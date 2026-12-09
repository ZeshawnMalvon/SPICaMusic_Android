package me.spica27.spicamusic.ui.navigation

import androidx.compose.runtime.Composable
import me.spica27.spicamusic.ui.about.AboutScreen
import me.spica27.spicamusic.ui.about.AppLicenseScreen
import me.spica27.spicamusic.ui.about.OpenSourceLicensesScreen
import me.spica27.spicamusic.ui.about.PrivacyPolicyScreen
import me.spica27.spicamusic.ui.albumdetail.AlbumDetailScreen
import me.spica27.spicamusic.ui.artistdetail.ArtistDetailScreen
import me.spica27.spicamusic.ui.audioeffects.AudioEffectsScreen
import me.spica27.spicamusic.ui.favorite.FavoriteScreen
import me.spica27.spicamusic.ui.feiniu.FeiniuScreen
import me.spica27.spicamusic.ui.home.HomeScreen
import me.spica27.spicamusic.ui.ignoredsongs.IgnoredSongsScreen
import me.spica27.spicamusic.ui.playlist.AllPlaylistsScreen
import me.spica27.spicamusic.ui.playlist.PlaylistCreatorScreen
import me.spica27.spicamusic.ui.playlistdetail.PlaylistDetailScreen
import me.spica27.spicamusic.ui.plugin.PluginManagerScreen
import me.spica27.spicamusic.ui.scan.ScannerScreen
import me.spica27.spicamusic.ui.search.SearchScreen
import me.spica27.spicamusic.ui.settings.SettingsScreen
import me.spica27.spicamusic.ui.tagedit.SongTagEditorScreen
import me.spica27.spicamusic.ui.webdav.WebDavScreen

/**
 * 全屏页面路由 → Composable 的唯一映射。
 *
 * 两处共用，避免维护两份：
 * 1. [appEntryProvider] 给 NavDisplay 用（手机窄屏的单栏整个页面栈）；
 * 2. [me.spica27.spicamusic.ui.home.homelib.TwoPaneHome] 在宽屏双栏模式下，
 *    把栈顶页面直接渲染进右侧内容区，左侧导航保持常驻。
 *
 * 参数是 sealed interface，新增路由时编译器会强制在这里补分支。
 */
@Composable
fun ScreenRouteContent(route: ScreenRoute) {
    when (route) {
        is HomeRoute -> HomeScreen()
        is AlbumDetailRoute -> AlbumDetailScreen(album = route.album)
        is ArtistDetailRoute -> ArtistDetailScreen(artist = route.artist)
        is PlaylistDetailRoute -> PlaylistDetailScreen(playlist = route.playlist)
        is AllPlaylistsRoute -> AllPlaylistsScreen()
        is PlaylistCreatorRoute -> PlaylistCreatorScreen()
        is SearchRoute -> SearchScreen()
        is SettingsRoute -> SettingsScreen()
        is AboutRoute -> AboutScreen()
        is AppLicenseRoute -> AppLicenseScreen()
        is OpenSourceLicensesRoute -> OpenSourceLicensesScreen()
        is PrivacyPolicyRoute -> PrivacyPolicyScreen()
        is AudioEffectsRoute -> AudioEffectsScreen()
        is FavoriteRoute -> FavoriteScreen()
        is IgnoredSongsRoute -> IgnoredSongsScreen()
        is ScannerRoute -> ScannerScreen()
        is PluginManagerRoute -> PluginManagerScreen()
        is WebDavRoute -> WebDavScreen()
        is FeiniuRoute -> FeiniuScreen()
        is SongTagEditorRoute -> SongTagEditorScreen(song = route.song)
    }
}
