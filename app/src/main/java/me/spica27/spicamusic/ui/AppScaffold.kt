package me.spica27.spicamusic.ui

import android.app.Activity
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.skydoves.landscapist.core.Landscapist
import com.skydoves.landscapist.image.LocalLandscapist
import dev.chrisbanes.haze.rememberHazeState
import me.spica27.spicamusic.common.entity.ThemeColorStyle
import me.spica27.spicamusic.common.entity.ThemeMode
import me.spica27.spicamusic.core.preferences.PreferencesManager
import me.spica27.spicamusic.ui.adaptive.CarMode
import me.spica27.spicamusic.ui.adaptive.LocalPaneInfo
import me.spica27.spicamusic.ui.adaptive.LocalShellInsets
import me.spica27.spicamusic.ui.adaptive.LocalWindowLayout
import me.spica27.spicamusic.ui.adaptive.PaneInfo
import me.spica27.spicamusic.ui.adaptive.ShellInsets
import me.spica27.spicamusic.ui.adaptive.rememberWindowLayout
import me.spica27.spicamusic.ui.glass.LiquidGlassConfig
import me.spica27.spicamusic.ui.glass.LocalDialogHazeState
import me.spica27.spicamusic.ui.glass.LocalLiquidGlassConfig
import me.spica27.spicamusic.ui.glass.liquidGlassSource
import me.spica27.spicamusic.ui.home.TwoPaneHomeMinWidth
import me.spica27.spicamusic.ui.navigation.DialogRoute
import me.spica27.spicamusic.ui.navigation.HomeRoute
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.navigation.MotionDialogSceneStrategy
import me.spica27.spicamusic.ui.navigation.Route
import me.spica27.spicamusic.ui.navigation.appEntryProvider
import me.spica27.spicamusic.ui.navigation.rememberAppNavigator
import me.spica27.spicamusic.ui.player.LocalPlayerViewModel
import me.spica27.spicamusic.ui.player.PlayerViewModel
import me.spica27.spicamusic.ui.theme.SPICaMusicTheme
import me.spica27.spicamusic.utils.Nav3Transitions
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinActivityViewModel

@Composable
fun AppScaffold() {
    val preferencesManager = koinInject<PreferencesManager>()

    // 主题模式：跟随系统 / 浅色 / 深色。旧版只有深色开关，未设置新键时按它迁移。
    val themeModeValue by
        preferencesManager
            .getString(PreferencesManager.Keys.THEME_MODE, "")
            .collectAsStateWithLifecycle("")
    val legacyDarkMode by
        preferencesManager
            .getBoolean(PreferencesManager.Keys.DARK_MODE)
            .collectAsStateWithLifecycle(false)
    val systemDarkTheme = isSystemInDarkTheme()
    val themeMode =
        remember(themeModeValue, legacyDarkMode) {
            ThemeMode.fromString(themeModeValue, legacyDarkMode)
        }
    val isDarkMode =
        when (themeMode) {
            ThemeMode.System -> systemDarkTheme
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
        }

    val liquidGlassEnabled by
        preferencesManager
            .getBoolean(PreferencesManager.Keys.LIQUID_GLASS_ENABLED, false)
            .collectAsStateWithLifecycle(false)

    val themeColorStyleValue by
        preferencesManager
            .getString(PreferencesManager.Keys.THEME_COLOR_STYLE, ThemeColorStyle.Textured.value)
            .collectAsStateWithLifecycle(ThemeColorStyle.Textured.value)

    val playerViewModel: PlayerViewModel = koinActivityViewModel()
    val color by playerViewModel.playerThemeColor.collectAsStateWithLifecycle()
    val keepScreenOn by
        preferencesManager
            .getBoolean(PreferencesManager.Keys.KEEP_SCREEN_ON)
            .collectAsStateWithLifecycle(false)
    val isPlaying by playerViewModel.isPlaying.collectAsStateWithLifecycle()

    KeepScreenOnEffect(enabled = keepScreenOn && isPlaying)

    val view = LocalView.current
    LaunchedEffect(isDarkMode) {
        val window = (view.context as Activity).window
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !isDarkMode
        WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !isDarkMode
    }

    val navigator = rememberAppNavigator()
    val dialogStrategy = remember { MotionDialogSceneStrategy<Route>() }
    val sceneStrategies = remember(dialogStrategy) { listOf(dialogStrategy) }
    val saveableStateDecorator = rememberSaveableStateHolderNavEntryDecorator<Route>()
    val viewModelStoreDecorator = rememberViewModelStoreNavEntryDecorator<Route>()
    val entryDecorators =
        remember(saveableStateDecorator, viewModelStoreDecorator) {
            listOf(saveableStateDecorator, viewModelStoreDecorator)
        }
    val entryProvider = appEntryProvider()
    val dialogHazeState = rememberHazeState()

    val windowLayout = rememberWindowLayout()

    // 宽屏双栏：全屏页面栈不交给 NavDisplay，而是由 TwoPaneHome 渲染进右侧内容区，
    // 这样点开设置 / 扫描 / WebDAV / 关于等页面时左侧导航仍然常驻。
    // NavDisplay 只保留主页与对话框（菜单、确认框仍要浮在最上层）。
    val useTwoPane = windowLayout.width >= TwoPaneHomeMinWidth
    val entries = navigator.entries
    val navBackStack =
        remember(entries, useTwoPane) {
            if (useTwoPane) {
                entries.filter { it is HomeRoute || it is DialogRoute }
            } else {
                entries
            }
        }

    // API 30 及更早没有 RenderEffect（API 31 才有），haze 毛玻璃无法真正生效；
    // 大屏车机即使系统支持也关掉，避免实时模糊拖慢 GPU。
    val glassAllowed = CarMode.supportsRenderEffect && !CarMode.isLargeScreen

    SPICaMusicTheme(
        darkTheme = isDarkMode,
        themeColor = color,
        themeColorStyle = ThemeColorStyle.fromString(themeColorStyleValue),
    ) {
        CompositionLocalProvider(
            LocalLiquidGlassConfig provides LiquidGlassConfig(enabled = liquidGlassEnabled && glassAllowed),
            LocalDialogHazeState provides dialogHazeState,
            LocalPlayerViewModel provides playerViewModel,
            LocalBackStack provides navigator,
            LocalLandscapist provides Landscapist.getInstance(),
            LocalWindowLayout provides windowLayout,
            LocalShellInsets provides ShellInsets(),
            LocalPaneInfo provides PaneInfo(),
        ) {
            // 页面层单独提供模糊源，避免对话框采样到自身。
            SharedTransitionLayout {
                NavDisplay(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .liquidGlassSource(dialogHazeState),
                    backStack = navBackStack,
                    onBack = { navigator.removeLastOrNull() },
                    entryDecorators = entryDecorators,
                    sceneStrategies = sceneStrategies,
                    entryProvider = entryProvider,
                    transitionSpec = {
                        Nav3Transitions.iosStyle()
                    },
                    popTransitionSpec = {
                        Nav3Transitions.iosStylePop()
                    },
                    sharedTransitionScope = this,
                )
            }
        }
    }
}

@Composable
private fun KeepScreenOnEffect(enabled: Boolean) {
    val view = LocalView.current

    DisposableEffect(view, enabled) {
        val previous = view.keepScreenOn
        view.keepScreenOn = enabled

        onDispose {
            view.keepScreenOn = previous
        }
    }
}
