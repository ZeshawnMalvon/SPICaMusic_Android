package me.spica27.spicamusic.common.entity

import androidx.compose.runtime.Immutable

/**
 * 标签编辑页所需的原始字段。
 *
 * [Song] 里的艺术家 / 作曲 / 作词是拼好的显示串，而写回文件需要拆分前的原始多值，
 * 因此编辑时单独取这一份数据，避免再把显示串按分隔符猜着拆一遍。
 */
@Immutable
data class SongTagInfo(
    val mediaStoreId: Long,
    val path: String,
    val title: String,
    val artists: List<String>,
    val album: String,
    val albumArtists: List<String>,
    val composers: List<String>,
    val lyricists: List<String>,
    val year: Int,
    val trackNumber: Int,
    val discNumber: Int,
    val isCompilation: Boolean,
) {
    /** 是否与另一份字段完全相同（用于判断有没有需要写回的内容） */
    fun sameAs(other: SongTagInfo): Boolean =
        title == other.title &&
            artists == other.artists &&
            album == other.album &&
            albumArtists == other.albumArtists &&
            composers == other.composers &&
            lyricists == other.lyricists &&
            year == other.year &&
            trackNumber == other.trackNumber &&
            discNumber == other.discNumber &&
            isCompilation == other.isCompilation
}
