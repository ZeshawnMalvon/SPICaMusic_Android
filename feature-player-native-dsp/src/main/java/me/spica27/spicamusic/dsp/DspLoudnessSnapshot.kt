package me.spica27.spicamusic.dsp

/**
 * 响度链路的实时快照，供自检 / 排障使用。
 *
 * Kotlin 只知道「下发了什么」，实际有没有用上要看引擎：[appliedGainDb] 直接取自
 * 原生侧当前生效的增益。两者对不上就是链路断了（开关没到、参考响度没到、
 * 或者这块 PCM 根本没进 DSP）。
 */
data class DspLoudnessSnapshot(
    val available: Boolean = false,
    val configured: Boolean = false,
    val enabled: Boolean = false,
    val targetLufs: Float = 0f,
    /** 当前曲目的参考响度；0 = 没有标签值，引擎退回实时计量。 */
    val trackLufs: Float = 0f,
    /** 引擎实际施加的增益（dB）；null = 引擎没在跑响度（未开 / 未配置 / 没有参考值）。 */
    val appliedGainDb: Float? = null,
    /**
     * 峰值保护当前施加的衰减（dB，≤0）；null = 没在跑响度。
     *
     * 零前瞻限幅逐帧比较峰值，正增益在母带已经顶到满刻度时会被整块削回去。
     * 只看 [appliedGainDb] 会误以为「已经加了 3dB」，所以要连这个一起看。
     */
    val peakProtectionDb: Float? = null,
) {
    /** 真正落在音频上的净增益：想加的 + 被削的。 */
    val netGainDb: Float?
        get() {
            val gain = appliedGainDb ?: return null
            return gain + (peakProtectionDb ?: 0f)
        }
}
