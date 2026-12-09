package me.spica27.spicamusic.storage.impl.tag

import me.spica27.spicamusic.common.entity.SongTagInfo

/**
 * 把「编辑后的字段」与「磁盘上的现状」比对成待写入的属性表。
 *
 * 只输出真正变化的键，[AudioTagWriter.writeProperties] 是合并语义，
 * 未列出的标签在文件里保持原样。
 */
object SongTagPatch {
    fun diff(
        original: SongTagInfo,
        edited: SongTagInfo,
    ): Map<String, List<String>> {
        val updates = LinkedHashMap<String, List<String>>()
        if (edited.title.trim() != original.title) {
            updates[TagKeys.TITLE] = listOf(edited.title.trim())
        }
        if (edited.artists != original.artists) {
            updates[TagKeys.ARTIST] = edited.artists.cleaned()
        }
        if (edited.album.trim() != original.album) {
            updates[TagKeys.ALBUM] = listOf(edited.album.trim())
        }
        if (edited.albumArtists != original.albumArtists) {
            updates[TagKeys.ALBUM_ARTIST] = edited.albumArtists.cleaned()
        }
        if (edited.composers != original.composers) {
            updates[TagKeys.COMPOSER] = edited.composers.cleaned()
        }
        if (edited.lyricists != original.lyricists) {
            updates[TagKeys.LYRICIST] = edited.lyricists.cleaned()
        }
        if (edited.year != original.year) {
            updates[TagKeys.DATE] = edited.year.takeIf { it > 0 }?.let { listOf(it.toString()) }.orEmpty()
        }
        if (edited.trackNumber != original.trackNumber) {
            updates[TagKeys.TRACK_NUMBER] =
                edited.trackNumber.takeIf { it > 0 }?.let { listOf(it.toString()) }.orEmpty()
        }
        if (edited.discNumber != original.discNumber) {
            updates[TagKeys.DISC_NUMBER] =
                edited.discNumber.takeIf { it > 0 }?.let { listOf(it.toString()) }.orEmpty()
        }
        if (edited.isCompilation != original.isCompilation) {
            updates[TagKeys.COMPILATION] = if (edited.isCompilation) listOf("1") else emptyList()
        }
        return updates
    }

    private fun List<String>.cleaned(): List<String> = map(String::trim).filter(String::isNotEmpty).distinct()
}
