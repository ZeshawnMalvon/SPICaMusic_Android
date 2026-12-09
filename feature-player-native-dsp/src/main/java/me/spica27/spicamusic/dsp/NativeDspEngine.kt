package me.spica27.spicamusic.dsp

import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 基于 Rust/OxiMedia 的 FFT、EQ 和响度处理引擎。
 *
 * 输入和输出保持 Media3 协商的交错 PCM 格式。仅在原生代码内部转换为 f64，
 * 处理后按原位深和大小端顺序重新编码。动态库加载失败时，[isAvailable] 为 false，
 * 上层 Media3 适配器直接旁路，继续传递原始 PCM 数据。
 */
@UnstableApi
class NativeDspEngine : Closeable, PcmDspProcessor {

    companion object {
        private const val BAND_WAIT_TIMEOUT_MS = 250
        private const val BAND_COUNT = 31

        /** 当前 ABI 对应的 DSP 动态库加载成功时为 true。 */
        val isNativeLibraryLoaded: Boolean = runCatching {
            System.loadLibrary("spica_native_dsp")
        }.isSuccess
    }

    private val handle = AtomicLong(
        if (isNativeLibraryLoaded) nativeCreate() else 0L,
    )

    private val _bands = MutableStateFlow(FloatArray(BAND_COUNT))
    val bands: StateFlow<FloatArray> = _bands.asStateFlow()

    private val _spectrumGeneration = MutableStateFlow(0L)
    /** 频谱片段的代次，绘制层据此替换 seek 或切歌前的分析目标。 */
    val spectrumGeneration: StateFlow<Long> = _spectrumGeneration.asStateFlow()

    private val _isFftEnabled = MutableStateFlow(false)
    val isFftEnabled: StateFlow<Boolean> = _isFftEnabled.asStateFlow()

    override val isAvailable: Boolean
        get() = handle.get() != 0L

    private val stateLock = Any()
    // 音频处理和 UI 参数发布可以并发进行。
    // 释放资源时独占写锁，等待所有 JNI 读操作结束后再销毁句柄。
    private val nativeLifecycle = ReentrantReadWriteLock()
    private val eqGains = FloatArray(10)
    private var eqEnabled = false
    private var loudnessEnabled = false
    private var targetLufs = -14f
    /** 当前曲目的预分析整曲响度；0 表示没分析过，退回实时计量。 */
    private var trackLufs = 0f
    private var reverbEnabled = false
    private var reverbWet = 0f
    private var reverbDamping = 0.2f
    private var reverbWidth = 0.7f
    private var spatialEnabled = false
    private var spatialAmount = 0f
    private var vocalEnabled = false
    private var vocalAmount = 0f
    private var bassEnabled = false
    private var bassAmount = 0f
    @Volatile private var playbackActive = false
    @Volatile private var configured = false
    @Volatile private var lastBandSequence = 0L
    @Volatile private var bandStateGeneration = 0L
    @Volatile private var closing = false
    private var pollBuffer = FloatArray(BAND_COUNT)

    // 必须声明在 bandReader 之前，否则其初始化会覆盖线程工厂写入的值。
    @Volatile private var bandReaderThread: Thread? = null
    private val bandReader: ExecutorService? = if (isAvailable) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Native-DSP-Bands").apply {
                priority = Thread.NORM_PRIORITY
                bandReaderThread = this
            }
        }.also { executor ->
            executor.execute(::readBandsLoop)
        }
    } else {
        null
    }

    /** 配置新的 Media3 PCM 音频流，必须在调用 [process] 前完成。 */
    override fun configure(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        maxFrames: Int,
        channelMask: Int,
    ): Boolean {
        // 重建原生引擎会停止旧 FFT 线程并分配缓冲区，放在 stateLock 之外，
        // 避免主线程的 EQ 和频谱操作在切歌时被阻塞；生命周期读锁保证句柄不被释放。
        val success = nativeLifecycle.read {
            val currentHandle = handle.get()
            currentHandle != 0L && nativeConfigure(
                currentHandle, sampleRate, channelCount, encoding,
                maxFrames.coerceAtLeast(1),
                channelMask,
            )
        }
        synchronized(stateLock) {
            bandStateGeneration++
            configured = success && handle.get() != 0L
            clearSpectrumLocked()
            if (configured) wakeBandReader()
            return configured
        }
    }

    /** 将一块交错 PCM 数据处理后写入 [output]，输入和输出都必须是直接缓冲区。 */
    override fun process(input: ByteBuffer, output: ByteBuffer, byteCount: Int): Int {
        nativeLifecycle.read {
            val currentHandle = handle.get()
            if (currentHandle == 0L || !configured || byteCount < 0 ||
                input.position() < 0 || output.position() < 0 ||
                input.remaining() < byteCount || output.remaining() < byteCount ||
                !input.isDirect || !output.isDirect
            ) return -1
            return nativeProcess(
                currentHandle, input, output, input.position(), output.position(), byteCount,
            )
        }
    }

    fun setEqEnabled(enabled: Boolean) {
        synchronized(stateLock) { eqEnabled = enabled; publishParameters() }
    }

    fun setEqBandGain(band: Int, gainDb: Float) {
        if (band !in eqGains.indices) return
        synchronized(stateLock) {
            eqGains[band] = gainDb.coerceIn(-12f, 12f)
            publishParameters()
        }
    }

    fun setAllEqBands(gains: FloatArray) {
        if (gains.size != eqGains.size) return
        synchronized(stateLock) {
            for (i in eqGains.indices) eqGains[i] = gains[i].coerceIn(-12f, 12f)
            publishParameters()
        }
    }

    fun setLoudnessEnabled(enabled: Boolean) {
        synchronized(stateLock) { loudnessEnabled = enabled; publishParameters() }
    }

    fun setTargetLufs(target: Float) {
        synchronized(stateLock) {
            targetLufs = target.coerceIn(-40f, 0f)
            publishParameters()
        }
    }

    /**
     * 下发当前曲目的参考响度（LUFS，来自文件里的 ReplayGain 标签）。
     *
     * 有效值时响度归一化走静态增益：切歌那一块就落在目标电平上，
     * 不必等瞬时响度表的 400ms 窗口。传 0（或 NaN）表示这首歌没有标签值，
     * 退回实时计量。
     */
    fun setTrackLufs(lufs: Float) {
        val value = if (lufs.isFinite()) lufs else 0f
        synchronized(stateLock) {
            if (trackLufs == value) return
            trackLufs = value
            publishParameters()
        }
    }

    /**
     * 响度链路的实时快照：自检与排障用。
     *
     * 原生调用是 try-lock（音频线程正在出声时返回 -1），所以这里拿不到增益不算异常，
     * 重试一次或下一次自检就有了。
     */
    fun loudnessSnapshot(): DspLoudnessSnapshot {
        synchronized(stateLock) {
            val handleValue = handle.get()
            val running = handleValue != 0L && configured && loudnessEnabled
            val gainLinear =
                if (running) {
                    runCatching { nativeLoudnessGain(handleValue) }.getOrDefault(-1.0)
                } else {
                    -1.0
                }
            val protectionLinear =
                if (running) {
                    runCatching { nativePeakProtection(handleValue) }.getOrDefault(-1.0)
                } else {
                    -1.0
                }
            return DspLoudnessSnapshot(
                available = handleValue != 0L,
                configured = configured,
                enabled = loudnessEnabled,
                targetLufs = targetLufs,
                trackLufs = trackLufs,
                appliedGainDb = gainLinear.takeIf { it > 0.0 && it.isFinite() }?.let(::linearToDb),
                peakProtectionDb =
                    protectionLinear
                        .takeIf { it >= 0.0 && it.isFinite() }
                        ?.let(::linearToDb)
                        ?.coerceAtMost(0f),
            )
        }
    }

    private fun linearToDb(value: Double): Float =
        if (value <= 1e-6) -120f else (20.0 * kotlin.math.ln(value) / kotlin.math.ln(10.0)).toFloat()

    /** 混响开关；仅在原生引擎可用时生效。 */
    fun setReverbEnabled(enabled: Boolean) {
        synchronized(stateLock) { reverbEnabled = enabled; publishParameters() }
    }

    /** 混响湿度（湿声强度）0~1，0 表示干声直通。 */
    fun setReverbWet(wet: Float) {
        synchronized(stateLock) {
            reverbWet = if (wet.isFinite()) wet.coerceIn(0f, 1f) else 0f
            publishParameters()
        }
    }

    /** 混响阻尼 0~1，越大高频衰减越快、尾音越闷。 */
    fun setReverbDamping(damping: Float) {
        synchronized(stateLock) {
            reverbDamping = if (damping.isFinite()) damping.coerceIn(0f, 0.95f) else 0.2f
            publishParameters()
        }
    }

    /** 混响声场 0~1，0 为单声道化，1 为最宽立体声展宽。 */
    fun setReverbWidth(width: Float) {
        synchronized(stateLock) {
            reverbWidth = if (width.isFinite()) width.coerceIn(0f, 1f) else 0.7f
            publishParameters()
        }
    }

    /** 空间音效开关；仅在原生引擎可用且流为立体声及以上时生效。 */
    fun setSpatialEnabled(enabled: Boolean) {
        synchronized(stateLock) { spatialEnabled = enabled; publishParameters() }
    }

    /** 空间音效强度 0~1，控制交叉馈送与中侧展宽的整体比例。 */
    fun setSpatialAmount(amount: Float) {
        synchronized(stateLock) {
            spatialAmount = if (amount.isFinite()) amount.coerceIn(0f, 1f) else 0f
            publishParameters()
        }
    }

    /** 人声增强开关；只作用于左右中置分量，声像不变。 */
    fun setVocalEnabled(enabled: Boolean) {
        synchronized(stateLock) { vocalEnabled = enabled; publishParameters() }
    }

    /** 人声增强强度 0~1，控制 2.6kHz 存在感的提升量。 */
    fun setVocalAmount(amount: Float) {
        synchronized(stateLock) {
            vocalAmount = if (amount.isFinite()) amount.coerceIn(0f, 1f) else 0f
            publishParameters()
        }
    }

    /** 虚拟低音开关；仅在原生引擎可用时生效。 */
    fun setBassEnabled(enabled: Boolean) {
        synchronized(stateLock) { bassEnabled = enabled; publishParameters() }
    }

    /** 虚拟低音强度 0~1，控制低频谐波的混合量。 */
    fun setBassAmount(amount: Float) {
        synchronized(stateLock) {
            bassAmount = if (amount.isFinite()) amount.coerceIn(0f, 1f) else 0f
            publishParameters()
        }
    }

    fun enableFft() {        _isFftEnabled.value = true
        synchronized(stateLock) {
            handle.get().takeIf { it != 0L }?.let { nativeSetFftEnabled(it, true) }
        }
        wakeBandReader()
    }

    fun disableFft() {
        _isFftEnabled.value = false
        synchronized(stateLock) {
            bandStateGeneration++
            handle.get().takeIf { it != 0L }?.let { nativeSetFftEnabled(it, false) }
            clearSpectrumLocked()
        }
    }

    fun setPlaybackActive(active: Boolean) {
        playbackActive = active
        synchronized(stateLock) {
            if (!active) bandStateGeneration++
            handle.get().takeIf { it != 0L }?.let { nativeSetPlaybackActive(it, active) }
            if (!active) {
                clearSpectrumLocked()
            }
        }
        if (active) wakeBandReader()
    }

    override fun reset() {
        synchronized(stateLock) {
            bandStateGeneration++
            handle.get().takeIf { it != 0L }?.let { nativeReset(it) }
            clearSpectrumLocked()
        }
    }

    /** 只清理频谱，播放器事件不能在音频线程外重置 EQ 或响度状态。 */
    fun resetFft() {
        synchronized(stateLock) {
            bandStateGeneration++
            handle.get().takeIf { it != 0L }?.let { nativeResetFft(it) }
            clearSpectrumLocked()
        }
    }

    /** 先发布空频谱，再发布代次；消费者读取新代次时不会看到旧片段数据。 */
    private fun clearSpectrumLocked() {
        lastBandSequence = 0L
        _bands.value = FloatArray(BAND_COUNT)
        _spectrumGeneration.value = bandStateGeneration
    }

    private fun wakeBandReader() {
        bandReaderThread?.let(LockSupport::unpark)
    }

    private fun publishParameters() {
        val currentHandle = handle.get()
        if (currentHandle != 0L) {
            nativeSetParameters(
                currentHandle,
                eqGains,
                eqEnabled,
                loudnessEnabled,
                targetLufs,
                trackLufs,
                _isFftEnabled.value,
                reverbEnabled,
                reverbWet,
                reverbDamping,
                reverbWidth,
                spatialEnabled,
                spatialAmount,
                vocalEnabled,
                vocalAmount,
                bassEnabled,
                bassAmount,
            )
        }
    }

    private fun readBandsLoop() {
        while (!closing && !Thread.currentThread().isInterrupted) {
            val currentHandle = handle.get()
            if (currentHandle == 0L) return

            if (!configured || !_isFftEnabled.value || !playbackActive) {
                // 空闲时不轮询：configure、enableFft、setPlaybackActive(true) 会 unpark，
                // close 的 shutdownNow 会中断 park。先到的 unpark 留有许可，不会丢失。
                LockSupport.park(this)
                continue
            }

            val generation = bandStateGeneration
            val observedSequence = lastBandSequence
            val sequence = nativeLifecycle.read {
                if (handle.get() != currentHandle) {
                    0L
                } else {
                    nativeAwaitBands(
                        currentHandle,
                        observedSequence,
                        pollBuffer,
                        BAND_WAIT_TIMEOUT_MS,
                    )
                }
            }
            if (sequence == 0L || sequence == observedSequence) continue

            synchronized(stateLock) {
                if (closing || handle.get() != currentHandle ||
                    generation != bandStateGeneration || !configured ||
                    !_isFftEnabled.value || !playbackActive ||
                    sequence == lastBandSequence
                ) return@synchronized

                lastBandSequence = sequence
                // StateFlow 消费方可能持有数组引用，因此发布副本，
                // 避免下一次原生等待复用 pollBuffer 时修改已发布的数据。
                _bands.value = pollBuffer.copyOf()
            }
        }
    }

    override fun close() {
        closing = true
        val currentHandle =
            synchronized(stateLock) {
                bandStateGeneration++
                configured = false
                clearSpectrumLocked()
                handle.getAndSet(0L).also { value ->
                    // 关闭 FFT 会重置并唤醒原生等待，
                    // 使读取线程立即感知关闭状态，无需等到超时。
                    if (value != 0L) nativeSetFftEnabled(value, false)
                }
            }
        bandReader?.shutdownNow()
        bandReader?.awaitTermination(
            BAND_WAIT_TIMEOUT_MS.toLong() + 250L,
            TimeUnit.MILLISECONDS,
        )
        nativeLifecycle.write {
            if (currentHandle != 0L) nativeRelease(currentHandle)
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeConfigure(
        handle: Long, sampleRate: Int, channels: Int, encoding: Int, maxFrames: Int, channelMask: Int,
    ): Boolean
    private external fun nativeProcess(
        handle: Long, input: ByteBuffer, output: ByteBuffer,
        inputPosition: Int, outputPosition: Int, byteCount: Int,
    ): Int
    private external fun nativeSetParameters(
        handle: Long, gains: FloatArray?, eqEnabled: Boolean,
        loudnessEnabled: Boolean, targetLufs: Float, trackLufs: Float, fftEnabled: Boolean,
        reverbEnabled: Boolean, reverbWet: Float, reverbDamping: Float, reverbWidth: Float,
        spatialEnabled: Boolean, spatialAmount: Float,
        vocalEnabled: Boolean, vocalAmount: Float,
        bassEnabled: Boolean, bassAmount: Float,
    )
    private external fun nativeSetFftEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetPlaybackActive(handle: Long, active: Boolean)
    private external fun nativeAwaitBands(
        handle: Long,
        afterSequence: Long,
        output: FloatArray,
        timeoutMs: Int,
    ): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeResetFft(handle: Long)
    private external fun nativeRelease(handle: Long)

    /** 引擎实际施加的响度增益（线性）；-1 = 没有引擎或响度未开。 */
    private external fun nativeLoudnessGain(handle: Long): Double

    /** 峰值保护当前施加的衰减（线性，1.0 = 没削）；-1 = 没在跑响度。 */
    private external fun nativePeakProtection(handle: Long): Double
}
