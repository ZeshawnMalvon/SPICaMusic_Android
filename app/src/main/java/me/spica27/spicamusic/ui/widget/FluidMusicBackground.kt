package me.spica27.spicamusic.ui.widget

import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.skydoves.landscapist.components.rememberImageComponent
import com.skydoves.landscapist.crossfade.CrossfadePlugin
import com.skydoves.landscapist.image.LandscapistImage
import com.skydoves.landscapist.transformation.blur.BlurTransformationPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.spica27.spicamusic.common.entity.DynamicSpectrumBackground
import me.spica27.spicamusic.player.api.IFFTProcessor
import me.spica27.spicamusic.ui.adaptive.CarMode
import me.spica27.spicamusic.ui.player.LocalPlayerViewModel
import me.spica27.spicamusic.ui.settings.SettingsViewModel
import org.koin.compose.viewmodel.koinViewModel
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 流动融合动态背景组件
 * 响应音乐FFT数据和封面颜色
 *
 * @param modifier 修饰符
 * @param coverColor 封面主色，用于色彩调整
 * @param enabled 是否启用动画
 * @param isDarkMode 暗色模式（true）或亮色模式（false），null时自动判断
 * @param coverModel 封面模型提供器：Uri 或 MusicArtwork（远端 WebDAV 歌走 fetcher 缓存）
 */
@Composable
fun FluidMusicBackground(
    modifier: Modifier = Modifier,
    coverColor: Color = Color(0xFF2196F3),
    isDarkMode: Boolean? = null,
    coverModel: () -> Any? = { null },
    enabled: Boolean = true,
) {
    val playerViewModel = LocalPlayerViewModel.current
    val settingsViewModel: SettingsViewModel = koinViewModel()
    val modeValue by settingsViewModel.dynamicSpectrumBackground.collectAsStateWithLifecycle()
    val backgroundMode = remember(modeValue) { DynamicSpectrumBackground.fromString(modeValue) }

    // 只有真正消费 FFT 数据的动态模式才收集；OFF 和纯静态的 BlurCover 不收集，
    // 避免驱动无意义的插值计算与每帧重组
    val enable =
        remember(backgroundMode, enabled) {
            backgroundMode != DynamicSpectrumBackground.OFF &&
                backgroundMode != DynamicSpectrumBackground.BlurCover &&
                enabled
        }

    // 频谱数据分两条通道下发：
    // - 软件 Canvas / GL 背景（TopGlow、LiquidAurora、FluidWarp）只需要一个最新数组引用，
    //   走 [FftFeed] 直接写给渲染线程，组合阶段不再逐帧重组；
    // - EffectShader 的 RuntimeShader 参数在组合体内计算，仍需快照值，只有这一个模式保留收集。
    val fftFeed = remember { FftFeed() }
    LaunchedEffect(enable) {
        if (!enable) {
            fftFeed.update(EMPTY_BANDS)
            return@LaunchedEffect
        }
        playerViewModel.fftDrawData.collect { fftFeed.update(it) }
    }
    val shaderFftData: FloatArray =
        if (enable && backgroundMode == DynamicSpectrumBackground.EffectShader) {
            playerViewModel.fftDrawData.collectAsStateWithLifecycle().value
        } else {
            EMPTY_BANDS
        }
    val surfaceColor = MaterialTheme.colorScheme.surface
    when (backgroundMode) {
        DynamicSpectrumBackground.TopGlow ->
            TopGlowBackground(
                modifier = modifier.blur(72.dp),
                feed = fftFeed,
                coverColor = coverColor,
                enabled = enabled,
            )

        DynamicSpectrumBackground.LiquidAurora ->
            LiquidAuroraBackground(
                modifier = modifier.blur(40.dp),
                feed = fftFeed,
                coverColor = coverColor,
                isDarkMode = isDarkMode,
                enabled = enabled,
            )

        DynamicSpectrumBackground.EffectShader -> {
            EffectShaderBackground(
                modifier = modifier,
                coverColor = coverColor,
                fftDrawData = shaderFftData,
                isDarkMode = isDarkMode,
                enabled = enabled,
            )
        }

        DynamicSpectrumBackground.FluidWarp -> {
            FluidWarpBackground(
                modifier = modifier,
                coverColor = coverColor,
                fftFeed = fftFeed,
                isDarkMode = isDarkMode,
                coverModel = coverModel,
                enabled = enabled,
            )
        }

        DynamicSpectrumBackground.OFF ->
            Box(modifier = modifier)

        DynamicSpectrumBackground.BlurCover -> {
            // 仅模糊封面，无动态效果
            Box(
                modifier = modifier,
            ) {
                Box(
                    modifier =
                        Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.surface),
                )
                LandscapistImage(
                    modifier =
                        Modifier
                            .matchParentSize(),
                    imageModel = { coverModel() },
                    component =
                        rememberImageComponent {
                            +CrossfadePlugin(duration = 550)
                            // 高斯模糊直接对原图做卷积（native 多线程，API30 可用），
                            // 比 BlurHash 保留更多中频细节，不会有放大后的方块感。
                            // radius 是像素半径，内部按 25 上限分多趟完成。
                            +BlurTransformationPlugin(radius = COVER_BLUR_RADIUS)
                        },
                )
                // 这层只为夜间压暗封面、让歌词/按钮看得清。日间 surface 接近白，
                // 50% 叠上去就是一层白蒙蒙的遮罩，所以日间不叠。
                if (isDarkMode ?: (MaterialTheme.colorScheme.surface.luminance() < 0.5f)) {
                    Box(
                        modifier =
                            Modifier
                                .matchParentSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)),
                    )
                }
            }
        }
    }
}

/**
 * 模糊封面背景的高斯半径（像素）。BlurHash 只有 8x8 低频分量、放大后是色块，
 * 换成正态高斯卷积保留更多封面细节；半径再大才会重新糊到看不出内容。
 */
private const val COVER_BLUR_RADIUS = 16

/**
 * 渲染节奏按 60fps 对齐（16ms）而不是 125fps（8ms）：
 * 绘制走 TextureView 软件 Canvas，帧内容只由 FFT 插值数据驱动，而插值器本身也是 60fps；
 * 再快的输出只会被显示面板丢掉，纯烧 CPU。8ms 循环在弱机 / 车机上能占到整机 15% 以上。
 */
private const val RENDER_FRAME_DELAY_MS = 16L

/** 画面静止（暂停、频谱已收敛）时的空转间隔：只查标记、不绘制 */
private const val IDLE_RENDER_DELAY_MS = 100L

private val EMPTY_BANDS = FloatArray(IFFTProcessor.BAND_COUNT)

/**
 * 渲染线程专用的 FFT 数据槽。
 *
 * 频谱每 16ms 更新一次，若走 `collectAsState*` 会把整个背景子树按帧重组一遍
 * （快照写入 + 重组扫描 + SideEffect），而绘制侧其实只需要一个最新数组引用。
 * 这里直接写 volatile 字段，让组合阶段完全退出逐帧路径：只有颜色 / 模式变化才重组。
 */
class FftFeed {
    @Volatile
    var data: FloatArray = EMPTY_BANDS

    /** 每次数据更新递增；渲染循环据此跳过静止画面，避免暂停后继续空转重绘 */
    @Volatile
    var stamp: Long = 0L
        private set

    fun update(next: FloatArray) {
        data = next
        stamp++
    }
}

/**
 * API < 31 时 `Modifier.blur` 是 no-op（RenderEffect 自 API 31 才有），
 * 顶部流光 / 液态极光会把 Canvas 内容原样画出、边缘生硬。
 * 降级方案：SurfaceTexture buffer 降到 1/[LEGACY_BLUR_DOWNSCALE] 分辨率绘制，
 * TextureView 双线性放大天然柔化，近似原模糊观感；
 * 绘制代码按 canvas.width/height 等比布局，无需任何改动。
 */
private const val LEGACY_BLUR_DOWNSCALE = 4

/** Android 11 及更早版本无 RenderEffect：降低 buffer 分辨率让放大插值代替模糊。 */
private fun softenSurfaceForLegacyBlur(
    surface: SurfaceTexture,
    width: Int,
    height: Int,
) {
    if (CarMode.supportsRenderEffect) return
    surface.setDefaultBufferSize(
        (width / LEGACY_BLUR_DOWNSCALE).coerceAtLeast(1),
        (height / LEGACY_BLUR_DOWNSCALE).coerceAtLeast(1),
    )
}

private class TextureViewRenderLoop(
    threadName: String,
) {
    private val surfaceActive = AtomicBoolean(false)

    // 前台门控：切后台（ON_STOP）时置 true。TextureView 在 Activity 进后台时视图仍附着、
    // SurfaceTexture 不销毁，若不显式门控，渲染线程会拿着冻结的数据在后台继续 ~125fps 空转。
    private val paused = AtomicBoolean(false)

    // 场景可见性门控：与 Activity 生命周期独立。底层场景仍在栈中时冻结最后一帧，
    // 避免歌词页覆盖期间动态背景线程继续以约 125fps 空转。
    private val renderEnabled = AtomicBoolean(true)
    private val generation = AtomicInteger(0)
    private val stateLock = Any()
    private val renderDispatcher: ExecutorCoroutineDispatcher =
        Executors
            .newSingleThreadExecutor { runnable ->
                Thread(runnable, threadName).apply {
                    priority = Thread.MIN_PRIORITY
                }
            }.asCoroutineDispatcher()
    private val renderScope = CoroutineScope(renderDispatcher + SupervisorJob())
    private var drawJob: Job? = null

    // 保存 surface 与绘制逻辑，以便 resume() 时无需重新走 onSurfaceTextureAvailable 即可重启
    private var textureView: TextureView? = null
    private var drawFrame: ((android.graphics.Canvas) -> Unit)? = null
    private var frameStamp: (() -> Long)? = null

    fun start(
        textureView: TextureView,
        stamp: (() -> Long)? = null,
        drawFrame: (android.graphics.Canvas) -> Unit,
    ) {
        synchronized(stateLock) {
            this.textureView = textureView
            this.drawFrame = drawFrame
            this.frameStamp = stamp
        }
        launchLoop()
    }

    private fun launchLoop() {
        // 非阻塞地停掉旧循环：单线程 dispatcher 会串行化新旧循环，
        // 加上 generation token 校验，旧循环不可能在新循环启动后再向同一 surface 绘制。
        stop()
        if (paused.get() || !renderEnabled.get()) return
        val tv: TextureView
        val draw: (android.graphics.Canvas) -> Unit
        val stamp: (() -> Long)?
        synchronized(stateLock) {
            tv = textureView ?: return
            draw = drawFrame ?: return
            stamp = frameStamp
        }
        surfaceActive.set(true)
        val token = generation.incrementAndGet()

        synchronized(stateLock) {
            drawJob =
                renderScope.launch {
                    // 画面内容只由 FFT 数据驱动：标记没变就说明这一帧和上一帧像素完全相同，
                    // 跳过 lockCanvas 直接等下一个标记（暂停 / 频谱收敛后整段零绘制）。
                    var lastStamp: Long? = null
                    while (
                        isActive &&
                        surfaceActive.get() &&
                        generation.get() == token &&
                        renderEnabled.get()
                    ) {
                        val currentStamp = stamp?.invoke()
                        if (currentStamp != null && currentStamp == lastStamp) {
                            delay(IDLE_RENDER_DELAY_MS)
                            continue
                        }

                        val canvas =
                            try {
                                tv.lockCanvas(null)
                            } catch (e: IllegalStateException) {
                                Timber
                                    .tag("FluidMusicBackground")
                                    .w(e, "TextureView lockCanvas failed, stopping render loop")
                                break
                            }

                        if (canvas == null) {
                            delay(RENDER_FRAME_DELAY_MS)
                            continue
                        }

                        var shouldContinue = true
                        try {
                            if (!surfaceActive.get() || generation.get() != token) {
                                shouldContinue = false
                            } else {
                                draw(canvas)
                                lastStamp = currentStamp
                            }
                        } finally {
                            try {
                                tv.unlockCanvasAndPost(canvas)
                            } catch (e: IllegalStateException) {
                                Timber
                                    .tag("FluidMusicBackground")
                                    .w(
                                        e,
                                        "TextureView unlockCanvasAndPost failed, stopping render loop",
                                    )
                                shouldContinue = false
                            }
                        }

                        if (!shouldContinue) {
                            break
                        }

                        delay(RENDER_FRAME_DELAY_MS)
                    }
                }
        }
    }

    /** 切后台：暂停渲染，保留 surface 引用，回前台可无缝 resume。 */
    fun pause() {
        paused.set(true)
        stop()
    }

    /** 回前台：若之前处于暂停态则重启循环。 */
    fun resume() {
        if (!paused.getAndSet(false)) return
        launchLoop()
    }

    /** 场景不可见时冻结最后一帧；重新可见时恢复渲染。 */
    fun setEnabled(enabled: Boolean) {
        if (renderEnabled.getAndSet(enabled) == enabled) return
        if (enabled) {
            if (!paused.get()) launchLoop()
        } else {
            stop()
        }
    }

    /**
     * 非阻塞停止：翻转标志并 cancel job，但不 join。
     * 主线程路径（start / release / pause）用它，避免被渲染线程正卡在 lockCanvas 上拖住。
     */
    private fun stop() {
        surfaceActive.set(false)
        generation.incrementAndGet()
        synchronized(stateLock) {
            drawJob?.cancel()
            drawJob = null
        }
    }

    /**
     * surface 销毁路径专用：必须等渲染线程真正停手再返回 true，否则系统释放 SurfaceTexture 后
     * 渲染线程可能触到已释放的 surface。此处发生在 surface 已在销毁中，lockCanvas 会快速失败，
     * join 几乎不阻塞。
     */
    fun onSurfaceDestroyed() {
        val job =
            synchronized(stateLock) {
                surfaceActive.set(false)
                generation.incrementAndGet()
                val j = drawJob
                drawJob = null
                textureView = null
                drawFrame = null
                j
            }
        job?.cancel()
        if (job != null) {
            runBlocking { job.join() }
        }
    }

    fun release() {
        stop()
        synchronized(stateLock) {
            textureView = null
            drawFrame = null
        }
        renderScope.coroutineContext.cancel()
        renderDispatcher.close()
    }
}

/** 线程安全数据持有者，供 TopGlowBackground 绘制线程读取 */
private class TopGlowHolder {
    @Volatile
    var feed: FftFeed? = null

    @Volatile
    var colorA: Int = android.graphics.Color.BLUE

    @Volatile
    var colorB: Int = android.graphics.Color.TRANSPARENT

    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val rectF = RectF()

    // 渐变 shader 每帧重建会产生一次 native 分配（60fps 即每秒 60 个），
    // 而它只取决于画布尺寸与两个颜色，实测这两者在播放期间长期不变，缓存即可。
    var shader: LinearGradient? = null
    var shaderWidth = Float.NaN
    var shaderHeight = Float.NaN
    var shaderColorA = 0
    var shaderColorB = 0

    fun shaderFor(
        width: Float,
        height: Float,
    ): LinearGradient {
        val cached = shader
        if (cached != null &&
            width == shaderWidth &&
            height == shaderHeight &&
            colorA == shaderColorA &&
            colorB == shaderColorB
        ) {
            return cached
        }
        val created = LinearGradient(0f, 0f, width, height, colorA, colorB, Shader.TileMode.CLAMP)
        shader = created
        shaderWidth = width
        shaderHeight = height
        shaderColorA = colorA
        shaderColorB = colorB
        return created
    }
}

@Composable
private fun TopGlowBackground(
    modifier: Modifier,
    feed: FftFeed,
    coverColor: Color,
    enabled: Boolean,
) {
    val holder = remember { TopGlowHolder() }
    val renderLoop = remember { TextureViewRenderLoop("TopGlow-Renderer") }

    // 只在颜色 / 可见性变化时执行：FFT 逐帧数据走 feed，不进快照，因此这里不再逐帧触发
    SideEffect {
        renderLoop.setEnabled(enabled)
        holder.feed = feed
        val luminance = calculateLuminance(coverColor)
        val hueShift = if (luminance < 0.5f) 24f else -24f
        holder.colorA = shiftHue(coverColor, hueShift).copy(alpha = 0.85f).toArgb()
        holder.colorB = shiftHue(coverColor, hueShift * 1.6f).copy(alpha = 0.2f).toArgb()
    }

    // 切后台暂停渲染、回前台恢复；组合销毁时释放
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, renderLoop) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> renderLoop.pause()
                    Lifecycle.Event.ON_START -> renderLoop.resume()
                    else -> {}
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            renderLoop.release()
        }
    }

    AndroidView(
        modifier = modifier.blur(45.dp),
        factory = { ctx ->
            TextureView(ctx).also { tv ->
                tv.isOpaque = false
                tv.surfaceTextureListener =
                    object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                            softenSurfaceForLegacyBlur(surface, width, height)
                            renderLoop.start(
                                textureView = tv,
                                stamp = { feed.stamp },
                            ) { canvas ->
                                canvas.drawColor(
                                    android.graphics.Color.TRANSPARENT,
                                    PorterDuff.Mode.CLEAR,
                                )
                                val data = feed.data
                                if (data.isEmpty()) return@start

                                val w = canvas.width.toFloat()
                                val h = canvas.height.toFloat()
                                val bandWidth = w / data.size
                                holder.paint.shader = holder.shaderFor(w, h)

                                for (index in data.indices) {
                                    val energy = data[index].coerceIn(0f, 1f)
                                    val barHeight = h * 0.8f * energy + h * 0.08f
                                    val left = index * bandWidth
                                    holder.rectF.set(
                                        left,
                                        0f,
                                        left + max(1f, bandWidth * 0.9f),
                                        barHeight,
                                    )
                                    canvas.drawRect(holder.rectF, holder.paint)
                                }
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            renderLoop.onSurfaceDestroyed()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
                    }
            }
        },
    )
}

/** 线程安全数据持有者，供 LiquidAuroraBackground 绘制线程读取 */
private class LiquidAuroraHolder {
    @Volatile
    var feed: FftFeed? = null

    val layerColorA = IntArray(3)
    val layerColorB = IntArray(3)
    val paths = Array(3) { android.graphics.Path() }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // 每层渐变只取决于画布高度与两个颜色（颜色只在换歌时变），逐帧重建纯属浪费
    val shaders = arrayOfNulls<LinearGradient>(3)
    var shaderHeight = Float.NaN

    fun shaderFor(
        layer: Int,
        height: Float,
    ): LinearGradient {
        val cached = shaders[layer]
        if (cached != null && height == shaderHeight) return cached
        val created =
            LinearGradient(
                0f,
                0f,
                0f,
                height * 0.5f,
                intArrayOf(layerColorA[layer], layerColorB[layer], layerColorB[layer]),
                null,
                Shader.TileMode.CLAMP,
            )
        shaders[layer] = created
        shaderHeight = height
        return created
    }

    fun invalidateShaders() {
        shaders.fill(null)
        shaderHeight = Float.NaN
    }
}

@Composable
private fun LiquidAuroraBackground(
    modifier: Modifier,
    feed: FftFeed,
    coverColor: Color,
    isDarkMode: Boolean?,
    enabled: Boolean,
) {
    val holder = remember { LiquidAuroraHolder() }
    val renderLoop = remember { TextureViewRenderLoop("LiquidAurora-Renderer") }

    SideEffect {
        renderLoop.setEnabled(enabled)
        holder.feed = feed

        val alpha = if (isDarkMode == true) 0.9f else 0.75f
        for (layer in 0 until 3) {
            val colorA = shiftHue(coverColor, layer * 18f + 120f)
            val colorB = shiftHue(coverColor, layer * -14f - 116f)
            holder.layerColorA[layer] = colorA.copy(alpha = (alpha - layer * 0.2f)).toArgb()
            holder.layerColorB[layer] =
                colorB.copy(alpha = (alpha - layer * 0.3f).coerceAtLeast(0.1f)).toArgb()
        }
        holder.invalidateShaders()
    }

    // 切后台暂停渲染、回前台恢复；组合销毁时释放
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, renderLoop) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> renderLoop.pause()
                    Lifecycle.Event.ON_START -> renderLoop.resume()
                    else -> {}
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            renderLoop.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).also { tv ->
                tv.isOpaque = true
                tv.surfaceTextureListener =
                    object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                            softenSurfaceForLegacyBlur(surface, width, height)
                            renderLoop.start(
                                textureView = tv,
                                stamp = { feed.stamp },
                            ) { canvas ->
                                canvas.drawColor(
                                    android.graphics.Color.TRANSPARENT,
                                    PorterDuff.Mode.CLEAR,
                                )
                                val data = feed.data
                                if (data.isEmpty()) return@start

                                val w = canvas.width.toFloat()
                                val h = canvas.height.toFloat()
                                val layers = 3
                                val chunkSize = (data.size / layers).coerceAtLeast(1)
                                // 相位在这里按时间推进：以前靠「每帧重组」顺带刷新 holder.phase，
                                // 现在组合体已与帧解耦，必须由绘制线程自己走，否则波浪会定格。
                                val phase = (System.currentTimeMillis() % 20_000L) / 20_000f * 360f

                                repeat(layers) { layer ->
                                    val startIndex = layer * chunkSize
                                    val endIndex = min(data.size, startIndex + chunkSize)
                                    if (startIndex >= endIndex) return@repeat

                                    val path = holder.paths[layer]
                                    path.reset()
                                    path.moveTo(0f, 0f)

                                    val steps = endIndex - startIndex
                                    val amplitude = h * (0.28f - layer * 0.05f)
                                    val phaseShift =
                                        (phase + layer * 45f) * (PI / 180.0)

                                    for (index in 0 until steps) {
                                        val progress =
                                            if (steps == 1) {
                                                0f
                                            } else {
                                                index / (steps - 1f)
                                            }
                                        val energy = data[startIndex + index].coerceIn(0f, 1f)
                                        val wave =
                                            sin(progress * 6f + phaseShift).toFloat()
                                        val y =
                                            h * 0.35f -
                                                amplitude * energy -
                                                amplitude * 0.2f * wave
                                        path.lineTo(progress * w, y)
                                    }

                                    path.lineTo(w, 0f)
                                    path.close()

                                    holder.paint.shader = holder.shaderFor(layer, h)
                                    canvas.drawPath(path, holder.paint)
                                }
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            renderLoop.onSurfaceDestroyed()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
                    }
            }
        },
    )
}

/**
 * 计算颜色亮度（感知亮度）
 */
private fun calculateLuminance(color: Color): Float = 0.299f * color.red + 0.587f * color.green + 0.114f * color.blue

/**
 * 色相偏移辅助函数
 * 简化版本：通过RGB分量旋转实现
 */
private fun shiftHue(
    color: Color,
    degrees: Float,
): Color {
    val amount = degrees / 360f

    // 简单的颜色偏移算法
    val r = color.red
    val g = color.green
    val b = color.blue

    return when {
        amount > 0 ->
            Color(
                red = (r + amount * (1 - r)).coerceIn(0f, 1f),
                green = (g - amount * g * 0.5f).coerceIn(0f, 1f),
                blue = (b + amount * (1 - b) * 0.5f).coerceIn(0f, 1f),
                alpha = color.alpha,
            )

        else ->
            Color(
                red = (r + amount * r * 0.5f).coerceIn(0f, 1f),
                green = (g - amount * (1 - g)).coerceIn(0f, 1f),
                blue = (b + amount * (1 - b)).coerceIn(0f, 1f),
                alpha = color.alpha,
            )
    }
}
