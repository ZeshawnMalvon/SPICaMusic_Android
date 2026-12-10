package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import android.os.ParcelFileDescriptor
import com.kyant.taglib.TagLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.storage.impl.remote.ReplayGainTags
import timber.log.Timber
import java.io.File

/**
 * 远端音频的**内嵌歌词**（标签里的 `LYRICS` / `UNSYNCEDLYRICS` / `USLT` / `©lyr`）。
 *
 * 与 [WebDavLyrics] 分工：那边读同目录的 `.lrc`，这边读文件标签里的歌词。
 * 远端没法像本地那样开 fd 让 TagLib 慢慢读，只能把「标签所在的那一段」
 * Range 下来、写成临时文件再交给 TagLib。
 *
 * 两道保险，因为远端拿到的是**不完整文件**：
 *  1. TagLib 正常解析 propertyMap（权威，键名已由 TagLib 归一化）；
 *  2. TagLib 读不出来时（截断、容器边角、键名不认识），直接在标签区字节里
 *     扫连续的时间标签行（`[00:12.34]...`）。≥3 行才算歌词，避免把音频
 *     数据里偶然出现的方括号当成歌词。
 *
 * 取多少字节按容器算：ID3v2 读头里声明的长度；FLAC 顺着 metadata block
 * 链走到 VORBIS_COMMENT 为止（大封面可能排在它前面）；其余先取 128KB。
 * MP4 的 moov 若挪到文件尾，这里读不到 —— 头部和尾部拼不成合法容器，
 * 这种文件在诊断里会明确写出来，不做假装成功。
 */
object WebDavTags {
    private const val SNIFF_BYTES = 128 * 1024
    private const val MAX_TAG_BYTES = 4 * 1024 * 1024

    /** TagLib propertyMap 里可能承载歌词的键，大写；按优先级排列（与本地路径一致）。 */
    private val LYRIC_KEYS =
        listOf("LYRICS", "UNSYNCEDLYRICS", "USLT", "LYRIC", "UNSYNCED LYRICS")

    /** LRC 行：[mm:ss]、[mm:ss.xx]、[mm:ss:xx]（最后一种是旧写法）。 */
    private val LRC_LINE = Regex("""^\s*\[\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?].*$""")

    /** 一次探测的完整结果，给诊断用。 */
    data class Probe(
        val container: String,
        val fetched: Int,
        val lyrics: String?,
        val tagKeys: List<String>,
        val viaRawScan: Boolean,
    )

    /**
     * 读远端文件里的内嵌歌词。
     * @return 歌词原文；没有内嵌歌词或读取失败返回 null
     */
    suspend fun readLyrics(c: Context, cfg: WebDavStore.Config, songUrl: String): String? =
        probe(c, cfg, songUrl).lyrics

    /** 跑一次完整探测（歌词 + 容器 + 标签键），供诊断显示。 */
    suspend fun probe(c: Context, cfg: WebDavStore.Config, songUrl: String): Probe =
        withContext(Dispatchers.IO) {
            val bytes = tagBytes(cfg, songUrl)
            if (bytes == null || bytes.isEmpty()) {
                return@withContext Probe("读取失败（无 Range / 认证被拒）", 0, null, emptyList(), false)
            }
            val container = containerOf(bytes)
            val (fromTagLib, keys) = readTagLib(c, bytes)
            val lyrics = fromTagLib ?: rawScan(bytes)
            Probe(
                container = container,
                fetched = bytes.size,
                lyrics = lyrics,
                tagKeys = keys,
                viaRawScan = fromTagLib == null && lyrics != null,
            )
        }

    // ── 取字节 ──────────────────────────────────────────────────────────────

    /** 标签所在的那段字节：先 128KB，再按容器声明补取一次。 */
    private fun tagBytes(cfg: WebDavStore.Config, url: String): ByteArray? {
        val head = WebDavHttp.getRange(cfg, url, 0, SNIFF_BYTES) ?: return null
        val need = when {
            // ID3v2：头里写死了总长度（含封面）
            ReplayGainTags.id3TagLength(head) > 0 -> ReplayGainTags.id3TagLength(head)
            // FLAC：顺着 block 链走到 VORBIS_COMMENT 为止
            isFlac(head) -> flacExtent(head)
            else -> head.size
        }
        if (need <= head.size || need > MAX_TAG_BYTES) return head
        return WebDavHttp.getRange(cfg, url, 0, need) ?: head
    }

    private fun isFlac(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() &&
            b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()

    /**
     * FLAC 的 metadata 区到 VORBIS_COMMENT 结尾为止的字节数。
     *
     * 顺序是 STREAMINFO → 其余 block，PICTURE（封面，可能几 MB）完全可能排在
     * VORBIS_COMMENT 前面，所以不能像 MP3 那样只看头 128KB。
     */
    private fun flacExtent(b: ByteArray): Int {
        var off = 4
        while (off + 4 <= b.size) {
            val flag = b[off].toInt()
            val type = flag and 0x7F
            val len = ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)
            if (len < 0) return off
            off += 4 + len
            // type 4 = VORBIS_COMMENT；读完它就够了，后面的封面不用下
            if (type == 4) return off
            if (flag and 0x80 != 0) return off
            if (off > MAX_TAG_BYTES) return off
        }
        return off
    }

    private fun containerOf(b: ByteArray): String {
        fun at(i: Int) = b.getOrNull(i)?.toInt()?.toChar() ?: ' '
        return when {
            at(0) == 'I' && at(1) == 'D' && at(2) == '3' -> "ID3v2（MP3）"
            isFlac(b) -> "FLAC"
            at(4) == 'f' && at(5) == 't' && at(6) == 'y' && at(7) == 'p' ->
                "MP4/M4A（moov 在文件尾时读不到）"
            at(0) == 'O' && at(1) == 'g' && at(2) == 'g' && at(3) == 'S' -> "OGG"
            at(0) == 'R' && at(1) == 'I' && at(2) == 'F' && at(3) == 'F' -> "WAV"
            else -> "未知（前 4 字节 ${b.take(4).joinToString(" ") { "%02X".format(it) }}）"
        }
    }

    // ── 解析 ────────────────────────────────────────────────────────────────

    /** TagLib 解析。返回 (歌词, 标签键列表)。 */
    private fun readTagLib(c: Context, bytes: ByteArray): Pair<String?, List<String>> {
        val tmp =
            runCatching {
                File.createTempFile("wdtag", ".bin", c.cacheDir).also { it.writeBytes(bytes) }
            }.getOrNull() ?: return null to emptyList()
        try {
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            // detachFd() 把 fd 所有权转给 TagLib，由它读完关闭（与本地内嵌路径同一范式）
            val fd = pfd.use { it.detachFd() }
            val map = TagLib.getMetadata(fd = fd, readPictures = false)?.propertyMap
                ?: return null to emptyList()
            val keys = map.keys.map { it.uppercase() }.sorted()
            val text =
                LYRIC_KEYS
                    .asSequence()
                    .mapNotNull { key ->
                        map.entries
                            .firstOrNull { it.key.equals(key, ignoreCase = true) }
                            ?.value
                            ?.firstOrNull()
                            ?.takeIf { it.isNotBlank() }
                    }.firstOrNull()
            return text to keys
        } catch (e: Throwable) {
            Timber.tag("WebDav").d(e, "TagLib 解析内嵌歌词失败")
            return null to emptyList()
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /**
     * 兜底：在标签区字节里扫连续的时间标签行。
     *
     * 宽松 UTF-8 解码（非法序列替换掉）—— 标签区里除了歌词还有二进制帧头，
     * 严格解码整段必失败，但 LRC 行本身在 UTF-8 下是完整的。要求 ≥3 行
     * 才算命中，宁可读不到也不把音频数据当歌词。
     */
    private fun rawScan(bytes: ByteArray): String? {
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return null
        val hits = ArrayList<String>(32)
        for (line in text.lineSequence()) {
            val t = line.trim('\u0000', ' ', '\t')
            if (LRC_LINE.matches(t)) hits.add(t)
            if (hits.size >= 3) return hits.joinToString("\n")
        }
        return null
    }
}
