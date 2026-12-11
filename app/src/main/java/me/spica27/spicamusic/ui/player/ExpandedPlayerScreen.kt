package me.spica27.spicamusic.ui.player

import android.os.Bundle
import android.os.FileUtils
import android.text.TextUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.ArrowRight
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import com.linc.amplituda.Amplituda
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.App
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.artwork
import me.spica27.spicamusic.common.entity.DynamicCoverType
import me.spica27.spicamusic.common.entity.ProgressBarStyle
import me.spica27.spicamusic.core.preferences.PreferencesManager
import me.spica27.spicamusic.feature.library.domain.ArtistUseCases
import me.spica27.spicamusic.feature.library.domain.SongUseCases
import me.spica27.spicamusic.player.api.AudioFormatInfo
import me.spica27.spicamusic.player.api.PlayMode
import me.spica27.spicamusic.player.api.SleepTimerState
import me.spica27.spicamusic.ui.adaptive.LocalWindowLayout
import me.spica27.spicamusic.ui.dialog.artistRouteFor
import me.spica27.spicamusic.ui.home.TwoPaneHomeMinWidth
import me.spica27.spicamusic.ui.home.player_bar.CoverFlightState
import me.spica27.spicamusic.ui.home.player_bar.FlightRectState
import me.spica27.spicamusic.ui.home.player_bar.PlayButtonFlightState
import me.spica27.spicamusic.ui.home.player_bar.PlayerFlightExtras
import me.spica27.spicamusic.ui.navigation.ConfirmationDialogRoute
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.navigation.Route
import me.spica27.spicamusic.ui.navigation.SleepTimerRoute
import me.spica27.spicamusic.ui.theme.EaseOutEmphasized
import me.spica27.spicamusic.ui.theme.LocalReducedMotion
import me.spica27.spicamusic.ui.theme.Shapes
import me.spica27.spicamusic.ui.theme.Spacing
import me.spica27.spicamusic.ui.widget.AudioCover
import me.spica27.spicamusic.ui.widget.FluidMusicBackground
import me.spica27.spicamusic.ui.widget.LyricsDisplayMode
import me.spica27.spicamusic.ui.widget.ShowOnIdleContent
import me.spica27.spicamusic.ui.widget.audio_seekbar.AudioDynamicWaveSlider
import me.spica27.spicamusic.ui.widget.audio_seekbar.AudioWaveSlider
import me.spica27.spicamusic.ui.widget.audio_seekbar.ElectrocardiogramSlider
import me.spica27.spicamusic.ui.widget.audio_seekbar.GlowParticleSeekBar
import me.spica27.spicamusic.ui.widget.audio_seekbar.SpectrogramSlider
import me.spica27.spicamusic.ui.widget.clickHighlight
import me.spica27.spicamusic.ui.widget.holographicCoverTilt
import me.spica27.spicamusic.ui.widget.materialSharedAxisYIn
import me.spica27.spicamusic.ui.widget.materialSharedAxisYOut
import me.spica27.spicamusic.ui.widget.rememberIOSOverScrollEffect
import me.spica27.spicamusic.utils.Nav3Transitions
import me.spica27.spicamusic.utils.rememberDominantColorFromArtwork
import org.koin.compose.koinInject
import timber.log.Timber
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import androidx.compose.ui.util.lerp as floatLerp

// 常量定义

// 展开动画透明度阈值常量
private const val PAGE_COUNT = 2
const val DEFAULT_PAGE = 0
const val QUEUE_PAGE = 1

// 窄屏左右分页：封面控制在左（进入播放页的落点），歌词在右（左滑手指进入）。
private const val PHONE_PLAYER_PAGE = 0
private const val PHONE_LYRICS_PAGE = 1
private const val PHONE_PAGE_COUNT = 2
private const val PLAYER_SURFACE_ENTER_DURATION_MILLIS = 240
private const val PLAYER_SURFACE_EXIT_DURATION_MILLIS = 160
private const val HERO_REVEAL_THRESHOLD = 0.08f
private const val META_REVEAL_THRESHOLD = 0.18f
private const val MINI_LYRIC_REVEAL_THRESHOLD = 0.24f
private const val TAGS_REVEAL_THRESHOLD = 0.28f
private const val SEEKBAR_REVEAL_THRESHOLD = 0.34f
private const val PLAYER_CONTROLS_REVEAL_THRESHOLD = 0.48f
private const val COLLAPSED_HERO_SCALE = 0.82f

/** 车机左栏队列展开 / 收回的时长（对照参考视频，展开略慢于收回）。 */
private const val CAR_QUEUE_ENTER_DURATION_MILLIS = 340

/** 上滑翻页：越过 touch slop 后才开始跟随手指。 */
private const val CAR_QUEUE_SWIPE_SLOP_DP = 20

/** 松手吸附：拖过这个比例（或带足够速度）就翻到列表页。 */
private const val CAR_QUEUE_SETTLE_RATIO = 0.4f

/** 松手吸附的最低翻页速度（px/s）。 */
private const val CAR_QUEUE_SETTLE_VELOCITY = 900f

private val EmptyFftDrawData = FloatArray(0)

private enum class PlayerSurface {
    Player,
    Lyrics,
}

private fun playerSurfaceTransform(reducedMotion: Boolean): ContentTransform =
    if (reducedMotion) {
        fadeIn(
            tween(
                durationMillis = PLAYER_SURFACE_EXIT_DURATION_MILLIS,
                easing = EaseOutEmphasized,
            ),
        ) togetherWith
            fadeOut(
                tween(
                    durationMillis = PLAYER_SURFACE_EXIT_DURATION_MILLIS,
                    easing = EaseOutEmphasized,
                ),
            )
    } else {
        (
            fadeIn(
                tween(
                    durationMillis = PLAYER_SURFACE_ENTER_DURATION_MILLIS,
                    delayMillis = 40,
                    easing = EaseOutEmphasized,
                ),
            ) +
                scaleIn(
                    animationSpec =
                        tween(
                            durationMillis = PLAYER_SURFACE_ENTER_DURATION_MILLIS,
                            easing = EaseOutEmphasized,
                        ),
                    initialScale = 0.985f,
                )
        ) togetherWith
            (
                fadeOut(
                    tween(
                        durationMillis = PLAYER_SURFACE_EXIT_DURATION_MILLIS,
                        easing = EaseOutEmphasized,
                    ),
                ) +
                    scaleOut(
                        animationSpec =
                            tween(
                                durationMillis = PLAYER_SURFACE_ENTER_DURATION_MILLIS,
                                easing = EaseOutEmphasized,
                            ),
                        targetScale = 0.96f,
                    )
            )
    }

/** 保存播放器被覆盖前的位置，隐藏场景不再读取高频 Snapshot 状态。 */
private class PlaybackPositionHolder {
    @Volatile
    var realPosition: Float = 0f

    @Volatile
    var seekPosition: Float = 0f
}

// 主屏幕组件

/**
 * 全屏播放器页面
 */
@Composable
fun ExpandedPlayerScreen(
    modifier: Modifier = Modifier,
    viewModel: PlayerViewModel = LocalPlayerViewModel.current,
    onCollapse: () -> Unit,
    progressProvider: () -> Float = { 1f }, // 展开进度提供器，避免整棵树每帧重组
    initialPage: Int = DEFAULT_PAGE, // 初始页面索引
    animationsEnabled: Boolean = true,
    dragHandle: @Composable () -> Unit = {},
    // sheet 的竖向拖动手势：车机布局挂到左栏整列，全区域下拉即可关闭播放页。
    dragModifier: Modifier = Modifier,
    // 与迷你播放条共享封面：本页只报「落地坐标」，飞行由外层脚手架画
    coverFlight: CoverFlightState? = null,
    // 与迷你播放条共享播放键：同理，只报落地坐标
    playFlight: PlayButtonFlightState? = null,
    // 上一曲 / 下一曲 / 歌名 / 歌手的一镜到底落点
    flightExtras: PlayerFlightExtras? = null,
) {
    val backStack = LocalBackStack.current
    var playerSurface by remember { mutableStateOf(PlayerSurface.Player) }
    // 播放页只有一套：宽屏（车机 / 平板）左右分栏、歌词常驻右栏；窄屏改成上下分区。
    // 判定用设计稿 dp（AutoSize 已换算：手机约 375，车机 720）。
    val splitLayout = LocalWindowLayout.current.width >= TwoPaneHomeMinWidth
    // 窄屏专用左右分页：第 0 页封面 + 控制、第 1 页歌词，默认落在控制页。
    // 手指左滑 → 去右边的歌词页；右滑回来。车机走原来的分栏，不用这个状态。
    val phonePagerState =
        rememberPagerState(initialPage = PHONE_PLAYER_PAGE, pageCount = { PHONE_PAGE_COUNT })
    // 队列在「左栏」滑出（宽屏右栏歌词照旧可见），这里只是它的开合状态。
    var carQueueOpen by remember { mutableStateOf(initialPage == QUEUE_PAGE) }
    LaunchedEffect(initialPage) {
        carQueueOpen = initialPage == QUEUE_PAGE
    }
    // 左栏上滑拉出队列；向上才消费手势，向下留给外层的下拉收起。
    // 翻页跟手：手指实时带动两页位移（0 = 第一页，1 = 列表页），松手吸附。
    val queueProgress = remember { Animatable(0f) }
    var paneHeightPx by remember { mutableFloatStateOf(0f) }
    // 第二页只在翻页可见时组合，跨过阈值才重组一次，拖动过程不逐帧重组
    val queueVisible by remember { derivedStateOf { queueProgress.value > 0.01f } }
    LaunchedEffect(carQueueOpen) {
        queueProgress.animateTo(
            targetValue = if (carQueueOpen) 1f else 0f,
            animationSpec = tween(CAR_QUEUE_ENTER_DURATION_MILLIS, easing = EaseOutCubic),
        )
    }
    val carQueueDragModifier =
        rememberCarQueueDragProgress(queueProgress, paneHeightPx) { settledOpen ->
            carQueueOpen = settledOpen
        }
    // 列表页整页下滑翻回：列表滚到顶继续下滑时，由 nestedScroll 接管剩余位移，
    // 跟手把两页拉回去，不再只靠顶部那条 40dp 的抓手。滑一半松手按位移/速度吸附。
    val latestQueueHeight = rememberUpdatedState(paneHeightPx)
    val queueCollapseSettle = rememberUpdatedState { open: Boolean -> carQueueOpen = open }
    val queueScrollScope = rememberCoroutineScope()
    val queueCollapseScroll =
        remember(queueProgress) {
            object : NestedScrollConnection {
                // 本次手势是否已接管：接管后上下位移都归翻页，列表不再滚动
                var engaged = false

                fun applyDelta(dy: Float) {
                    val height = latestQueueHeight.value.takeIf { it > 0f } ?: return
                    queueScrollScope.launch {
                        queueProgress.snapTo((queueProgress.value + dy / height).coerceIn(0f, 1f))
                    }
                }

                override fun onPreScroll(
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (!engaged) return Offset.Zero
                    applyDelta(available.y)
                    return Offset(0f, available.y)
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    // 列表已在顶部、手指仍在下滑（y 为负）：接管剩余位移开始收回
                    if (available.y < 0f) {
                        engaged = true
                        applyDelta(available.y)
                        return Offset(0f, available.y)
                    }
                    return Offset.Zero
                }

                override suspend fun onPostFling(
                    consumed: Velocity,
                    available: Velocity,
                ): Velocity {
                    if (engaged) {
                        engaged = false
                        // 拉回过四成、或带着明显下滑速度，就算翻回第一页
                        val close =
                            queueProgress.value < 1f - CAR_QUEUE_SETTLE_RATIO ||
                                (queueProgress.value < 0.98f && -available.y > CAR_QUEUE_SETTLE_VELOCITY)
                        queueProgress.animateTo(
                            targetValue = if (close) 0f else 1f,
                            animationSpec = tween(CAR_QUEUE_ENTER_DURATION_MILLIS, easing = EaseOutCubic),
                        )
                        if (close) queueCollapseSettle.value(false)
                    }
                    return Velocity.Zero
                }
            }
        }
    // 列表页整页下滑收回的跟手手势：手指不在列表上（抓手/歌曲卡/头行/底部）随时可拖；
    // 在列表上时若列表还没滚到顶就整段让给列表滚动（到顶后的剩余位移由上面的
    // nestedScroll 兜底接管），到顶了就跟手收回。判方向用累计位移，慢拖同样有效。
    val queueListState = rememberLazyListState()
    var queueListBounds by remember { mutableStateOf<Rect?>(null) }
    var queuePaneOrigin by remember { mutableStateOf(Offset.Zero) }
    val queueCollapseDragModifier =
        rememberQueueCollapseDrag(
            progress = queueProgress,
            paneHeightPx = paneHeightPx,
            // 按下点换算到根坐标后与列表边界比对：不在列表上随时可拖；
            // 在列表上且列表还能往上滚（没到顶）就让给列表滚动
            claimDown = { localPos ->
                val overList = queueListBounds?.contains(localPos + queuePaneOrigin) == true
                !overList || !queueListState.canScrollBackward
            },
            onSettle = { open -> carQueueOpen = open },
        )
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val sleepTimer by viewModel.sleepTimer.collectAsStateWithLifecycle()
    val playMode by viewModel.playMode.collectAsStateWithLifecycle()
    val currentMediaItem by viewModel.currentMediaItem.collectAsStateWithLifecycle()
    val duration by viewModel.currentDuration.collectAsStateWithLifecycle()
    val audioQualityInfo =
        remember(currentMediaItem?.mediaId, currentMediaItem?.mediaMetadata?.extras) {
            currentMediaItem.toAudioQualityInfo()
        }

    // 直接监听生命周期，避免后台停止收集后无法更新前台状态。
    val lifecycleOwner = LocalLifecycleOwner.current
    var isAppInForeground by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, _ ->
                isAppInForeground =
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 切歌时重置拖动进度。
    val mediaId = currentMediaItem?.mediaId
    // 保留状态引用，在进度条中读取，避免整页随播放位置更新。
    val seekValueState = remember(mediaId) { mutableFloatStateOf(0f) }
    var isSeekingState by remember(mediaId) { mutableStateOf(false) }

    // 场景不可见时不订阅播放位置；SeekBar 通过 PlaybackPositionHolder 保留最后一帧。
    val positionState =
        if (animationsEnabled) {
            viewModel.currentPosition.collectAsStateWithLifecycle()
        } else {
            remember(mediaId) { mutableLongStateOf(0L) }
        }
    val positionHolder = remember(mediaId) { PlaybackPositionHolder() }

    val songLikeState by viewModel.currentSongIsLike.collectAsStateWithLifecycle()

    LaunchedEffect(songLikeState) {
        Timber.tag("ExpandedPlayerScreen").d("当前歌曲收藏状态: $songLikeState")
    }

    // 将连续进度转换为阈值状态，仅跨过阈值时触发重组。
    val isFullyExpanded by remember(progressProvider) {
        derivedStateOf { progressProvider() >= FlightRectState.FLIGHT_END }
    }
    val isPlayerPageRevealed by remember(progressProvider) {
        derivedStateOf { progressProvider() > .4f }
    }
    // 页面根节点在屏幕上的位置：过渡中整页会被外层向上平移，封面报的矩形要减掉它，
    // 才是「进度 1 时的屏幕坐标」（与迷你条的起点同处一个静止坐标系）。
    //
    // 这里存 LayoutCoordinates 而不是缓存的 Offset：父容器每帧都在平移，缓存值可能落后
    // 一帧，跟封面矩形相减后就会剩下一帧的位移量——飞行中的封面于是每帧被推一下，
    // 看着就是「放大的过程中跳了一下」。实时读坐标保证两端取自同一帧的布局结果。
    val pageCoords = remember { mutableStateOf<LayoutCoordinates?>(null) }
    // 页面原点要抵消手机 HorizontalPager 的水平滚动：预组合后播放页滑到屏幕外仍在报点，
    // 不减掉这一页的位移，落点就会被写成负 x，从歌词页直接收起时一镜到底飞错位置。
    // 车机的 phonePagerState 恒停在 0 页，补偿为 0，行为完全不变。
    val pageOrigin: () -> Offset =
        remember(phonePagerState) {
            {
                val coords = pageCoords.value
                if (coords == null) {
                    // 播放页第一次 measure 时，子元素的 onGloballyPositioned 先于页面根回调，
                    // 此刻还没有页面原点。返回无效坐标让报点跳过，不能用 Zero 兜底：
                    // 那会把「页面内坐标」写成屏幕坐标（多出整页 top 位移），且作为首次
                    // 落点被接受、飞行期间冻结，于是第一次进入的一镜到底整个飞错位置。
                    // 下一帧页面随 progress 平移，子元素会重新报点，那时原点已就绪。
                    Offset(Float.NaN, Float.NaN)
                } else {
                    val scroll = phonePagerState.currentPage + phonePagerState.currentPageOffsetFraction
                    coords.positionInRoot() + Offset(-scroll * coords.size.width, 0f)
                }
            }
        }

    // 在协程中同步播放位置，避免组合阶段读取高频状态。
    LaunchedEffect(mediaId, animationsEnabled) {
        if (!animationsEnabled) return@LaunchedEffect
        snapshotFlow { positionState.value }
            .collect { position ->
                positionHolder.realPosition = position.toFloat()
                if (!isSeekingState) {
                    seekValueState.floatValue = position.toFloat()
                    positionHolder.seekPosition = position.toFloat()
                }
            }
    }

    val coroutineScope = rememberCoroutineScope()

    // 使用指定的初始页面。
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PAGE_COUNT })
    val amplitudeCache = remember { linkedMapOf<String, List<Int>>() }

    BackHandler(isFullyExpanded && animationsEnabled) {
        when {
            carQueueOpen -> carQueueOpen = false
            // 手机在歌词页时，返回键先回到封面控制页，不直接收起播放器。
            !splitLayout && phonePagerState.currentPage == PHONE_LYRICS_PAGE -> {
                coroutineScope.launch {
                    phonePagerState.animateScrollToPage(PHONE_PLAYER_PAGE)
                }
            }
            else -> onCollapse.invoke()
        }
    }

    // 滚动结束后吸附到最近页面，避免手势取消时停在两页之间。
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }
            .collect { scrolling ->
                if (!scrolling && abs(pagerState.currentPageOffsetFraction) > 0.01f) {
                    pagerState.animateScrollToPage(
                        pagerState.currentPage,
                        animationSpec = tween(durationMillis = 300, easing = EaseOutCubic),
                    )
                }
            }
    }

    // 从封面提取主色调。远端歌（WebDAV / 飞牛）的 artworkUri 是空的，
    // 只给 Uri 永远只能拿到兜底主题色 —— 这里改成拿 artwork 模型走封面字节缓存。
    val coverArtwork = currentMediaItem?.mediaMetadata?.artwork()
    val coverColor =
        rememberDominantColorFromArtwork(
            artwork = coverArtwork,
            uri = currentMediaItem?.mediaMetadata?.artworkUri,
            fallbackColor = MaterialTheme.colorScheme.primary,
        )
    val hazeState = rememberHazeState()
    val lyricsScrimAlpha =
        animateFloatAsState(
            targetValue = if (playerSurface == PlayerSurface.Lyrics) 1f else 0f,
            animationSpec = tween(durationMillis = PLAYER_SURFACE_ENTER_DURATION_MILLIS, easing = EaseOutEmphasized),
            label = "lyricsScrimAlpha",
        )
    val lyricsScrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.14f)

    Box(
        modifier =
            modifier
                .onGloballyPositioned { pageCoords.value = it }
                .graphicsLayer {
                    alpha = progressProvider()
                }.background(MaterialTheme.colorScheme.surface)
                .fillMaxSize(),
    ) {
        // 仅在页面可见且应用在前台时启用动态背景。
        FluidMusicBackground(
            modifier =
                Modifier
                    .fillMaxSize()
                    // 队列顶栏在关闭玻璃时仍需采样动态背景，用于渐变模糊。
                    .hazeSource(hazeState),
            coverColor = coverColor,
            isDarkMode = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
            // MusicArtwork 优先：远端（WebDAV / 飞牛）歌没有可解码的 albumart Uri，
            // 封面要走 fetcher 的远端缓存；Uri 仅作 extras 缺失时的兜底
            coverModel = {
                coverArtwork ?: currentMediaItem?.mediaMetadata?.artworkUri
            },
            enabled = animationsEnabled && isAppInForeground,
        )

        // 歌词模式只压暗同一份动态背景，不创建第二个背景实例。
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = lyricsScrimAlpha.value }
                    .background(lyricsScrimColor),
        )

        // 一套播放页：宽屏（车机 / 平板）左右分栏、歌词常驻，窄屏上下分区，内容与交互一致。
        val playerPane: @Composable (Modifier) -> Unit = { paneModifier ->
            Column(
                modifier =
                    paneModifier
                        // 手机走 HorizontalPager，横向翻页手势必须独占 touch slop：
                        // 整页再挂竖向 draggable / 上滑翻页会和 pager 抢事件，表现为
                        // 「横滑一小段画面才跟着动」。手机下拉收起靠顶部 dragHandle
                        // （它自身已带 dragModifier），不需要整页这层；车机无 pager，
                        // 仍保留整页下拉与上滑翻队列，行为不变。
                        .then(if (splitLayout && !carQueueOpen) dragModifier else Modifier)
                        .then(if (splitLayout && !carQueueOpen) carQueueDragModifier else Modifier),
            ) {
                dragHandle()
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .onSizeChanged { paneHeightPx = it.height.toFloat() },
                ) {
                    // 第一页：整页向上滑出
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    translationY = -queueProgress.value * paneHeightPx
                                },
                    ) {
                        val carPageContent: @Composable () -> Unit = {
                            CarPlayerPage(
                                playerViewModel = viewModel,
                                hazeState = hazeState,
                                currentMediaItem = { currentMediaItem },
                                seekPositionProvider = {
                                    if (animationsEnabled) {
                                        seekValueState.floatValue
                                    } else {
                                        positionHolder.seekPosition
                                    }
                                },
                                realPositionProvider = {
                                    if (animationsEnabled) {
                                        positionState.value.toFloat()
                                    } else {
                                        positionHolder.realPosition
                                    }
                                },
                                duration = duration,
                                isPlaying = isPlaying,
                                isLike = songLikeState,
                                playMode = playMode,
                                onValueChange = {
                                    isSeekingState = true
                                    seekValueState.floatValue = it * duration
                                    positionHolder.seekPosition = seekValueState.floatValue
                                },
                                onValueChangeFinished = {
                                    viewModel.seekTo(seekValueState.floatValue.toLong())
                                    isSeekingState = false
                                },
                                onPlayPauseClick = { viewModel.togglePlayPause() },
                                onPreviousClick = { viewModel.skipToPrevious() },
                                onNextClick = { viewModel.skipToNext() },
                                onPlayModeClick = { viewModel.togglePlayMode() },
                                onFavoriteClick = { viewModel.toggleLikeCurrentSong() },
                                onSleepTimerClick = { backStack.add(SleepTimerRoute) },
                                onArtistClick = { route -> backStack.add(route) },
                                onPlaylistClick = { carQueueOpen = true },
                                sleepTimer = sleepTimer,
                                progressProvider = progressProvider,
                                isAppInForeground = isAppInForeground,
                                animationsEnabled = animationsEnabled,
                                amplitudeCache = amplitudeCache,
                                isSeekingState = isSeekingState,
                                coverFlight = coverFlight,
                                pageOrigin = pageOrigin,
                                playFlight = playFlight,
                                flightExtras = flightExtras,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        if (coverFlight != null) {
                            // 共享封面：整页不能再走 expand() 入场（会把封面二次缩放，
                            // 目标矩形每帧都在变）。这一页要在动画第一帧就把封面落点量出来，
                            // 所以不再按 0.4 的门槛延后组合，靠各处 calculateFadeAlpha 自行淡入。
                            ShowOnIdleContent(
                                modifier = Modifier.fillMaxSize(),
                                visible = true,
                                delayMillis = 48,
                                enter = fadeIn(snap()),
                            ) {
                                carPageContent()
                            }
                        } else {
                            ShowOnIdleContent(
                                modifier = Modifier.fillMaxSize(),
                                visible = isPlayerPageRevealed,
                                delayMillis = 225,
                                enter = Nav3Transitions.expand().targetContentEnter,
                            ) {
                                carPageContent()
                            }
                        }
                    }

                    // 第二页：从底部滑入；翻回第一页后不再组合。
                    // 整页下滑收回：跟手手势 + nestedScroll 兜底（列表滚到顶后的剩余位移）。
                    if (queueVisible) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .onGloballyPositioned { queuePaneOrigin = it.positionInRoot() }
                                    .nestedScroll(queueCollapseScroll)
                                    .then(queueCollapseDragModifier)
                                    .graphicsLayer {
                                        translationY = (1f - queueProgress.value) * paneHeightPx
                                    },
                        ) {
                            CarQueueBlock(
                                playerViewModel = viewModel,
                                onDismiss = { carQueueOpen = false },
                                listState = queueListState,
                                onListBounds = { queueListBounds = it },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
        val lyricsPane: @Composable (Modifier, LyricsDisplayMode) -> Unit = { paneModifier, mode ->
            // 歌词不加底色，直接透出动态背景。
            Box(modifier = paneModifier) {
                LyricsPanel(
                    modifier = Modifier.fillMaxSize(),
                    displayMode = mode,
                )
            }
        }
        if (splitLayout) {
            Row(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding(),
            ) {
                playerPane(Modifier.weight(0.44f).fillMaxHeight())
                lyricsPane(Modifier.weight(0.56f).fillMaxHeight(), LyricsDisplayMode.Car)
            }
        } else {
            // 手机：封面控制与歌词彻底分成左右两页。手指左滑进入右侧歌词页，
            // 右滑回到控制页；车机依旧是上面那套左右分栏，不受影响。
            HorizontalPager(
                state = phonePagerState,
                // 预组合相邻歌词页：否则首次左滑时现场组合整个 LyricsPanel
                // （LazyColumn + 逐帧时钟 + Canvas）会连掉好几帧。落点已用 pageOrigin
                // 抵消 pager 位移，屏幕外的播放页不会污染一镜到底。
                beyondViewportPageCount = 1,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding(),
            ) { page ->
                when (page) {
                    PHONE_LYRICS_PAGE ->
                        Column(Modifier.fillMaxSize()) {
                            // 歌词页顶部也放一个抓手：下拉收起控制台仍在。
                            dragHandle()
                            lyricsPane(Modifier.weight(1f).fillMaxWidth(), LyricsDisplayMode.Fullscreen)
                        }
                    else -> playerPane(Modifier.fillMaxSize())
                }
            }
        }
    }
}

// 音频信息组件

@Immutable
private data class AudioQualityInfo(
    val sampleRate: Int,
    val bitRate: Int,
    val isLossless: Boolean,
)

private fun MediaItem?.toAudioQualityInfo(): AudioQualityInfo {
    val extras = this?.mediaMetadata?.extras
    val sampleRate = extras?.getInt("sampleRate") ?: 0
    val bitRate = extras?.getInt("bitRate") ?: 0
    val mimeType = extras?.getString("mimeType").orEmpty()
    val isLossless =
        mimeType.contains("flac", ignoreCase = true) ||
            mimeType.contains("alac", ignoreCase = true) ||
            mimeType.contains("wav", ignoreCase = true)

    return AudioQualityInfo(
        sampleRate = sampleRate,
        bitRate = bitRate,
        isLossless = isLossless,
    )
}

// 播放器页面

/**
 * 播放器页面（原有的播放器内容）
 */
@Composable
private fun PlayerPage(
    playerViewModel: PlayerViewModel,
    hazeState: HazeState,
    currentMediaItem: () -> MediaItem?,
    audioQualityInfo: AudioQualityInfo,
    seekPositionProvider: () -> Float,
    realPositionProvider: () -> Float,
    duration: Long,
    isPlaying: Boolean,
    isLike: Boolean,
    playMode: PlayMode,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onPlayModeClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    onSleepTimerClick: () -> Unit,
    /** 一位艺人时为详情页路由，多位署名时为选择框路由 */
    onArtistClick: (Route) -> Unit,
    onLyricsClick: () -> Unit,
    onPlaylistClick: () -> Unit,
    sleepTimer: SleepTimerState?,
    progressProvider: () -> Float,
    isAppInForeground: Boolean,
    animationsEnabled: Boolean,
    amplitudeCache: MutableMap<String, List<Int>>,
    modifier: Modifier = Modifier,
    isSeekingState: Boolean = false,
    // 共享封面 / 播放键：本页把落点报给外层，飞行由脚手架画
    coverFlight: CoverFlightState? = null,
    playFlight: PlayButtonFlightState? = null,
    flightExtras: PlayerFlightExtras? = null,
    pageOrigin: () -> Offset = { Offset.Zero },
) {
    // 读取动态封面设置
    val preferencesManager: PreferencesManager = koinInject()
    val dynamicCoverTypeValue by preferencesManager
        .getString(PreferencesManager.Keys.DYNAMIC_COVER_TYPE, DynamicCoverType.ShiningStars.value)
        .collectAsStateWithLifecycle(initialValue = DynamicCoverType.ShiningStars.value)
    val dynamicCoverType =
        remember(dynamicCoverTypeValue) {
            DynamicCoverType.fromString(dynamicCoverTypeValue)
        }
    val progressBarStyleValue by preferencesManager
        .getString(PreferencesManager.Keys.PROGRESS_BAR_STYLE, ProgressBarStyle.TimeDomainWaveform.value)
        .collectAsStateWithLifecycle(initialValue = ProgressBarStyle.TimeDomainWaveform.value)
    val progressBarStyle =
        remember(progressBarStyleValue) {
            ProgressBarStyle.fromString(progressBarStyleValue)
        }
    val songUseCases = koinInject<SongUseCases>()
    val artistUseCases = koinInject<ArtistUseCases>()
    val scope = rememberCoroutineScope()
    var openingArtist by remember { mutableStateOf(false) }

    val coverEffectsEnabled = animationsEnabled && isAppInForeground && !LocalReducedMotion.current

    val title =
        currentMediaItem
            .invoke()
            ?.mediaMetadata
            ?.title
            ?.toString()
            ?: stringResource(R.string.unknown_song)
    val artistName =
        currentMediaItem
            .invoke()
            ?.mediaMetadata
            ?.artist
            ?.toString()
            ?.takeIf { it.isNotBlank() }
    val artist = artistName ?: stringResource(R.string.unknown_artist)

    Column(
        modifier =
            modifier
                .navigationBarsPadding()
                .padding(horizontal = Spacing.ExtraLarge)
                .padding(top = Spacing.Medium, bottom = Spacing.Large),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 封面使用剩余空间，下方信息和控件保持底部对齐。
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = Spacing.Medium),
            contentAlignment = Alignment.Center,
        ) {
            // 点击封面，在当前播放器容器内切换到全屏歌词。
            Box(
                modifier =
                    Modifier
                        .aspectRatio(1f)
                        .onGloballyPositioned { coords ->
                            val flight = coverFlight ?: return@onGloballyPositioned
                            // 用 positionInRoot 而不是 boundsInRoot：后者带裁剪，而这一页的
                            // 根节点正被 PlayerRevealShape 按进度裁成一张长高的卡片——
                            // 封面一旦越过卡片下沿就被切掉，报出来的矩形每帧都在变，
                            // 飞行中的封面就会跟着抖。positionInRoot + 真实尺寸不受裁剪影响。
                            flight.submitTo(
                                Rect(coords.positionInRoot() - pageOrigin(), coords.size.toSize()),
                                progressProvider(),
                            )
                        }.graphicsLayer {
                            if (coverFlight != null) {
                                // 飞行中封面由最上层图层画，这里只管落地那一帧（位置完全重合）
                                alpha = if (coverFlight.flying(progressProvider())) 0f else 1f
                            } else {
                                val heroReveal =
                                    calculateFadeAlpha(progressProvider(), HERO_REVEAL_THRESHOLD)
                                alpha = heroReveal
                                translationY = (1f - heroReveal) * 48f
                                scaleX = floatLerp(COLLAPSED_HERO_SCALE, 1f, heroReveal)
                                scaleY = floatLerp(COLLAPSED_HERO_SCALE, 1f, heroReveal)
                            }
                        }.holographicCoverTilt(
                            enabled = coverEffectsEnabled,
                            highlightColor = Color.White,
                            spectralColor = MaterialTheme.colorScheme.tertiary,
                        ).clip(Shapes.LargeCornerBasedShape),
            ) {
                AnimatedContent(
                    currentMediaItem.invoke(),
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        materialSharedAxisYIn(true) togetherWith materialSharedAxisYOut(true)
                    },
                    contentKey = { it?.mediaId ?: "-1" },
                ) { currentMediaItem ->
                    AudioCover(
                        artwork = currentMediaItem?.mediaMetadata?.artwork(),
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .clip(Shapes.LargeCornerBasedShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .clickHighlight(onClick = onLyricsClick),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Spacing.Large))

        // 歌曲信息
        SongInfo(
            title = title,
            artist = artist,
            onArtistClick =
                if (artistName != null && !openingArtist) {
                    { _ ->
                        val mediaStoreId = currentMediaItem.invoke()?.mediaId?.toLongOrNull()
                        if (mediaStoreId != null) {
                            openingArtist = true
                            scope.launch {
                                try {
                                    artistRouteFor(artistUseCases.getSongCredits(mediaStoreId))?.let(onArtistClick)
                                } finally {
                                    openingArtist = false
                                }
                            }
                        }
                    }
                } else {
                    null
                },
            modifier =
                Modifier.graphicsLayer {
                    val metaReveal = calculateFadeAlpha(progressProvider(), META_REVEAL_THRESHOLD)
                    alpha = metaReveal
                    translationY = (1f - metaReveal) * 24f
                },
        )

        Spacer(modifier = Modifier.height(Spacing.ExtraSmall))

        // 点击迷你歌词，切换到全屏歌词。
        MiniLyric(
            onClick = onLyricsClick,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val lyricReveal =
                            calculateFadeAlpha(progressProvider(), MINI_LYRIC_REVEAL_THRESHOLD)
                        alpha = lyricReveal
                        translationY = (1f - lyricReveal) * 24f
                    },
        )

        val amplituda: Amplituda = koinInject<Amplituda>()

        // 缓存由模式切换层持有，歌词返回后不会重复提取波形。
        var ampState by remember { mutableStateOf(listOf<Int>()) }

        // 音频波形数据
        LaunchedEffect(currentMediaItem.invoke()?.mediaId, progressBarStyle) {
            if (progressBarStyle != ProgressBarStyle.TimeDomainWaveform) {
                ampState = emptyList()
                return@LaunchedEffect
            }
            val mediaId = currentMediaItem.invoke()?.mediaId ?: return@LaunchedEffect

            // 检查缓存
            if (amplitudeCache.containsKey(mediaId)) {
                ampState = amplitudeCache[mediaId] ?: emptyList()
                return@LaunchedEffect
            }
            launch(Dispatchers.IO) {
                val data = loadAmplitudeData(currentMediaItem.invoke(), amplituda, songUseCases)

                // 保存到缓存，最多保留3首歌曲的数据
                if (amplitudeCache.size >= 3) {
                    // 移除最旧的项
                    amplitudeCache.remove(amplitudeCache.keys.first())
                }
                amplitudeCache[mediaId] = data
                ampState = data
            }
        }
        Spacer(modifier = Modifier.height(Spacing.Small))
        // 固定音质标签区域高度，避免布局跳动。
        val qualityTags =
            buildList {
                if (audioQualityInfo.sampleRate > 0) {
                    add("${audioQualityInfo.sampleRate / 1000}kHz")
                }
                if (audioQualityInfo.bitRate > 0) {
                    add("${audioQualityInfo.bitRate / 1000}kbps")
                }
                if (audioQualityInfo.isLossless) {
                    add(stringResource(R.string.lossless))
                }
                if (audioQualityInfo.bitRate >= 320000 && !audioQualityInfo.isLossless) {
                    add(stringResource(R.string.high_quality))
                }
            }
        Box(
            modifier =
                Modifier
                    .graphicsLayer {
                        val tagsReveal =
                            calculateFadeAlpha(progressProvider(), TAGS_REVEAL_THRESHOLD)
                        alpha = tagsReveal
                        translationY = (1f - tagsReveal) * 24f
                    },
            contentAlignment = Alignment.Center,
        ) {
            if (qualityTags.isNotEmpty()) {
                Row(
                    modifier =
                        Modifier
                            .padding(horizontal = Spacing.Medium, vertical = 5.dp)
                            .animateContentSize(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    qualityTags.forEachIndexed { index, tag ->
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.surface,
                            modifier =
                                Modifier
                                    .background(
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                        shape = Shapes.SmallCornerBasedShape,
                                    ).padding(horizontal = Spacing.Small, vertical = 4.dp),
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(Spacing.Medium))
        // 进度条（位置读取下沉到该子组件，避免每秒重组整个 PlayerPage）
        SeekBarSection(
            seekPositionProvider = seekPositionProvider,
            realPositionProvider = realPositionProvider,
            duration = duration,
            amplitudes = ampState,
            progressBarStyle = progressBarStyle,
            playerViewModel = playerViewModel,
            isPlaying = isPlaying,
            isAppInForeground = isAppInForeground,
            animationsEnabled = animationsEnabled,
            isSeekingState = isSeekingState,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            progressProvider = progressProvider,
        )
        // 进度条上移：拉开与播放控制的间距（封面区的 weight 会自动吸收压缩）
        Spacer(modifier = Modifier.height(Spacing.Large + 50.dp))
        // 主播放控制：上一曲、播放/暂停、下一曲单独成行
        TransportControls(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val controlsReveal =
                            calculateFadeAlpha(progressProvider(), PLAYER_CONTROLS_REVEAL_THRESHOLD)
                        alpha = controlsReveal
                        // 播放键一镜到底时不能带位移：飞行落点量的是它最终停留的位置，
                        // 整行若还在往上滑，落地那一帧就会和飞行的按钮错开
                        translationY = if (playFlight != null) 0f else (1f - controlsReveal) * 24f
                    },
            hazeState = hazeState,
            isPlaying = isPlaying,
            onPlayPauseClick = onPlayPauseClick,
            onPreviousClick = onPreviousClick,
            onNextClick = onNextClick,
            playFlight = playFlight,
            pageOrigin = pageOrigin,
            progressProvider = progressProvider,
        )
        // 底部四键单独下移：与上方间距 +50、底部 padding -50，两者抵消，
        // 进度条和控制行位置不变（Column 里的 weight 吸收总量不变）
        Spacer(modifier = Modifier.height(Spacing.Medium + 50.dp))
        SecondaryActions(
            modifier = Modifier.fillMaxWidth(),
            playMode = playMode,
            isLike = isLike,
            sleepTimer = sleepTimer,
            onPlayModeClick = onPlayModeClick,
            onFavoriteClick = onFavoriteClick,
            onSleepTimerClick = onSleepTimerClick,
            onPlaylistClick = onPlaylistClick,
        )
    }
}

// 车机双栏播放页左栏

/**
 * 车机左栏：歌曲信息置顶，封面垂直居中，进度条 / 播放控制在下。
 *
 * 不复用 [PlayerPage]：它按整屏竖排设计（封面 weight(1f) + 一堆固定高度控件），
 * 放到半屏宽、横屏矮窗口里会把控件挤出视口。这里按容器实测高度决定封面边长，
 * 并在封面上下各放一个等重弹性留白使其居中。
 */
@Composable
private fun CarPlayerPage(
    playerViewModel: PlayerViewModel,
    hazeState: HazeState,
    currentMediaItem: () -> MediaItem?,
    seekPositionProvider: () -> Float,
    realPositionProvider: () -> Float,
    duration: Long,
    isPlaying: Boolean,
    isLike: Boolean,
    playMode: PlayMode,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onPlayModeClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    onSleepTimerClick: () -> Unit,
    onArtistClick: (Route) -> Unit,
    onPlaylistClick: () -> Unit,
    sleepTimer: SleepTimerState?,
    progressProvider: () -> Float,
    isAppInForeground: Boolean,
    animationsEnabled: Boolean,
    amplitudeCache: MutableMap<String, List<Int>>,
    modifier: Modifier = Modifier,
    isSeekingState: Boolean = false,
    // 共享封面 / 播放键：本页把落点报给外层，飞行由脚手架画
    coverFlight: CoverFlightState? = null,
    playFlight: PlayButtonFlightState? = null,
    flightExtras: PlayerFlightExtras? = null,
    pageOrigin: () -> Offset = { Offset.Zero },
) {
    val preferencesManager: PreferencesManager = koinInject()
    val progressBarStyleValue by preferencesManager
        .getString(PreferencesManager.Keys.PROGRESS_BAR_STYLE, ProgressBarStyle.TimeDomainWaveform.value)
        .collectAsStateWithLifecycle(initialValue = ProgressBarStyle.TimeDomainWaveform.value)
    val progressBarStyle =
        remember(progressBarStyleValue) {
            ProgressBarStyle.fromString(progressBarStyleValue)
        }
    val songUseCases = koinInject<SongUseCases>()
    val artistUseCases = koinInject<ArtistUseCases>()
    val amplituda: Amplituda = koinInject<Amplituda>()
    val scope = rememberCoroutineScope()
    var openingArtist by remember { mutableStateOf(false) }

    val mediaItem = currentMediaItem()
    val title =
        mediaItem
            ?.mediaMetadata
            ?.title
            ?.toString()
            ?: stringResource(R.string.unknown_song)
    val artistName =
        mediaItem
            ?.mediaMetadata
            ?.artist
            ?.toString()
            ?.takeIf { it.isNotBlank() }
    val artist = artistName ?: stringResource(R.string.unknown_artist)

    // 音源格式 + 实际输出规格：播放器侧汇总（Tracks + AudioSink configure），这里只负责展示
    val audioFormat by playerViewModel.audioFormat.collectAsStateWithLifecycle()

    // 与手机页共用波形缓存；车机不再显示迷你歌词，波形进度条仍可用。
    var ampState by remember { mutableStateOf(listOf<Int>()) }
    val mediaId = mediaItem?.mediaId
    val latestMediaItem = rememberUpdatedState(currentMediaItem)
    LaunchedEffect(mediaId, progressBarStyle) {
        if (progressBarStyle != ProgressBarStyle.TimeDomainWaveform) {
            ampState = emptyList()
            return@LaunchedEffect
        }
        val id = mediaId ?: return@LaunchedEffect
        amplitudeCache[id]?.let {
            ampState = it
            return@LaunchedEffect
        }
        launch(Dispatchers.IO) {
            val data = loadAmplitudeData(latestMediaItem.value(), amplituda, songUseCases)
            if (amplitudeCache.size >= 3) {
                amplitudeCache.remove(amplitudeCache.keys.first())
            }
            amplitudeCache[id] = data
            ampState = data
        }
    }

    BoxWithConstraints(
        modifier = modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
    ) {
        // AutoSize 按宽度适配，横屏车机高度可能只有 ~400dp，此时整体收紧。
        val compact = maxHeight < 600.dp
        val coverSize =
            minOf(
                maxWidth - Spacing.Large * 2f,
                maxHeight * if (compact) 0.28f else 0.46f,
            ).coerceAtLeast(96.dp)
        val sliderHeight = if (compact) 48.dp else 72.dp
        val gap = if (compact) Spacing.ExtraSmall else Spacing.Small

        Column(
            // 底部留呼吸空隙，控件整体上移不贴屏幕下边缘。
            modifier = Modifier.fillMaxSize().padding(bottom = 66.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 歌曲信息置顶。
            SongInfo(
                title = title,
                artist = artist,
                largeText = !compact,
                titleFlight = flightExtras?.title,
                artistFlight = flightExtras?.artist,
                pageOrigin = pageOrigin,
                progressProvider = progressProvider,
                onArtistClick =
                    if (artistName != null && !openingArtist) {
                        { _ ->
                            val mediaStoreId = mediaItem.mediaId.toLongOrNull()
                            if (mediaStoreId != null) {
                                openingArtist = true
                                scope.launch {
                                    try {
                                        artistRouteFor(artistUseCases.getSongCredits(mediaStoreId))?.let(onArtistClick)
                                    } finally {
                                        openingArtist = false
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
            )

            // 封面垂直居中：上下等重弹性留白，歌曲信息贴顶、进度与控件贴底。
            Spacer(modifier = Modifier.weight(1f))

            Box(
                modifier =
                    Modifier
                        .size(coverSize)
                        .onGloballyPositioned { coords ->
                            val flight = coverFlight ?: return@onGloballyPositioned
                            // 相对页面根节点报点：过渡中整页会随卡片上移，屏幕坐标不成立。
                            // positionInRoot 而非 boundsInRoot：后者带裁剪，卡片按进度长高时
                            // 会把封面切掉一截，矩形逐帧变化 → 飞行的封面一直抖。
                            // 值不变时 Rect 相等，state 不会失效，不会引起逐帧重组。
                            flight.submitTo(
                                Rect(coords.positionInRoot() - pageOrigin(), coords.size.toSize()),
                                progressProvider(),
                            )
                        }.graphicsLayer {
                            if (coverFlight != null) {
                                // 飞行中封面由最上层图层画，这里只管落地那一帧（位置完全重合）
                                alpha = if (coverFlight.flying(progressProvider())) 0f else 1f
                            } else {
                                val heroReveal =
                                    calculateFadeAlpha(progressProvider(), HERO_REVEAL_THRESHOLD)
                                alpha = heroReveal
                                translationY = (1f - heroReveal) * 48f
                                scaleX = floatLerp(COLLAPSED_HERO_SCALE, 1f, heroReveal)
                                scaleY = floatLerp(COLLAPSED_HERO_SCALE, 1f, heroReveal)
                            }
                        }.clip(Shapes.LargeCornerBasedShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                AnimatedContent(
                    targetState = mediaItem,
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        materialSharedAxisYIn(true) togetherWith materialSharedAxisYOut(true)
                    },
                    contentKey = { it?.mediaId ?: "-1" },
                ) { item ->
                    AudioCover(
                        artwork = item?.mediaMetadata?.artwork(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // 专辑图正下方：音源格式 + 实际输出 PCM 规格。
            // 跟随封面的折叠动画（alpha / 上移），否则左栏队列展开时它会留在原地。
            CarAudioSpecLine(
                info = audioFormat,
                extras = mediaItem?.mediaMetadata?.extras,
                mimeType = mediaItem?.localConfiguration?.mimeType,
                compact = compact,
                modifier =
                    Modifier
                        .padding(top = if (compact) 6.dp else 10.dp)
                        .graphicsLayer {
                            // 共享封面飞行时，规格行等封面「落地」后再出现，否则会在
                            // 飞行中的封面上先浮出一行字
                            val revealFrom = if (coverFlight != null) 0.82f else HERO_REVEAL_THRESHOLD
                            val heroReveal = calculateFadeAlpha(progressProvider(), revealFrom)
                            alpha = heroReveal
                            translationY = (1f - heroReveal) * 48f
                        },
            )

            Spacer(modifier = Modifier.weight(1f))

            Spacer(modifier = Modifier.height(gap))

            SeekBarSection(
                seekPositionProvider = seekPositionProvider,
                realPositionProvider = realPositionProvider,
                duration = duration,
                amplitudes = ampState,
                progressBarStyle = progressBarStyle,
                playerViewModel = playerViewModel,
                isPlaying = isPlaying,
                isAppInForeground = isAppInForeground,
                animationsEnabled = animationsEnabled,
                isSeekingState = isSeekingState,
                onValueChange = onValueChange,
                onValueChangeFinished = onValueChangeFinished,
                progressProvider = progressProvider,
                sliderHeight = sliderHeight,
                tightTimeLabels = true,
            )

            // 进度条上移：拉开与播放控制的间距（上方封面区的 weight 自动吸收）
            Spacer(modifier = Modifier.height(gap + 50.dp))

            TransportControls(
                modifier = Modifier.fillMaxWidth(),
                hazeState = hazeState,
                isPlaying = isPlaying,
                onPlayPauseClick = onPlayPauseClick,
                onPreviousClick = onPreviousClick,
                onNextClick = onNextClick,
                compact = compact,
                playFlight = playFlight,
                previousFlight = flightExtras?.previous,
                nextFlight = flightExtras?.next,
                pageOrigin = pageOrigin,
                progressProvider = progressProvider,
            )

            // 底部四键单独下移：上方间距 +50、底部 padding -50 抵消，进度条与控制行不动
            Spacer(modifier = Modifier.height(gap + 50.dp))

            SecondaryActions(
                modifier = Modifier.fillMaxWidth(),
                playMode = playMode,
                isLike = isLike,
                sleepTimer = sleepTimer,
                onPlayModeClick = onPlayModeClick,
                onFavoriteClick = onFavoriteClick,
                onSleepTimerClick = onSleepTimerClick,
                onPlaylistClick = onPlaylistClick,
            )
        }
    }
}

// 界面子组件

/**
 * 车机播放页专辑图下方的规格条。
 *
 * 第一行是**音源**（FLAC · 24bit · 96 kHz · 立体声），第二行是**实际输出**
 * （输出 PCM · 32bit Float · 96 kHz · 立体声 · DSP）。分成两行是因为它们常常不同：
 * 源是高码率无损，经过 float 输出与原生音效后送进 AudioTrack 的规格并不一样，
 * 设备只支持 48 kHz 时混音层还会再重采样。
 *
 * 数据来源分工：
 * - 编码 / 采样率 / 声道 → ExoPlayer 的 Tracks（真实解析结果，远端流也准）
 * - 音源位深 → 压缩格式解码前拿不到，退回曲库扫描时写的 digit 标签
 * - 输出规格 → SpicaDspAudioSink 每次 configure 上报的实际 PCM 格式
 *
 * 全都拿不到时整条不渲染（切歌到新曲 prepare 完成之间会有这种瞬间）。
 */
@Composable
private fun CarAudioSpecLine(
    info: AudioFormatInfo,
    extras: Bundle?,
    mimeType: String?,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val stereoLabel = stringResource(R.string.stereo)
    val monoLabel = stringResource(R.string.mono)
    val outputPrefix = stringResource(R.string.audio_output_prefix)
    val context = LocalContext.current

    fun channelLabel(channels: Int): String =
        when (channels) {
            1 -> monoLabel
            2 -> stereoLabel
            else -> context.getString(R.string.channels_format, channels)
        }

    // 位深优先用曲库标签：FLAC 24bit 这种信息解码前 ExoPlayer 报不出来
    val sourceRate = info.sourceSampleRate.takeIf { it > 0 } ?: (extras?.getInt("sampleRate") ?: 0)
    val sourceDepth = (extras?.getInt("digit") ?: 0).takeIf { it > 0 } ?: info.sourceBitDepth
    val sourceChannels = info.sourceChannels.takeIf { it > 0 } ?: (extras?.getInt("channels") ?: 0)
    val codec = info.codec ?: codecLabelFromMime(mimeType)

    val sourceLine =
        listOfNotNull(
            codec,
            sourceDepth.takeIf { it > 0 }?.let { "${it}bit" },
            sourceRate.takeIf { it > 0 }?.let { formatSampleRate(it) },
            sourceChannels.takeIf { it > 0 }?.let { channelLabel(it) },
        ).joinToString(" · ")

    val outputLine =
        if (info.hasOutput) {
            listOfNotNull(
                "$outputPrefix PCM",
                when {
                    info.outputFloat -> "32bit Float"
                    info.outputBitDepth > 0 -> "${info.outputBitDepth}bit"
                    else -> null
                },
                info.outputSampleRate.takeIf { it > 0 }?.let { formatSampleRate(it) },
                info.outputChannels.takeIf { it > 0 }?.let { channelLabel(it) },
                if (info.dspActive) "DSP" else null,
            ).joinToString(" · ")
        } else {
            null
        }

    if (sourceLine.isEmpty() && outputLine.isNullOrEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        val style =
            if (compact) {
                MaterialTheme.typography.labelSmall
            } else {
                MaterialTheme.typography.bodySmall
            }
        val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f)
        if (sourceLine.isNotEmpty()) {
            Text(
                text = sourceLine,
                style = style,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        if (!outputLine.isNullOrEmpty()) {
            Text(
                text = outputLine,
                style = style,
                color = color.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 44100 → "44.1 kHz"，48000 → "48 kHz"，192000 → "192 kHz" */
private fun formatSampleRate(hz: Int): String {
    val khz = hz / 1000.0
    val text = if (khz % 1.0 == 0.0) khz.toInt().toString() else String.format(Locale.US, "%.1f", khz)
    return "$text kHz"
}

/** Tracks 还没上报时，用 MediaItem 带的 mimeType 先兜一个编码名 */
private fun codecLabelFromMime(mimeType: String?): String? {
    val mime = mimeType?.lowercase() ?: return null
    return when {
        mime.contains("flac") -> "FLAC"
        mime.contains("alac") -> "ALAC"
        mime.contains("mpeg") || mime.contains("mp3") -> "MP3"
        mime.contains("aac") || mime.contains("mp4") || mime.contains("m4a") -> "AAC"
        mime.contains("wav") -> "WAV"
        mime.contains("opus") -> "OPUS"
        mime.contains("vorbis") || mime.contains("ogg") -> "VORBIS"
        mime.contains("ape") -> "APE"
        mime.contains("dsd") -> "DSD"
        else -> null
    }
}

/**
 * 车机左栏的队列块（对照 Salt Player 的动效：随左栏底部展开/收回，不是覆盖层）。
 *
 * 占左栏下半（50%），无底色，直接浮在播放页的动态背景上：顶部一行下滑提示，往下是
 * 当前歌曲卡、「n / total · 播放列表 · 清除」头行，再是队列行；当前播放项画一条
 * 圆角高亮，行尾的减号直接把它移出队列。
 *
 * 展开时上方的封面与控件区（weight 弹性）被逐帧压缩 —— 内容同步上移让位；
 * 收起时回落，与参考视频一致。
 */
@Composable
private fun CarQueueBlock(
    playerViewModel: PlayerViewModel,
    onDismiss: () -> Unit,
    listState: LazyListState,
    onListBounds: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val playlist by playerViewModel.currentPlaylist.collectAsStateWithLifecycle()
    val currentIndex by playerViewModel.currentMediaItemIndex.collectAsStateWithLifecycle()
    val currentMediaItem by playerViewModel.currentMediaItem.collectAsStateWithLifecycle()
    val playMode by playerViewModel.playMode.collectAsStateWithLifecycle()
    val backStack = LocalBackStack.current

    val clearTitle = stringResource(R.string.clear_current_playlist_title)
    val clearMessage = stringResource(R.string.clear_current_playlist_message)
    val clearLabel = stringResource(R.string.clear_playlist)
    val cancelLabel = stringResource(R.string.cancel)
    val removeLabel = stringResource(R.string.remove_from_queue)
    val swipeHint = stringResource(R.string.car_queue_swipe_hint)
    val queueTitle = stringResource(R.string.queue_title)
    val modeText =
        when (playMode) {
            PlayMode.LOOP -> stringResource(R.string.play_mode_loop)
            PlayMode.LIST -> stringResource(R.string.play_mode_repeat_one)
            PlayMode.SHUFFLE -> stringResource(R.string.shuffle_play)
            else -> stringResource(R.string.play_mode_sequence)
        }

    // 打开（或翻页重新组合）时停在当前歌曲附近（上一首作上下文）；切歌时跟随。
    // listState 由外层提升：整页下滑手势要读 canScrollBackward 判断列表是否到顶。
    LaunchedEffect(currentIndex, playlist) {
        if (playlist.isNotEmpty()) {
            listState.scrollToItem((currentIndex - 1).coerceAtLeast(0))
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.Medium),
    ) {
        // 下滑收起：抓手与提示放在一起，位置照参考视频
        CarQueueGrabber(
            hint = swipeHint,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )

        // 当前歌曲卡
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.ExtraSmall, bottom = Spacing.Small),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(8.dp)),
            ) {
                AudioCover(
                    artwork = currentMediaItem?.mediaMetadata?.artwork(),
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Column(modifier = Modifier.padding(start = Spacing.Small).weight(1f)) {
                Text(
                    text =
                        currentMediaItem?.mediaMetadata?.title?.toString()
                            ?: stringResource(R.string.unknown_song),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = queueSubtitle(currentMediaItem),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 头行：位置计数 · 标题 · 清除
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text =
                    if (playlist.isEmpty()) {
                        "0 / 0"
                    } else {
                        "${(currentIndex + 1).coerceAtMost(playlist.size)} / ${playlist.size}"
                    },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
            Text(
                text = queueTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    backStack.add(
                        ConfirmationDialogRoute(
                            title = clearTitle,
                            message = clearMessage,
                            confirmLabel = clearLabel,
                            dismissLabel = cancelLabel,
                            destructive = true,
                            onConfirm = { dismiss ->
                                playerViewModel.pause()
                                playerViewModel.updatePlaylist(emptyList())
                                onDismiss()
                                dismiss()
                            },
                        ),
                    )
                },
            ) {
                Text(text = clearLabel, style = MaterialTheme.typography.labelLarge)
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))

        if (playlist.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        // 空列表也上报「无列表」，让整页下滑手势在空白区随时生效
                        .onGloballyPositioned { onListBounds(null) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.queue_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .weight(1f)
                        // 边界（根坐标）上报给外层：整页下滑手势用它判断按下点是否在列表上
                        .onGloballyPositioned { onListBounds(it.boundsInRoot()) },
                verticalArrangement = Arrangement.spacedBy(2.dp),
                contentPadding = PaddingValues(vertical = Spacing.Small),
                overscrollEffect = rememberIOSOverScrollEffect(Orientation.Vertical),
            ) {
                itemsIndexed(
                    items = playlist,
                    key = { index, item -> "${index}_${item.mediaId}" },
                    contentType = { _, _ -> "car_queue_row" },
                ) { index, item ->
                    val isCurrent = index == currentIndex
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(
                                    if (isCurrent) {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
                                    } else {
                                        Color.Transparent
                                    },
                                ).clickable { playerViewModel.playQueueIndex(index) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text =
                                    item.mediaMetadata.title?.toString()
                                        ?: stringResource(R.string.unknown_song),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = queueSubtitle(item),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { playerViewModel.removeFromPlaylist(listOf(index)) }) {
                            Icon(
                                imageVector = Icons.Rounded.Remove,
                                contentDescription = removeLabel,
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                            )
                        }
                    }
                }
            }
        }

        // 底部一条当前模式，对照视频里左下角的模式胶囊；不可点，切换仍在播放页
        Text(
            text = modeText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            modifier =
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = Spacing.ExtraSmall),
        )
    }
}

/** 「歌手 - 专辑」；缺专辑时只留歌手，都缺时留空。 */
private fun queueSubtitle(item: MediaItem?): String {
    val artist =
        item
            ?.mediaMetadata
            ?.artist
            ?.toString()
            .orEmpty()
    val album =
        item
            ?.mediaMetadata
            ?.albumTitle
            ?.toString()
            .orEmpty()
    return when {
        artist.isNotEmpty() && album.isNotEmpty() -> "$artist - $album"
        else -> artist
    }
}

/**
 * 队列面板顶部的小把手 + 下滑提示（纯视觉）。
 *
 * 下滑收回已由列表页整页跟手手势接管：在把手这条上按下拖动同样跟手翻回，
 * 不再需要这里单独判 40dp 阈值。
 */
@Composable
private fun CarQueueGrabber(
    hint: String,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier,
    ) {
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
        )
        Box(
            modifier =
                Modifier
                    .padding(bottom = 6.dp)
                    .size(width = 40.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)),
        )
    }
}

/**
 * 车机左栏「上滑翻页」的跟手手势：手指实时带动 [progress]（0 = 第一页，1 = 列表页），
 * 松手按位移与速度吸附到某一页（由 [onSettle] 写回开关状态，吸附动画从当前值继续）。
 *
 * 两个关键点（「拖了没反应」的根源都在这）：
 * 1. 认领看**累计位移**过 slop，不是单帧位移 —— 慢拖时每帧只有几个像素，
 *    按单帧判定永远凑不够，整段拖动就会毫无反应。
 * 2. 在 Initial pass 观察（先于子控件处理）：认领前一个事件都不消费，按钮/进度条
 *    照常工作；一旦认领就开始消费，子控件的点击/拖动自动取消。此前在 Main pass
 *    观察，子控件（进度条、按钮区）一旦消费事件就直接放弃，盖住了大半个左栏。
 *
 * 判明是向下（交给外层下拉收起）或横向（进度条横拖）意图就立刻退出、一个事件
 * 都不消费，原手势照常工作。
 */
@Composable
private fun rememberCarQueueDragProgress(
    progress: Animatable<Float, AnimationVector1D>,
    paneHeightPx: Float,
    onSettle: (Boolean) -> Unit,
): Modifier {
    val density = LocalDensity.current
    val slopPx = with(density) { CAR_QUEUE_SWIPE_SLOP_DP.dp.toPx() }
    val latestSettle = rememberUpdatedState(onSettle)
    val latestHeight = rememberUpdatedState(paneHeightPx)
    // 手势循环（AwaitPointerEventScope）是受限挂起作用域，snapTo 要派发到这个协程
    val gestureScope = rememberCoroutineScope()
    return Modifier.pointerInput(progress, slopPx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var lastY = down.position.y
            var lastTime = down.uptimeMillis
            var velocity = 0f
            var netDy = 0f
            var netDx = 0f
            var claimed = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val dy = change.position.y - lastY
                val dt = (change.uptimeMillis - lastTime).coerceAtLeast(1)
                // 速度向上为正（px/s），指数平滑避免单帧抖动
                velocity = velocity * 0.7f + (-dy / dt * 1000f) * 0.3f
                lastY = change.position.y
                lastTime = change.uptimeMillis
                if (!claimed) {
                    netDy += dy
                    netDx += change.position.x - change.previousPosition.x
                    // 横向意图（进度条横拖等）：整段让路
                    if (abs(netDx) > slopPx && abs(netDx) > abs(netDy)) break
                    // 往下动：不认领，让给外层的下拉收起
                    if (netDy > slopPx) break
                    // 累计上滑过 slop 就认领 —— 慢拖也能翻页
                    claimed = netDy < -slopPx
                }
                if (claimed) {
                    val height = latestHeight.value.takeIf { it > 0f } ?: size.height.toFloat()
                    // AwaitPointerEventScope 是受限挂起作用域，snapTo 需要派发到外层协程；
                    // Animatable 内部有互斥，逐帧排队执行，顺序与手势一致。
                    gestureScope.launch { progress.snapTo((progress.value - dy / height).coerceIn(0f, 1f)) }
                    change.consume()
                }
            }
            if (claimed) {
                // 过半、或者拖出一点还带着向上速度，都算翻到列表页
                val open =
                    progress.value > CAR_QUEUE_SETTLE_RATIO ||
                        (progress.value > 0.02f && velocity > CAR_QUEUE_SETTLE_VELOCITY)
                latestSettle.value(open)
            }
        }
    }
}

/**
 * 车机列表页「整页下滑收回」的跟手手势（与第一页上滑翻页同一套模型，方向相反）。
 *
 * 在 Initial pass 观察：认领前不消费任何事件，列表滚动/按钮照常；认领后消费，
 * 子控件自动让路。[claimDown] 由调用方按按下位置判定这次下滑能不能收：
 * 不在列表上随时可收，在列表上则等列表滚到顶（nestedScroll 兜底接管同一段拖动）。
 * 判明向上或横向意图就立刻退出、一个事件都不消费。
 */
@Composable
private fun rememberQueueCollapseDrag(
    progress: Animatable<Float, AnimationVector1D>,
    paneHeightPx: Float,
    claimDown: (Offset) -> Boolean,
    onSettle: (Boolean) -> Unit,
): Modifier {
    val density = LocalDensity.current
    val slopPx = with(density) { CAR_QUEUE_SWIPE_SLOP_DP.dp.toPx() }
    val latestClaim = rememberUpdatedState(claimDown)
    val latestSettle = rememberUpdatedState(onSettle)
    val latestHeight = rememberUpdatedState(paneHeightPx)
    val gestureScope = rememberCoroutineScope()
    return Modifier.pointerInput(progress, slopPx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var lastY = down.position.y
            var lastTime = down.uptimeMillis
            var velocity = 0f
            var netDy = 0f
            var netDx = 0f
            var claimed = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val dy = change.position.y - lastY
                val dt = (change.uptimeMillis - lastTime).coerceAtLeast(1)
                // 速度向上为正（px/s），与第一页手势同一套约定
                velocity = velocity * 0.7f + (-dy / dt * 1000f) * 0.3f
                lastY = change.position.y
                lastTime = change.uptimeMillis
                if (!claimed) {
                    netDy += dy
                    netDx += change.position.x - change.previousPosition.x
                    // 横向意图（列表行内点击附近的小幅斜移等）：整段让路
                    if (abs(netDx) > slopPx && abs(netDx) > abs(netDy)) break
                    // 向上：不是收回手势，直接退出，让列表照常滚
                    if (netDy < -slopPx) break
                    // 累计下滑过 slop 才询问能否收回
                    if (netDy > slopPx && latestClaim.value(down.position)) {
                        claimed = true
                    }
                }
                if (claimed) {
                    val height = latestHeight.value.takeIf { it > 0f } ?: size.height.toFloat()
                    // 下滑（dy > 0）→ progress 减小，两页往回翻
                    gestureScope.launch { progress.snapTo((progress.value - dy / height).coerceIn(0f, 1f)) }
                    change.consume()
                }
            }
            if (claimed) {
                // 拉回过四成、或带着明显下滑速度，就算翻回第一页
                val close =
                    progress.value < 1f - CAR_QUEUE_SETTLE_RATIO ||
                        (progress.value < 0.98f && velocity < -CAR_QUEUE_SETTLE_VELOCITY)
                latestSettle.value(!close)
            }
        }
    }
}

/** 独立进度条，局部读取播放位置。 */
@Composable
private fun SeekBarSection(
    seekPositionProvider: () -> Float,
    realPositionProvider: () -> Float,
    duration: Long,
    amplitudes: List<Int>,
    progressBarStyle: ProgressBarStyle,
    playerViewModel: PlayerViewModel,
    isPlaying: Boolean,
    isAppInForeground: Boolean,
    animationsEnabled: Boolean,
    isSeekingState: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    progressProvider: () -> Float,
    sliderHeight: Dp = 80.dp,
    /** 车机分栏布局下时间标签贴住进度条下沿。 */
    tightTimeLabels: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val seekPosition = seekPositionProvider()
    val realPosition = realPositionProvider()
    // 频谱图按曲目沉积：切歌必须清空，别把上一首的形状留在新歌的轨道上
    val mediaItemForSeekBar by playerViewModel.currentMediaItem.collectAsStateWithLifecycle()
    val currentMediaKey = mediaItemForSeekBar?.mediaId
    // FFT 订阅在 AudioDynamicWaveSlider 内部完成，这里不读取频谱状态
    val useDynamicWaveform =
        progressBarStyle == ProgressBarStyle.DynamicWaveform &&
            isAppInForeground &&
            animationsEnabled
    Column(
        modifier =
            modifier.graphicsLayer {
                val seekbarReveal =
                    calculateFadeAlpha(progressProvider(), SEEKBAR_REVEAL_THRESHOLD)
                alpha = seekbarReveal
                translationY = (1f - seekbarReveal) * 24f
            },
    ) {
        val sliderProgress = if (duration > 0) (seekPosition / duration).coerceIn(0f, 1f) else 0f
        when (progressBarStyle) {
            ProgressBarStyle.DynamicWaveform -> {
                AudioDynamicWaveSlider(
                    progress = sliderProgress,
                    fftAmplitudes = EmptyFftDrawData,
                    // 频谱数据由 Slider 内部收集并写入绘制层：
                    // 之前在这里 collectAsState 会让整段进度条（含时间标签）按 60fps 重组
                    fftFlow = if (useDynamicWaveform) playerViewModel.fftDrawData else null,
                    onProgressChange = {
                        onValueChange.invoke(it)
                    },
                    onProgressChangeFinished = {
                        onValueChangeFinished.invoke()
                    },
                    waveformBrush = SolidColor(MaterialTheme.colorScheme.surfaceContainerHighest),
                    progressBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(sliderHeight),
                )
            }

            ProgressBarStyle.TimeDomainWaveform -> {
                AudioWaveSlider(
                    progress = sliderProgress,
                    amplitudes = amplitudes,
                    onProgressChange = {
                        onValueChange.invoke(it)
                    },
                    onProgressChangeFinished = {
                        onValueChangeFinished.invoke()
                    },
                    waveformBrush = SolidColor(MaterialTheme.colorScheme.surfaceContainerHighest),
                    progressBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(sliderHeight),
                )
            }

            ProgressBarStyle.GlowParticles -> {
                GlowParticleSeekBar(
                    progress = sliderProgress,
                    onProgressChange = onValueChange,
                    onProgressChangeFinished = onValueChangeFinished,
                    animationsEnabled = isPlaying && isAppInForeground && animationsEnabled && !LocalReducedMotion.current,
                    modifier = Modifier.fillMaxWidth().height(sliderHeight),
                )
            }

            ProgressBarStyle.Electrocardiogram -> {
                ElectrocardiogramSlider(
                    progress = sliderProgress,
                    onProgressChange = onValueChange,
                    onProgressChangeFinished = onValueChangeFinished,
                    waveformBrush = SolidColor(MaterialTheme.colorScheme.surfaceContainerHighest),
                    progressBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(sliderHeight),
                )
            }

            ProgressBarStyle.Spectrogram -> {
                // 频谱只在真正出声时沉积：暂停 / 后台就断开订阅，静止时零重绘
                SpectrogramSlider(
                    progress = sliderProgress,
                    trackKey = currentMediaKey,
                    fftFlow = if (isPlaying && isAppInForeground) playerViewModel.fftDrawData else null,
                    idleColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    playedColor = MaterialTheme.colorScheme.onSurface,
                    onProgressChange = onValueChange,
                    onProgressChangeFinished = onValueChangeFinished,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(sliderHeight),
                )
            }
        }
        if (!tightTimeLabels) {
            Spacer(modifier = Modifier.height(Spacing.Small))
        }
        // 时间使用等宽数字，避免跳动。
        val timeLabelPadding = if (tightTimeLabels) 2.dp else 4.dp
        val timeStyle =
            MaterialTheme.typography.labelMedium.copy(
                fontFeatureSettings = "tnum",
            )
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                Text(
                    text = formatTime(realPosition.toLong()),
                    style = timeStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = timeLabelPadding),
                )
                // 滑动到的地方
                AnimatedVisibility(
                    visible = isSeekingState,
                ) {
                    Text(
                        modifier =
                            Modifier
                                .background(
                                    MaterialTheme.colorScheme.inversePrimary,
                                    shape = Shapes.SmallCornerBasedShape,
                                ).padding(vertical = 4.dp, horizontal = 8.dp),
                        text = formatTime(seekPosition.toLong()),
                        style = timeStyle,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Text(
                text = formatTime(duration),
                style = timeStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(vertical = timeLabelPadding),
            )
        }
    }
}

// 播放器控制组件

/** 歌曲信息 */
@Composable
private fun SongInfo(
    title: String,
    artist: String,
    onArtistClick: ((String) -> Unit)?,
    /** 车机竖屏分栏下放大一档，便于远距离辨认。 */
    largeText: Boolean = false,
    modifier: Modifier = Modifier,
    // 与 mini 条共享歌名 / 歌手：本页只报落地坐标，飞行由外层脚手架画
    titleFlight: FlightRectState? = null,
    artistFlight: FlightRectState? = null,
    pageOrigin: () -> Offset = { Offset.Zero },
    progressProvider: () -> Float = { 1f },
) {
    fun flight(state: FlightRectState?): Modifier =
        Modifier
            .onGloballyPositioned { coords ->
                if (state != null) {
                    state.submitTo(
                        Rect(coords.positionInRoot() - pageOrigin(), coords.size.toSize()),
                        progressProvider(),
                    )
                }
            }.graphicsLayer {
                if (state != null) {
                    alpha = if (state.flying(progressProvider())) 0f else 1f
                }
            }
    val titleStyle =
        if (largeText) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge
    val artistStyle =
        if (largeText) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedContent(
            title,
            transitionSpec = {
                materialSharedAxisYIn(true) togetherWith materialSharedAxisYOut(true)
            },
            contentKey = { it },
        ) { title ->
            Text(
                modifier = Modifier.fillMaxWidth().then(flight(titleFlight)).basicMarquee(),
                text = title,
                style = titleStyle,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(Spacing.ExtraSmall))
        AnimatedContent(
            artist,
            contentKey = { it },
            transitionSpec = {
                materialSharedAxisYIn(true) togetherWith materialSharedAxisYOut(true)
            },
        ) { artist ->
            Text(
                text = artist,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(flight(artistFlight))
                        .clickHighlight(
                            enabled = onArtistClick != null,
                            onClickLabel = stringResource(R.string.view_artist),
                            role = Role.Button,
                            onClick = { onArtistClick?.invoke(artist) },
                        ),
                style = artistStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 播放按钮动画 */
private fun controlIconTransform() = Nav3Transitions.rocket()

/** 主播放控制：上一曲、播放/暂停、下一曲。 */
@Composable
internal fun TransportControls(
    modifier: Modifier,
    hazeState: HazeState,
    isPlaying: Boolean,
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    /** 横屏车机矮窗口：按钮整体缩小一档，给封面腾出高度。 */
    compact: Boolean = false,
    /** 播放键一镜到底：本页只报落点，飞行由外层脚手架画。 */
    playFlight: PlayButtonFlightState? = null,
    /** 上一曲 / 下一曲一镜到底：同上，只报落点。 */
    previousFlight: FlightRectState? = null,
    nextFlight: FlightRectState? = null,
    pageOrigin: () -> Offset = { Offset.Zero },
    progressProvider: () -> Float = { 1f },
) {
    val sideButtonSize = if (compact) 44.dp else 52.dp
    val playButtonSize = if (compact) 64.dp else 80.dp
    val sideIconSize = if (compact) 26.dp else 32.dp
    val playIconSize = if (compact) 36.dp else 44.dp
    // 与下方 SecondaryActions（4 个 48dp 默认 IconButton + 3 个 20dp 间隔）同宽，
    // 撑开上一曲/下一曲间距后两行左右边缘上下对齐。
    val secondarySpan = 48.dp * 4 + 20.dp * 3
    val transportSpan = sideButtonSize * 2 + playButtonSize
    val sideGap = ((secondarySpan - transportSpan) / 2).coerceAtLeast(Spacing.Small)

    fun flight(state: FlightRectState?): Modifier =
        Modifier
            .onGloballyPositioned { coords ->
                if (state != null) {
                    state.submitTo(
                        Rect(coords.positionInRoot() - pageOrigin(), coords.size.toSize()),
                        progressProvider(),
                    )
                }
            }.graphicsLayer {
                if (state != null) {
                    alpha = if (state.flying(progressProvider())) 0f else 1f
                }
            }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(sideGap),
        ) {
            IconButton(
                onClick = onPreviousClick,
                modifier = Modifier.size(sideButtonSize).then(flight(previousFlight)),
                colors =
                    IconButtonDefaults.iconButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.previous_track),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(sideIconSize),
                )
            }
            val playInteraction = remember { MutableInteractionSource() }
            val playPressed by playInteraction.collectIsPressedAsState()
            val playScale by animateFloatAsState(
                targetValue = if (playPressed) 0.92f else 1f,
                animationSpec =
                    spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = 1100f,
                    ),
                label = "playPressScale",
            )
            IconButton(
                onClick = onPlayPauseClick,
                interactionSource = playInteraction,
                modifier =
                    Modifier
                        .size(playButtonSize)
                        .onGloballyPositioned { coords ->
                            val flight = playFlight ?: return@onGloballyPositioned
                            // 同封面：positionInRoot 不受卡片裁剪影响，再减掉页面原点
                            flight.submitTo(
                                Rect(coords.positionInRoot() - pageOrigin(), coords.size.toSize()),
                                progressProvider(),
                            )
                        }.graphicsLayer {
                            // 飞行中按钮由最上层图层画，这里只管落地那一帧
                            if (playFlight != null) {
                                alpha = if (playFlight.flying(progressProvider())) 0f else 1f
                            }
                        },
            ) {
                Box(
                    modifier =
                        Modifier.graphicsLayer {
                            scaleX = playScale
                            scaleY = playScale
                        },
                ) {
                    AnimatedContent(
                        targetState = isPlaying,
                        transitionSpec = { controlIconTransform() },
                        label = "playPauseIcon",
                    ) { playing ->
                        Icon(
                            imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription =
                                if (playing) {
                                    stringResource(R.string.pause)
                                } else {
                                    stringResource(R.string.play)
                                },
                            // 圆形底色已去掉，图标统一用 onSurface，与两侧按钮一致
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(playIconSize),
                        )
                    }
                }
            }

            IconButton(
                onClick = onNextClick,
                modifier = Modifier.size(sideButtonSize).then(flight(nextFlight)),
                colors =
                    IconButtonDefaults.iconButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.next_track),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(sideIconSize),
                )
            }
        }
    }
}

/** 播放辅助操作：收藏、睡眠定时、播放模式和播放队列。 */
@Composable
private fun SecondaryActions(
    modifier: Modifier,
    playMode: PlayMode,
    isLike: Boolean,
    sleepTimer: SleepTimerState?,
    onPlayModeClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    onSleepTimerClick: () -> Unit,
    onPlaylistClick: () -> Unit,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            shape = Shapes.SmallCornerBasedShape,
            onClick = onFavoriteClick,
            colors =
                IconButtonDefaults.iconButtonColors(
                    containerColor = Color.Transparent,
                    contentColor =
                        if (isLike) {
                            Color(0xffcf1322)
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                ),
        ) {
            AnimatedContent(
                targetState = isLike,
                transitionSpec = { controlIconTransform() },
                label = "favoriteIcon",
            ) { liked ->
                Icon(
                    imageVector = if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = stringResource(R.string.favorite),
                    tint = LocalContentColor.current,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        IconButton(
            shape = Shapes.SmallCornerBasedShape,
            onClick = onSleepTimerClick,
            colors =
                IconButtonDefaults.iconButtonColors(
                    containerColor = Color.Transparent,
                    contentColor =
                        if (sleepTimer != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                ),
        ) {
            Icon(
                imageVector = Icons.Default.Schedule,
                contentDescription = stringResource(R.string.settings_sleep_timer),
                tint = LocalContentColor.current,
            )
        }
        IconButton(
            shape = Shapes.SmallCornerBasedShape,
            onClick = onPlayModeClick,
            colors =
                IconButtonDefaults.iconButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
        ) {
            AnimatedContent(
                targetState = playMode,
                transitionSpec = { controlIconTransform() },
                label = "playModeIcon",
            ) { mode ->
                Icon(
                    imageVector =
                        when (mode) {
                            PlayMode.LOOP -> Icons.Rounded.Repeat
                            PlayMode.LIST -> Icons.Rounded.RepeatOne
                            PlayMode.SHUFFLE -> Icons.Rounded.Shuffle
                            // 顺序播放：一首接一首，播到末尾停下（箭头表示单向往下）
                            PlayMode.SEQUENCE -> Icons.AutoMirrored.Rounded.ArrowRight
                        },
                    contentDescription = stringResource(R.string.play_mode),
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        IconButton(
            shape = Shapes.SmallCornerBasedShape,
            onClick = onPlaylistClick,
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    containerColor = Color.Transparent,
                ),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Default.PlaylistPlay,
                contentDescription = stringResource(R.string.queue),
                tint = LocalContentColor.current,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

// 工具函数

/**
 * 格式化时间 (毫秒 -> mm:ss)
 */
fun formatTime(millis: Long): String {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(millis)
    val seconds = TimeUnit.MILLISECONDS.toSeconds(millis) % 60
    return String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
}

/**
 * 计算淡入透明度
 * @param progress 当前进度 (0-1)
 * @param threshold 开始淡入的阈值
 * @return 透明度值 (0-1)
 */
private fun calculateFadeAlpha(
    progress: Float,
    threshold: Float,
): Float =
    if (progress < threshold) {
        0f
    } else {
        ((progress - threshold) / (1f - threshold)).coerceIn(0f, 1f)
    }

/**
 * 加载音频波形数据
 */
private suspend fun loadAmplitudeData(
    mediaItem: MediaItem?,
    amplituda: Amplituda,
    songUseCases: SongUseCases,
): List<Int> =
    withContext(Dispatchers.IO) {
        val config = mediaItem?.localConfiguration ?: return@withContext emptyList()

        // ALAC 和 MP4 格式不支持波形提取
        if (config.mimeType == MimeTypes.AUDIO_ALAC || config.mimeType == MimeTypes.AUDIO_MP4) {
            return@withContext emptyList()
        }

        val cache = mediaItem.mediaMetadata.extras?.getString("waveformData")

        if (!TextUtils.isEmpty(cache)) {
            val cachedList = cache!!.split(",").mapNotNull { it.toIntOrNull() }
            if (cachedList.isNotEmpty()) {
                Timber.tag("ExpandedPlayerScreen").d("使用缓存的波形数据，长度: ${cachedList.size}")
                return@withContext cachedList
            }
        }
        Timber.tag("ExpandedPlayerScreen").d("没有缓存的波形数据，开始提取...")
        return@withContext try {
            val uri = config.uri
            App.getInstance().contentResolver.openInputStream(uri)?.use { inputStream ->
                val tempFile =
                    File.createTempFile("amplitude_cache", null, App.getInstance().cacheDir)

                try {
                    tempFile.outputStream().use { outputStream ->
                        FileUtils.copy(inputStream, outputStream)
                    }

                    var result = emptyList<Int>()
                    Timber.tag("ExpandedPlayerScreen").d("处理缓存文件: ${tempFile.absolutePath}")
                    amplituda.processAudio(tempFile).get(
                        {
                            result = it.amplitudesAsList()
                        },
                        { result = emptyList() },
                    )
                    songUseCases.updateSongWaveform(
                        mediaId = mediaItem.mediaId.toLongOrNull() ?: 0L,
                        waveformData = result.joinToString(","),
                    )
                    mediaItem.mediaMetadata.extras?.putString(
                        "waveformData",
                        result.joinToString(","),
                    )
                    result
                } finally {
                    tempFile.delete()
                }
            } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }
