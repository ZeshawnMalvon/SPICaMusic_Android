package me.spica27.spicamusic.ui.settings

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.spica27.spicamusic.common.entity.BottomBarLayout
import me.spica27.spicamusic.common.entity.DynamicCoverType
import me.spica27.spicamusic.common.entity.DynamicSpectrumBackground
import me.spica27.spicamusic.common.entity.ProgressBarStyle
import me.spica27.spicamusic.common.entity.ThemeColorStyle
import me.spica27.spicamusic.common.entity.ThemeMode
import me.spica27.spicamusic.feature.settings.domain.SettingsUseCases

/**
 * 设置页面 ViewModel
 */
@Stable
class SettingsViewModel(
    private val settingsUseCases: SettingsUseCases,
    private val player: me.spica27.spicamusic.feature.player.domain.PlayerUseCases,
) : ViewModel() {
    // 主题模式：跟随系统 / 浅色 / 深色。未写入新键时按旧版深色开关迁移显示。
    val themeMode =
        combine(
            settingsUseCases.getString(SettingsUseCases.Keys.THEME_MODE, ""),
            settingsUseCases.getBoolean(SettingsUseCases.Keys.DARK_MODE, false),
        ) { value, legacyDark ->
            ThemeMode.fromString(value, legacyDark)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.System)

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.THEME_MODE, mode.value)
        }
    }

    // 液态玻璃：默认关闭
    val liquidGlassEnabled =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.LIQUID_GLASS_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setLiquidGlassEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.LIQUID_GLASS_ENABLED, enabled)
        }
    }

    // 底栏布局独立于玻璃材质，默认传统。
    val bottomBarLayout =
        settingsUseCases
            .getString(SettingsUseCases.Keys.BOTTOM_BAR_LAYOUT, BottomBarLayout.Traditional.value)
            .map(BottomBarLayout::fromString)
            .stateIn(viewModelScope, SharingStarted.Eagerly, BottomBarLayout.Traditional)

    fun setBottomBarLayout(layout: BottomBarLayout) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.BOTTOM_BAR_LAYOUT, layout.value)
        }
    }

    // 主题色风格
    val themeColorStyle =
        settingsUseCases
            .getString(
                SettingsUseCases.Keys.THEME_COLOR_STYLE,
                ThemeColorStyle.Textured.value,
            ).stateIn(viewModelScope, SharingStarted.Eagerly, ThemeColorStyle.Textured.value)

    fun setThemeColorStyle(value: String) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.THEME_COLOR_STYLE, value)
        }
    }

    // 屏幕常亮
    val keepScreenOn =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.KEEP_SCREEN_ON, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.KEEP_SCREEN_ON, enabled)
        }
    }

    // 桌面歌词开关：只持久化状态；悬浮窗权限申请与服务的启停由设置页（持有 Context）负责。
    // App 启动时会读这个值自动恢复服务。
    val floatingLyricsEnabled =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_ENABLED, false)
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setFloatingLyricsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_ENABLED, enabled)
        }
    }

    // 桌面歌词外观：服务与 UI 同进程、共用同一个 DataStore，写值后服务会立刻收到并应用到悬浮窗，
    // 不需要重启服务。背景默认开（保持原有半透明底），字号默认 100%。
    val floatingLyricsBgEnabled =
        settingsUseCases
            .getBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_BG_ENABLED, true)
            .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setFloatingLyricsBgEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsUseCases.setBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_BG_ENABLED, enabled)
        }
    }

    val floatingLyricsFontScale =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_FONT_SCALE, 1f)
            .stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    fun setFloatingLyricsFontScale(scale: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(SettingsUseCases.Keys.FLOATING_LYRICS_FONT_SCALE, scale.coerceIn(0.6f, 2f))
        }
    }

    // 阴影深度 / 浓度都是 0~1 的比例：深度换算模糊半径与下沉量，浓度换算 alpha。
    // 与字号一样由服务实时应用，不重启悬浮窗。默认对应此前写死的「4px 黑边、约 70% 浓度」。
    val floatingLyricsShadowDepth =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_DEPTH, DEFAULT_SHADOW_DEPTH)
            .stateIn(viewModelScope, SharingStarted.Eagerly, DEFAULT_SHADOW_DEPTH)

    fun setFloatingLyricsShadowDepth(depth: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_DEPTH, depth.coerceIn(0f, 1f))
        }
    }

    val floatingLyricsShadowAlpha =
        settingsUseCases
            .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_ALPHA, DEFAULT_SHADOW_ALPHA)
            .stateIn(viewModelScope, SharingStarted.Eagerly, DEFAULT_SHADOW_ALPHA)

    fun setFloatingLyricsShadowAlpha(alpha: Float) {
        viewModelScope.launch {
            settingsUseCases.setFloat(
                SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_ALPHA,
                alpha.coerceIn(0f, MAX_SHADOW_ALPHA),
            )
        }
    }

    // ==================== 播放行为 ====================

    /** 播放速度（0.5x ~ 2.0x），持久化在 player.xml，播放中改动立即生效。 */
    val playbackSpeed =
        player.playbackSpeed.stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    fun setPlaybackSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    /** 记忆播放：启动后自动继续播放上次的歌曲（默认关闭 = 恢复到暂停态）。 */
    val resumeOnStart =
        player.resumeOnStart.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setResumeOnStart(enabled: Boolean) {
        player.setResumeOnStart(enabled)
    }

    // 动态频谱
    val dynamicSpectrumBackground =
        settingsUseCases
            .getString(
                SettingsUseCases.Keys.DYNAMIC_SPECTRUM_BACKGROUND,
                DynamicSpectrumBackground.FluidWarp.value,
            ).stateIn(viewModelScope, SharingStarted.Eagerly, DynamicSpectrumBackground.FluidWarp.value)

    fun setDynamicSpectrumBackground(value: String) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.DYNAMIC_SPECTRUM_BACKGROUND, value)
        }
    }

    // 动态封面
    val dynamicCoverType =
        settingsUseCases
            .getString(
                SettingsUseCases.Keys.DYNAMIC_COVER_TYPE,
                DynamicCoverType.ShiningStars.value,
            ).stateIn(viewModelScope, SharingStarted.Eagerly, DynamicCoverType.ShiningStars.value)

    fun setDynamicCoverType(value: String) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.DYNAMIC_COVER_TYPE, value)
        }
    }

    // 进度条样式
    val progressBarStyle =
        settingsUseCases
            .getString(
                SettingsUseCases.Keys.PROGRESS_BAR_STYLE,
                ProgressBarStyle.DynamicWaveform.value,
            ).stateIn(viewModelScope, SharingStarted.Eagerly, ProgressBarStyle.DynamicWaveform.value)

    fun setProgressBarStyle(value: String) {
        viewModelScope.launch {
            settingsUseCases.setString(SettingsUseCases.Keys.PROGRESS_BAR_STYLE, value)
        }
    }

    companion object {
        /** 阴影默认值：与 FloatingLyricsService 的兜底一致，保证设置页显示与实际渲染同源。 */
        const val DEFAULT_SHADOW_DEPTH = 0.35f
        const val DEFAULT_SHADOW_ALPHA = 0.7f

        /** 浓度上限 150%：0~100% 走 alpha，超出部分由服务多画一层加强。 */
        const val MAX_SHADOW_ALPHA = 1.5f
    }
}
