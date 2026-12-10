package me.spica27.spicamusic.storage.impl.webdav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.charset.Charset

/**
 * 远端音频的**内嵌歌词**（标签里的 `LYRICS` / `UNSYNCEDLYRICS` / `USLT` / `SYLT` / `©lyr`）。
 *
 * 与 [WebDavLyrics] 分工：那边读同目录的 `.lrc`，这边读文件标签里的歌词。
 *
 * 以前把「标签区那一段」Range 下来交给 TagLib 解析，实测不可行：
 * TagLib 面对**被截断的文件**会直接判为无效容器，`propertyMap` 返回空
 * （诊断里表现成「标签键：没解析出任何标签」，但其实标签就在那 128KB 里）。
 * 所以这里改成自己按容器格式解析元数据，不依赖完整文件：
 *
 *  - **FLAC**：`fLaC` + 元数据块链，找 type=4 的 VORBIS_COMMENT，
 *    按小端长度逐条读 `KEY=value`。封面（PICTURE）排在前面时按块长度
 *    **跳到该块起点**再读，不把几 MB 的封面下下来。
 *  - **MP3/ID3v2**：按帧遍历，取 `USLT`（无时间轴歌词）、`TXXX`（描述含
 *    LYRIC 的自定义帧）、`SYLT`（同步歌词，转成 LRC 行）。
 *  - **MP4/M4A**：扫描 `©lyr` atom + 其后的 `data` atom 载荷；
 *    moov 在文件尾的，单独取尾部一段来找。
 *  - **OGG**：扫描 `\x03vorbis` 注释头，复用 vorbis 解析。
 *
 * 取字节是**按需增长**的：先 256KB，结构没读完就涨到 1MB、4MB；
 * 遇到超大前置块则按绝对偏移跳读。全部失败才退到文本扫描（扫连续 LRC 行）。
 */
object WebDavTags {
    /** 首轮窗口。绝大多数文件的标签都在这个范围内。 */
    private const val FIRST_WINDOW = 256 * 1024

    /** 跳读窗口：跳过前置大块后，读目标块用这么大。 */
    private const val JUMP_WINDOW = 1024 * 1024

    /** 逐轮增长的窗口上限。 */
    private const val MAX_WINDOW = 4 * 1024 * 1024

    /** vorbis 单条 entry / ID3 单帧的合理上限，超过就认为结构坏了。 */
    private const val ENTRY_CAP = 8 * 1024 * 1024

    /** MP4 尾部探测窗口（moov 在文件尾时）。 */
    private const val TAIL_WINDOW = 1024 * 1024

    /** 可能承载歌词的键，大写；按优先级排列。 */
    private val LYRIC_KEYS =
        listOf("LYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS", "LYRIC", "LYRICS-XXX", "USLT")

    /** LRC 行：[mm:ss]、[mm:ss.xx]、[mm:ss:xx]（最后一种是旧写法）。 */
    private val LRC_LINE = Regex("""^\s*\[\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?].*$""")

    private val GBK: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    /** 一次探测的完整结果，给诊断用。 */
    data class Probe(
        val container: String,
        val fetched: Int,
        val lyrics: String?,
        val tagKeys: List<String>,
        /** 命中来源：vorbis / uslt / sylt / txxx / mp4 / ogg / scan。 */
        val source: String,
    ) {
        /** 是否只靠文本扫描兜底（TagLib 或结构解析都没认出来）。 */
        val viaRawScan: Boolean get() = source == "scan"
    }

    /**
     * 读远端文件里的内嵌歌词。
     * @return 歌词原文；没有内嵌歌词或读取失败返回 null
     */
    suspend fun readLyrics(cfg: WebDavStore.Config, songUrl: String): String? =
        probe(cfg, songUrl).lyrics

    /** 跑一次完整探测（歌词 + 容器 + 标签键），供诊断显示。 */
    suspend fun probe(cfg: WebDavStore.Config, songUrl: String): Probe =
        withContext(Dispatchers.IO) {
            var largest: Seg? = null
            var container = ""
            var major = 0
            var keys = emptyList<String>()

            // 1) 从头部按窗口增长，能读全就读全
            for (window in intArrayOf(FIRST_WINDOW, 1024 * 1024, MAX_WINDOW)) {
                val b = WebDavHttp.getRange(cfg, songUrl, 0, window)
                    ?: return@withContext Probe("读取失败（Range 被拒 / 认证失败）", 0, null, keys, "")
                val seg = Seg(b, 0L)
                if (largest == null || b.size > largest!!.bytes.size) largest = seg
                if (container.isEmpty()) {
                    container = containerOf(b)
                    major = if (isId3(b)) b[3].toInt() and 0xFF else 0
                }
                val p = parse(seg, container, major)
                if (p.keys.isNotEmpty()) keys = p.keys
                p.lyrics?.let { return@withContext Probe(container, b.size, it, keys, p.source) }
                // MP4 首轮读完不代表没歌词：moov 可能整个挪在文件尾，留给后面单独取
                if (!p.needMore && !container.startsWith("MP4")) {
                    return@withContext Probe(container, b.size, null, keys, "")
                }

                // 结构被一个超大前置块挡住（多半是封面）：按偏移跳读，别下整个封面
                val jump = p.wantOffset
                if (jump != null && jump >= b.size) {
                    val j = WebDavHttp.getRange(cfg, songUrl, jump, JUMP_WINDOW)
                    if (j != null && j.isNotEmpty()) {
                        val js = Seg(j, jump)
                        val p2 = parse(js, container, major)
                        if (p2.keys.isNotEmpty()) keys = p2.keys
                        p2.lyrics?.let {
                            return@withContext Probe(container, b.size + j.size, it, keys, p2.source)
                        }
                        if (!p2.needMore) {
                            return@withContext Probe(container, b.size + j.size, null, keys, "")
                        }
                    }
                }
                // 服务器给的比要的少 = 文件本身就这么短，再涨也没用
                if (b.size < window) break
            }

            // 2) MP4 的 moov 常挪到文件尾，头部窗口里没有
            if (container.startsWith("MP4")) {
                val total = WebDavHttp.contentLength(cfg, songUrl)
                if (total != null && total > TAIL_WINDOW) {
                    val start = total - TAIL_WINDOW
                    val tail = WebDavHttp.getRange(cfg, songUrl, start, TAIL_WINDOW)
                    if (tail != null && tail.isNotEmpty()) {
                        val ts = Seg(tail, start)
                        mp4Lyrics(ts)?.let {
                            return@withContext Probe(container, tail.size, it, keys, "mp4-tail")
                        }
                    }
                }
            }

            // 3) 兜底：在已有字节里扫连续 LRC 行
            val scan = largest?.let { rawScan(it.bytes) }
            Probe(
                container = container.ifEmpty { "未知" },
                fetched = largest?.bytes?.size ?: 0,
                lyrics = scan,
                tagKeys = keys,
                source = if (scan != null) "scan" else "",
            )
        }.also { if (it.lyrics == null) Timber.tag("WebDav").d("内嵌歌词未取到：%s", it.container) }

    // ── 分段读取：以文件绝对偏移寻址 ──────────────────────────────────────

    private class Seg(val bytes: ByteArray, val base: Long) {
        val end: Long get() = base + bytes.size
        fun has(off: Long, n: Int): Boolean = off >= base && off + n <= end
        fun u8(off: Long): Int = bytes[(off - base).toInt()].toInt() and 0xFF
        fun be16(off: Long): Int = (u8(off) shl 8) or u8(off + 1)
        fun be24(off: Long): Int = (u8(off) shl 16) or (u8(off + 1) shl 8) or u8(off + 2)
        fun be32(off: Long): Long = (be16(off).toLong() shl 16) or be16(off + 2).toLong()
        fun le32(off: Long): Long =
            u8(off).toLong() or
                (u8(off + 1).toLong() shl 8) or
                (u8(off + 2).toLong() shl 16) or
                (u8(off + 3).toLong() shl 24)

        /** ID3 的 syncsafe 整数（每字节只用低 7 位）。 */
        fun syncsafe(off: Long): Long =
            ((u8(off) and 0x7F).toLong() shl 21) or
                ((u8(off + 1) and 0x7F).toLong() shl 14) or
                ((u8(off + 2) and 0x7F).toLong() shl 7) or
                (u8(off + 3) and 0x7F).toLong()

        fun slice(off: Long, len: Int): ByteArray =
            bytes.copyOfRange((off - base).toInt(), (off - base).toInt() + len)
    }

    private data class Parsed(
        val lyrics: String?,
        val keys: List<String>,
        /** 结构没读完，需要更大的窗口或跳到 [wantOffset]。 */
        val needMore: Boolean,
        /** 缺的那段的绝对起点（块/帧边界，可据此重新开读）。 */
        val wantOffset: Long? = null,
        val source: String = "",
    )

    /**
     * 按容器分派解析。
     *
     * 容器与 ID3 版本由调用方传进来，不在这里就地判断——跳读回来的分段
     * 起点不在文件头，`fLaC` / `ID3` 标识都不在那个位置。
     */
    private fun parse(seg: Seg, container: String, major: Int): Parsed = when {
        container.startsWith("FLAC") -> parseFlac(seg)
        container.startsWith("ID3v2") -> parseId3(seg, major)
        else -> parseByScan(seg)
    }

    private fun isFlac(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() &&
            b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()

    private fun isId3(b: ByteArray): Boolean =
        b.size >= 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() &&
            b[2] == '3'.code.toByte()

    private fun containerOf(b: ByteArray): String {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        fun ch(i: Int) = at(i).toChar()
        return when {
            isId3(b) -> "ID3v2（MP3）"
            isFlac(b) -> "FLAC"
            ch(4) == 'f' && ch(5) == 't' && ch(6) == 'y' && ch(7) == 'p' -> "MP4/M4A"
            ch(0) == 'O' && ch(1) == 'g' && ch(2) == 'g' && ch(3) == 'S' -> "OGG"
            ch(0) == 'R' && ch(1) == 'I' && ch(2) == 'F' && ch(3) == 'F' -> "WAV"
            at(0) == 0x30 && at(1) == 0x26 && at(2) == 0xB2 -> "WMA/ASF"
            else -> "未知（前 4 字节 ${b.take(4).joinToString(" ") { "%02X".format(it) }}）"
        }
    }

    // ── FLAC ───────────────────────────────────────────────────────────────

    /**
     * FLAC 元数据块链。
     *
     * 从 [Seg.base] 开始当一个块头读——这样既能从文件头（跳过 `fLaC`）走，
     * 也能从跳读回来的块边界继续。
     */
    private fun parseFlac(seg: Seg): Parsed {
        var off = if (seg.base == 0L) 4L else seg.base
        while (true) {
            if (!seg.has(off, 4)) return Parsed(null, emptyList(), true, off)
            val flag = seg.u8(off)
            val type = flag and 0x7F
            val len = seg.be24(off + 1)
            val data = off + 4
            if (type == 4) {
                // VORBIS_COMMENT：内容本身可能很大（内嵌封面会转 base64 塞在这里），
                // 但只要按 entry 顺序往下读，通常几条就能遇到 LYRICS。
                return parseVorbis(seg, data, len.toLong())
            }
            if (data + len > seg.end) {
                // 前面有个放不下的大块（PICTURE 封面）；跳到它的末尾继续，不下这段
                return Parsed(null, emptyList(), true, data + len)
            }
            off = data + len
            if (flag and 0x80 != 0) return Parsed(null, emptyList(), false) // 到链尾了
        }
    }

    /** vorbis comment：`vendorLen(4,LE) vendor count(4,LE) [len(4,LE) "KEY=value"]*`。 */
    private fun parseVorbis(seg: Seg, start: Long, len: Long): Parsed {
        var off = start
        if (!seg.has(off, 4)) return Parsed(null, emptyList(), true, off)
        val vendorLen = seg.le32(off)
        off += 4
        if (vendorLen > ENTRY_CAP) return Parsed(null, emptyList(), false)
        if (off + vendorLen > seg.end) return Parsed(null, emptyList(), true, off)
        off += vendorLen
        if (!seg.has(off, 4)) return Parsed(null, emptyList(), true, off)
        val count = seg.le32(off)
        off += 4
        if (count > 100_000) return Parsed(null, emptyList(), false)

        val keys = ArrayList<String>(16)
        var i = 0L
        while (i < count) {
            if (!seg.has(off, 4)) return Parsed(null, keys, true, off)
            val n = seg.le32(off)
            off += 4
            if (n <= 0 || n > ENTRY_CAP) return Parsed(null, keys, false)
            if (off + n > seg.end) return Parsed(null, keys, true, off)
            val entry = seg.slice(off, n.toInt())
            val eq = entry.indexOf('='.code.toByte())
            if (eq > 0) {
                val key = String(entry, 0, eq, Charsets.UTF_8).uppercase()
                keys += key
                if (key in LYRIC_KEYS) {
                    val value = decodeLoose(entry.copyOfRange(eq + 1, entry.size))
                    if (value.isNotBlank()) return Parsed(clean(value), keys, false, null, "vorbis")
                }
            }
            off += n
            i++
        }
        return Parsed(null, keys, false)
    }

    // ── ID3v2（MP3）────────────────────────────────────────────────────────

    private fun parseId3(seg: Seg, major: Int): Parsed {
        val fromHead = seg.base == 0L
        val flags = if (fromHead) seg.u8(5) else 0
        val tagSize = if (fromHead) seg.syncsafe(6) else Long.MAX_VALUE
        var off = if (fromHead) 10L else seg.base
        if (fromHead && flags and 0x40 != 0) {
            // 扩展头：v2.3 的 4 字节长度不含自身，v2.4 的 syncsafe 含自身
            if (!seg.has(off, 4)) return Parsed(null, emptyList(), true, off)
            val ext = if (major >= 4) seg.syncsafe(off) else seg.be32(off) + 4
            off += ext
        }
        val tagEnd = if (fromHead) 10L + tagSize else Long.MAX_VALUE
        val keys = ArrayList<String>(16)
        var sylt: String? = null
        var uslt: String? = null
        var txxx: String? = null

        while (off + 10 <= tagEnd) {
            if (!seg.has(off, 10)) return Parsed(uslt ?: sylt ?: txxx, keys, true, off)
            val id = String(seg.slice(off, 4), Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break // 到 padding
            val size = if (major >= 4) seg.syncsafe(off + 4) else seg.be32(off + 4)
            val body = off + 10
            if (size <= 0 || body + size > tagEnd + 1) break
            if (body + size > seg.end) return Parsed(null, keys, true, off)
            keys += id
            val frame = seg.slice(body, size.toInt())
            when (id) {
                "USLT" -> if (uslt == null) uslt = readUslt(frame)
                "SYLT" -> if (sylt == null) sylt = readSylt(frame)
                "TXXX" -> if (txxx == null) txxx = readTxxx(frame)
            }
            off = body + size
        }
        return when {
            !uslt.isNullOrBlank() -> Parsed(clean(uslt!!), keys, false, null, "uslt")
            !sylt.isNullOrBlank() -> Parsed(clean(sylt!!), keys, false, null, "sylt")
            !txxx.isNullOrBlank() -> Parsed(clean(txxx!!), keys, false, null, "txxx")
            else -> Parsed(null, keys, false)
        }
    }

    /** USLT：`enc(1) lang(3) 描述(0 结尾) 歌词`。 */
    private fun readUslt(f: ByteArray): String? {
        if (f.size < 5) return null
        val enc = f[0].toInt() and 0xFF
        val textStart = skipTerminated(f, 4, wide = enc == 1 || enc == 2)
        if (textStart < 0 || textStart >= f.size) return null
        return decodeId3(f, textStart, f.size, enc)
    }

    /** TXXX：`enc(1) 描述(0 结尾) 值`；只认描述里带 LYRIC 的。 */
    private fun readTxxx(f: ByteArray): String? {
        if (f.size < 2) return null
        val enc = f[0].toInt() and 0xFF
        val wide = enc == 1 || enc == 2
        val valueStart = skipTerminated(f, 1, wide)
        if (valueStart < 0 || valueStart >= f.size) return null
        val desc = decodeId3(f, 1, (valueStart - if (wide) 2 else 1).coerceAtLeast(1), enc)
        if (!desc.uppercase().contains("LYRIC")) return null
        return decodeId3(f, valueStart, f.size, enc)
    }

    /**
     * SYLT：`enc(1) lang(3) 时间格式(1) 内容类型(1) 描述(0 结尾)` 之后是
     * `文本(0 结尾) 时间(4,BE,毫秒)` 反复。转成 LRC 行，播放页就能直接用。
     */
    private fun readSylt(f: ByteArray): String? {
        if (f.size < 7) return null
        val enc = f[0].toInt() and 0xFF
        val timeFormat = f[4].toInt() and 0xFF
        if (timeFormat != 2) return null // 2 = 毫秒；其他单位不猜
        val wide = enc == 1 || enc == 2
        var off = skipTerminated(f, 6, wide)
        if (off < 0) return null
        val out = StringBuilder()
        while (off < f.size) {
            val textEnd = skipTerminated(f, off, wide)
            if (textEnd < 0) break
            val bodyEnd = textEnd - if (wide) 2 else 1
            if (bodyEnd < off) break
            val text = decodeId3(f, off, bodyEnd, enc).trim()
            if (textEnd + 4 > f.size) break
            val ms = ((f[textEnd].toInt() and 0xFF) shl 24) or
                ((f[textEnd + 1].toInt() and 0xFF) shl 16) or
                ((f[textEnd + 2].toInt() and 0xFF) shl 8) or
                (f[textEnd + 3].toInt() and 0xFF)
            if (text.isNotEmpty()) {
                out.append(
                    String.format(
                        "[%02d:%02d.%03d]%s\n",
                        ms / 60000,
                        (ms / 1000) % 60,
                        ms % 1000,
                        text,
                    ),
                )
            }
            off = textEnd + 4
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    /** 跳过以 0 结尾的字符串，返回其后第一个字节的下标；找不到返回 -1。 */
    private fun skipTerminated(f: ByteArray, start: Int, wide: Boolean): Int {
        if (start >= f.size) return -1
        var i = start
        if (wide) {
            while (i + 1 < f.size) {
                if (f[i].toInt() == 0 && f[i + 1].toInt() == 0) return i + 2
                i += 2
            }
        } else {
            while (i < f.size) {
                if (f[i].toInt() == 0) return i + 1
                i++
            }
        }
        return -1
    }

    /** ID3 文本帧解码：0=Latin1（中文标签常实为 GBK）/1=UTF-16 带 BOM/2=UTF-16BE/3=UTF-8。 */
    private fun decodeId3(f: ByteArray, from: Int, to: Int, enc: Int): String {
        if (from >= to || from < 0 || to > f.size) return ""
        val raw = f.copyOfRange(from, to)
        return when (enc) {
            0 -> {
                // 声明是 Latin1，但中文曲库里绝大多数实际写的是 GBK；能按 GBK 解就用 GBK
                val gbk = GBK?.let { cs ->
                    runCatching {
                        cs.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(raw))
                            .toString()
                    }.getOrNull()
                }
                gbk ?: String(raw, Charsets.ISO_8859_1)
            }
            1 -> decodeUtf16(raw, withBom = true)
            2 -> decodeUtf16(raw, withBom = false)
            else -> String(raw, Charsets.UTF_8)
        }
    }

    private fun decodeUtf16(raw: ByteArray, withBom: Boolean): String {
        if (raw.size >= 2) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            val le = if (withBom) (b0 == 0xFF && b1 == 0xFE) else true
            val skip = if (withBom && (b0 == 0xFF || b0 == 0xFE)) 2 else 0
            return String(raw, skip, raw.size - skip, if (le) Charsets.UTF_16LE else Charsets.UTF_16BE)
        }
        return String(raw, Charsets.UTF_16LE)
    }

    // ── MP4 / OGG / 其他 ───────────────────────────────────────────────────

    private fun parseByScan(seg: Seg): Parsed {
        mp4Lyrics(seg)?.let { return Parsed(it, emptyList(), false, null, "mp4") }
        oggLyrics(seg)?.let { return Parsed(it, emptyList(), false, null, "ogg") }
        return Parsed(null, emptyList(), false)
    }

    /** MP4：找 `©lyr` atom，其后第一个子 atom 是 `data`，载荷从 +16 开始。 */
    private fun mp4Lyrics(seg: Seg): String? {
        var i = seg.base
        while (i + 8 <= seg.end) {
            if (seg.u8(i) == 0xA9 &&
                seg.u8(i + 1) == 'l'.code &&
                seg.u8(i + 2) == 'y'.code &&
                seg.u8(i + 3) == 'r'.code
            ) {
                val child = i + 4
                if (seg.has(child, 8) && seg.has(child + 4, 4)) {
                    val name = String(seg.slice(child + 4, 4), Charsets.ISO_8859_1)
                    val childSize = seg.be32(child)
                    if (name == "data" && childSize > 16 && child + childSize <= seg.end) {
                        val text = String(seg.slice(child + 16, (childSize - 16).toInt()), Charsets.UTF_8)
                        if (text.isNotBlank()) return text.trim()
                    }
                }
            }
            i++
        }
        return null
    }

    /** OGG：扫描 `\x03vorbis` 注释头，后面就是标准 vorbis comment。 */
    private fun oggLyrics(seg: Seg): String? {
        var i = seg.base
        while (i + 7 <= seg.end) {
            if (seg.u8(i) == 0x03 && seg.u8(i + 1) == 'v'.code &&
                seg.u8(i + 2) == 'o'.code && seg.u8(i + 3) == 'r'.code
            ) {
                val p = parseVorbis(seg, i + 7, seg.end - (i + 7))
                if (p.lyrics != null) return p.lyrics
            }
            i++
        }
        return null
    }

    // ── 兜底 ───────────────────────────────────────────────────────────────

    /**
     * 最后一道：在标签区字节里扫连续的时间标签行。
     *
     * 宽松 UTF-8 解码（非法序列替换掉）—— 标签区里除了歌词还有二进制帧头，
     * 严格解码整段必失败，但 LRC 行本身在 UTF-8 下往往是完整的。
     * 要求 ≥3 行才算命中，避免把音频数据里偶然出现的方括号当成歌词。
     * 末尾若没有换行符，最后一行按截断处理丢掉，免得给出半句歌词。
     */
    private fun rawScan(bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8)
        val endsClean = bytes.isNotEmpty() && bytes[bytes.size - 1] == '\n'.code.toByte()
        val lines = text.split('\n')
        val hits = ArrayList<String>(64)
        val last = lines.lastIndex
        for ((idx, line) in lines.withIndex()) {
            if (!endsClean && idx == last) break // 最后一行可能被切断
            val t = line.trim('\u0000', ' ', '\t', '\r')
            if (LRC_LINE.matches(t)) hits.add(t)
        }
        return hits.takeIf { it.size >= 3 }?.joinToString("\n")
    }

    /** 宽松解码：先 UTF-8，坏字节多的再试 GBK。 */
    private fun decodeLoose(raw: ByteArray): String {
        val utf8 = String(raw, Charsets.UTF_8)
        val bad = utf8.count { it == '\uFFFD' }
        if (bad == 0) return utf8
        val gbk = GBK?.let { runCatching { String(raw, it) }.getOrNull() }
        return if (gbk != null && gbk.count { it == '\uFFFD' } < bad) gbk else utf8
    }

    /** 去掉结尾的 0 与多余空白。 */
    private fun clean(s: String): String =
        s.trim('\u0000').trim().removePrefix("\uFEFF")
}
