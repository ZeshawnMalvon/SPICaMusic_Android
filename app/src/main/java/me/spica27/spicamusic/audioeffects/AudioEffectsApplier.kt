package me.spica27.spicamusic.audioeffects

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.spica27.spicamusic.feature.player.domain.PlayerUseCases
import me.spica27.spicamusic.feature.settings.domain.SettingsUseCases

/** Applies persisted audio-effect settings to the native player engine. */
class AudioEffectsApplier(
    private val settings: SettingsUseCases,
    private val player: PlayerUseCases,
) {
    private val defaultEqBands = List(10) { 0f }

    /** Starts collecting settings; call once from Application.onCreate. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.EQ_ENABLED, false)
                .collect { player.setEQEnabled(it) }
        }

        scope.launch {
            settings
                .getFloatList(SettingsUseCases.Keys.EQ_BANDS, defaultEqBands)
                .distinctUntilChanged()
                .collect { player.setAllEQBands(it.toFloatArray()) }
        }

        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.LOUDNESS_NORMALIZATION_ENABLED, false)
                .collect { player.setLoudnessNormalizationEnabled(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.LOUDNESS_TARGET_LUFS, -14f)
                .distinctUntilChanged()
                .collect { player.setLoudnessTargetLufs(it) }
        }

        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.REVERB_ENABLED, false)
                .collect { player.setReverbEnabled(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.REVERB_WET, DEFAULT_REVERB_WET)
                .distinctUntilChanged()
                .collect { player.setReverbWet(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.REVERB_DAMPING, DEFAULT_REVERB_DAMPING)
                .distinctUntilChanged()
                .collect { player.setReverbDamping(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.REVERB_WIDTH, DEFAULT_REVERB_WIDTH)
                .distinctUntilChanged()
                .collect { player.setReverbWidth(it) }
        }

        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.SPATIAL_ENABLED, false)
                .collect { player.setSpatialEnabled(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.SPATIAL_AMOUNT, DEFAULT_SPATIAL_AMOUNT)
                .distinctUntilChanged()
                .collect { player.setSpatialAmount(it) }
        }

        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.VOCAL_ENABLED, false)
                .collect { player.setVocalEnabled(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.VOCAL_AMOUNT, DEFAULT_VOCAL_AMOUNT)
                .distinctUntilChanged()
                .collect { player.setVocalAmount(it) }
        }

        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.BASS_ENABLED, false)
                .collect { player.setBassEnabled(it) }
        }

        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.BASS_AMOUNT, DEFAULT_BASS_AMOUNT)
                .distinctUntilChanged()
                .collect { player.setBassAmount(it) }
        }

        // DSP 总旁路（诊断开关）：独立于各音效参数，直通时整链不进原生引擎。
        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.DSP_BYPASS_ENABLED, false)
                .collect { player.setDspBypassed(it) }
        }
    }

    companion object {
        /** 默认混响湿度：线性湿声曲线下约等于 Freeverb 经典湿声强度。 */
        const val DEFAULT_REVERB_WET = 0.45f

        /** 默认阻尼：Freeverb 经典值，尾音自然。 */
        const val DEFAULT_REVERB_DAMPING = 0.2f

        /** 默认声场：接近全宽，保留少量交叉让左右湿声衔接。 */
        const val DEFAULT_REVERB_WIDTH = 0.7f

        /** 默认空间音效强度：中高展宽，车机近距离扬声器下保持可感知包围感。 */
        const val DEFAULT_SPATIAL_AMOUNT = 0.5f

        /** 默认人声增强强度：中等存在感提升，音量不明显的曲目也能听出人声更靠前。 */
        const val DEFAULT_VOCAL_AMOUNT = 0.5f

        /** 默认虚拟低音强度：车机小尺寸车门扬声器下补一点低频下潜，不过分膨胀。 */
        const val DEFAULT_BASS_AMOUNT = 0.45f
    }
}
