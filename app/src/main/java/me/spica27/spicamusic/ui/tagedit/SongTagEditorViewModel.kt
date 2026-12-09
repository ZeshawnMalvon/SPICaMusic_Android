package me.spica27.spicamusic.ui.tagedit

import android.app.Application
import android.media.MediaScannerConnection
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.common.entity.SongTagInfo
import me.spica27.spicamusic.feature.library.domain.MusicScanUseCases
import me.spica27.spicamusic.feature.library.domain.SongUseCases
import me.spica27.spicamusic.feature.lyrics.domain.CachedLyrics
import me.spica27.spicamusic.feature.lyrics.domain.LyricsUseCases
import me.spica27.spicamusic.storage.impl.tag.AudioTagWriter
import me.spica27.spicamusic.storage.impl.tag.SongTagPatch
import me.spica27.spicamusic.storage.impl.tag.TagKeys
import me.spica27.spicamusic.storage.impl.tag.TagWritePermissionRequiredException
import timber.log.Timber
import kotlin.coroutines.resume

/** 编辑页的全部可变状态。数字字段保留字符串形态，避免用户清空输入框时被强行归零。 */
@Immutable
data class SongTagEditorState(
    val loading: Boolean = true,
    val saving: Boolean = false,
    val title: String = "",
    val artists: String = "",
    val album: String = "",
    val albumArtists: String = "",
    val composers: String = "",
    val lyricists: String = "",
    val year: String = "",
    val trackNumber: String = "",
    val discNumber: String = "",
    val isCompilation: Boolean = false,
    /** 新选的封面（已压缩）；null 表示没换 */
    val pickedCover: CoverImageProcessor.Cover? = null,
    /** 用户点了清除封面 */
    val coverCleared: Boolean = false,
    /** 库里已有歌词，允许写回文件 */
    val hasLyrics: Boolean = false,
    val writeLyrics: Boolean = false,
    val errorMessage: String? = null,
    /** 需要用户授权后才能写，UI 弹系统确认框 */
    val needsWritePermission: Boolean = false,
    val saved: Boolean = false,
    /** 没有任何改动 */
    val dirty: Boolean = false,
)

class SongTagEditorViewModel(
    private val song: Song,
    private val app: Application,
    private val songUseCases: SongUseCases,
    private val scanUseCases: MusicScanUseCases,
    private val lyricsUseCases: LyricsUseCases,
) : ViewModel() {
    private val resolver = app.contentResolver
    private val writer = AudioTagWriter(resolver)

    private val _state = MutableStateFlow(SongTagEditorState())
    val state: StateFlow<SongTagEditorState> = _state.asStateFlow()

    /** 磁盘上的现状，用于计算需要写入的差集 */
    private var original: SongTagInfo? = null

    private var cachedLyrics: CachedLyrics? = null

    init {
        load()
    }

    private fun load() {
        viewModelScope.launch {
            val info =
                withContext(Dispatchers.IO) {
                    runCatching { songUseCases.getSongTagInfo(song.mediaStoreId) }
                        .onFailure { Timber.tag(TAG).w(it, "读取标签失败") }
                        .getOrNull()
                }
            val lyrics =
                withContext(Dispatchers.IO) {
                    runCatching { lyricsUseCases.getCachedLyrics(song.mediaStoreId) }
                        .onFailure { Timber.tag(TAG).w(it, "读取歌词失败") }
                        .getOrNull()
                }
            original = info
            cachedLyrics = lyrics
            if (info == null) {
                _state.update { it.copy(loading = false, errorMessage = "无法读取这首歌的标签") }
                return@launch
            }
            _state.value =
                SongTagEditorState(
                    loading = false,
                    title = info.title,
                    artists = info.artists.joinToString(ARTIST_JOIN),
                    album = info.album,
                    albumArtists = info.albumArtists.joinToString(ARTIST_JOIN),
                    composers = info.composers.joinToString(ARTIST_JOIN),
                    lyricists = info.lyricists.joinToString(ARTIST_JOIN),
                    year =
                        info.year
                            .takeIf { it > 0 }
                            ?.toString()
                            .orEmpty(),
                    trackNumber =
                        info.trackNumber
                            .takeIf { it > 0 }
                            ?.toString()
                            .orEmpty(),
                    discNumber =
                        info.discNumber
                            .takeIf { it > 0 }
                            ?.toString()
                            .orEmpty(),
                    isCompilation = info.isCompilation,
                    hasLyrics = !lyrics?.lyrics.isNullOrBlank(),
                )
        }
    }

    fun onTitle(value: String) = update { it.copy(title = value) }

    fun onArtists(value: String) = update { it.copy(artists = value) }

    fun onAlbum(value: String) = update { it.copy(album = value) }

    fun onAlbumArtists(value: String) = update { it.copy(albumArtists = value) }

    fun onComposers(value: String) = update { it.copy(composers = value) }

    fun onLyricists(value: String) = update { it.copy(lyricists = value) }

    fun onYear(value: String) = update { it.copy(year = value.filter(Char::isDigit).take(4)) }

    fun onTrackNumber(value: String) = update { it.copy(trackNumber = value.filter(Char::isDigit).take(3)) }

    fun onDiscNumber(value: String) = update { it.copy(discNumber = value.filter(Char::isDigit).take(3)) }

    fun onCompilation(value: Boolean) = update { it.copy(isCompilation = value) }

    fun onToggleWriteLyrics(value: Boolean) = update { it.copy(writeLyrics = value) }

    fun onPickCover(cover: CoverImageProcessor.Cover) = update { it.copy(pickedCover = cover, coverCleared = false) }

    /** 从相册 / 文件选择器拿到图片后解码压缩，失败时保持原封面 */
    fun pickCover(uri: Uri) {
        viewModelScope.launch {
            val cover = CoverImageProcessor.load(resolver, uri)
            if (cover == null) {
                _state.update { it.copy(errorMessage = "无法读取这张图片") }
                return@launch
            }
            update { it.copy(pickedCover = cover, coverCleared = false) }
        }
    }

    fun onClearCover() = update { it.copy(pickedCover = null, coverCleared = true) }

    fun onErrorShown() = _state.update { it.copy(errorMessage = null) }

    fun onPermissionDenied() = update { it.copy(needsWritePermission = false, errorMessage = "没有获得写入权限，标签未保存") }

    private fun update(transform: (SongTagEditorState) -> SongTagEditorState) {
        _state.update { current -> transform(current).copy(dirty = true) }
    }

    fun save() {
        val current = _state.value
        if (current.saving) return
        val base = original
        if (base == null) {
            _state.update { it.copy(errorMessage = "标签尚未加载完成") }
            return
        }
        if (current.title.isBlank()) {
            _state.update { it.copy(errorMessage = "标题不能为空") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, errorMessage = null, needsWritePermission = false) }
            try {
                applyChanges(base, current)
                _state.update { it.copy(saving = false, saved = true, dirty = false) }
            } catch (e: TagWritePermissionRequiredException) {
                Timber.tag(TAG).w(e, "需要写入授权")
                _state.update { it.copy(saving = false, needsWritePermission = true) }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "保存标签失败")
                _state.update { it.copy(saving = false, errorMessage = e.message ?: "保存失败") }
            }
        }
    }

    private suspend fun applyChanges(
        base: SongTagInfo,
        current: SongTagEditorState,
    ) {
        val edited =
            SongTagInfo(
                mediaStoreId = base.mediaStoreId,
                path = base.path,
                title = current.title.trim(),
                artists = splitArtists(current.artists),
                album = current.album.trim(),
                albumArtists = splitArtists(current.albumArtists),
                composers = splitArtists(current.composers),
                lyricists = splitArtists(current.lyricists),
                year = current.year.toIntOrNull() ?: 0,
                trackNumber = current.trackNumber.toIntOrNull() ?: 0,
                discNumber = current.discNumber.toIntOrNull() ?: 0,
                isCompilation = current.isCompilation,
            )
        val uri = songUri(base.mediaStoreId)
        val updates = SongTagPatch.diff(base, edited).toMutableMap()
        if (current.writeLyrics) {
            val raw = cachedLyrics?.lyrics?.trim().orEmpty()
            if (raw.isNotEmpty()) updates[TagKeys.LYRICS] = listOf(raw)
        }

        withContext(Dispatchers.IO) {
            if (updates.isNotEmpty()) {
                val ok = writer.writeProperties(uri, updates)
                if (!ok) throw IllegalStateException("文件格式不支持写入标签")
            }
            val pickedCover = current.pickedCover
            if (pickedCover != null) {
                val ok = writer.writeCover(uri, pickedCover.bytes, pickedCover.mimeType)
                if (!ok) throw IllegalStateException("封面写入失败")
            } else if (current.coverCleared) {
                val ok = writer.writeCover(uri, null)
                if (!ok) throw IllegalStateException("清除封面失败")
            }
        }

        // 文件刚被改写，MediaStore 里的 size / dateModified 还没刷新；
        // 先让系统重扫这个文件，再走增量扫描，专辑与排序名才会跟着更新。
        notifyMediaStore(base.path)
        withContext(Dispatchers.IO) {
            runCatching { scanUseCases.rescanSongs(setOf(base.mediaStoreId)) }
                .onFailure { Timber.tag(TAG).w(it, "单曲重扫失败") }
        }
    }

    /** 等 MediaScanner 把文件的新状态写进媒体库；超时则继续走扫描（增量判断会兜底） */
    private suspend fun notifyMediaStore(path: String) {
        if (path.isBlank()) return
        withTimeoutOrNull(MEDIA_SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                MediaScannerConnection.scanFile(app, arrayOf(path), null) { _, _ ->
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    private fun splitArtists(value: String): List<String> =
        value
            .split(ARTIST_JOIN, "、", ";", ",")
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()

    private fun songUri(mediaStoreId: Long): Uri =
        android.content.ContentUris.withAppendedId(
            android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            mediaStoreId,
        )

    private companion object {
        const val TAG = "SongTagEditor"

        /** 多值字段在输入框里的分隔符 */
        const val ARTIST_JOIN = " / "

        const val MEDIA_SCAN_TIMEOUT_MS = 6_000L
    }
}
