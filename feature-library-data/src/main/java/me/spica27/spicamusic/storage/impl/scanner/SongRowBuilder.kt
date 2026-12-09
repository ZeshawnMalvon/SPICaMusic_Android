package me.spica27.spicamusic.storage.impl.scanner

import me.spica27.spicamusic.storage.impl.dao.SongDao
import me.spica27.spicamusic.storage.impl.entity.SongEntity
import me.spica27.spicamusic.storage.impl.entity.TagStatus
import me.spica27.spicamusic.storage.impl.index.IndexText
import me.spica27.spicamusic.storage.impl.index.TagJson
import me.spica27.spicamusic.storage.impl.index.TagParser

/** MediaStore 提供的文件事实；title / artist / bitRate 只在 TagLib 读取失败时作回退 */
data class MediaFileRow(
    val mediaStoreId: Long,
    val path: String,
    val fileName: String,
    val size: Long,
    val mimeType: String,
    /** DATE_MODIFIED（秒） */
    val dateModified: Long,
    val durationMs: Long,
    val title: String?,
    val artist: String?,
    val bitRate: Int,
)

/** 合并文件事实、TagLib 结果与已有用户状态，生成待写入的歌曲行 */
object SongRowBuilder {
    /**
     * 提取的字段或解析规则变化时 +1，下次扫描重读受影响的文件。
     * v2：标签缺 ARTIST 时回退 MediaStore 的歌手机（此前 artistDisplay 空串被当成非空，
     * 导致整库歌手的兜底失效）。存量行必须重读才能补回 artistTags。
     * v3：响度改为读标签里的 ReplayGain（不再整曲预分析）。存量行必须重读，
     * 让「没有 ReplayGain 标签」的文件把 lufs 落成 null，而不是留着旧的预分析值。
     */
    const val TAG_VERSION = 3

    private const val MEDIA_STORE_UNKNOWN = "<unknown>"

    /** MediaStore 给不出歌手时的各种占位写法，一律当成没有 */
    private val UNKNOWN_ARTISTS = setOf("<unknown>", "unknown", "未知", "未知艺人", "未知艺术家")

    /** 文件名开头的音轨号「01.」「02 -」「03_」等 */
    private val TRACK_PREFIX = Regex("^\\d{1,3}[\\s._\\-]+")

    /** 「艺人 - 歌名」里的连字符；只认带空格的写法，避免拆错 "Jay-Z" 这类名字 */
    private val NAME_SEPARATORS = listOf(" - ", " – ", " — ", " ~ ")

    /**
     * 标签和 MediaStore 都没给出歌手时的最后兜底：从「艺人 - 歌名.mp3」里取前半段。
     * 与 WebDAV 远端曲目的推断规则一致；推不出就返回 null，宁可显示未知艺人也不猜错。
     */
    private fun artistFromFileName(fileName: String): String? {
        val base =
            fileName
                .substringBeforeLast('.', fileName)
                .trim()
                .replace(TRACK_PREFIX, "")
                .trim()
        if (base.isEmpty()) return null
        for (sep in NAME_SEPARATORS) {
            val i = base.indexOf(sep)
            if (i > 0 && i + sep.length < base.length) {
                return base.substring(0, i).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    /** 时间戳、大小与提取版本都没变才跳过；时间戳为 0（未知）时总是重读 */
    fun isUnchanged(
        file: MediaFileRow,
        existing: SongDao.SongScanInfo?,
    ): Boolean =
        existing != null &&
            file.dateModified != 0L &&
            existing.dateModified == file.dateModified &&
            existing.size == file.size &&
            existing.tagVersion >= TAG_VERSION

    fun build(
        file: MediaFileRow,
        extracted: ExtractedTags,
        existing: SongDao.SongScanInfo?,
        text: IndexText,
        isImported: Boolean = false,
    ): SongEntity {
        val tags = extracted.properties?.let(TagParser::parse)
        val audio = extracted.audio
        val fallbackArtist =
            file.artist?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in UNKNOWN_ARTISTS }
                ?: artistFromFileName(file.fileName)
        val title =
            tags?.title
                ?: file.title?.trim()?.takeIf { it.isNotEmpty() && it != MEDIA_STORE_UNKNOWN }
                ?: file.fileName.substringBeforeLast('.').ifBlank { file.fileName }
        val bitRate = audio?.bitRate?.takeIf { it > 0 } ?: file.bitRate.coerceAtLeast(0)
        // 标签读到了但没有 ARTIST 字段时 artistDisplay 是空串（不是 null），
        // 因此必须显式判空再回退，否则 MediaStore 的歌手会被丢弃、整首歌归入未知艺人。
        val tagArtist = tags?.artistDisplay?.takeIf { it.isNotBlank() }
        // 索引器只认 artistTags：这里同样要有回退，否则艺人关系全落到未知艺人
        val tagArtists = tags?.artists.orEmpty().ifEmpty { listOfNotNull(fallbackArtist) }
        // 只因提取版本升级而重读时文件没变，波形可以保留
        val fileChanged = existing != null && (existing.dateModified != file.dateModified || existing.size != file.size)
        return SongEntity(
            songId = existing?.songId ?: 0,
            mediaStoreId = file.mediaStoreId,
            path = file.path,
            size = file.size,
            mimeType = file.mimeType,
            dateModified = file.dateModified,
            displayName = title,
            artist = tagArtist ?: fallbackArtist.orEmpty(),
            // 不回退 MediaStore ALBUM：系统会给没有专辑标签的文件填上目录名
            album = tags?.album.orEmpty(),
            artistTags = TagJson.encode(tagArtists),
            albumArtistTags = TagJson.encode(tags?.albumArtists.orEmpty()),
            composerTags = TagJson.encode(tags?.composers.orEmpty()),
            lyricistTags = TagJson.encode(tags?.lyricists.orEmpty()),
            trackNumber = tags?.trackNumber ?: 0,
            discNumber = tags?.discNumber ?: 0,
            year = tags?.year ?: 0,
            isCompilation = tags?.isCompilation ?: false,
            duration = audio?.durationMs?.takeIf { it > 0 } ?: file.durationMs.coerceAtLeast(0),
            sampleRate = audio?.sampleRate?.coerceAtLeast(0) ?: 0,
            bitRate = bitRate,
            channels = audio?.channels?.coerceAtLeast(0) ?: 0,
            // taglib 1.0.6 的 AudioProperties 不提供位深
            digit = 0,
            codec = resolveCodec(file.mimeType, bitRate),
            tagStatus = if (tags != null) TagStatus.TAGLIB else TagStatus.FALLBACK,
            tagVersion = TAG_VERSION,
            albumId = existing?.albumId,
            sortName = text.sortName(title),
            like = existing?.like ?: false,
            isIgnore = existing?.isIgnore ?: false,
            isImported = isImported || existing?.isImported == true,
            sort = existing?.sort ?: 0,
            // 文件内容变化后旧波形失效
            waveformData = if (fileChanged) null else existing?.waveformData,
            // 参考响度只认标签：文件没换也不沿用旧值——旧值可能是上一版整曲预分析
            // 算出来的，而这版开始不再分析，混着用会让"到底哪来的增益"说不清。
            lufs = tags?.lufs,
        )
    }

    fun resolveCodec(
        mimeType: String,
        bitRate: Int,
    ): String {
        val codec =
            when {
                mimeType.contains("mp3", ignoreCase = true) -> "MP3"
                mimeType.contains("aac", ignoreCase = true) -> "AAC"
                mimeType.contains("flac", ignoreCase = true) -> "FLAC"
                mimeType.contains("alac", ignoreCase = true) -> "ALAC"
                mimeType.contains("opus", ignoreCase = true) -> "Opus"
                mimeType.contains("vorbis", ignoreCase = true) -> "Vorbis"
                mimeType.contains("wav", ignoreCase = true) -> "WAV"
                mimeType.contains("m4a", ignoreCase = true) -> "M4A"
                else -> mimeType.substringAfter("/").uppercase()
            }
        return if (codec == "M4A") {
            if (bitRate >= 700_000) "ALAC" else "AAC"
        } else {
            codec
        }
    }
}
