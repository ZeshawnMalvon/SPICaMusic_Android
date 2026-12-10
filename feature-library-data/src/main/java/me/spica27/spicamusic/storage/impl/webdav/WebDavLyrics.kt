package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 远端歌曲的外挂歌词（同目录的 `.lrc`）。
 *
 * 不需要扫描期建映射：歌词地址可以由歌曲地址推导（换扩展名）。命中后落盘
 * `filesDir/webdav_lyrics/<sha1>.lrc`，0 字节文件表示「这首歌确认没有 lrc」。
 *
 * 查找分三级，因为**只靠「同名换扩展名」不够用**：
 *  1. 先按 `歌名.lrc` 直接 GET —— 绝大多数曲库是这个摆法，一次 RTT；
 *  2. 再 PROPFIND 列一遍同目录（含 `lyrics/` 子目录），按文件名归一化匹配。
 *     实际曲库里歌词与音频的命名常常不逐字一致：`01. 歌名` 对 `歌名`、
 *     `歌名 (Live).lrc` 对 `歌名.flac`、`歌名 - 歌手.lrc` 等等，
 *     只做第 1 步会让这类曲库整库「没有歌词」；
 *  3. 最后读音频文件自己的标签（[WebDavTags]）—— 不少曲库把歌词内嵌在
 *     LYRICS / USLT 里，根本没有单独的 .lrc 文件。这一步要把文件头下下来，
 *     所以排在最后。
 *
 * 与封面同一套取舍：远端曲库大多按专辑目录组织；内嵌 USLT 需要整段标签解析，
 * 播放路径上成本过高，不做。
 */
object WebDavLyrics {
    private const val DIR = "webdav_lyrics"
    private const val MAX_LYRIC_BYTES = 1L * 1024L * 1024L

    /**
     * 缓存版本。
     *
     * v1 只有「同目录 .lrc」，那时写入的空标记（0 字节 = 这首歌没歌词）是在
     * **还不读内嵌标签**的年代下的结论，直接沿用会让内嵌歌词永远读不到。
     * v2 靠 TagLib 读内嵌标签，但它对截断文件直接放弃，于是 v2 缓存里存的
     * 是「只有三行」的残缺歌词（文本扫描兜底的产物）——同样不能用。
     * 每次换解析策略就升一版，让旧结论自然失效，代价只是目录里多几个死
     * 文件（清缓存会带走）。
     */
    private const val CACHE_VERSION = 3

    /** 直接推导时依次尝试的后缀。Linux 上的 WebDAV 区分大小写，`.LRC` 并不少见。 */
    private val DIRECT_SUFFIXES = listOf("lrc", "LRC", "txt")

    private val LYRIC_EXTS = setOf("lrc", "txt", "ttml", "ttml2", "yrc")

    /** 歌词常单独放在这些同名子目录里。 */
    private val LYRIC_DIR_NAMES = setOf("lyrics", "lyric", "lrc", "歌词")

    /**
     * 本进程内已确认「服务器上确实没有这首歌的歌词」的地址。
     *
     * 只缓存**列目录成功但没找到**的结论；网络失败一律不记——
     * 否则一次断网会让这一会话里的整库都读不到歌词。
     */
    private val knownMissing: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun cacheDir(c: Context) = File(c.applicationContext.filesDir, DIR)

    /** 一首歌的歌词缓存文件（见 [CACHE_VERSION] 的说明）。 */
    private fun cacheFile(dir: File, songUrl: String): File =
        File(dir, "${RemoteCover.sha1(songUrl)}.v$CACHE_VERSION.lrc")

    /** 歌曲 URL → 同目录同名的 .lrc 地址（保留给诊断显示）。 */
    fun lyricUrlFor(songUrl: String): String = "${baseOf(songUrl)}.lrc"

    /**
     * 取歌词文本。须在 IO 线程调用。
     * @return 歌词文本；确认没有（或读取失败）时返回 null
     */
    suspend fun load(c: Context, songUrl: String): String? = withContext(Dispatchers.IO) {
        val cfg = WebDavStore.active(c) ?: return@withContext null
        val dir = cacheDir(c)
        val f = cacheFile(dir, songUrl)
        // 命中缓存
        if (f.isFile) {
            if (f.length() == 0L) return@withContext null
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            val cached = runCatching { f.readText() }.getOrNull()
            if (!cached.isNullOrBlank()) return@withContext cached
        }
        if (songUrl in knownMissing) return@withContext null

        // 1) 同目录同名 .lrc —— 最常见，一次请求就能命中
        val base = baseOf(songUrl)
        fetchText(cfg, "$base.lrc")?.let {
            save(dir, f, it)
            return@withContext it
        }

        // 2) 列目录按文件名找（覆盖 .LRC/.txt、lyrics/ 子目录、序号与括号写法）
        val lookup = findByListing(cfg, songUrl)
        if (lookup.url != null) {
            val text = fetchText(cfg, lookup.url)
            if (text != null) {
                save(dir, f, text)
                return@withContext text
            }
        }
        if (!lookup.listed) {
            // 服务器不让列目录时才盲试其余后缀；能列目录的话上面已经看全了
            for (suffix in DIRECT_SUFFIXES.drop(1)) {
                fetchText(cfg, "$base.$suffix")?.let {
                    save(dir, f, it)
                    return@withContext it
                }
            }
        }

        // 3) 内嵌标签：歌词直接写在音频文件里。放在最后是因为要按容器结构
        //    往下 Range（256KB 起，必要时跳到块边界或读文件尾），比上面几条贵。
        WebDavTags.readLyrics(cfg, songUrl)?.takeIf { it.isNotBlank() }?.let {
            save(dir, f, it)
            return@withContext it
        }

        // 只有「列目录成功、也没有内嵌歌词」才算确认这首歌没歌词；
        // 网络/权限失败不记，否则一次断网会让这一会话整库读不到歌词。
        if (lookup.listed) knownMissing += songUrl
        Timber.tag("WebDav").d(
            "歌词未取到（%s）：%s",
            if (lookup.listed) "无 .lrc 且无内嵌" else "网络/权限失败",
            fileNameOf(songUrl),
        )
        null
    }

    /**
     * 歌词诊断：把 URL 推导 / 缓存 / HTTP / 目录匹配 / 解码每一环都跑一遍，给人话结论。
     * 由 [WebDavLibrary.diagnoseLyrics] 取曲库第一首 WebDAV 歌传入地址。
     */
    suspend fun diagnose(c: Context, songUrl: String): String = withContext(Dispatchers.IO) {
        val cfg = WebDavStore.active(c) ?: return@withContext "请先启用 WebDAV 并填写服务器地址"
        val dir = cacheDir(c)
        val f = cacheFile(dir, songUrl)
        val url = lyricUrlFor(songUrl)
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
            var bytes = WebDavHttp.getBytes(cfg, url, maxBytes = MAX_LYRIC_BYTES)
            var hit = if (bytes != null) "同名 .lrc" else null
            if (bytes == null && DIRECT_SUFFIXES.size > 1) {
                for (suffix in DIRECT_SUFFIXES.drop(1)) {
                    bytes = WebDavHttp.getBytes(cfg, "${baseOf(songUrl)}.$suffix", MAX_LYRIC_BYTES)
                    if (bytes != null) {
                        hit = "同名 .$suffix"
                        break
                    }
                }
            }
            // 放在请求之后：上面的探测可能刚完成 Digest 挑战，这里才看得到协商结果
            append("认证：").append(WebDavHttp.authMode(cfg)).append('\n')
            append("下载：").append(
                when {
                    bytes != null && hit != null -> "${bytes.size} 字节（$hit）"
                    else -> "同名文件不存在（404 / 认证被拒 / 网络不通）"
                },
            ).append('\n')
            if (bytes == null) {
                val lookup = findByListing(cfg, songUrl)
                append("目录匹配：").append(
                    when {
                        !lookup.listed -> "列目录失败 —— 服务器不允许 PROPFIND 列文件，或网络不通"
                        lookup.url == null -> "同目录及 lyrics/ 里没有能对上的歌词文件"
                        else -> pretty(lookup.url) + "（按文件名匹配命中）"
                    },
                ).append('\n')
                val probe = WebDavTags.probe(cfg, songUrl)
                append("内嵌标签：").append(
                    when {
                        probe.lyrics != null ->
                            "OK ${probe.lyrics.length} 字符" +
                                when (probe.source) {
                                    "scan" -> "（结构解析失败，靠文本扫描捞到，可能不全）"
                                    else -> "（来源 ${probe.source}）"
                                } +
                                "，首行：${probe.lyrics.lineSequence().firstOrNull()?.take(40)}"
                        else -> "读不到 —— 标签里没有歌词键，或容器结构不支持"
                    },
                ).append('\n')
                append("容器：").append(probe.container)
                    .append(" · 取了 ").append(probe.fetched / 1024).append("KB").append('\n')
                append("标签键：").append(
                    when {
                        probe.tagKeys.isEmpty() -> "（没解析出任何标签键）"
                        probe.tagKeys.size <= 15 -> probe.tagKeys.joinToString(", ")
                        else -> probe.tagKeys.take(15).joinToString(", ") + " …共 ${probe.tagKeys.size} 个"
                    },
                )
            }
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
        knownMissing.clear()
        runCatching { cacheDir(c).deleteRecursively() }
    }

    // ── 查找 ────────────────────────────────────────────────────────────────

    private data class Lookup(val url: String?, val listed: Boolean)

    /** GET 一次候选地址并解码；不存在或解不出返回 null。 */
    private fun fetchText(cfg: WebDavStore.Config, url: String): String? {
        val bytes = WebDavHttp.getBytes(cfg, url, maxBytes = MAX_LYRIC_BYTES) ?: return null
        return decodeText(bytes)?.takeIf { it.isNotBlank() }
    }

    /** 列同目录（及歌词子目录），按文件名找歌词。 */
    private suspend fun findByListing(cfg: WebDavStore.Config, songUrl: String): Lookup {
        val dirUrl = songUrl.substringBefore('?').substringBefore('#').substringBeforeLast('/', "") + "/"
        if (dirUrl == "/") return Lookup(null, false)
        val entries = runCatching { WebDavClient.list(cfg, dirUrl) }.getOrNull()
            ?: return Lookup(null, false)

        val songBase = baseNameOf(decodeName(fileNameOf(songUrl)))
        pick(entries, songBase)?.let { return Lookup(it.url, true) }

        val lyricDirs = entries.filter { it.isDir && it.name.lowercase() in LYRIC_DIR_NAMES }
        for (sub in lyricDirs) {
            val subEntries = runCatching { WebDavClient.list(cfg, sub.url) }.getOrNull() ?: continue
            pick(subEntries, songBase)?.let { return Lookup(it.url, true) }
        }
        return Lookup(null, true)
    }

    /** 从一层条目里挑歌词文件：逐字同名 → 归一化同名 → 互相包含（长度接近）。 */
    private fun pick(entries: List<WebDavClient.Entry>, songBase: String): WebDavClient.Entry? {
        val lyrics = entries.filter { !it.isDir && extOf(it.name) in LYRIC_EXTS }
        if (lyrics.isEmpty()) return null
        lyrics.firstOrNull { baseNameOf(it.name).equals(songBase, ignoreCase = true) }?.let { return it }
        val target = fold(songBase)
        if (target.isEmpty()) return null
        lyrics.firstOrNull { fold(baseNameOf(it.name)) == target }?.let { return it }
        // 「01. 歌名」「歌名 (Live)」「歌名 - 歌手」这类写法；长度差太大就不认，避免串到别的歌
        return lyrics.firstOrNull {
            val n = fold(baseNameOf(it.name))
            n.isNotEmpty() &&
                (n.contains(target) || target.contains(n)) &&
                abs(n.length - target.length) <= 12
        }
    }

    /** 归一化：小写、去序号前缀、去括号补充说明、去空白与分隔符。 */
    private fun fold(s: String): String =
        s.lowercase()
            .replace(Regex("^\\s*\\d{1,3}\\s*[.\\-_、]?\\s*"), "")
            .replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), "")
            .replace(Regex("[\\s._\\-·]+"), "")

    private fun fileNameOf(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/')

    private fun baseNameOf(name: String): String = name.substringBeforeLast('.', name)

    private fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    private fun decodeName(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    /**
     * 歌曲 URL → 去扩展名的基址（扩展名取**最后一段**里的点，别把目录名里的点砍掉）。
     * 百分号编码保持原样，交给 [WebDavHttp.encode] 统一处理。
     */
    private fun baseOf(songUrl: String): String {
        val stripped = songUrl.substringBefore('?').substringBefore('#')
        val slash = stripped.lastIndexOf('/')
        val dot = stripped.lastIndexOf('.')
        return if (dot > slash) stripped.substring(0, dot) else stripped
    }

    private fun save(dir: File, f: File, text: String) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${f.name}.${System.nanoTime()}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) f.writeText(text)
        }
    }

    private fun pretty(s: String): String =
        runCatching { URLDecoder.decode(s.substringAfterLast('/'), "UTF-8") }
            .getOrDefault(s.substringAfterLast('/'))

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
