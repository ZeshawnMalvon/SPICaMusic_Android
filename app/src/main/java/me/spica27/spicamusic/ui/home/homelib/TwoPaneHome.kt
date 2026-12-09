package me.spica27.spicamusic.ui.home.homelib

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.spica27.spicamusic.R
import me.spica27.spicamusic.common.entity.ThemeMode
import me.spica27.spicamusic.ui.adaptive.LocalWindowLayout
import me.spica27.spicamusic.ui.home.TwoPaneHomeMinWidth
import me.spica27.spicamusic.ui.navigation.AboutRoute
import me.spica27.spicamusic.ui.navigation.AudioEffectsRoute
import me.spica27.spicamusic.ui.navigation.ConfirmationDialogRoute
import me.spica27.spicamusic.ui.navigation.FeiniuRoute
import me.spica27.spicamusic.ui.navigation.HomeRoute
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.navigation.ScannerRoute
import me.spica27.spicamusic.ui.navigation.ScreenRoute
import me.spica27.spicamusic.ui.navigation.ScreenRouteContent
import me.spica27.spicamusic.ui.navigation.WebDavRoute
import me.spica27.spicamusic.ui.settings.SettingsScreen
import me.spica27.spicamusic.ui.settings.SettingsViewModel
import org.koin.compose.viewmodel.koinActivityViewModel

/** 右侧内容区水平边距 */
internal val PaneHorizontalPadding = 16.dp

/** 右侧控制行图标间距 */
internal val PaneIconGap = 4.dp

/** 左侧导航卡片圆角 */
private val SideCardShape = RoundedCornerShape(24.dp)

/** 侧栏导航条目：图标用固定彩色，还原"彩色图标 + 文字"的经典曲库风格 */
internal enum class HomeSection(
    val titleRes: Int,
    val icon: ImageVector,
    val tint: Color,
) {
    SONGS(R.string.music_tab_songs, Icons.Rounded.MusicNote, Color(0xFF43A047)),
    ALBUMS(R.string.music_tab_albums, Icons.Rounded.Album, Color(0xFFE53935)),
    ARTISTS(R.string.music_tab_artists, Icons.Rounded.Mic, Color(0xFFFB8C00)),
    FOLDERS(R.string.folders_title, Icons.Rounded.Folder, Color(0xFF1E88E5)),
    PLAYLISTS(R.string.my_playlists, Icons.Rounded.LibraryMusic, Color(0xFF3949AB)),
    STATS(R.string.listening_stats, Icons.Rounded.BarChart, Color(0xFFE53935)),
    SETTINGS(R.string.nav_tab_settings, Icons.Rounded.Settings, Color(0xFF43A047)),
}

/**
 * 主页唯一实现：左侧导航面板 + 右侧内容区。
 *
 * 手机与车机共用这一套结构：宽屏（≥ 600dp）常驻 272dp 完整文字面板；
 * 窄屏（手机）把整个面板收进左上角按钮，点开才以抽屉形式覆盖内容，
 * 选完分区自动收起。两端导航项完全一致。
 */
@Composable
internal fun TwoPaneHome(
    bottomContentPadding: Dp,
    topContentPadding: Dp,
    onOpenQueue: () -> Unit,
) {
    var section by rememberSaveable { mutableStateOf(HomeSection.SONGS) }
    // 窄屏（手机）不再常驻图标栏：左上角放一个按钮，点开才把完整侧栏拉出来。
    // 判定用的宽度是「设计稿 dp」（AutoSize 已换算），手机约 375，车机 720。
    val narrow = LocalWindowLayout.current.width < TwoPaneHomeMinWidth
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    // 侧栏常驻：任何非「歌曲」的内容页都可以用返回键退回歌曲页，
    // 这样从设置/统计里退出时不会直接退出应用。
    // 只在主页是栈顶时接管：设置里点进 WebDAV / 音效等全屏二级页时，返回键归那些页面。
    val backStack = LocalBackStack.current
    val homeOnTop by remember(backStack) {
        derivedStateOf { backStack.lastScreenOrNull() is HomeRoute }
    }
    BackHandler(enabled = homeOnTop && !drawerOpen && section != HomeSection.SONGS) {
        section = HomeSection.SONGS
    }

    // 栈顶是二级页面（设置 / 扫描 / WebDAV / 关于 / 详情页…）时渲染在右侧内容区，
    // 左侧导航照旧显示；栈顶回到 HomeRoute 就恢复曲库内容。
    val detailRoute = backStack.lastScreenOrNull()?.takeIf { it !is HomeRoute }

    // 二级页在右栏时自己收返回：NavDisplay 拿到的栈里只有主页，
    // 它未必还会替我们 pop，这里显式接管，两个 handler 互斥（见上面的 homeOnTop 条件）。
    BackHandler(enabled = detailRoute != null && !drawerOpen) {
        backStack.removeLastOrNull()
    }
    // 抽屉打开时返回键优先收抽屉，不要顺带把二级页也退掉。
    BackHandler(enabled = drawerOpen) {
        drawerOpen = false
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            if (!narrow) {
                LibrarySidePanel(
                    section = section,
                    onSelectSection = { section = it },
                    topContentPadding = topContentPadding,
                    compact = false,
                    modifier =
                        Modifier
                            .width(272.dp)
                            // 状态栏只避开一次：左栏自己处理，右栏曲库也自己处理，
                            // 而二级页面（设置/扫描/关于等）内部本来就避让过，不能再叠一层。
                            .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)),
                )
            }
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        // 窄屏左上角留给抽屉按钮，别压住内容区标题。
                        .padding(start = if (narrow) 56.dp else 0.dp),
            ) {
                val detail = detailRoute
                if (detail != null) {
                    // 二级页不知道底部有迷你播放条，这里替它让出高度，
                    // 否则扫描页那类贴底操作区会被播放条压住。
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(bottom = bottomContentPadding),
                    ) {
                        ScreenRouteContent(detail)
                    }
                } else {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)),
                    ) {
                        AnimatedContent(
                            targetState = section,
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "libraryPane",
                            modifier = Modifier.fillMaxSize(),
                        ) { target ->
                            when (target) {
                                HomeSection.SONGS ->
                                    SongsPane(
                                        bottomContentPadding = bottomContentPadding,
                                        onOpenQueue = onOpenQueue,
                                    )
                                HomeSection.ALBUMS -> AlbumsPane(bottomContentPadding)
                                HomeSection.ARTISTS -> ArtistsPane(bottomContentPadding)
                                HomeSection.FOLDERS -> FoldersPane(bottomContentPadding)
                                HomeSection.PLAYLISTS -> PlaylistsPane(bottomContentPadding)
                                HomeSection.STATS -> StatsPane(bottomContentPadding)
                                // 设置页内嵌进右侧内容区：左侧导航保留，返回键 / 侧栏都能退回歌曲页。
                                HomeSection.SETTINGS ->
                                    SettingsScreen(
                                        embedded = true,
                                        bottomContentPadding = bottomContentPadding,
                                        applyStatusBarInset = false,
                                        title = stringResource(HomeSection.SETTINGS.titleRes),
                                    )
                            }
                        }
                    }
                }
            }
        }

        if (narrow) {
            // 侧栏收进左上角按钮：点开时整块覆盖，选完分区 / 跳二级页自动收起。
            AnimatedVisibility(
                visible = drawerOpen,
                enter = fadeIn() + slideInHorizontally { fullWidth -> -fullWidth / 2 },
                exit = fadeOut() + slideOutHorizontally { fullWidth -> -fullWidth / 2 },
                modifier = Modifier.matchParentSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f))
                                .clickable { drawerOpen = false },
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 12.dp,
                        modifier = Modifier.align(Alignment.TopStart).fillMaxHeight(),
                    ) {
                        LibrarySidePanel(
                            section = section,
                            onSelectSection = { section = it },
                            onActionDone = { drawerOpen = false },
                            // 顶部让出按钮位置，避免菜单键压住第一个功能卡。
                            topContentPadding = topContentPadding + 56.dp,
                            compact = false,
                            modifier =
                                Modifier
                                    .width(300.dp)
                                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)),
                        )
                    }
                }
            }
            // 最后绘制：抽屉打开时同一个按钮变成关闭键。
            IconButton(
                onClick = { drawerOpen = !drawerOpen },
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
                        .padding(start = 8.dp, top = topContentPadding + 4.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                            RoundedCornerShape(14.dp),
                        ),
            ) {
                Icon(
                    imageVector = if (drawerOpen) Icons.Rounded.Close else Icons.Rounded.Menu,
                    contentDescription =
                        stringResource(
                            if (drawerOpen) R.string.home_close_nav else R.string.home_open_nav,
                        ),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

// ── 左侧导航面板 ──────────────────────────────────────────────────────────

@Composable
private fun LibrarySidePanel(
    section: HomeSection,
    onSelectSection: (HomeSection) -> Unit,
    topContentPadding: Dp,
    modifier: Modifier = Modifier,
    /** 窄屏折叠：只留图标，横向空间不够放文字。 */
    compact: Boolean = false,
    /** 抽屉里的侧栏在跳转后需要自动收起；常驻侧栏传默认值即可。 */
    onActionDone: () -> Unit = {},
) {
    val backStack = LocalBackStack.current
    val settingsViewModel: SettingsViewModel = koinActivityViewModel()
    val themeMode by settingsViewModel.themeMode.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val exitLabel = stringResource(R.string.home_exit_app)
    val exitMessage = stringResource(R.string.home_exit_confirm_message)
    val cancelLabel = stringResource(R.string.cancel)

    // 昼夜三档循环：浅色 → 深色 → 跟随系统 → 浅色。
    // 图标表示「当前处于哪一档」（与设置页选择器同一套图标），配色顺便区分档位，
    // 免得太阳 / 月亮 / 自动三个图标在小尺寸下分辨不出来。
    val themeIcon =
        when (themeMode) {
            ThemeMode.Light -> Icons.Rounded.WbSunny
            ThemeMode.Dark -> Icons.Rounded.DarkMode
            ThemeMode.System -> Icons.Rounded.BrightnessAuto
        }
    val themeTint =
        when (themeMode) {
            ThemeMode.Light -> Color(0xFFFFB300)
            ThemeMode.Dark -> Color(0xFF7986CB)
            ThemeMode.System -> Color(0xFF26A69A)
        }
    val themeLabel =
        stringResource(
            when (themeMode) {
                ThemeMode.Light -> R.string.theme_mode_light
                ThemeMode.Dark -> R.string.theme_mode_dark
                ThemeMode.System -> R.string.theme_mode_system
            },
        )
    // 切到「跟随系统」时配色可能和当前完全一样，界面看不出变化，补一句提示
    val systemThemeLabel = stringResource(R.string.theme_mode_system)

    // 点左侧任何一项都先把页面栈收回主页：右栏正显示二级页时才不会「点了没反应」。
    val selectSection: (HomeSection) -> Unit = { target ->
        backStack.popToHome()
        onSelectSection(target)
        onActionDone()
    }
    val openScreen: (ScreenRoute) -> Unit = { route ->
        backStack.popToHome()
        backStack.add(route)
        onActionDone()
    }

    Column(
        modifier =
            modifier
                .fillMaxHeight()
                .padding(
                    start = 12.dp,
                    end = 4.dp,
                    top = topContentPadding + 12.dp,
                    bottom = 12.dp,
                ).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 顶部功能卡：音效 / 日夜主题 / 退出
        val audioEffectsAction: @Composable () -> Unit = {
            SideActionIcon(
                icon = Icons.Rounded.GraphicEq,
                tint = Color(0xFF1E88E5),
                contentDescription = stringResource(R.string.audio_effects_subtitle),
                onClick = { openScreen(AudioEffectsRoute) },
            )
        }
        val themeAction: @Composable () -> Unit = {
            SideActionIcon(
                icon = themeIcon,
                tint = themeTint,
                contentDescription = themeLabel,
                onClick = {
                    val next =
                        when (themeMode) {
                            ThemeMode.Light -> ThemeMode.Dark
                            ThemeMode.Dark -> ThemeMode.System
                            ThemeMode.System -> ThemeMode.Light
                        }
                    settingsViewModel.setThemeMode(next)
                    if (next == ThemeMode.System) {
                        Toast.makeText(context, systemThemeLabel, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        val exitAction: @Composable () -> Unit = {
            SideActionIcon(
                icon = Icons.AutoMirrored.Rounded.Logout,
                tint = Color(0xFFE53935),
                contentDescription = exitLabel,
                onClick = {
                    // 退出确认走全局对话框路由；stringResource 只能在组合期求值，先在面板里取好
                    backStack.add(
                        ConfirmationDialogRoute(
                            title = exitLabel,
                            message = exitMessage,
                            confirmLabel = exitLabel,
                            dismissLabel = cancelLabel,
                            destructive = true,
                            onConfirm = {
                                (context as? android.app.Activity)?.finishAffinity()
                            },
                        ),
                    )
                    onActionDone()
                },
            )
        }
        Surface(
            shape = SideCardShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        ) {
            // 窄屏只有 76dp：三个动作竖排，横排会溢出
            if (compact) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    audioEffectsAction()
                    themeAction()
                    exitAction()
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    audioEffectsAction()
                    themeAction()
                    exitAction()
                }
            }
        }

        // 导航卡：歌曲 / 专辑 / 艺术家 / 文件夹 / 歌单
        Surface(
            shape = SideCardShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        ) {
            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                listOf(
                    HomeSection.SONGS,
                    HomeSection.ALBUMS,
                    HomeSection.ARTISTS,
                    HomeSection.FOLDERS,
                    HomeSection.PLAYLISTS,
                ).forEach { item ->
                    SideNavItem(
                        icon = item.icon,
                        label = stringResource(item.titleRes),
                        tint = item.tint,
                        selected = section == item,
                        compact = compact,
                        onClick = { selectSection(item) },
                    )
                }
            }
        }

        // 工具卡：扫描音乐 / 音乐库 / 统计 / 设置 / 关于
        Surface(
            shape = SideCardShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        ) {
            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                val toolEntries =
                    listOf(
                        SideEntry(Icons.Rounded.Inventory2, stringResource(R.string.home_scan_music), Color(0xFF7C4DFF), false) {
                            openScreen(ScannerRoute)
                        },
                        SideEntry(Icons.Rounded.Cloud, stringResource(R.string.settings_webdav), Color(0xFFFFB300), false) {
                            openScreen(WebDavRoute)
                        },
                        SideEntry(Icons.Rounded.Storage, stringResource(R.string.feiniu_title), Color(0xFF26A69A), false) {
                            openScreen(FeiniuRoute)
                        },
                        SideEntry(
                            HomeSection.STATS.icon,
                            stringResource(HomeSection.STATS.titleRes),
                            HomeSection.STATS.tint,
                            section == HomeSection.STATS,
                        ) { selectSection(HomeSection.STATS) },
                        SideEntry(
                            HomeSection.SETTINGS.icon,
                            stringResource(HomeSection.SETTINGS.titleRes),
                            HomeSection.SETTINGS.tint,
                            section == HomeSection.SETTINGS,
                        ) { selectSection(HomeSection.SETTINGS) },
                        SideEntry(Icons.Rounded.Info, stringResource(R.string.setting_about), Color(0xFF1E88E5), false) {
                            openScreen(AboutRoute)
                        },
                    )
                toolEntries.forEach { entry ->
                    SideNavItem(
                        icon = entry.icon,
                        label = entry.label,
                        tint = entry.tint,
                        selected = entry.selected,
                        compact = compact,
                        onClick = entry.onClick,
                    )
                }
            }
        }
    }
}

/** 侧栏条目：分区与工具入口共用，宽屏 / 窄屏两种排版共用同一份描述。 */
private data class SideEntry(
    val icon: ImageVector,
    val label: String,
    val tint: Color,
    val selected: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun SideActionIcon(
    icon: ImageVector,
    tint: Color,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = tint,
        modifier =
            modifier
                .size(28.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onClick)
                .padding(2.dp),
    )
}

@Composable
private fun SideNavItem(
    icon: ImageVector,
    label: String,
    tint: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val background =
        if (selected) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        } else {
            Color.Transparent
        }
    if (compact) {
        // 窄屏：只留图标，方块可点区域 + 选中底色，label 走无障碍描述
        Box(
            modifier =
                modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(background)
                    .clickable(onClick = onClick)
                    .padding(vertical = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        return
    }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(background)
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ── 右侧内容区通用组件 ────────────────────────────────────────────────────

/** 内容区标题行：大标题 + 尾部操作 */
@Composable
internal fun PaneHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = PaneHorizontalPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing()
    }
}
