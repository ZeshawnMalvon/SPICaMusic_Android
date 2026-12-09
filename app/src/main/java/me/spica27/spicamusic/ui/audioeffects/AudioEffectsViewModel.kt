package me.spica27.spicamusic.ui.audioeffects

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.spica27.spicamusic.audioeffects.AudioEffectsApplier
import me.spica27.spicamusic.feature.settings.domain.SettingsUseCases

/**
 * 音效配置 ViewModel
 *
 * 管理 EQ 和响度归一化效果的状态，并持久化到 DataStore
 */
@Stable
class AudioEffectsViewModel(
    private val settingsUseCases: SettingsUseCases,
) : ViewModel() {
    companion object {
        /** 默认目标响度（LUFS），与 Spotify/YouTube 一致 */
        const val DEFAULT_TARGET_LUFS = -14f

        /** 可选目标响度：流媒体 / ReplayGain 传统参考 / EBU R128 广播标准 */
        val TARGET_LUFS_OPTIONS = listOf(-14f, -18f, -23f)
    }

    // EQ 默认频段（10段）
    private val defaultEqBands = List(10) { 0f }

    // EQ 开关
    val eqEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.EQ_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // EQ 频段增益值 (-12dB to +12dB)
    val eqBands: StateFlow<List<Float>> =
        settingsUseCases
            .getFloatList(SettingsUseCases.Keys.EQ_BANDS, defaultEqBands)
            .stateIn(viewModelScope, SharingStarted.Eagerly, defaultEqBands)

    // 响度归一化开关
    val loudnessNormalizationEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.LOUDNESS_NORMALIZATION_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 目标响度（LUFS），与 Rust/OxiMedia 实时增益控制的范围保持一致。
    val loudnessTargetLufs: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.LOUDNESS_TARGET_LUFS, DEFAULT_TARGET_LUFS)
            .stateIn(viewModelScope, SharingStarted.Eagerly, DEFAULT_TARGET_LUFS)

    // 混响开关
    val reverbEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.REVERB_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 混响湿度（湿声强度 0~1）
    val reverbWet: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.REVERB_WET, AudioEffectsApplier.DEFAULT_REVERB_WET)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_REVERB_WET)

    // 混响阻尼（高频衰减 0~1，越大越闷）
    val reverbDamping: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.REVERB_DAMPING, AudioEffectsApplier.DEFAULT_REVERB_DAMPING)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_REVERB_DAMPING)

    // 混响声场（立体声展宽 0~1）
    val reverbWidth: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.REVERB_WIDTH, AudioEffectsApplier.DEFAULT_REVERB_WIDTH)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_REVERB_WIDTH)

    // 空间音效开关
    val spatialEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.SPATIAL_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 空间音效强度（0~1）
    val spatialAmount: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.SPATIAL_AMOUNT, AudioEffectsApplier.DEFAULT_SPATIAL_AMOUNT)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_SPATIAL_AMOUNT)

    // 人声增强开关
    val vocalEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.VOCAL_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 人声增强强度（0~1）
    val vocalAmount: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.VOCAL_AMOUNT, AudioEffectsApplier.DEFAULT_VOCAL_AMOUNT)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_VOCAL_AMOUNT)

    // 虚拟低音开关
    val bassEnabled: StateFlow<Boolean> =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.BASS_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 虚拟低音强度（0~1）
    val bassAmount: StateFlow<Float> =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.BASS_AMOUNT, AudioEffectsApplier.DEFAULT_BASS_AMOUNT)
            .stateIn(viewModelScope, SharingStarted.Eagerly, AudioEffectsApplier.DEFAULT_BASS_AMOUNT)

    // 加载状态
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /**
     * 设置 EQ 开关
     * 只更新 DataStore，通过 Flow 监听自动应用到播放器
     */
    fun setEqEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.EQ_ENABLED, enabled)
        }
    }

    /**
     * 设置单个 EQ 频段增益
     * @param band 频段索引 (0-9)
     * @param gainDb 增益值 (-12.0 to +12.0)
     */
    fun setEqBandGain(
        band: Int,
        gainDb: Float,
    ) {
        if (band !in 0..9) return

        viewModelScope.launch {
            val newBands = eqBands.value.toMutableList()
            newBands[band] = gainDb.coerceIn(-12f, 12f)
            settingsUseCases.setFloatList(SettingsUseCases.Keys.EQ_BANDS, newBands)
        }
    }

    /**
     * 设置所有 EQ 频段增益
     */
    fun setAllEqBands(bands: List<Float>) {
        if (bands.size != 10) return

        viewModelScope.launch {
            val clampedBands = bands.map { it.coerceIn(-12f, 12f) }
            settingsUseCases.setFloatList(SettingsUseCases.Keys.EQ_BANDS, clampedBands)
        }
    }

    /**
     * 应用预设配置
     */
    fun applyPreset(preset: Preset) {
        viewModelScope.launch {
            val bands =
                when (preset) {
                    Preset.POP -> listOf(1f, 2f, 3f, 2f, 0f, -1f, -2f, -2f, 1f, 2f)
                    Preset.ROCK -> listOf(4f, 3f, 2f, 0f, -2f, -1f, 1f, 3f, 4f, 5f)
                    Preset.CLASSICAL -> listOf(3f, 2f, 0f, 0f, -2f, -2f, 0f, 1f, 2f, 3f)
                    Preset.JAZZ -> listOf(2f, 1f, 0f, 1f, 2f, 2f, 1f, 0f, 1f, 2f)
                }
            setAllEqBands(bands)
        }
    }

    /**
     * 设置响度归一化开关
     */
    fun setLoudnessNormalizationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.LOUDNESS_NORMALIZATION_ENABLED, enabled)
        }
    }

    /** 设置目标响度（LUFS）。 */
    fun setLoudnessTargetLufs(target: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.LOUDNESS_TARGET_LUFS,
                target.coerceIn(-40f, 0f),
            )
        }
    }

    /** 设置混响开关。 */
    fun setReverbEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.REVERB_ENABLED, enabled)
        }
    }

    /** 设置混响湿度（0~1）。 */
    fun setReverbWet(wet: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.REVERB_WET,
                wet.coerceIn(0f, 1f),
            )
        }
    }

    /** 设置混响阻尼（0~1）。 */
    fun setReverbDamping(damping: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.REVERB_DAMPING,
                damping.coerceIn(0f, 1f),
            )
        }
    }

    /** 设置混响声场（0~1）。 */
    fun setReverbWidth(width: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.REVERB_WIDTH,
                width.coerceIn(0f, 1f),
            )
        }
    }

    /** 设置空间音效开关。 */
    fun setSpatialEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.SPATIAL_ENABLED, enabled)
        }
    }

    /** 设置空间音效强度（0~1）。 */
    fun setSpatialAmount(amount: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.SPATIAL_AMOUNT,
                amount.coerceIn(0f, 1f),
            )
        }
    }

    /** 设置人声增强开关。 */
    fun setVocalEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.VOCAL_ENABLED, enabled)
        }
    }

    /** 设置人声增强强度（0~1）。 */
    fun setVocalAmount(amount: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(SettingsUseCases.Keys.VOCAL_AMOUNT, amount.coerceIn(0f, 1f))
        }
    }

    /** 设置虚拟低音开关。 */
    fun setBassEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.BASS_ENABLED, enabled)
        }
    }

    /** 设置虚拟低音强度（0~1）。 */
    fun setBassAmount(amount: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(SettingsUseCases.Keys.BASS_AMOUNT, amount.coerceIn(0f, 1f))
        }
    }

    /**
     * 重置所有音效到默认值
     */
    fun resetToDefaults() {
        viewModelScope.launch {
            _isLoading.value = true

            // 重置 EQ
            setEqEnabled(false)
            setAllEqBands(defaultEqBands)

            // 重置响度归一化
            setLoudnessNormalizationEnabled(false)
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.LOUDNESS_TARGET_LUFS,
                DEFAULT_TARGET_LUFS,
            )

            // 重置混响
            setReverbEnabled(false)
            setReverbWet(AudioEffectsApplier.DEFAULT_REVERB_WET)
            setReverbDamping(AudioEffectsApplier.DEFAULT_REVERB_DAMPING)
            setReverbWidth(AudioEffectsApplier.DEFAULT_REVERB_WIDTH)

            // 重置空间音效
            setSpatialEnabled(false)
            setSpatialAmount(AudioEffectsApplier.DEFAULT_SPATIAL_AMOUNT)

            // 重置人声增强 / 虚拟低音
            setVocalEnabled(false)
            setVocalAmount(AudioEffectsApplier.DEFAULT_VOCAL_AMOUNT)
            setBassEnabled(false)
            setBassAmount(AudioEffectsApplier.DEFAULT_BASS_AMOUNT)

            _isLoading.value = false
        }
    }

    /**
     * 预设类型
     */
    enum class Preset {
        POP, // 流行
        ROCK, // 摇滚
        CLASSICAL, // 古典
        JAZZ, // 爵士
    }
}
