package me.spica27.spicamusic.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.rememberHazeState
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.artwork
import me.spica27.spicamusic.ui.adaptive.LocalWindowLayout
import me.spica27.spicamusic.ui.glass.LocalLiquidGlassConfig
import me.spica27.spicamusic.ui.glass.liquidGlassSource
import me.spica27.spicamusic.ui.home.homelib.TwoPaneHome
import me.spica27.spicamusic.ui.home.player_bar.CoverFlightState
import me.spica27.spicamusic.ui.home.player_bar.FlightRectState
import me.spica27.spicamusic.ui.home.player_bar.HomePlayerScaffold
import me.spica27.spicamusic.ui.home.player_bar.MiniPlayerBar
import me.spica27.spicamusic.ui.home.player_bar.PlayButtonFlightState
import me.spica27.spicamusic.ui.home.player_bar.PlayerFlightExtras
import me.spica27.spicamusic.ui.home.player_bar.PlayerSheetHandle
import me.spica27.spicamusic.ui.home.player_bar.PlayerSheetState
import me.spica27.spicamusic.ui.home.player_bar.SharedFlightLayer
import me.spica27.spicamusic.ui.home.player_bar.rememberPlayerSheetState
import me.spica27.spicamusic.ui.navigation.HomeRoute
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.player.DEFAULT_PAGE
import me.spica27.spicamusic.ui.player.ExpandedPlayerScreen
import me.spica27.spicamusic.ui.player.LocalPlayerViewModel
import me.spica27.spicamusic.ui.player.QUEUE_PAGE
import me.spica27.spicamusic.ui.theme.LocalReducedMotion
import me.spica27.spicamusic.ui.widget.AudioCover
import org.koin.compose.viewmodel.koinActivityViewModel

/** 双栏主页的最小窗口宽度：车机 / 平板竖屏从 Medium（600dp）档起启用。 */
val TwoPaneHomeMinWidth: Dp = 600.dp

@Composable
fun HomeScreen() {
    val homeViewModel: HomeViewModel = koinActivityViewModel()
    val playerViewModel = LocalPlayerViewModel.current
    val backStack = LocalBackStack.current
    val homeOnTop by remember(backStack) { derivedStateOf { backStack.lastScreenOrNull() is HomeRoute } }
    val bottomBarLayout by homeViewModel.bottomBarLayout.collectAsStateWithLifecycle()
    val mediaItem by playerViewModel.currentMediaItem.collectAsStateWithLifecycle()
    // 保留歌曲信息，供退出动画显示。
    var lastMediaItem by remember { mutableStateOf(mediaItem) }
    if (mediaItem != null) SideEffect { lastMediaItem = mediaItem }
    val displayedMediaItem = mediaItem ?: lastMediaItem
    val glassEnabled = LocalLiquidGlassConfig.current.enabled
    val hazeState = rememberHazeState()
    val isPlaying by playerViewModel.isPlaying.collectAsStateWithLifecycle()
    val reducedMotion = LocalReducedMotion.current
    val sheetState = rememberPlayerSheetState()
    // 进出动画刚度按窗口档位分：手机利落、车机维持原手感。判定与播放页一致（设计稿 dp）。
    // stiffness 是普通字段，这里赋值不会触发重组。
    val isCarLayout = LocalWindowLayout.current.width >= TwoPaneHomeMinWidth
    sheetState.stiffness =
        if (isCarLayout) {
            PlayerSheetState.CAR_SHEET_STIFFNESS
        } else {
            PlayerSheetState.PHONE_SHEET_STIFFNESS
        }
    // 一镜到底：迷你条与播放页共用同一张封面、同一个播放键，由脚手架的最上层负责飞行
    val coverFlight = remember { CoverFlightState() }
    val playFlight = remember { PlayButtonFlightState() }
    val flightExtras = remember { PlayerFlightExtras() }
    // 这里不再读 sheetState.isVisible：可见性一变 HomeScene 重组会让 fullScreenPlayer
    // lambda 换新、播放页整棵组合被重建，点击展开就会卡一下。
    // 脚手架内部自己按可见性放开交互；播放页在 lambda 里通过稳定 lambda 自己判断。
    var initialPlayerPage by rememberSaveable { mutableIntStateOf(DEFAULT_PAGE) }

    HomePlayerScaffold(
        playerAvailable = mediaItem != null,
        sheetState = sheetState,
        layout = bottomBarLayout,
        active = homeOnTop,
        onMiniPlayerDragStart = { initialPlayerPage = DEFAULT_PAGE },
        // 底部文字导航已取消：导航统一进左侧面板（窄屏折叠为图标栏）。
        navigationBar = {},
        miniPlayer = { dragModifier ->
            val metadata = displayedMediaItem?.mediaMetadata
            MiniPlayerBar(
                title = metadata?.title?.toString() ?: stringResource(R.string.unknown_song),
                artist = metadata?.artist?.toString() ?: stringResource(R.string.unknown_artist),
                artwork = metadata?.artwork(),
                isPlaying = isPlaying,
                onExpand = {
                    initialPlayerPage = DEFAULT_PAGE
                    sheetState.animateTo(true, reducedMotion)
                },
                onPlayPause = playerViewModel::togglePlayPause,
                onPrevious = playerViewModel::skipToPrevious,
                onNext = playerViewModel::skipToNext,
                modifier = dragModifier,
                sheetProgress = { sheetState.progress },
                coverFlight = coverFlight,
                playFlight = playFlight,
                flightExtras = flightExtras,
                hazeState = hazeState,
                glassEnabled = glassEnabled,
                layout = bottomBarLayout,
                large = isCarLayout,
            )
        },
        fullScreenPlayer = { progress, dragModifier, hiddenForPrewarm, sheetVisible ->
            val collapse = { sheetState.animateTo(false, reducedMotion) }
            ExpandedPlayerScreen(
                onCollapse = collapse,
                progressProvider = progress,
                initialPage = initialPlayerPage,
                // 二级页之上展开播放页时 homeOnTop=false，但播放页确实覆盖了整个屏幕。
                // 预热态还没上屏则关掉动态背景等逐帧负载。
                animationsEnabled = (homeOnTop || sheetVisible()) && !hiddenForPrewarm(),
                dragHandle = { PlayerSheetHandle(collapse, dragModifier) },
                dragModifier = dragModifier,
                coverFlight = coverFlight,
                playFlight = playFlight,
                flightExtras = flightExtras,
            )
        },
        flyer = { travelProvider ->
            val flightProgress = { sheetState.progress }
            // 落点终点按当前帧卡片位移修正：两端真身都在随 top 平移，飞行层要跟同一条轨迹。
            // 封面：10dp 圆角方图 → 16dp 圆角大封面
            SharedFlightLayer(
                state = coverFlight,
                progress = flightProgress,
                travelProvider = travelProvider,
                fromCorner = 10.dp,
                toCorner = 16.dp,
            ) { m ->
                AudioCover(artwork = displayedMediaItem?.mediaMetadata?.artwork(), modifier = m)
            }
            // 播放键：16dp 圆角方块 → 圆形主按钮，圆角随尺寸连续插值
            SharedFlightLayer(
                state = playFlight,
                progress = flightProgress,
                travelProvider = travelProvider,
                fromCorner = 16.dp,
                endIsCircle = true,
            ) { m ->
                // 背景已去掉（两端播放键都是无底色图标），飞行层也只画图标。
                // 圆角/裁剪仍由 SharedFlightLayer 插值，几何交接不受影响。
                Box(modifier = m, contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxSize(0.55f),
                    )
                }
            }
            // 另外四个共享元素：上一曲 / 下一曲按钮，歌名 / 歌手。
            // 落点全部由播放页按页面坐标上报，这里只按进度画同一次飞行。
            val density = LocalDensity.current
            val flyTitle = displayedMediaItem?.mediaMetadata?.title?.toString() ?: stringResource(R.string.unknown_song)
            val flyArtist = displayedMediaItem?.mediaMetadata?.artist?.toString() ?: stringResource(R.string.unknown_artist)

            fun iconPxToDp(state: FlightRectState): Dp =
                with(density) {
                    (state.toRect?.height?.times(0.62f) ?: 32.dp.toPx()).toDp()
                }
            SharedFlightLayer(
                state = flightExtras.previous,
                progress = flightProgress,
                travelProvider = travelProvider,
            ) { m ->
                Box(modifier = m, contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.SkipPrevious,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(iconPxToDp(flightExtras.previous)),
                    )
                }
            }
            SharedFlightLayer(
                state = flightExtras.next,
                progress = flightProgress,
                travelProvider = travelProvider,
            ) { m ->
                Box(modifier = m, contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.SkipNext,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(iconPxToDp(flightExtras.next)),
                    )
                }
            }
            // 文字两端宽度差很大，走等比缩放，避免横向压扁。
            SharedFlightLayer(
                state = flightExtras.title,
                progress = flightProgress,
                travelProvider = travelProvider,
                uniformScale = true,
            ) { m ->
                Text(
                    text = flyTitle,
                    modifier = m,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                )
            }
            SharedFlightLayer(
                state = flightExtras.artist,
                progress = flightProgress,
                travelProvider = travelProvider,
                uniformScale = true,
            ) { m ->
                Text(
                    text = flyArtist,
                    modifier = m,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().liquidGlassSource(hazeState)) {
            // 手机与车机共用同一套主页：侧栏随宽度折叠，内容区始终单栏。
            TwoPaneHome(
                bottomContentPadding = padding.calculateBottomPadding(),
                topContentPadding = padding.calculateTopPadding(),
                onOpenQueue = {
                    initialPlayerPage = QUEUE_PAGE
                    sheetState.animateTo(true, reducedMotion)
                },
            )
        }
    }
}
