package me.spica27.spicamusic.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.window.DialogProperties
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.DialogSceneStrategy
import me.spica27.spicamusic.ui.albumdetail.AlbumMenuDialogContent
import me.spica27.spicamusic.ui.dialog.ArtistPickerDialogContent
import me.spica27.spicamusic.ui.dialog.ConfirmationDialogContent
import me.spica27.spicamusic.ui.dialog.CreatePlaylistForSongDialogContent
import me.spica27.spicamusic.ui.dialog.PlaylistPickerDialogContent
import me.spica27.spicamusic.ui.dialog.SongInfoDialogContent
import me.spica27.spicamusic.ui.dialog.SongMenuDialogContent
import me.spica27.spicamusic.ui.dialog.SortMenuDialogContent
import me.spica27.spicamusic.ui.dialog.TextInputDialogContent
import me.spica27.spicamusic.ui.player.SleepTimerDialogContent
import me.spica27.spicamusic.ui.player.scene.CurrentListDialogContent
import me.spica27.spicamusic.ui.playlistdetail.PlaylistOptionsDialogContent
import me.spica27.spicamusic.ui.playlistdetail.SongPickerDialogContent
import me.spica27.spicamusic.ui.scan.ScanFoldersDialogContent
import me.spica27.spicamusic.ui.scan.ScanRulesDialogContent
import me.spica27.spicamusic.ui.widget.LyricsSourceDialogContent

private val dialogMetadata =
    DialogSceneStrategy.dialog(
        DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    )

/** 对话框锚点的导航元数据键。 */
const val PopupAnchorMetadataKey: String = "me.spica27.spicamusic.PopupAnchor"

private fun dialogMetadataWith(anchor: PopupAnchor?): Map<String, Any> =
    if (anchor == null) {
        dialogMetadata
    } else {
        dialogMetadata + (PopupAnchorMetadataKey to anchor)
    }

@Composable
fun appEntryProvider(): (Route) -> NavEntry<Route> =
    remember {
        { key: Route ->
            when (key) {
                // ── Stack Routes ─────────────────────────────────────────
                // 页面映射集中在 ScreenRouteContent：双栏模式要用同一份映射把
                // 栈顶页面渲染进右侧内容区，避免两处各写一套 when 而漏改。
                is ScreenRoute -> NavEntry(key) { ScreenRouteContent(key) }
                // ── Dialog Routes ────────────────────────────────────────
                is CurrentListRoute -> NavEntry(key, metadata = dialogMetadata) { CurrentListDialogContent() }
                is SleepTimerRoute -> NavEntry(key, metadata = dialogMetadata) { SleepTimerDialogContent() }
                is ScanFoldersRoute -> NavEntry(key, metadata = dialogMetadata) { ScanFoldersDialogContent() }
                is ScanRulesRoute -> NavEntry(key, metadata = dialogMetadata) { ScanRulesDialogContent() }
                is LyricsSourceRoute -> NavEntry(key, metadata = dialogMetadata) { LyricsSourceDialogContent() }
                is SongMenuRoute -> NavEntry(key, metadata = dialogMetadata) { SongMenuDialogContent(song = key.song) }
                is SongInfoRoute -> NavEntry(key, metadata = dialogMetadata) { SongInfoDialogContent(song = key.song) }
                is AlbumMenuRoute -> NavEntry(key, metadata = dialogMetadata) { AlbumMenuDialogContent(album = key.album) }
                is ArtistPickerRoute -> NavEntry(key, metadata = dialogMetadata) { ArtistPickerDialogContent(credits = key.credits) }
                is PlaylistPickerRoute ->
                    NavEntry(
                        key,
                        metadata = dialogMetadata,
                    ) { PlaylistPickerDialogContent(song = key.song) }
                is CreatePlaylistForSongRoute ->
                    NavEntry(key, metadata = dialogMetadata) {
                        CreatePlaylistForSongDialogContent(song = key.song)
                    }
                is SongPickerRoute -> NavEntry(key, metadata = dialogMetadata) { SongPickerDialogContent(playlistId = key.playlistId) }
                is PlaylistOptionsRoute ->
                    NavEntry(key, metadata = dialogMetadataWith(key.anchor)) {
                        PlaylistOptionsDialogContent(
                            playlistName = key.playlistName,
                            isMultiSelectMode = key.isMultiSelectMode,
                            isPlaylistEmpty = key.isPlaylistEmpty,
                            playlistId = key.playlistId,
                            onSelectAll = key.onSelectAll,
                            onDeselectAll = key.onDeselectAll,
                            onEnterSortMode = key.onEnterSortMode,
                            onToggleMultiSelectMode = key.onToggleMultiSelectMode,
                            onRename = key.onRename,
                            onDelete = key.onDelete,
                        )
                    }
                is SortMenuDialogRoute ->
                    NavEntry(key, metadata = dialogMetadataWith(key.anchor)) {
                        SortMenuDialogContent(
                            options = key.options,
                            selectedId = key.selectedId,
                            onSelect = key.onSelect,
                        )
                    }
                is TextInputDialogRoute ->
                    NavEntry(key, metadata = dialogMetadata) {
                        TextInputDialogContent(
                            title = key.title,
                            initialValue = key.initialValue,
                            label = key.label,
                            confirmLabel = key.confirmLabel,
                            dismissLabel = key.dismissLabel,
                            onConfirm = key.onConfirm,
                        )
                    }
                is ConfirmationDialogRoute ->
                    NavEntry(key, metadata = dialogMetadata) {
                        ConfirmationDialogContent(
                            title = key.title,
                            message = key.message,
                            confirmLabel = key.confirmLabel,
                            dismissLabel = key.dismissLabel,
                            icon = key.icon,
                            destructive = key.destructive,
                            onConfirm = key.onConfirm,
                        )
                    }
            }
        }
    }
