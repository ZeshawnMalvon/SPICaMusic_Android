package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * 远端歌曲的外挂歌词（同目录同名 `.lrc`）。
 *
 * 不需要扫描期建映射：歌词地址可以由歌曲地址直接推导（换扩展名），
 * 一次 HEAD/GET 404 就知道有没有。命中后落盘 `filesDir/webdav_lyrics/<sha1>.lrc`，
 * 0 字节文件表示「这首歌确认没有 lrc」，避免每次播放都去问服务器。
 *
 * 与封面同一套取舍：远端曲库大多按专辑目录组织，同名 lrc 是最普遍的存放方式；
 * 内嵌 USLT/APIC 歌词需要整段标签解析，播放路径上成本过高，不做。
 */
object WebDavLyrics {
    private const val DIR = "webdav_lyrics"
    private const val MAX_LYRIC_BYTES = 1L * 1024L * 1024L

    private fun cacheDir(c: Context) = File(c.applicationContext.filesDir, DIR)

    /** 歌曲 URL → 同目录同名 .lrc 的 URL。 */
    fun lyricUrlFor(songUrl: String): String {
        val stripped = songUrl.substringBefore('?').substringBefore('#')
        val base = stripped.substringBeforeLast('.', stripped)
        return "$base.lrc"
    }

    /**
     * 取歌词文本。须在 IO 线程调用。
     * @return 歌词文本；确认没有（或读取失败）时返回 null
     */
    suspend fun load(c: Context, songUrl: String): String? = withContext(Dispatchers.IO) {
        val cfg = WebDavStore.active(c) ?: return@withContext null
        val dir = cacheDir(c)
        val f = File(dir, "${RemoteCover.sha1(songUrl)}.lrc")
        // 命中缓存
        if (f.isFile) {
            if (f.length() == 0L) return@withContext null
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            val cached = runCatching { f.readText() }.getOrNull()
            if (!cached.isNullOrBlank()) return@withContext cached
        }

        val url = lyricUrlFor(songUrl)
        val bytes = WebDavHttp.getBytes(cfg, url, maxBytes = MAX_LYRIC_BYTES)
        if (bytes == null) {
            // 404 / 网络失败：区分「确认没有」与「暂时读不到」没有意义——
            // 一次失败就下结论会让一次断网导致整库永久无歌词，这里只记日志不落负标记。
            Timber.tag("WebDav").d("歌词未取到：%s", url.substringAfterLast('/'))
            return@withContext null
        }
        val text = decodeText(bytes)
        if (text.isNullOrBlank()) {
            // 空文件按「没有歌词」处理并落负标记，避免反复下载
            runCatching {
                dir.mkdirs()
                f.writeBytes(ByteArray(0))
            }
            return@withContext null
        }
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${f.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) f.writeText(text)
        }
        text
    }

    /**
     * 歌词诊断：把 URL 推导 / 缓存 / HTTP / 解码每一环都跑一遍，给人话结论。
     * 由 [WebDavLibrary.diagnoseLyrics] 取曲库第一首 WebDAV 歌传入地址。
     */
    suspend fun diagnose(c: Context, songUrl: String): String = withContext(Dispatchers.IO) {
        val cfg = WebDavStore.active(c) ?: return@withContext "请先启用 WebDAV 并填写服务器地址"
        val dir = cacheDir(c)
        val f = File(dir, "${RemoteCover.sha1(songUrl)}.lrc")
        val url = lyricUrlFor(songUrl)
        fun pretty(s: String): String =
            runCatching { java.net.URLDecoder.decode(s.substringAfterLast('/'), "UTF-8") }.getOrDefault(s)
        buildString {
            append("歌曲：").append(pretty(songUrl)).append('\n')
            append("推导歌词地址：").append(pretty(url)).append('\n')
            append("缓存：").append(
                when {
                    !f.isFile -> "无"
                    f.length() == 0L -> "空标记（曾判定无歌词）"
                    else -> "${f.length()} 字节"
                },
            ).append('\n')
            val bytes = WebDavHttp.getBytes(cfg, url, maxBytes = MAX_LYRIC_BYTES)
            // 放在请求之后：上面的探测可能刚完成 Digest 挑战，这里才看得到协商结果
            append("认证：").append(WebDavHttp.authMode(cfg)).append('\n')
            append("下载：").append(
                when (bytes) {
                    null -> "失败（404 / 认证被拒 / 网络不通）"
                    else -> "${bytes.size} 字节"
                },
            ).append('\n')
            if (bytes != null) {
                val text = decodeText(bytes)
                append("解码：").append(
                    when {
                        text.isNullOrBlank() -> "空文本 / 解不出（可能二进制）"
                        else -> "OK ${text.length} 字符，首行：${text.lineSequence().firstOrNull()?.take(40)}"
                    },
                )
            }
        }
    }

    /** 「清空音频缓存」时一并清掉歌词缓存。 */
    fun clear(c: Context) {
        runCatching { cacheDir(c).deleteRecursively() }
    }

    private fun decodeText(bytes: ByteArray): String? {
        val (charset, offset) =
            when {
                bytes.size >= 3 &&
                    bytes[0] == 0xEF.toByte() &&
                    bytes[1] == 0xBB.toByte() &&
                    bytes[2] == 0xBF.toByte() -> Charsets.UTF_8 to 3

                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                    Charsets.UTF_16LE to 2

                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                    Charsets.UTF_16BE to 2

                // 中文 lrc 常见的 GBK 无 BOM：先按 UTF-8 严格解，失败再退回 GBK
                else -> Charsets.UTF_8 to 0
            }
        val payload = bytes.copyOfRange(offset, bytes.size)
        val strict =
            runCatching {
                charset
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(payload))
                    .toString()
            }.getOrNull()
        val text = strict ?: runCatching { String(payload, charset("GBK")) }.getOrNull() ?: return null
        if (text.any { it == '\u0000' }) return null
        return text.removePrefix("\uFEFF")
    }
}
