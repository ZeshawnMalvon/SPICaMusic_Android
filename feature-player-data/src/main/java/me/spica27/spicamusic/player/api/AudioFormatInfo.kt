package me.spica27.spicamusic.player.api

/**
 * 当前曲目的音频规格：**音源侧**（容器 / 解码器输入）+ **输出侧**（真正送进 AudioTrack 的 PCM）。
 *
 * 两段分开存，是因为它们经常不一样：FLAC 24bit/96kHz 的源，经过 float 输出、
 * 原生 DSP（EQ / 响度 / 环绕）之后，送进 AudioTrack 的实际是 32bit float 的 PCM；
 * 设备只支持 48kHz 时混音层还会再重采样。界面要能同时说清「源是什么」和
 * 「现在以什么规格输出」，不能混成一个数。
 *
 * 所有字段取 0 / null 表示未知（还没 prepare、播放器未上报、或远端流的格式解析不出）。
 */
data class AudioFormatInfo(
    /** 音源编码的展示名，如 FLAC / MP3 / AAC；未知为 null */
    val codec: String? = null,
    /** 音源采样率（Hz） */
    val sourceSampleRate: Int = 0,
    val sourceChannels: Int = 0,
    /** 音源位深；压缩格式通常拿不到，需要曲库标签补充 */
    val sourceBitDepth: Int = 0,
    /** 音源比特率（bps） */
    val sourceBitrate: Int = 0,
    /** 输出 PCM 采样率（Hz） */
    val outputSampleRate: Int = 0,
    val outputChannels: Int = 0,
    /** 输出 PCM 位深：16 / 24 / 32 */
    val outputBitDepth: Int = 0,
    /** 输出是否为 float PCM（32bit float） */
    val outputFloat: Boolean = false,
    /** 原生 DSP 是否真的接管了这段 PCM（动态库缺失 / 非线性 PCM 时为 false） */
    val dspActive: Boolean = false,
) {
    val hasSource: Boolean
        get() = codec != null || sourceSampleRate > 0 || sourceChannels > 0

    val hasOutput: Boolean
        get() = outputSampleRate > 0 || outputChannels > 0

    val isEmpty: Boolean
        get() = !hasSource && !hasOutput
}
