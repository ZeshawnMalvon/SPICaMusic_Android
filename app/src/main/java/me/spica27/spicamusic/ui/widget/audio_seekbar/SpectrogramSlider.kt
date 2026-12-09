package me.spica27.spicamusic.ui.widget.audio_seekbar

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 频谱图（spectrogram）样式的进度条。
 *
 * 轨道是一条 160 列 × 64 频带的频谱图：**边听边沉积**——播放到哪一列，
 * 就把那一列的实时 FFT 写进图里，听过的地方永久留下声音的形状，
 * 没听过的地方是空白。已播放区用 [playedColor] 描亮，未播放区保持 [idleColor] 的暗调；
 * 播放头是带光晕的亮点。
 *
 * 为什么是「沉积」而不是整首预分析：整首歌的 STFT 要把音频完整解一遍，
 * 一首无损几十 MB、几千万采样，远端流（飞牛 / WebDAV）根本拿不到全量字节；
 * 而实时 FFT 播放时本来就有，顺手写一列几乎零成本。代价是第一次听时右侧是空的，
 * 越听越完整——本来也符合「这首歌被听过多少」的直觉。
 *
 * 性能：频谱图画在一张 [Bitmap] 上（160×64，一列写入 64 个像素），
 * 绘制时只做两次 drawImage（暗底 + 已播放裁切贴亮色 tint），不做逐像素运算；
 * [tick] 只在进入新的一列时自增，暂停时完全不重绘。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpectrogramSlider(
    progress: Float,
    /** 切歌标记：变化时清空频谱图（不能把上一首的形状留在新歌上）。 */
    trackKey: Any?,
    /** 实时频谱。暂停 / 后台时传 null，停止沉积与重绘。 */
    fftFlow: StateFlow<FloatArray>?,
    /** 未播放区的色调。 */
    idleColor: Color,
    /** 已播放区的色调。 */
    playedColor: Color,
    onProgressChange: (Float) -> Unit,
    onProgressChangeFinished: (() -> Unit)? = null,
    /** 时间轴的列数。列越少越像色块、越多越细腻。 */
    columns: Int = 160,
    modifier: Modifier = Modifier,
) {
    val smoothProgress =
        animateFloatAsState(
            progress.coerceIn(0f, 1f),
            tween(60),
            label = "",
        ).value

    val track = remember(columns) { SpectrogramTrack(columns) }
    // 只在「进入新列」时自增：draw 阶段读它决定是否重绘，暂停时保持不动
    val tick = remember { mutableIntStateOf(0) }
    val latestProgress = rememberUpdatedState(smoothProgress)

    // 只在切歌时清空。**不能把 fftFlow 也放进这个 effect 的 key**：
    // 暂停时调用方会把 fftFlow 置 null，effect 重启就会把已沉积的频谱整条抹掉。
    LaunchedEffect(trackKey) {
        track.clear()
        tick.intValue++
    }
    LaunchedEffect(fftFlow) {
        val flow = fftFlow ?: return@LaunchedEffect
        flow.collect { frame ->
            if (track.push(latestProgress.value, frame)) tick.intValue++
        }
    }

    Slider(
        modifier =
            modifier.graphicsLayer(
                compositingStrategy = CompositingStrategy.Offscreen,
            ),
        value = smoothProgress,
        thumb = {},
        track = {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(),
            ) {
                // 读一下版本号才会订阅位图更新：仅重绘，不冒泡成重组
                tick.intValue
                val playedWidth = smoothProgress * size.width
                val image = track.image()
                if (image != null) {
                    // 整条暗底（未播放区）
                    drawImage(
                        image = image,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(image.width, image.height),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                        alpha = 0.5f,
                        colorFilter = ColorFilter.tint(idleColor),
                    )
                    // 已播放区：裁到播放头之前，用亮色满强度重画
                    if (playedWidth > 0f) {
                        clipRect(left = 0f, top = 0f, right = playedWidth, bottom = size.height) {
                            drawImage(
                                image = image,
                                srcOffset = IntOffset.Zero,
                                srcSize = IntSize(image.width, image.height),
                                dstOffset = IntOffset.Zero,
                                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                                colorFilter = ColorFilter.tint(playedColor),
                            )
                        }
                    }
                } else {
                    // 还没有任何频谱数据：一条安静的基线，至少让进度位置可读
                    drawLine(
                        color = idleColor.copy(alpha = 0.35f),
                        start = Offset(0f, size.height / 2f),
                        end = Offset(size.width, size.height / 2f),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }

                // 播放头：带光晕的亮点（与心电图样式同一套视觉语言）
                val headX = playedWidth
                drawCircle(
                    brush = SolidColor(Color.White.copy(alpha = 0.30f)),
                    radius = 9.dp.toPx(),
                    center = Offset(headX, size.height / 2f),
                )
                drawCircle(
                    brush = SolidColor(Color.White.copy(alpha = 0.45f)),
                    radius = 5.5.dp.toPx(),
                    center = Offset(headX, size.height / 2f),
                )
                drawCircle(
                    color = Color.White,
                    radius = 3.dp.toPx(),
                    center = Offset(headX, size.height / 2f),
                )
            }
        },
        valueRange = 0f..1f,
        onValueChange = onProgressChange,
        onValueChangeFinished = { onProgressChangeFinished?.invoke() },
    )
}

/**
 * 频谱图的数据与位图。
 *
 * 一列 = 时间轴上的一个格，一行 = 一个频带（低频在底部）。
 * 每次只写一列 64 个像素，Bitmap 原地更新；[image] 包装同一个 Bitmap，
 * 数据变化后无需重新创建 ImageBitmap。
 */
private class SpectrogramTrack(
    private val columns: Int,
) {
    private var bitmap: Bitmap? = null
    private var imageCache: ImageBitmap? = null
    private var lastColumn = -1

    /**
     * 每列每频带的峰值 alpha。
     *
     * 一列对应 1 秒左右的时间，这段时间里会来几十帧 FFT；只记写入那一瞬间的
     * 瞬时值会漏掉拍点上的强能量，所以同列内取峰值累积。像素先写进 bitmap，
     * 屏幕等进入下一列时才重绘一次——既拿到完整峰值，又不会每帧刷屏。
     */
    private var peaks: IntArray? = null
    private var pixelBuffer: IntArray? = null

    fun image(): ImageBitmap? = imageCache

    fun clear() {
        bitmap?.eraseColor(android.graphics.Color.TRANSPARENT)
        peaks?.fill(0)
        lastColumn = -1
    }

    /** 把一帧频谱写进当前播放位置对应的列；进入新列时返回 true。 */
    fun push(
        progress: Float,
        frame: FloatArray,
    ): Boolean {
        if (frame.isEmpty()) return false
        val bands = frame.size
        val bmp = ensureBitmap(bands) ?: return false
        val column = (progress.coerceIn(0f, 1f) * (columns - 1)).roundToInt()
        val newColumn = column != lastColumn
        lastColumn = column

        val peaks = peaks ?: IntArray(columns * bands).also { peaks = it }
        val pixels = pixelBuffer ?: IntArray(bands).also { pixelBuffer = it }
        val base = column * bands
        var changed = false
        var band = 0
        while (band < bands) {
            val energy = frame[band].coerceIn(0f, 1f)
            // gamma < 1：弱频段也能露出一点颜色，整条图不至于只剩几个大白块
            val alpha = (energy.pow(0.65f) * 255f).roundToInt().coerceIn(0, 255)
            val row = bands - 1 - band // 低频放底部：bitmap 第 0 行是顶部
            if (alpha > peaks[base + row]) {
                peaks[base + row] = alpha
                pixels[row] = (alpha shl 24) or 0x00FFFFFF
                changed = true
            } else {
                pixels[row] = (peaks[base + row] shl 24) or 0x00FFFFFF
            }
            band++
        }
        if (changed || newColumn) {
            bmp.setPixels(pixels, 0, 1, column, 0, 1, bands)
        }
        return newColumn
    }

    private fun ensureBitmap(bands: Int): Bitmap? {
        val existing = bitmap
        if (existing != null && existing.height == bands) return existing
        return runCatching {
            Bitmap.createBitmap(columns, bands, Bitmap.Config.ARGB_8888).also {
                bitmap = it
                imageCache = it.asImageBitmap()
                peaks = IntArray(columns * bands)
                pixelBuffer = IntArray(bands)
                lastColumn = -1
            }
        }.getOrNull()
    }
}
