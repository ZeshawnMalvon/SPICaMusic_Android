package me.spica27.spicamusic.common.entity

import androidx.compose.runtime.Immutable

/**
 * 播放器进度条样式。
 */
@Immutable
sealed class ProgressBarStyle(
    val value: String,
    val name: String,
) {
    object DynamicWaveform : ProgressBarStyle(
        "dynamic_waveform",
        "动态波形",
    )

    object TimeDomainWaveform : ProgressBarStyle(
        "time_domain_waveform",
        "时域波形",
    )

    object GlowParticles : ProgressBarStyle(
        "glow_particles",
        "辉光粒子",
    )

    object Electrocardiogram : ProgressBarStyle(
        "electrocardiogram",
        "心电图",
    )

    /** 边听边沉积的频谱图：听过的时间段留下声音的形状。 */
    object Spectrogram : ProgressBarStyle(
        "spectrogram",
        "频谱图",
    )

    override fun toString(): String = name

    companion object {
        fun fromString(value: String): ProgressBarStyle =
            when (value) {
                DynamicWaveform.value -> DynamicWaveform
                TimeDomainWaveform.value -> TimeDomainWaveform
                GlowParticles.value -> GlowParticles
                Electrocardiogram.value -> Electrocardiogram
                Spectrogram.value -> Spectrogram
                else -> TimeDomainWaveform
            }

        val presets: List<ProgressBarStyle>
            get() = listOf(DynamicWaveform, TimeDomainWaveform, GlowParticles, Electrocardiogram, Spectrogram)
    }
}
