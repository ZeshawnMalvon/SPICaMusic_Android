package me.spica27.spicamusic.storage.impl.remote

/**
 * 从「标签所在的原始字节」里读 ReplayGain 参考响度。
 *
 * 本地文件走 TagLib 的 propertyMap（权威、免解析），远端曲目没这个条件：
 * 文件在 NAS 上，为了一个数字把整首下回来不划算。好在三种主流容器的增益标签
 * 都落在文件开头（ID3v2 在最前、FLAC 的 VORBIS_COMMENT 在前几个 metadata block、
 * MP4 的 faststart moov 也在前），一次 128KB 的 Range 请求就能覆盖，
 * 所以这里直接在字节里找，不写三套容器解析器。
 *
 * 代价是只能读到「人写出来的那串文本」，因此判据卡得比较死：
 * 必须出现 `REPLAYGAIN_TRACK_GAIN` / `REPLAYGAIN_ALBUM_GAIN`，
 * 且后面紧跟一个带 `dB` 单位的数字。宁可读不到，也不能把别的数字当增益 ——
 * 一个错的增益比没有增益糟糕得多。
 */
object ReplayGainTags {

    /** ReplayGain 的参考电平：89 dB SPL ≡ -18 LUFS（RG1 与 RG2 同一锚点）。 */
    private const val REFERENCE_LUFS = -18f

    /** 单曲优先：整张专辑常常共享 album gain，单曲值更贴近这一首。 */
    private val NEEDLES = listOf("REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_ALBUM_GAIN")

    /** 峰值标签：`REPLAYGAIN_TRACK_PEAK=0.988925`，用来算正增益的余量。 */
    private val PEAK_NEEDLES = listOf("REPLAYGAIN_TRACK_PEAK", "REPLAYGAIN_ALBUM_PEAK")

    /** 增益值形如 "-6.53 dB" / "+2.10 dB"；单位是必需的（见类注释）。 */
    private val GAIN =
        Regex("""(?<![\d.])[-+−]?\d{1,2}(?:[.,]\d{1,3})?\s*dB""", RegexOption.IGNORE_CASE)

    /** 峰值是无单位的 0~1 小数（少数写入方给 +0.99）。 */
    private val PEAK = Regex("""(?<![\d.])[+]?\d(?:[.,]\d{1,9})?""")

    /** 读到参考响度（LUFS）；读不到返回 null。 */
    fun lufsFrom(bytes: ByteArray): Float? {
        val gain = gainDb(bytes) ?: return null
        // 与 TagParser.referenceLufs 同一套换算：lufs = -18 - gain
        return (REFERENCE_LUFS - gain).coerceIn(-70f, -5f)
    }

    /**
     * 从字节里抠出样本峰值（线性，0~1 附近）；读不到返回 null。
     *
     * 有这个值才能判断「+3dB 到底推得动吗」：峰值已经顶到 1.0 的母带，
     * 任何正增益都会被限幅削回去，只剩下负增益有效。
     */
    fun peak(bytes: ByteArray): Float? {
        if (bytes.size < 32) return null
        val raw = String(bytes, Charsets.ISO_8859_1)
        val compact = if (raw.indexOf('\u0000') >= 0) raw.replace("\u0000", "") else raw
        for (needle in PEAK_NEEDLES) {
            for (text in if (compact === raw) listOf(raw) else listOf(compact, raw)) {
                val at = text.indexOfIgnoreCase(needle)
                if (at < 0) continue
                val tail = text.substring(at + needle.length, minOf(at + needle.length + 24, text.length))
                val match = PEAK.find(tail) ?: continue
                val value =
                    match.value.replace(',', '.').trimStart('+').toFloatOrNull() ?: continue
                if (value.isFinite() && value in 0.0001f..4f) return value
            }
        }
        return null
    }

    /** 从字节里抠出增益值（dB）；读不到返回 null。 */
    fun gainDb(bytes: ByteArray): Float? {
        if (bytes.size < 32) return null
        // ISO-8859-1 保字节不变：tag 里的 ASCII 部分原样可比
        val raw = String(bytes, Charsets.ISO_8859_1)
        // ID3v2 的 TXXX 描述可能是 UTF-16LE（mp3tag 默认就是），那样每个 ASCII
        // 字符后面跟一个 0x00，直接搜会全部落空。去掉 NUL 之后两种编码都能命中，
        // 而纯 ASCII 的标签本来就没有 NUL，走同一份文本即可。
        val compact = if (raw.indexOf('\u0000') >= 0) raw.replace("\u0000", "") else raw

        for (needle in NEEDLES) {
            for (text in if (compact === raw) listOf(raw) else listOf(compact, raw)) {
                val at = text.indexOfIgnoreCase(needle)
                if (at < 0) continue
                val tail = text.substring(at + needle.length, minOf(at + needle.length + 48, text.length))
                val match = GAIN.find(tail) ?: continue
                val value =
                    match.value
                        .replace("−", "-")
                        .replace(',', '.')
                        .filter { it.isDigit() || it == '-' || it == '+' || it == '.' }
                        .toFloatOrNull()
                if (value != null && value.isFinite() && value in -40f..40f) return value
            }
        }
        return null
    }

    /**
     * ID3v2 标签的总长度（含 10 字节头）；不是 ID3 开头返回 0。
     *
     * 有的文件把整张封面塞在标签里，增益帧排在几 MB 之后——只知道"标签在开头"
     * 不够，得按头里声明的长度把这一段取全。
     */
    fun id3TagLength(bytes: ByteArray): Int {
        if (bytes.size < 10) return 0
        if (bytes[0] != 'I'.code.toByte() ||
            bytes[1] != 'D'.code.toByte() ||
            bytes[2] != '3'.code.toByte()
        ) {
            return 0
        }
        // syncsafe：每字节只用低 7 位
        val len =
            ((bytes[6].toInt() and 0x7F) shl 21) or ((bytes[7].toInt() and 0x7F) shl 14) or
                ((bytes[8].toInt() and 0x7F) shl 7) or (bytes[9].toInt() and 0x7F)
        return len + 10
    }

    private fun String.indexOfIgnoreCase(needle: String): Int {
        if (needle.isEmpty()) return -1
        val last = length - needle.length
        var i = 0
        while (i <= last) {
            if (regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }
}
