package me.spica27.spicamusic.feature.settings.domain

import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.flow.Flow
import me.spica27.spicamusic.core.preferences.PreferencesManager

class SettingsUseCases(
    private val preferencesManager: PreferencesManager,
) {
    object Keys {
        val DARK_MODE = PreferencesManager.Keys.DARK_MODE
        val THEME_MODE = PreferencesManager.Keys.THEME_MODE
        val LIQUID_GLASS_ENABLED = PreferencesManager.Keys.LIQUID_GLASS_ENABLED
        val BOTTOM_BAR_LAYOUT = PreferencesManager.Keys.BOTTOM_BAR_LAYOUT
        val THEME_COLOR_STYLE = PreferencesManager.Keys.THEME_COLOR_STYLE
        val KEEP_SCREEN_ON = PreferencesManager.Keys.KEEP_SCREEN_ON
        val FLOATING_LYRICS_ENABLED = PreferencesManager.Keys.FLOATING_LYRICS_ENABLED
        val FLOATING_LYRICS_BG_ENABLED = PreferencesManager.Keys.FLOATING_LYRICS_BG_ENABLED
        val FLOATING_LYRICS_FONT_SCALE = PreferencesManager.Keys.FLOATING_LYRICS_FONT_SCALE
        val FLOATING_LYRICS_SHADOW_DEPTH = PreferencesManager.Keys.FLOATING_LYRICS_SHADOW_DEPTH
        val FLOATING_LYRICS_SHADOW_ALPHA = PreferencesManager.Keys.FLOATING_LYRICS_SHADOW_ALPHA
        val DYNAMIC_SPECTRUM_BACKGROUND = PreferencesManager.Keys.DYNAMIC_SPECTRUM_BACKGROUND
        val DYNAMIC_COVER_TYPE = PreferencesManager.Keys.DYNAMIC_COVER_TYPE
        val PROGRESS_BAR_STYLE = PreferencesManager.Keys.PROGRESS_BAR_STYLE
        val EQ_ENABLED = PreferencesManager.Keys.EQ_ENABLED
        val EQ_BANDS = PreferencesManager.Keys.EQ_BANDS
        val LOUDNESS_NORMALIZATION_ENABLED = PreferencesManager.Keys.LOUDNESS_NORMALIZATION_ENABLED
        val LOUDNESS_TARGET_LUFS = PreferencesManager.Keys.LOUDNESS_TARGET_LUFS
        val REVERB_ENABLED = PreferencesManager.Keys.REVERB_ENABLED
        val REVERB_WET = PreferencesManager.Keys.REVERB_WET
        val REVERB_DAMPING = PreferencesManager.Keys.REVERB_DAMPING
        val REVERB_WIDTH = PreferencesManager.Keys.REVERB_WIDTH
        val SPATIAL_ENABLED = PreferencesManager.Keys.SPATIAL_ENABLED
        val SPATIAL_AMOUNT = PreferencesManager.Keys.SPATIAL_AMOUNT
        val VOCAL_ENABLED = PreferencesManager.Keys.VOCAL_ENABLED
        val VOCAL_AMOUNT = PreferencesManager.Keys.VOCAL_AMOUNT
        val BASS_ENABLED = PreferencesManager.Keys.BASS_ENABLED
        val BASS_AMOUNT = PreferencesManager.Keys.BASS_AMOUNT
        val DSP_BYPASS_ENABLED = PreferencesManager.Keys.DSP_BYPASS_ENABLED
        val SCAN_LAST_COMPLETED_AT = PreferencesManager.Keys.SCAN_LAST_COMPLETED_AT
    }

    fun getBoolean(
        key: Preferences.Key<Boolean>,
        defaultValue: Boolean = false,
    ): Flow<Boolean> = preferencesManager.getBoolean(key, defaultValue)

    suspend fun setBoolean(
        key: Preferences.Key<Boolean>,
        value: Boolean,
    ) {
        preferencesManager.setBoolean(key, value)
    }

    fun getString(
        key: Preferences.Key<String>,
        defaultValue: String = "",
    ): Flow<String> = preferencesManager.getString(key, defaultValue)

    suspend fun setString(
        key: Preferences.Key<String>,
        value: String,
    ) {
        preferencesManager.setString(key, value)
    }

    fun getFloat(
        key: Preferences.Key<String>,
        defaultValue: Float = 0f,
    ): Flow<Float> = preferencesManager.getFloat(key, defaultValue)

    suspend fun setFloat(
        key: Preferences.Key<String>,
        value: Float,
    ) {
        preferencesManager.setFloat(key, value)
    }

    fun getFloatList(
        key: Preferences.Key<String>,
        defaultValue: List<Float> = emptyList(),
    ): Flow<List<Float>> = preferencesManager.getFloatList(key, defaultValue)

    suspend fun setFloatList(
        key: Preferences.Key<String>,
        value: List<Float>,
    ) {
        preferencesManager.setFloatList(key, value)
    }
}
