package me.spica27.spicamusic.ui.home.player_bar

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.SubcomposeSlotReusePolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.spica27.spicamusic.R
import me.spica27.spicamusic.common.entity.BottomBarLayout
import me.spica27.spicamusic.ui.theme.EaseOutEmphasized
import me.spica27.spicamusic.ui.theme.LocalReducedMotion
import kotlin.math.roundToInt

private const val MiniPlayerFadeEnd = 0.3f
private const val NavigationFadeEnd = 0.5f

/** 底栏最大宽度：手机屏宽以内不受影响，宽屏（车机/平板）居中收短。 */
private val NavigationBarMaxWidth = 440.dp

/**
 * mini 播放条最大宽度：只在大平板/横屏兜底收短。
 *
 * 车机竖屏设计宽 720dp，这里不再像以前那样卡 600dp（两侧各留 60dp）——留白和
 * 展开时那张揭示卡片对不上（卡片用的是 [BottomBarAppearance.horizontalMargin]），
 * 展开动画一开始就会「跳框」。现在条宽与卡片一致，封面飞行也用得上真实位置。
 */
private val MiniPlayerMaxWidth = 880.dp

private enum class PlayerLayoutSlot { MiniPlayer, Navigation, Page, Player, Flight }

/** 尺寸不纳入状态观察，拖拽仅更新布局和绘制。 */
private class PlayerLayoutMeasurements {
    var height = 0
    var miniPlayerHeight = 0
    var navigationHeight = 0

    /** 迷你播放条从底部到顶部的行程；导航栏已固定在顶部，不参与行程。 */
    val travel: Float get() = (height - miniPlayerHeight).coerceAtLeast(0).toFloat()
}

/** 将全屏播放器裁剪为随进度扩展的卡片。 */
private class PlayerRevealShape(
    private val height: Float,
    private val radius: Float,
    private val bottomRadius: Float,
    private val leftInset: Float,
    private val rightInset: Float,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline =
        Outline.Rounded(
            RoundRect(
                left = leftInset,
                top = 0f,
                right = size.width - rightInset,
                bottom = height.coerceIn(0f, size.height),
                topLeftCornerRadius = CornerRadius(radius),
                topRightCornerRadius = CornerRadius(radius),
                bottomLeftCornerRadius = CornerRadius(bottomRadius),
                bottomRightCornerRadius = CornerRadius(bottomRadius),
            ),
        )
}

/** 复用迷你播放条，随展开进度移动并渐隐。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomePlayerScaffold(
    playerAvailable: Boolean,
    sheetState: PlayerSheetState,
    navigationBar: @Composable () -> Unit,
    miniPlayer: @Composable (dragModifier: Modifier) -> Unit,
    /**
     * [hidden] 只在前台预热、尚未真正展开时返回 true，播放页据此关掉动态背景等重负载；
     * [sheetVisible] 供播放页判断自己是否真的覆盖了屏幕（在二级页之上展开时也一样）。
     * 两者都是稳定 lambda，避免 HomeScene 因读取可见性而重组、进而重建播放页组合。
     */
    fullScreenPlayer: @Composable (
        progress: () -> Float,
        dragModifier: Modifier,
        hidden: () -> Boolean,
        sheetVisible: () -> Boolean,
    ) -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    onMiniPlayerDragStart: () -> Unit = {},
    layout: BottomBarLayout = BottomBarLayout.Traditional,
    // 一镜到底的飞行图层：调用方自己往里画（封面、播放键……），叠在最上层。
    // travel 是 mini 条从底部到顶部的行程：两端真身都随 top = travel*(1-progress) 平移，
    // 飞行层据此把「当前帧的真身位置」算出来，才能和背景同步。
    flyer: @Composable (travelProvider: () -> Float) -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val keyboardVisible = WindowInsets.isImeVisible
    val colors = MaterialTheme.colorScheme
    val appearance = BottomBarAppearance.forLayout(layout)
    val collapsedPlayerColor = appearance.miniPlayerContainerColor(colors)
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val safeInsets = WindowInsets.safeDrawing
    val horizontalMargin = with(density) { appearance.horizontalMargin.toPx() }
    val leftInset = if (appearance.isFloating) horizontalMargin + safeInsets.getLeft(density, layoutDirection) else 0f
    val rightInset = if (appearance.isFloating) horizontalMargin + safeInsets.getRight(density, layoutDirection) else 0f
    val miniPlayerGap = with(density) { appearance.gap.toPx() }
    // 导航栏固定在状态栏下方，顶部留白由布局阶段给页面内容。
    val navigationTopInset = safeInsets.getTop(density)
    // 系统导航栏（车机底部操作栏/手势条）高度：mini 播放条贴底，必须避开。
    val miniBottomInset =
        with(density) {
            WindowInsets.navigationBars.getBottom(density).toDp()
        }
    val measurements = remember { PlayerLayoutMeasurements() }
    val layoutState = remember { SubcomposeLayoutState(SubcomposeSlotReusePolicy(1)) }
    val progress = remember(sheetState) { { sheetState.progress } }
    val sheetVisible = sheetState.isVisible
    val dragState = rememberDraggableState { sheetState.dragBy(it, measurements.travel) }
    val distanceThreshold = with(density) { 56.dp.toPx() }
    val velocityThreshold = with(density) { 700.dp.toPx() }
    // 拖拽修饰符必须稳定：它在各 slot 的 remember key 里，展开瞬间重建会让播放页整棵树
    // 重新 subcompose，正是点击后「卡一下」的来源之一。
    val dragModifier =
        remember(
            dragState,
            sheetState,
            measurements,
            active,
            playerAvailable,
            reducedMotion,
            distanceThreshold,
            velocityThreshold,
            onMiniPlayerDragStart,
        ) {
            Modifier.draggable(
                state = dragState,
                orientation = Orientation.Vertical,
                enabled = (active || sheetState.isVisible) && playerAvailable,
                onDragStarted = {
                    if (!sheetState.isVisible) onMiniPlayerDragStart()
                    sheetState.beginDrag()
                },
                onDragStopped = { velocity ->
                    sheetState.settle(velocity, measurements.travel, distanceThreshold, velocityThreshold, reducedMotion)
                },
            )
        }
    // 主页面空闲时预热播放页：第一次点击展开不再承担整棵播放页的组合 / 测量开销。
    // 预热期间不摆放到屏幕上，只在 SubcomposeLayout 里把节点组合出来。
    var prewarmReady by remember { mutableStateOf(false) }
    DisposableEffect(playerAvailable, active) {
        if (!playerAvailable || !active) {
            prewarmReady = false
            onDispose {}
        } else {
            // 等主线程真正空闲再预热，避免把卡顿从「点击展开」挪到「刚进首页」。
            val queue = Looper.getMainLooper().queue
            val handler = Handler(Looper.getMainLooper())
            val idle =
                android.os.MessageQueue.IdleHandler {
                    handler.removeCallbacksAndMessages(null)
                    prewarmReady = true
                    false
                }
            queue.addIdleHandler(idle)
            // 长时间没有空闲（例如一直在滑动）也要保证预热最终发生。
            handler.postDelayed({
                queue.removeIdleHandler(idle)
                prewarmReady = true
            }, 3000L)
            onDispose {
                handler.removeCallbacksAndMessages(null)
                queue.removeIdleHandler(idle)
            }
        }
    }
    val hiddenForPrewarm =
        remember(sheetState, prewarmReady) {
            { prewarmReady && !sheetState.isVisible }
        }
    val sheetVisibleProvider = remember(sheetState) { { sheetState.isVisible } }
    val enter =
        if (reducedMotion) {
            fadeIn(snap())
        } else {
            fadeIn(tween(180, easing = EaseOutEmphasized)) +
                expandVertically(tween(220, easing = EaseOutEmphasized), expandFrom = Alignment.Bottom)
        }
    val exit =
        if (reducedMotion) {
            fadeOut(snap())
        } else {
            fadeOut(tween(140, easing = EaseOutEmphasized)) +
                shrinkVertically(tween(180, easing = EaseOutEmphasized), shrinkTowards = Alignment.Bottom)
        }
    // 顶部导航栏从上沿展开收起。
    val navEnter =
        if (reducedMotion) {
            fadeIn(snap())
        } else {
            fadeIn(tween(180, easing = EaseOutEmphasized)) +
                expandVertically(tween(220, easing = EaseOutEmphasized), expandFrom = Alignment.Top)
        }
    val navExit =
        if (reducedMotion) {
            fadeOut(snap())
        } else {
            fadeOut(tween(140, easing = EaseOutEmphasized)) +
                shrinkVertically(tween(180, easing = EaseOutEmphasized), shrinkTowards = Alignment.Top)
        }
    val hiddenSemantics = if (sheetVisible) Modifier.clearAndSetSemantics {} else Modifier

    LaunchedEffect(playerAvailable, reducedMotion) {
        if (!playerAvailable) sheetState.animateTo(false, reducedMotion)
    }
    // 播放器后注册，优先处理队列和歌词的返回操作。
    BackHandler(enabled = sheetVisible) { sheetState.animateTo(false, reducedMotion) }

    // 复用槽位内容，展开进度仅在布局和绘制阶段读取。
    val miniSlot: @Composable () -> Unit =
        remember(playerAvailable, keyboardVisible, miniPlayer, dragModifier, appearance, enter, exit, hiddenSemantics, miniBottomInset) {
            {
                Box(
                    hiddenSemantics.graphicsLayer {
                        alpha = (1f - progress() / MiniPlayerFadeEnd).coerceIn(0f, 1f)
                    },
                ) {
                    AnimatedVisibility(visible = playerAvailable && !keyboardVisible, enter = enter, exit = exit) {
                        Box(
                            Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Box(
                                Modifier
                                    .widthIn(max = MiniPlayerMaxWidth)
                                    .then(
                                        if (appearance.isFloating) {
                                            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                                        } else {
                                            Modifier
                                        },
                                    ).padding(
                                        start = appearance.horizontalMargin,
                                        end = appearance.horizontalMargin,
                                        bottom = appearance.gap + miniBottomInset,
                                    ),
                            ) { miniPlayer(dragModifier) }
                        }
                    }
                }
            }
        }
    val navigationSlot: @Composable () -> Unit =
        remember(keyboardVisible, navigationBar, appearance, navEnter, navExit, hiddenSemantics) {
            {
                Box(
                    hiddenSemantics.graphicsLayer {
                        val fraction = progress()
                        alpha = (1f - fraction / NavigationFadeEnd).coerceIn(0f, 1f)
                        // 顶部导航随播放器展开向上滑出。
                        translationY = -size.height * fraction
                    },
                ) {
                    AnimatedVisibility(visible = !keyboardVisible, enter = navEnter, exit = navExit) {
                        Box(
                            Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            // 无底色、无卡片、无水平留白：导航标题贴屏幕最左侧。
                            Box(
                                Modifier.widthIn(max = NavigationBarMaxWidth),
                            ) { navigationBar() }
                        }
                    }
                }
            }
        }
    val playerSlot: @Composable () -> Unit =
        remember(
            prewarmReady,
            fullScreenPlayer,
            dragModifier,
            hiddenForPrewarm,
            sheetVisibleProvider,
            progress,
            sheetState,
            colors,
            appearance,
            collapsedPlayerColor,
            leftInset,
            rightInset,
            miniPlayerGap,
        ) {
            {
                // 预热完成后这层一直组合；只有真正展开时才测量 / 摆放，
                // 所以点击展开时不会因为首次组合整棵播放页而掉帧。
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val fraction = progress()
                            val miniHeight = (measurements.miniPlayerHeight - miniPlayerGap).coerceAtLeast(0f)
                            val cardHeight = miniHeight + (size.height - miniHeight) * fraction
                            shape =
                                PlayerRevealShape(
                                    cardHeight,
                                    appearance.revealTopRadius.toPx() * (1f - fraction),
                                    appearance.revealBottomRadius.toPx() * (1f - fraction),
                                    leftInset * (1f - fraction),
                                    rightInset * (1f - fraction),
                                )
                            clip = true
                        }.drawBehind { drawRect(lerp(collapsedPlayerColor, colors.surface, progress())) },
                ) {
                    if (prewarmReady || sheetState.isVisible) {
                        fullScreenPlayer(progress, dragModifier, hiddenForPrewarm, sheetVisibleProvider)
                    }
                }
            }
        }

    // 飞行图层：最上层，不拦截触摸（没有可点区域）。
    // travel 在测量阶段写入，读取发生在绘制阶段，稳定且不触发重组。
    val flightSlot: @Composable () -> Unit =
        remember(flyer, measurements) {
            { Box(Modifier.fillMaxSize()) { flyer { measurements.travel } } }
        }

    SubcomposeLayout(state = layoutState, modifier = modifier.fillMaxSize().imePadding().clipToBounds()) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val chromeConstraints = constraints.copy(minWidth = width, minHeight = 0)
        val mini = subcompose(PlayerLayoutSlot.MiniPlayer, miniSlot).single().measure(chromeConstraints)
        val navigation = subcompose(PlayerLayoutSlot.Navigation, navigationSlot).single().measure(chromeConstraints)
        measurements.height = height
        measurements.miniPlayerHeight = mini.height
        measurements.navigationHeight = navigation.height
        val padding = PaddingValues(top = navigation.height.toDp(), bottom = mini.height.toDp())
        // 顶部给导航栏留白（页面自行叠加状态栏高度），底部给迷你播放条留白。
        val page =
            subcompose(PlayerLayoutSlot.Page) {
                Box(
                    Modifier
                        .fillMaxSize()
                        // 顶部留白是叠加关系而非消耗，状态栏 inset 仍留给页面自算。
                        .consumeWindowInsets(PaddingValues(bottom = padding.calculateBottomPadding())),
                ) {
                    Box(hiddenSemantics.fillMaxSize()) { content(padding) }
                    if (sheetVisible) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = progress() * 0.18f }
                                .background(colors.scrim)
                                .clickable(interactionSource = null, indication = null) { sheetState.animateTo(false, reducedMotion) }
                                .clearAndSetSemantics {},
                        )
                    }
                }
            }.single().measure(Constraints.fixed(width, height))
        val playerSub = subcompose(PlayerLayoutSlot.Player, playerSlot).single()
        // 预热态只组合不测量：省掉首帧整页测量，又不占用屏幕、不拦截触摸。
        val player = if (sheetVisible) playerSub.measure(Constraints.fixed(width, height)) else null
        // 飞行图层始终参与测量：singleOrNull 兜底，万一没输出节点也不该让整个脚手架崩
        val flight = subcompose(PlayerLayoutSlot.Flight, flightSlot).singleOrNull()?.measure(Constraints.fixed(width, height))
        layout(width, height) {
            val fraction = progress()
            val top = (measurements.travel * (1f - fraction)).roundToInt()
            page.placeRelative(0, 0)
            // 导航栏固定在状态栏下方。
            navigation.placeRelative(0, navigationTopInset)
            // 透明后置于播放器下层，避免拦截触摸。
            if (player != null) {
                if (fraction < MiniPlayerFadeEnd) {
                    player.placeRelative(0, top)
                    mini.placeRelative(0, top)
                } else {
                    mini.placeRelative(0, top)
                    player.placeRelative(0, top)
                }
            } else {
                mini.placeRelative(0, top)
            }
            // 飞行中的封面压在最上层：迷你条与卡片都在它下面，谁在上都不影响观感。
            flight?.placeRelative(0, 0)
        }
    }
}

@Composable
internal fun PlayerSheetHandle(
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.collapse)
    Box(
        modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable(role = Role.Button, onClick = onCollapse)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(36.dp, 4.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(2.dp)))
    }
}
