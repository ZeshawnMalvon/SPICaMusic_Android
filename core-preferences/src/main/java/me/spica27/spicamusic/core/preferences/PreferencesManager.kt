package me.spica27.spicamusic.core.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class PreferencesManager(
    private val context: Context,
) {
    private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

    object Keys {
        val DARK_MODE = booleanPreferencesKey("dark_mode")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val LIQUID_GLASS_ENABLED = booleanPreferencesKey("liquid_glass_enabled")
        val BOTTOM_BAR_LAYOUT = stringPreferencesKey("bottom_bar_layout")
        val THEME_COLOR_STYLE = stringPreferencesKey("theme_color_style")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val FLOATING_LYRICS_ENABLED = booleanPreferencesKey("floating_lyrics_enabled")

        // 桌面歌词外观：背景底是否显示、字号缩放（0.6~2.0，1.0 = 100%，float 以字符串存储）
        val FLOATING_LYRICS_BG_ENABLED = booleanPreferencesKey("floating_lyrics_bg_enabled")
        val FLOATING_LYRICS_FONT_SCALE = stringPreferencesKey("floating_lyrics_font_scale")

        // 桌面歌词文字阴影：深度（0~1，映射模糊半径与下沉量）与浓度（0~1，映射 alpha）
        val FLOATING_LYRICS_SHADOW_DEPTH = stringPreferencesKey("floating_lyrics_shadow_depth")
        val FLOATING_LYRICS_SHADOW_ALPHA = stringPreferencesKey("floating_lyrics_shadow_alpha")
        val DYNAMIC_SPECTRUM_BACKGROUND = stringPreferencesKey("dynamic_spectrum_background")
        val DYNAMIC_COVER_TYPE = stringPreferencesKey("dynamic_cover_type")
        val PROGRESS_BAR_STYLE = stringPreferencesKey("progress_bar_style")
        val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        val EQ_BANDS = stringPreferencesKey("eq_bands")
        val LOUDNESS_NORMALIZATION_ENABLED = booleanPreferencesKey("loudness_normalization_enabled")

        // 目标响度（LUFS）。本项目 float 一律以字符串存储，见 getFloat/setFloat
        val LOUDNESS_TARGET_LUFS = stringPreferencesKey("loudness_target_lufs")

        // 混响：开关 + 湿度/阻尼/声场（0~1，同样以字符串存储）
        val REVERB_ENABLED = booleanPreferencesKey("reverb_enabled")
        val REVERB_WET = stringPreferencesKey("reverb_wet")
        val REVERB_DAMPING = stringPreferencesKey("reverb_damping")
        val REVERB_WIDTH = stringPreferencesKey("reverb_width")

        // 空间音效：开关 + 强度（0~1，字符串存储）
        val SPATIAL_ENABLED = booleanPreferencesKey("spatial_enabled")
        val SPATIAL_AMOUNT = stringPreferencesKey("spatial_amount")

        // 人声增强 / 虚拟低音：开关 + 强度（0~1，字符串存储）
        val VOCAL_ENABLED = booleanPreferencesKey("vocal_enabled")
        val VOCAL_AMOUNT = stringPreferencesKey("vocal_amount")
        val BASS_ENABLED = booleanPreferencesKey("bass_enabled")
        val BASS_AMOUNT = stringPreferencesKey("bass_amount")

        // DSP 总旁路（诊断用）：true = 全部音效直通，PCM 不进原生引擎，用来对比车机 CPU 占用。
        val DSP_BYPASS_ENABLED = booleanPreferencesKey("dsp_bypass_enabled")
        val SCAN_MIN_DURATION_SEC = stringPreferencesKey("scan_min_duration_sec")
        val SCAN_MIN_FILE_SIZE_KB = stringPreferencesKey("scan_min_file_size_kb")
        val SCAN_ENABLED_FORMATS = stringPreferencesKey("scan_enabled_formats")
        val SCAN_LAST_COMPLETED_AT = stringPreferencesKey("scan_last_completed_at")

        // 是否把 "A/B"、"A、B"、"A & B" 等单个艺人字符串拆成多位艺人（默认关闭）
        val ARTIST_SPLIT_ENABLED = booleanPreferencesKey("artist_split_enabled")

        // 歌词显示：字号缩放（1.0 为 100%，float 以字符串存储）与行对齐（枚举名）
        val LYRICS_FONT_SCALE = stringPreferencesKey("lyrics_font_scale")
        val LYRICS_TEXT_ALIGN = stringPreferencesKey("lyrics_text_align")
    }

    fun getBoolean(
        key: Preferences.Key<Boolean>,
        defaultValue: Boolean = false,
    ): Flow<Boolean> =
        context.dataStore.data.map { preferences ->
            preferences[key] ?: defaultValue
        }.distinctUntilChanged()

    suspend fun setBoolean(
        key: Preferences.Key<Boolean>,
        value: Boolean,
    ) {
        context.dataStore.edit { preferences ->
            preferences[key] = value
        }
    }

    fun getInt(
        key: Preferences.Key<Int>,
        defaultValue: Int = 0,
    ): Flow<Int> =
        context.dataStore.data.map { preferences ->
            preferences[key] ?: defaultValue
        }.distinctUntilChanged()

    suspend fun setInt(
        key: Preferences.Key<Int>,
        value: Int,
    ) {
        context.dataStore.edit { preferences ->
            preferences[key] = value
        }
    }

    fun getString(
        key: Preferences.Key<String>,
        defaultValue: String = "",
    ): Flow<String> =
        context.dataStore.data.map { preferences ->
            preferences[key] ?: defaultValue
        }

    suspend fun setString(
        key: Preferences.Key<String>,
        value: String,
    ) {
        context.dataStore.edit { preferences ->
            preferences[key] = value
        }
    }

    fun getFloat(
        key: Preferences.Key<String>,
        defaultValue: Float = 0f,
    ): Flow<Float> =
        context.dataStore.data.map { preferences ->
            preferences[key]?.toFloatOrNull() ?: defaultValue
        }.distinctUntilChanged()

    suspend fun setFloat(
        key: Preferences.Key<String>,
        value: Float,
    ) {
        context.dataStore.edit { preferences ->
            preferences[key] = value.toString()
        }
    }

    fun getFloatList(
        key: Preferences.Key<String>,
        defaultValue: List<Float> = emptyList(),
    ): Flow<List<Float>> =
        context.dataStore.data.map { preferences ->
            val serialized = preferences[key]
            if (serialized.isNullOrEmpty()) {
                defaultValue
            } else {
                serialized.split(",").mapNotNull { it.toFloatOrNull() }.ifEmpty { defaultValue }
            }
        }

    suspend fun setFloatList(
        key: Preferences.Key<String>,
        value: List<Float>,
    ) {
        context.dataStore.edit { preferences ->
            preferences[key] = value.joinToString(",")
        }
    }
}
