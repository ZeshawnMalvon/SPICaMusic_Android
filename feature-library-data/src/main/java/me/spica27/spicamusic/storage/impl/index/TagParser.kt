package me.spica27.spicamusic.storage.impl.index

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** 从 TagLib propertyMap 解析出的标签。列表字段保留拆分前的原始值。 */
data class ParsedTags(
    val title: String?,
    /** 艺人显示串：标签原文，多个原生值以 " / " 连接 */
    val artistDisplay: String,
    val artists: List<String>,
    val album: String,
    val albumArtists: List<String>,
    val composers: List<String>,
    val lyricists: List<String>,
    val trackNumber: Int,
    val discNumber: Int,
    val year: Int,
    val isCompilation: Boolean,
    /**
     * 参考响度（LUFS），来自 ReplayGain 标签；没有标签就是 null。
     *
     * 这个值以前靠"解码整首歌再算积分响度"得到，代价是每首歌都要读一遍全曲
     * （远端还要先下整首）。现在直接读标签：抓轨 / 整理工具（foobar2000、
     * mp3tag、beets…）算过一次就写在文件里，播放器只要读出来即可。
     * 没打过 ReplayGain 的文件就是 null —— 宁可这一首不做归一化，也不再去猜。
     */
    val lufs: Float?,
)

object TagParser {
    private val NUMBER = Regex("^\\s*(\\d+)")
    private val YEAR = Regex("(\\d{4})")

    fun parse(properties: Map<String, List<String>>): ParsedTags {
        /** 按顺序取第一个有非空值的字段 */
        fun values(vararg keys: String): List<String> =
            keys.firstNotNullOfOrNull { key ->
                properties[key]?.map(String::trim)?.filter(String::isNotEmpty)?.takeIf { it.isNotEmpty() }
            }.orEmpty()

        fun first(vararg keys: String): String? = values(*keys).firstOrNull()

        // 同一格式里 ARTISTS / ALBUMARTISTS 是规范的多值字段，优先于单值字段
        val artist = values("ARTIST")
        val artists = values("ARTISTS").ifEmpty { artist }
        val album = first("ALBUM").orEmpty()
        val discFromTag = parseNumber(first("DISCNUMBER"))
        return ParsedTags(
            title = first("TITLE"),
            artistDisplay = artist.ifEmpty { artists }.joinToString(" / "),
            artists = artists,
            album = album,
            albumArtists = values("ALBUMARTISTS").ifEmpty { values("ALBUMARTIST", "ALBUM ARTIST") },
            composers = values("COMPOSER"),
            lyricists = values("LYRICIST"),
            trackNumber = parseNumber(first("TRACKNUMBER")),
            discNumber = discFromTag.takeIf { it > 0 } ?: AlbumTitles.discMarker(album),
            year = parseYear(first("DATE", "YEAR", "ORIGINALDATE")),
            isCompilation = first("COMPILATION")?.lowercase() in setOf("1", "true", "yes"),
            lufs =
                referenceLufs(
                    // 单曲优先：整张专辑常常统一打 album gain，单曲值更贴近这一首
                    gainDb = first("REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_ALBUM_GAIN"),
                    lufsTag = first("REPLAYGAIN_TRACK_LUFS", "LOUDNESS_LUFS", "LUFS"),
                ),
        )
    }

    /** ReplayGain 的参考电平：89 dB SPL ≡ -18 LUFS（RG1 与 RG2 用的是同一个锚点）。 */
    private const val RG_REFERENCE_LUFS = -18f

    /**
     * 「-6.53 dB」/「+2.10 dB」/「-6.5」。
     *
     * 前后都不许再贴数字：`-120 dB` 这种明显不是增益的值，正则会退一步去匹配
     * 尾巴上的「20 dB」，给出一个看着合理、其实是错的增益。
     */
    private val GAIN_DB = Regex("(?<![\\d.])[-+]?\\d{1,2}(?:\\.\\d{1,3})?(?![\\d.])")

    fun parseGainDb(raw: String?): Float? {
        val text = raw?.trim()?.replace('\u2212', '-').orEmpty()
        if (text.isEmpty()) return null
        val value = GAIN_DB.find(text)?.value?.toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it in -40f..40f }
    }

    /**
     * 参考响度（LUFS）。
     *
     * 优先用直接写着 LUFS 的标签（部分整理工具会写），否则由 ReplayGain 增益反推：
     * 增益是「离参考电平还差多少 dB」，所以 `lufs = -18 - gain`。
     * 结果削进 DSP 接受的范围（-70..-5）：越界的值原生侧会整首丢掉，
     * 削边只差零点几 dB，比「完全不归一化」好。
     */
    fun referenceLufs(
        gainDb: String?,
        lufsTag: String?,
    ): Float? {
        lufsTag?.trim()?.toFloatOrNull()?.takeIf { it in -70f..0f }?.let { return it }
        val gain = parseGainDb(gainDb) ?: return null
        return (RG_REFERENCE_LUFS - gain).coerceIn(-70f, -5f)
    }

    /** "3/12" → 3；无法解析为 0 */
    fun parseNumber(value: String?): Int =
        value
            ?.let { NUMBER.find(it)?.groupValues?.get(1) }
            ?.toIntOrNull()
            ?.takeIf { it in 1..9999 }
            ?: 0

    fun parseYear(value: String?): Int =
        value
            ?.let { YEAR.find(it)?.groupValues?.get(1) }
            ?.toIntOrNull()
            ?.takeIf { it in 1000..2999 }
            ?: 0
}

/** 专辑名结尾的碟号标记，如 "(Disc 1)"、"[CD2]"、"- CD 2"、"Disc2" */
object AlbumTitles {
    private val DISC_MARKER =
        Regex("(?i)\\s*[-–—:]?\\s*[(\\[（【]?\\s*(?<![\\p{L}\\p{N}])(?:disc|disk|cd)\\s*\\.?\\s*(\\d{1,2})\\s*[)\\]）】]?\\s*$")

    fun discMarker(title: String): Int {
        val match = DISC_MARKER.find(title) ?: return 0
        if (title.substring(0, match.range.first).isBlank()) return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    /** 去掉碟号标记后的标题；去掉后为空则保留原文 */
    fun strip(title: String): String {
        val trimmed = title.trim()
        val match = DISC_MARKER.find(trimmed) ?: return trimmed
        return trimmed.substring(0, match.range.first).trim().ifEmpty { trimmed }
    }
}

/** 原始多值标签在 Song 表中以 JSON 字符串数组保存 */
object TagJson {
    private val serializer = ListSerializer(String.serializer())

    fun encode(values: List<String>): String = Json.encodeToString(serializer, values)

    fun decode(json: String): List<String> = runCatching { Json.decodeFromString(serializer, json) }.getOrDefault(emptyList())
}
