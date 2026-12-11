package me.spica27.spicamusic.ui.home.player_bar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 迷你条 ↔ 播放页之间「同一个元素飞过去」的共用状态（一镜到底）。
 *
 * 两端各自把元素在**静止坐标系**里的矩形报进来：
 * - [fromRect]：迷你条未展开时该元素的屏幕矩形；
 * - [toRect]：播放页完全展开后该元素的位置，但要用**相对播放页根节点**的坐标——过渡中
 *   整张播放页会随卡片上移，用屏幕坐标会每帧都在变；相对页面的坐标等价于「进度 1
 *   时的屏幕坐标」，正好和 [fromRect] 落在同一个静止坐标系里。
 *
 * 这样外层只要按进度在两个矩形之间插值，画出来的就是同一个元素从迷你条飞到播放页，
 * 而不是原来那种「两边各自淡入淡出」的两张图交叉溶解。
 *
 * 写入只在布局变化时发生（值不变时 state 不会失效），读取都发生在布局 / 绘制阶段，
 * 不会引起逐帧重组。
 */
@Stable
open class FlightRectState {
    var fromRect by mutableStateOf<Rect?>(null)

    var toRect by mutableStateOf<Rect?>(null)

    /**
     * 是否正处于飞行区间。两端矩形齐备才飞：缺任何一端就退回各自的淡入淡出，
     * 不会出现「元素消失」。
     */
    fun flying(progress: Float): Boolean = progress > FLIGHT_START && progress < FLIGHT_END && fromRect != null && toRect != null

    /**
     * 接收播放页上报的落点。
     *
     * 飞行途中不改落点：飞行图层的节点尺寸与位置都由这个矩形决定，中途换一个值
     * 就等于让元素在缩放过程中瞬移一格。收起过程中的小抖动也是这么来的
     * （卡片在缩短，元素被重新裁一次）。
     *
     * 但「布局真的变了」（图标式规格行迟到、窗口尺寸变化）必须跟上，否则落地那一帧
     * 会和真实元素错开——所以放行超过 [JUMP_TOLERANCE_PX] 的明显位移，只压小幅噪声。
     */
    fun submitTo(
        rect: Rect,
        progress: Float,
    ) {
        val current = toRect
        if (current == null) {
            toRect = rect
            return
        }
        if (flying(progress) && current.isCloseTo(rect)) return
        if (current != rect) toRect = rect
    }

    private fun Rect.isCloseTo(other: Rect): Boolean =
        abs(left - other.left) < JUMP_TOLERANCE_PX &&
            abs(top - other.top) < JUMP_TOLERANCE_PX &&
            abs(width - other.width) < JUMP_TOLERANCE_PX &&
            abs(height - other.height) < JUMP_TOLERANCE_PX

    companion object {
        const val FLIGHT_START = 0.004f

        /** 飞行与真实元素的交接点；播放页的展开完成状态也用这个值，避免两处错帧。 */
        const val FLIGHT_END = 0.996f

        /** 小于这个位移当作布局噪声（逐帧抖动），大于它当作真实布局变化。 */
        const val JUMP_TOLERANCE_PX = 12f
    }
}

/** 封面：迷你条 44dp 方图 → 播放页大封面。 */
class CoverFlightState : FlightRectState()

/** 播放键：迷你条 48dp 圆角方块 → 播放页圆形主按钮。 */
class PlayButtonFlightState : FlightRectState()

/**
 * ExtraPlayer → mini 条之间另外四个共享元素：上一曲、下一曲、歌名、歌手。
 *
 * 单独装在一个对象里，避免每加一个元素就给播放页 / 控制行再加一层参数。
 */
@Stable
class PlayerFlightExtras(
    val previous: FlightRectState = FlightRectState(),
    val next: FlightRectState = FlightRectState(),
    val title: FlightRectState = FlightRectState(),
    val artist: FlightRectState = FlightRectState(),
)

/**
 * 独立于迷你条与播放页的飞行图层，放在脚手架最上层。
 *
 * 用固定尺寸节点 + graphicsLayer 缩放/平移实现，几何全部在图层 / 布局阶段算，
 * 进度变化不触发重组；圆角随矩形一起插值，落地那一帧与真实元素完全重合。
 *
 * @param fromCorner 迷你条那端的圆角
 * @param toCorner 播放页那端的圆角（[endIsCircle] 为 true 时忽略）
 * @param endIsCircle 终点是圆形按钮（半径 = 短边一半），圆角随尺寸连续插值
 * @param uniformScale 等比缩放（文字用）：两端宽度差很大时不做横向拉伸，按高度比缩放并居中对齐
 * @param content 元素内容，调用方以「终点尺寸」为基准布局，缩放由本图层负责
 */
@Composable
internal fun SharedFlightLayer(
    state: FlightRectState,
    progress: () -> Float,
    fromCorner: Dp = 10.dp,
    toCorner: Dp = 16.dp,
    endIsCircle: Boolean = false,
    uniformScale: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    // 目标矩形决定节点尺寸；它只在布局变化时更新，不会逐帧重组。
    // 拿不到目标时也必须输出一个节点：子组合里返回空集合，脚手架的 single() 会崩。
    val target = state.toRect
    // 本图层在根节点里的原点：起点报的是窗口坐标，换算到本图层坐标才能和终点对齐
    // （终点是相对播放页根节点的，而播放页铺满、与本图层同一个槽位原点）
    var layerOrigin by remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .onGloballyPositioned { layerOrigin = it.positionInRoot() }
                .clearAndSetSemantics {},
        contentAlignment = Alignment.TopStart,
    ) {
        if (target != null) {
            val density = LocalDensity.current
            val width = with(density) { target.width.toDp() }
            val height = with(density) { target.height.toDp() }
            val fromRadiusPx = with(density) { fromCorner.toPx() }
            val toRadiusPx =
                if (endIsCircle) {
                    min(target.width, target.height) / 2f
                } else {
                    with(density) { toCorner.toPx() }
                }
            Box(
                Modifier
                    // 先把节点摆到目标位置，缩放/平移都以它为基准
                    .offset { IntOffset(target.left.roundToInt(), target.top.roundToInt()) }
                    .size(width, height)
                    .graphicsLayer {
                        val p = progress()
                        val raw = state.fromRect
                        if (raw == null || !state.flying(p)) {
                            alpha = 0f
                            return@graphicsLayer
                        }
                        // 与背景同时间源（sheet 原始进度，弹簧已自带缓动，不再套 smoothstep），
                        // 但把 [FLIGHT_START, FLIGHT_END] 归一化到 [0, 1]：交接那一帧 e 正好 = 1，
                        // 飞行层几何精确落在终点，与真身完全重合。
                        // 未归一化时交接处还差 0.4% 位移（大封面约 1~2px），落地就抖一下。
                        // 归一化曲线中段几乎恒等于原始 p（分母 0.992），不会与背景脱节。
                        val e =
                            ((p - FlightRectState.FLIGHT_START) / (FlightRectState.FLIGHT_END - FlightRectState.FLIGHT_START)).coerceIn(
                                0f,
                                1f,
                            )
                        // 起点换算到本图层坐标系（终点本来就是）
                        val fromCx = raw.left - layerOrigin.x + raw.width / 2f
                        val fromCy = raw.top - layerOrigin.y + raw.height / 2f
                        val w = lerp(raw.width, target.width, e)
                        val h = lerp(raw.height, target.height, e)
                        val cx = lerp(fromCx, target.center.x, e)
                        val cy = lerp(fromCy, target.center.y, e)
                        val sx = w / target.width
                        val sy = h / target.height
                        // 缩放绕节点中心，平移量按「目标中心 → 插值中心」算
                        translationX = cx - (target.left + target.width / 2f)
                        translationY = cy - (target.top + target.height / 2f)
                        if (uniformScale) {
                            // 文字两端的宽度差可能很大（mini 里是文字实际宽，播放页里是整行宽），
                            // 非等比缩放会把字压扁；按高度比等比缩放，中心对齐即可。
                            val scale = sy
                            scaleX = scale
                            scaleY = scale
                            shape = RectangleShape
                            clip = false
                        } else {
                            scaleX = sx
                            scaleY = sy
                            // 圆角在本地坐标里生效、会随缩放一起放大，先除掉缩放
                            val radius = lerp(fromRadiusPx, toRadiusPx, e) / min(sx, sy).coerceAtLeast(0.01f)
                            shape = RoundedCornerShape(CornerSize(radius))
                            clip = true
                        }
                        alpha = 1f
                    },
            ) {
                content(Modifier.fillMaxSize())
            }
        }
    }
}
