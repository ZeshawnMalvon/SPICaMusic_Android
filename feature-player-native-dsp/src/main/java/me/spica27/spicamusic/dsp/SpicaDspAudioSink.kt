package me.spica27.spicamusic.dsp

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 送往下游（AudioTrack）的 PCM 规格快照。
 *
 * 这是**解码 + 音效之后**实际要写进音频设备的格式，不是文件里的格式：
 * 同一首 24bit/96kHz 的 FLAC，这里可能是 32bit float / 96kHz / 2ch。
 */
data class SinkOutputFormat(
    val sampleRate: Int,
    val channelCount: Int,
    val pcmEncoding: Int,
    /** 原生 DSP 是否真的接管了这段 PCM（false = 直通） */
    val dspActive: Boolean,
)

/**
 * 在 DefaultAudioSink 进行整数或浮点格式转换前执行 DSP。
 * 下游暂时无法继续接收数据时保留已处理的数据块，重试时直接复用，避免重复处理。
 */
@UnstableApi
class SpicaDspAudioSink(
    sink: AudioSink,
    private val engine: PcmDspProcessor,
    /**
     * 每次 configure 后上报实际输出规格，供播放界面展示。
     * 在播放线程上调用，实现里只做 StateFlow 赋值这类轻量操作。
     */
    private val onConfigured: ((SinkOutputFormat) -> Unit)? = null,
) : ForwardingAudioSink(sink) {
    private var configured = false
    private var sampleRate = 0
    private var frameSize = 0
    private var source: ByteBuffer? = null
    private var sourceStart = 0
    private var sourceChunkEnd = 0
    private var chunkPending = false
    private var chunkTimestampUs = 0L
    private var output = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    /**
     * DSP 总旁路开关（诊断用）：开启后每块 PCM 直接交给下游 AudioTrack，
     * 连 JNI / 原生引擎都不进，用来对比「有 DSP / 无 DSP」的车机 CPU 占用。
     * 与单个音效开关独立：此开关只做整链直通，不改变任何已保存的音效参数。
     */
    private val bypassed = AtomicBoolean(false)

    fun setBypass(enabled: Boolean) {
        if (bypassed.getAndSet(enabled) != enabled) {
            clearPending()
            engine.reset()
        }
    }

    fun isBypassed(): Boolean = bypassed.get()

    /** 原生引擎已成功配置、可在非旁路态接管 PCM。 */
    fun isDspConfigured(): Boolean = configured

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int =
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW) {
            super.getFormatSupport(format)
        } else {
            // 压缩音频直通会绕过公共 PCM 处理链，因此要求先解码为 PCM。
            AudioSink.SINK_FORMAT_UNSUPPORTED
        }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        AudioOffloadSupport.DEFAULT_UNSUPPORTED

    override fun setOffloadMode(offloadMode: Int) {
        super.setOffloadMode(AudioSink.OFFLOAD_MODE_DISABLED)
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        super.configure(audioSinkConfig)
        clearPending()
        val format = audioSinkConfig.format
        val linearPcm = format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            Util.isEncodingLinearPcm(format.pcmEncoding) && format.channelCount > 0
        sampleRate = format.sampleRate
        frameSize = if (linearPcm) Util.getPcmFrameSize(format.pcmEncoding, format.channelCount) else 0
        // 每次最多提前处理约 20 ms，避免大块 PCM 在等待写出时一直保留旧音效参数。
        val chunkFrames = (sampleRate / CHUNKS_PER_SECOND).coerceIn(1, MAX_FRAMES)
        // 原生层只接受能逐样本编解码的编码（不含大端浮点和 double），其余由 configure 拒绝后直接旁路。
        // configure 每次切歌才发生一次（不是逐帧），始终配置以便 bypass 切换时无需重新 configure。
        // 逐帧的开销全在 handleBuffer，那里由 bypassed 实时判定直接透传。
        configured = linearPcm && engine.isAvailable &&
            engine.configure(format.sampleRate, format.channelCount, format.pcmEncoding, chunkFrames, format.channelMask)
        if (configured) {
            output = ByteBuffer.allocateDirect(chunkFrames * frameSize).order(ByteOrder.nativeOrder())
            output.limit(0)
        }
        // 无论 DSP 是否接管都要上报：旁路时界面显示的是「PCM 直通」的真实规格
        onConfigured?.invoke(
            SinkOutputFormat(
                sampleRate = format.sampleRate.coerceAtLeast(0),
                channelCount = format.channelCount.coerceAtLeast(0),
                pcmEncoding = format.pcmEncoding,
                dspActive = configured && !bypassed.get(),
            ),
        )
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        // bypass 可在播放中随时切换：configured 是 configure 时的快照，这里再判一次实时开关。
        if (!configured || bypassed.get()) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (source == null) {
            source = buffer
            sourceStart = buffer.position()
        } else {
            check(source === buffer) { "Retry must retain the same input buffer" }
        }
        while (true) {
            if (chunkPending) {
                if (!super.handleBuffer(output, chunkTimestampUs, encodedAccessUnitCount)) return false
                if (output.hasRemaining()) {
                    // DefaultAudioSink 重置卡住的 AudioTrack 时会在内部 flush，丢弃当前输入后返回 true。
                    // 这里同样丢弃整块输入，并重置 DSP 状态以对齐下游的不连续点。
                    buffer.position(buffer.limit())
                    clearPending()
                    engine.reset()
                    return true
                }
                buffer.position(sourceChunkEnd)
                chunkPending = false
            }
            if (!buffer.hasRemaining()) {
                source = null
                return true
            }
            val size = minOf(buffer.remaining(), output.capacity())
            output.clear().limit(size)
            val processed = if (buffer.isDirect) engine.process(buffer, output, size) else -1
            if (processed != size) {
                // 原生处理按整块报告成功或失败；失败时复制原始字节，保证播放继续。
                output.clear().limit(size)
                val original = buffer.duplicate()
                original.limit(original.position() + size)
                output.put(original)
            }
            output.position(0).limit(size)
            chunkPending = true
            sourceChunkEnd = buffer.position() + size
            chunkTimestampUs = presentationTimeUs +
                (buffer.position() - sourceStart).toLong() / frameSize * 1_000_000L / sampleRate
        }
    }

    override fun flush() {
        clearPending()
        engine.reset()
        super.flush()
    }

    override fun handleDiscontinuity() {
        engine.reset()
        super.handleDiscontinuity()
    }

    override fun hasPendingData(): Boolean = chunkPending || super.hasPendingData()

    override fun isEnded(): Boolean = source == null && super.isEnded()

    override fun reset() {
        clearPending()
        configured = false
        engine.reset()
        super.reset()
    }

    override fun release() {
        clearPending()
        configured = false
        engine.reset()
        super.release()
    }

    private fun clearPending() {
        source = null
        chunkPending = false
        output.position(0).limit(0)
    }

    private companion object {
        const val MAX_FRAMES = 32 * 1024
        const val CHUNKS_PER_SECOND = 50
    }
}
