package me.spica27.spicamusic.ui.widget.audio_seekbar

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 心电图样式的进度条。
 *
 * 参考稿的形态：一条极细的基线上，每个周期只有一组小小的 QRS 尖峰；
 * 已播放段是**更粗**的实线（与未播放的细灰线形成对比），播放头是
 * 带光晕的白色圆点。
 *
 * 播放头沿波形起伏移动：它的 y 取当前播放位置处波形的实际高度——
 * 走到平段贴在基线上，撞上 R 峰就冲到峰顶，落入 S 谷就沉到谷底。
 * 已播放粗段的末端画到同一个点，所以整条进度端点都在跟着心电图起伏。
 *
 * 波形是纯静态的（不做逐帧心跳动画）：进度本身每秒推进一次，
 * 播放头沿波形上下走已经足够有「活着」的感觉；再叠 60fps 动画在车机上不划算。
 * 手势完全交给 Material3 Slider（空 thumb），拖动 seek 与波形样式行为一致。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ElectrocardiogramSlider(
    progress: Float,
    onProgressChange: (Float) -> Unit,
    onProgressChangeFinished: (() -> Unit)? = null,
    /** 未播放段的细线颜色（参考稿：浅灰）。 */
    waveformBrush: Brush = SolidColor(Color.White),
    /** 已播放段的粗线颜色（参考稿：黑）。 */
    progressBrush: Brush = SolidColor(Color.Blue),
    /** 一个心跳周期的宽度。周期越长波形越稀。 */
    period: Dp = 170.dp,
    modifier: Modifier = Modifier,
) {
    val progress =
        animateFloatAsState(
            progress.coerceIn(0f, 1f),
            tween(60),
            label = "",
        ).value

    var canvasSize by remember { mutableStateOf(Size(0f, 0f)) }
    val periodLength = remember(period) { period.coerceIn(60.dp, 400.dp) }

    // 波形路径缓存：draw 阶段按尺寸惰性重建，避免每帧 new Path
    val pathHolder = remember { EcgPathHolder() }

    var isTouch by remember { mutableStateOf(false) }

    val thumbWidth =
        animateDpAsState(
            if (isTouch) 40.dp else 0.dp,
            animationSpec = spring(dampingRatio = 0.9f, stiffness = 900f),
            label = "",
        )

    Slider(
        modifier =
            modifier.graphicsLayer(
                compositingStrategy = CompositingStrategy.Offscreen,
            ),
        value = progress,
        thumb = {},
        track = {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(),
            ) {
                canvasSize = size
                val periodPx = periodLength.toPx()
                if (periodPx < 1f || size.width < 1f) return@Canvas
                val baseline = size.height / 2f
                val upPx = size.height * EcgMath.UP_RATIO
                val downPx = size.height * EcgMath.DOWN_RATIO
                val idleStroke = 1.5.dp.toPx()
                val playedStroke = 2.5.dp.toPx()

                val ecgPath = pathHolder.get(size.width, size.height, periodPx, upPx, downPx)

                // 未播放：细线铺满全宽
                drawPath(
                    path = ecgPath,
                    brush = waveformBrush,
                    style = Stroke(width = idleStroke, cap = StrokeCap.Round),
                )

                // 已播放：同一条路径裁到播放头之前，用更粗的实线重描——
                // 粗细差异（而不是颜色差异）才是参考稿里「已播放」的主要信号
                val playedWidth = progress * size.width
                if (playedWidth > 0f) {
                    clipRect(left = 0f, top = 0f, right = playedWidth, bottom = size.height) {
                        drawPath(
                            path = ecgPath,
                            brush = progressBrush,
                            style = Stroke(width = playedStroke, cap = StrokeCap.Round),
                        )
                    }
                }

                // 播放头：沿着波形上下走——取播放位置处波形的 y，
                // 平段贴基线、R 峰冲到顶上，光晕/圆点一起跟随
                val headX = playedWidth
                val headY = baseline + EcgMath.offsetPx(headX, periodPx, upPx, downPx)
                drawCircle(
                    brush = SolidColor(Color.White.copy(alpha = 0.30f)),
                    radius = 9.dp.toPx(),
                    center = Offset(headX, headY),
                )
                drawCircle(
                    brush = SolidColor(Color.White.copy(alpha = 0.45f)),
                    radius = 5.5.dp.toPx(),
                    center = Offset(headX, headY),
                )
                drawCircle(
                    color = Color.White,
                    radius = 3.dp.toPx(),
                    center = Offset(headX, headY),
                )
            }
            if (thumbWidth.value > 0.dp) {
                Box(
                    modifier =
                        Modifier
                            .offset {
                                IntOffset(
                                    x = (progress * canvasSize.width - thumbWidth.value.toPx() / 2f).roundToInt(),
                                    y = 0,
                                )
                            }.width(thumbWidth.value)
                            .fillMaxHeight(),
                )
            }
        },
        valueRange = 0f..1f,
        onValueChange = {
            onProgressChange(it)
            isTouch = true
        },
        onValueChangeFinished = {
            onProgressChangeFinished?.invoke()
            isTouch = false
        },
    )
}

/**
 * 心电图几何的唯一数据源。
 *
 * 波形路径与播放头位置都从这张关键点表插值出来——两者共用一套几何，
 * 播放头的圆点才会严格落在粗线的末端上，不会出现「点在线上方/下方」的偏差。
 */
private object EcgMath {
    /** 上振幅占半高的比例（R 峰）。 */
    const val UP_RATIO = 0.30f

    /** 下振幅占半高的比例（S 谷）。 */
    const val DOWN_RATIO = 0.24f

    /**
     * 单周期关键点：交替存放 (t, v)。
     * t 是周期内归一化位置 0..1，v 是纵向偏移（-1 = 冲满上振幅，+1 = 冲满下振幅）。
     *
     * 形状对照参考稿：60% 以上的安静基线，中段先一个小 P 鼓包，再 Q 谷 / R 尖峰 / S 谷。
     */
    private val POINTS =
        floatArrayOf(
            0.000f,
            0f,
            0.400f,
            0f,
            0.412f,
            -0.05f,
            0.425f,
            -0.12f,
            0.440f,
            -0.15f,
            0.455f,
            -0.12f,
            0.468f,
            -0.05f,
            0.480f,
            0f,
            0.520f,
            0f,
            0.542f,
            0.30f, // Q 谷
            0.560f,
            -1.00f, // R 尖峰
            0.578f,
            0.60f, // S 谷
            0.596f,
            0f,
            0.620f,
            0f,
            1.000f,
            0f,
        )

    /** 周期内位置 [t]（0..1）对应的归一化纵向偏移（-1..1，负值向上）。 */
    private fun value(t: Float): Float {
        var i = 0
        while (i < POINTS.size - 2) {
            val t1 = POINTS[i + 2]
            if (t <= t1) {
                val t0 = POINTS[i]
                val v0 = POINTS[i + 1]
                val v1 = POINTS[i + 3]
                if (t1 <= t0) return v1
                val k = ((t - t0) / (t1 - t0)).coerceIn(0f, 1f)
                return v0 + (v1 - v0) * k
            }
            i += 2
        }
        return 0f
    }

    /** 屏幕横坐标 [x] 处的纵向像素偏移（正向下）。播放头与路径共用。 */
    fun offsetPx(
        x: Float,
        period: Float,
        upPx: Float,
        downPx: Float,
    ): Float {
        if (period <= 0f) return 0f
        val cycles = x / period
        val v = value(cycles - floor(cycles))
        return if (v >= 0f) v * downPx else v * upPx
    }

    /** 把单周期关键点平铺到整个宽度上，构建完整波形路径。 */
    fun buildPath(
        width: Float,
        height: Float,
        period: Float,
        upPx: Float,
        downPx: Float,
    ): Path {
        val baseline = height / 2f
        val path = Path()
        path.moveTo(0f, baseline)
        var cycleStart = 0f
        while (cycleStart < width) {
            var i = 0
            while (i < POINTS.size) {
                val x = cycleStart + POINTS[i] * period
                if (x > width) break
                val v = POINTS[i + 1]
                val y = baseline + if (v >= 0f) v * downPx else v * upPx
                path.lineTo(x, y)
                i += 2
            }
            cycleStart += period
        }
        // 收尾：宽度可能正好截在波形中间，按同一插值公式取右边缘的真实高度，
        // 不能直接拉回基线（会在右侧画出一段突兀的斜线）
        val tail = offsetPx(width, period, upPx, downPx)
        path.lineTo(width, baseline + tail)
        return path
    }
}

/** draw 阶段的路径缓存：尺寸或周期没变就复用上次构建的 Path。 */
private class EcgPathHolder {
    private var path: Path? = null
    private var width = 0f
    private var height = 0f
    private var period = 0f
    private var up = 0f
    private var down = 0f

    fun get(
        width: Float,
        height: Float,
        period: Float,
        upPx: Float,
        downPx: Float,
    ): Path {
        val cached = path
        if (cached != null &&
            this.width == width &&
            this.height == height &&
            this.period == period &&
            this.up == upPx &&
            this.down == downPx
        ) {
            return cached
        }
        return EcgMath.buildPath(width, height, period, upPx, downPx).also {
            path = it
            this.width = width
            this.height = height
            this.period = period
            this.up = upPx
            this.down = downPx
        }
    }
}
