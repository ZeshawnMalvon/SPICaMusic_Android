@file:OptIn(ExperimentalComposeUiApi::class)

package me.spica27.spicamusic.ui.widget.audio_seekbar

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/** 频谱帧数据的旁路槽：写入不经过组合，绘制层按需读取 */
private class WaveFrameHolder {
    var data: FloatArray = FloatArray(0)
}

private val MinSpikeWidthDp: Dp = 1.dp
private val MaxSpikeWidthDp: Dp = 24.dp
private val MinSpikePaddingDp: Dp = 0.dp
private val MaxSpikePaddingDp: Dp = 12.dp
private val MinSpikeRadiusDp: Dp = 0.dp
private val MaxSpikeRadiusDp: Dp = 12.dp

private const val MinProgress: Float = 0F
private const val MaxProgress: Float = 1F

private val MinSpikeHeight: Float = 1f
private const val DefaultGraphicsLayerAlpha: Float = .99F

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioWaveSlider(
    modifier: Modifier = Modifier,
    style: DrawStyle = Fill,
    waveformBrush: Brush = SolidColor(Color.White),
    progressBrush: Brush = SolidColor(Color.Blue),
    waveformAlignment: WaveformAlignment = WaveformAlignment.Center,
    amplitudeType: AmplitudeType = AmplitudeType.Avg,
    onProgressChangeFinished: (() -> Unit)? = null,
    spikeAnimationSpec: AnimationSpec<Float> = tween(500),
    spikeWidth: Dp = 4.dp,
    spikeRadius: Dp = 2.dp,
    spikePadding: Dp = 1.dp,
    progress: Float = 0F,
    amplitudes: List<Int>,
    onProgressChange: (Float) -> Unit,
) {
    val progress =
        animateFloatAsState(
            progress.coerceIn(MinProgress, MaxProgress),
            tween(65, easing = LinearEasing),
            label = "",
        ).value

    val spikeWidth = remember(spikeWidth) { spikeWidth.coerceIn(MinSpikeWidthDp, MaxSpikeWidthDp) }
    val spikePadding =
        remember(spikePadding) { spikePadding.coerceIn(MinSpikePaddingDp, MaxSpikePaddingDp) }
    val spikeRadius =
        remember(spikeRadius) { spikeRadius.coerceIn(MinSpikeRadiusDp, MaxSpikeRadiusDp) }
    val spikeTotalWidth =
        remember(spikeWidth, spikePadding) {
            derivedStateOf {
                spikeWidth + spikePadding
            }
        }.value
    var canvasSize by remember { mutableStateOf(Size(0f, 0f)) }
    var spikes by remember { mutableFloatStateOf(0F) }

    val spikesAmplitudes =
        remember(amplitudes, spikes, amplitudeType) {
            amplitudes.toDrawableAmplitudes(
                amplitudeType = amplitudeType,
                spikes = spikes.toInt(),
                minHeight = MinSpikeHeight,
                maxHeight = canvasSize.height.coerceAtLeast(MinSpikeHeight),
            )
        }.map { animateFloatAsState(it, spikeAnimationSpec, label = "").value }

    var isTouch by remember { mutableStateOf(false) }

    val trackScaleY =
        animateFloatAsState(
            if (isTouch) {
                0.8f
            } else {
                1f
            },
            spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
        )

    val thumbWidth =
        animateDpAsState(
            if (isTouch) {
                40.dp
            } else {
                0.dp
            },
            animationSpec =
                spring(
                    dampingRatio = 0.9f,
                    stiffness = 900f,
                ),
        )

    Slider(
        modifier =
            modifier.graphicsLayer(
                compositingStrategy = CompositingStrategy.Offscreen,
            ),
        value = progress,
        thumb = {
        },
        track = {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .graphicsLayer {
                            scaleY = trackScaleY.value
                            alpha = DefaultGraphicsLayerAlpha
                        },
            ) {
                canvasSize = size
                spikes = size.width / spikeTotalWidth.toPx()
                spikesAmplitudes.forEachIndexed { index, amplitude ->
                    drawRoundRect(
                        brush = waveformBrush,
                        topLeft =
                            Offset(
                                x = index * spikeTotalWidth.toPx(),
                                y =
                                    when (waveformAlignment) {
                                        WaveformAlignment.Top -> 0F
                                        WaveformAlignment.Bottom -> size.height - amplitude
                                        WaveformAlignment.Center -> size.height / 2F - amplitude / 2F
                                    },
                            ),
                        size =
                            Size(
                                width = spikeWidth.toPx(),
                                height = amplitude,
                            ),
                        cornerRadius = CornerRadius(spikeRadius.toPx(), spikeRadius.toPx()),
                        style = style,
                    )
                    drawRect(
                        brush = progressBrush,
                        size =
                            Size(
                                width = progress * size.width,
                                height = size.height,
                            ),
                        blendMode = BlendMode.SrcAtop,
                    )
                }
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
        valueRange = MinProgress..MaxProgress,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioDynamicWaveSlider(
    modifier: Modifier = Modifier,
    style: DrawStyle = Fill,
    waveformBrush: Brush = SolidColor(Color.White),
    progressBrush: Brush = SolidColor(Color.Blue),
    waveformAlignment: WaveformAlignment = WaveformAlignment.Center,
    onProgressChangeFinished: (() -> Unit)? = null,
    spikeWidth: Dp = 4.dp,
    spikeRadius: Dp = 2.dp,
    spikePadding: Dp = 1.dp,
    progress: Float = 0F,
    fftAmplitudes: FloatArray,
    /**
     * 动态频谱数据源。给出时按帧写入 holder 并只失效绘制层：
     * 频谱原本以参数形式每 16ms 变一次，会让包含时间标签、选中动画的整段进度条一起重组；
     * 改成数据旁路后，进度条外层恢复成「位置变化才重组」的低频节奏。
     */
    fftFlow: StateFlow<FloatArray>? = null,
    onProgressChange: (Float) -> Unit,
) {
    val progress =
        animateFloatAsState(
            progress.coerceIn(MinProgress, MaxProgress),
            tween(60, easing = LinearEasing),
            label = "",
        ).value

    val spikeWidth = remember(spikeWidth) { spikeWidth.coerceIn(MinSpikeWidthDp, MaxSpikeWidthDp) }
    val spikePadding =
        remember(spikePadding) { spikePadding.coerceIn(MinSpikePaddingDp, MaxSpikePaddingDp) }
    val spikeRadius =
        remember(spikeRadius) { spikeRadius.coerceIn(MinSpikeRadiusDp, MaxSpikeRadiusDp) }
    val spikeTotalWidth =
        remember(spikeWidth, spikePadding) {
            derivedStateOf {
                spikeWidth + spikePadding
            }
        }.value
    var canvasSize by remember { mutableStateOf(Size(0f, 0f)) }

    // 频谱帧数据与失效计数：只在 Canvas 的 draw 阶段读取，变化时仅重绘，不触发重组
    val waveFrame = remember { WaveFrameHolder() }
    val waveTick = remember { mutableIntStateOf(0) }
    LaunchedEffect(fftFlow) {
        val flow = fftFlow ?: return@LaunchedEffect
        flow.collect {
            waveFrame.data = it
            waveTick.intValue = waveTick.intValue + 1
        }
    }

    var isTouch by remember { mutableStateOf(false) }

    val trackScaleY =
        animateFloatAsState(
            if (isTouch) {
                1.02f
            } else {
                1f
            },
            spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
        )

    val thumbWidth =
        animateDpAsState(
            if (isTouch) {
                40.dp
            } else {
                0.dp
            },
            animationSpec =
                spring(
                    dampingRatio = 0.9f,
                    stiffness = 900f,
                ),
        )

    Slider(
        modifier =
            modifier.graphicsLayer(
                compositingStrategy = CompositingStrategy.Offscreen,
            ),
        value = progress,
        thumb = {
        },
        track = {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .graphicsLayer {
                            scaleY = trackScaleY.value
                            alpha = DefaultGraphicsLayerAlpha
                        },
            ) {
                canvasSize = size
                val amplitudes =
                    if (fftFlow != null) {
                        // 读取版本号只为让本层订阅频谱更新：变化时仅重绘，不冒泡成重组
                        waveTick.intValue
                        waveFrame.data
                    } else {
                        // 动态模式关闭/切后台时保留最后观测到的频谱，避免瞬间塌成最低条
                        val frozen = waveFrame.data
                        if (frozen.isEmpty()) fftAmplitudes else frozen
                    }
                val spikeWidthPx = spikeWidth.toPx()
                val spikePaddingPx = spikePadding.toPx()
                val spikeTotalWidthPx = spikeTotalWidth.toPx()
                val spikeRadiusPx = spikeRadius.toPx()
                val spikeCount = (size.width / spikeTotalWidthPx).toInt().coerceAtLeast(0)
                val minAmplitude = MinSpikeHeight.fastCoerceAtLeast(20f).coerceAtMost(size.height)
                var index = 0

                while (index < spikeCount) {
                    val normalizedAmplitude =
                        if (amplitudes.isEmpty()) {
                            0f
                        } else {
                            val sampleIndex = index * amplitudes.size / spikeCount
                            amplitudes[sampleIndex].coerceIn(0f, 1f)
                        }
                    val amplitude =
                        (normalizedAmplitude * size.height)
                            .coerceIn(minAmplitude, size.height)
                    drawRoundRect(
                        brush = waveformBrush,
                        topLeft =
                            Offset(
                                x = index * (spikeWidthPx + spikePaddingPx),
                                y =
                                    when (waveformAlignment) {
                                        WaveformAlignment.Top -> 0F
                                        WaveformAlignment.Bottom -> size.height - amplitude
                                        WaveformAlignment.Center -> size.height / 2F - amplitude / 2F
                                    },
                            ),
                        size =
                            Size(
                                width = spikeWidthPx,
                                height = amplitude,
                            ),
                        cornerRadius = CornerRadius(spikeRadiusPx, spikeRadiusPx),
                        style = style,
                    )
                    index++
                }

                drawRect(
                    brush = progressBrush,
                    size =
                        Size(
                            width = progress * size.width,
                            height = size.height,
                        ),
                    blendMode = BlendMode.SrcAtop,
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
        valueRange = MinProgress..MaxProgress,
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

private fun List<Int>.toDrawableAmplitudes(
    amplitudeType: AmplitudeType,
    spikes: Int,
    minHeight: Float,
    maxHeight: Float,
): List<Float> {
    val amplitudes = map { it * 1f }
    if (amplitudes.isEmpty() || spikes == 0) {
        return List(spikes) { minHeight.fastCoerceAtLeast(20f) }
    }
    val transform = { data: List<Float> ->
        when (amplitudeType) {
            AmplitudeType.Avg -> data.average()
            AmplitudeType.Max -> data.max()
            AmplitudeType.Min -> data.min()
        }.toFloat().coerceIn(minHeight, maxHeight)
    }
    val res =
        when {
            spikes > amplitudes.count() -> amplitudes.fillToSize(spikes, transform)
            else -> amplitudes.chunkToSize(spikes, transform)
        }.normalize(minHeight, maxHeight)

    return res
}
