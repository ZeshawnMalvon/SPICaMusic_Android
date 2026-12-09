package me.spica27.spicamusic.player.api

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.StateFlow
import me.spica27.spicamusic.dsp.DspLoudnessSnapshot

/**
 * 音乐播放器接口
 * 定义播放器的核心功能
 */
interface IMusicPlayer {
    /**
     * 播放模式 Flow
     */
    val playMode: StateFlow<PlayMode>

    /**
     * 播放速度 Flow（0.5x ~ 2.0x）
     */
    val playbackSpeed: StateFlow<Float>

    /**
     * 记忆播放：启动后是否自动继续播放上次的歌曲
     */
    val resumeOnStart: StateFlow<Boolean>

    /**
     * 设置播放速度。变速不影响音调补偿之外的任何音效参数。
     * @param speed 0.5 ~ 2.0，超出范围会被夹取
     */
    fun setPlaybackSpeed(speed: Float)

    /**
     * 设置记忆播放启动后是否自动继续
     */
    fun setResumeOnStart(enabled: Boolean)

    /**
     * 播放完成后暂停状态
     */
    val pauseWhenCompletion: StateFlow<Boolean>

    /**
     * 是否正在播放
     */
    val isPlaying: StateFlow<Boolean>

    /**
     * 睡眠定时器状态；无定时器时为 null。
     */
    val sleepTimer: StateFlow<SleepTimerState?>

    /**
     * 当前播放的媒体项
     */
    val currentMediaItem: StateFlow<MediaItem?>

    /**
     * 当前媒体元数据
     */
    val currentMediaMetadata: StateFlow<MediaMetadata?>

    /**
     * 当前播放列表元数据
     */
    val currentPlaylistMetadata: StateFlow<MediaMetadata?>

    /**
     * 当前播放时长
     */
    val currentDuration: StateFlow<Long>

    /**
     * 当前播放列表
     */
    val currentTimelineItems: StateFlow<List<MediaItem>>

    /**
     * 当前媒体项在 [currentTimelineItems] 中的索引；没有时为 -1
     */
    val currentMediaItemIndex: StateFlow<Int>

    /**
     * 当前播放位置（毫秒）
     */
    val currentPosition: Long

    /**
     * FFT 频谱处理器
     */
    val fftProcessor: IFFTProcessor

    /**
     * 当前曲目的音频规格：音源编码 / 采样率 / 声道 + 实际输出 PCM 规格。
     *
     * 切歌后到新曲目 prepare 完成之间为空 [AudioFormatInfo]；界面据此决定显示与否。
     */
    val audioFormat: StateFlow<AudioFormatInfo>

    /**
     * 响度链路的实时快照（开关 / 目标 / 当前曲目参考响度 / 引擎实际增益）。
     *
     * 只给自检与排障用：Kotlin 侧看到的"已下发"和引擎实际的"用上了"是两回事，
     * 飞牛响度问题就卡在这一步 —— 有标签值却听不出变化时，先看这里的增益。
     */
    fun dspLoudnessSnapshot(): DspLoudnessSnapshot

    /**
     * 包装所有解码器共用的 PCM 输出，接入 FFT、EQ 和响度处理。
     */
    @OptIn(UnstableApi::class)
    fun wrapAudioSink(audioSink: AudioSink): AudioSink

    /**
     * DSP 总旁路（诊断用）：true = 全部音效直通，PCM 不进原生引擎。
     * 用来在车机上对比「有 DSP / 无 DSP」的 CPU 占用；不改变各音效的持久设置。
     */
    fun setDspBypassed(enabled: Boolean)

    /**
     * 初始化播放器
     */
    fun init()

    /**
     * 执行播放器操作
     */
    fun doAction(action: PlayerAction)

    /**
     * 设置睡眠定时器。到期后暂停当前播放并保留播放位置和播放列表。
     *
     * 定时器按真实经过时间倒计时，即使应用退到后台或当前播放被手动暂停也不会暂停计时。
     * @throws IllegalArgumentException 当 durationMs 小于等于 0 时
     */
    fun setSleepTimer(durationMs: Long)

    /**
     * 取消当前睡眠定时器。
     */
    fun cancelSleepTimer()

    /**
     * 判断指定媒体项是否正在播放
     */
    fun isItemPlaying(mediaId: String): Boolean

    /**
     * 释放播放器资源
     */
    fun release()

    // ==================== 音效控制 ====================

    /**
     * 设置均衡器开关
     */
    fun setEQEnabled(enabled: Boolean)

    /**
     * 设置均衡器频段增益
     * @param band 频段索引 (0-9)
     * @param gainDb 增益值（-12.0～+12.0 dB）
     */
    fun setEQBandGain(band: Int, gainDb: Float)

    /**
     * 设置所有均衡器频段
     * @param gains 10个频段的增益数组
     */
    fun setAllEQBands(gains: FloatArray)

    /**
     * 设置响度归一化开关
     *
     * 播放链路使用 EBU R128/LUFS 测量驱动实时 AGC，并在输出端做峰值保护。
     * 目标是平滑曲内/曲间的感知响度，不改变 Media3 协商的 PCM 格式。
     */
    fun setLoudnessNormalizationEnabled(enabled: Boolean)

    /**
     * 设置响度归一化的目标响度（LUFS）
     *
     * 常用值：-14（Spotify/YouTube）、-18（ReplayGain 传统参考）、-23（EBU R128 广播标准）。
     * 因为库里存的是各曲的积分响度而非增益，改这个值不需要重新扫描。
     */
    fun setLoudnessTargetLufs(targetLufs: Float)

    /**
     * 设置混响开关
     *
     * 由原生 DSP 实现（Freeverb 风格梳状+全通网络），动态库不可用时静默旁路。
     */
    fun setReverbEnabled(enabled: Boolean)

    /**
     * 设置混响湿度（湿声强度）
     * @param wet 0～1，0 为干声直通；湿声在响度归一化之前叠加，峰值保护仍然有效
     */
    fun setReverbWet(wet: Float)

    /**
     * 设置混响阻尼
     * @param damping 0～1，反馈回路一阶低通系数，越大高频衰减越快、尾音越闷
     */
    fun setReverbDamping(damping: Float)

    /**
     * 设置混响声场
     * @param width 0～1，湿声立体声交叉混合比例，0 为单声道化，1 为最宽
     */
    fun setReverbWidth(width: Float)

    /**
     * 设置空间音效开关
     *
     * 虚拟环绕：交叉馈送 + 中侧展宽，由原生 DSP 实现，动态库不可用时静默旁路。
     * 仅对立体声及以上声道数生效，单声道内容不受影响。
     */
    fun setSpatialEnabled(enabled: Boolean)

    /**
     * 设置空间音效强度
     * @param amount 0～1，同时控制交叉馈送与中侧展宽的比例；输出仍受响度归一化与峰值保护约束
     */
    fun setSpatialAmount(amount: Float)

    /**
     * 设置人声增强开关
     *
     * 只提升左右中置分量（L+R）里 2.6kHz 的存在感，并把增量等量加回左右，
     * 因此声像不变、伴奏不会被整体抬高。由原生 DSP 实现，动态库不可用时静默旁路。
     */
    fun setVocalEnabled(enabled: Boolean)

    /**
     * 设置人声增强强度
     * @param amount 0～1，0 为不处理，1 为最大存在感提升（约 +7dB）
     */
    fun setVocalAmount(amount: Float)

    /**
     * 设置虚拟低音开关
     *
     * 把 140Hz 以下的低频整流出二次/三次谐波再叠回干声，让放不出 60Hz 的
     * 小扬声器也能「听到」低频。只在原信号本身有低频时产生谐波。
     */
    fun setBassEnabled(enabled: Boolean)

    /**
     * 设置虚拟低音强度
     * @param amount 0～1，0 为不处理，1 为最大谐波混合量；峰值由响度/限幅级兜底
     */
    fun setBassAmount(amount: Float)
}
