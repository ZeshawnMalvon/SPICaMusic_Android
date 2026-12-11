package me.spica27.spicamusic.ui.home.player_bar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.chrisbanes.haze.HazeState
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.MusicArtwork
import me.spica27.spicamusic.common.entity.BottomBarLayout
import me.spica27.spicamusic.ui.glass.LocalLiquidGlassConfig
import me.spica27.spicamusic.ui.widget.AudioCover

@Composable
internal fun MiniPlayerBar(
    title: String,
    artist: String,
    artwork: MusicArtwork?,
    isPlaying: Boolean,
    onExpand: () -> Unit,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    /** 展开进度：只用来判断封面是否已交给飞行图层，不参与布局。 */
    sheetProgress: () -> Float = { 0f },
    coverFlight: CoverFlightState? = null,
    /** 播放键的一镜到底：飞行中这里只留空位。 */
    playFlight: PlayButtonFlightState? = null,
    /** 上一曲 / 下一曲 / 歌名 / 歌手的一镜到底落点。 */
    flightExtras: PlayerFlightExtras? = null,
    hazeState: HazeState? = null,
    glassEnabled: Boolean = LocalLiquidGlassConfig.current.enabled,
    layout: BottomBarLayout = BottomBarLayout.Traditional,
    /** 车机竖屏：只把 mini 条加高（左右宽度不变），封面、按钮、字号一起放大。 */
    large: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val appearance = BottomBarAppearance.forLayout(layout)
    val container = appearance.miniPlayerContainerColor(colors)
    val foreground = appearance.miniPlayerContentColor(colors)
    val coverSize = if (large) 80.dp else 44.dp
    val controlSize = if (large) 80.dp else 48.dp
    val iconSize = if (large) 40.dp else 24.dp
    val playIconSize = if (large) 44.dp else 26.dp
    val rowMinHeight = if (large) 140.dp else appearance.miniPlayerMinHeight
    val rowVerticalPadding = if (large) 22.dp else 10.dp

    // 收起时采样起点；飞行中本条只留空位，由最上层飞行层画同一个元素。
    fun tracked(state: FlightRectState?): Modifier =
        Modifier
            .onGloballyPositioned { coords ->
                if (state != null && sheetProgress() <= 0.002f) {
                    state.fromRect = Rect(coords.positionInRoot(), coords.size.toSize())
                }
            }.graphicsLayer {
                if (state != null) {
                    alpha = if (state.flying(sheetProgress())) 0f else 1f
                }
            }
    Column(
        modifier
            .fillMaxWidth()
            .playerBarSurface(hazeState, container, glassEnabled, appearance.miniPlayerShape, appearance.isFloating)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.open_player), onClick = onExpand),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (appearance.isFloating) {
                        Modifier
                    } else {
                        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    },
                ).heightIn(min = rowMinHeight)
                .padding(horizontal = 16.dp, vertical = rowVerticalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AudioCover(
                artwork = artwork,
                modifier =
                    Modifier
                        .size(coverSize)
                        .clip(RoundedCornerShape(if (large) 16.dp else 10.dp))
                        .onGloballyPositioned { coords ->
                            // 只在收起时记录起点：展开后迷你条会随卡片上移到屏幕顶部，
                            // 那个位置不代表起点，飞回去时会把封面从天上扔下来
                            if (coverFlight != null && sheetProgress() <= 0.002f) {
                                // positionInRoot 而非 boundsInRoot：后者带裁剪，一旦迷你条
                                // 被卡片圆角裁到就会报出被切过的矩形，起点跟着变
                                coverFlight.fromRect = Rect(coords.positionInRoot(), coords.size.toSize())
                            }
                        }.graphicsLayer {
                            // 封面交给上层的飞行图层画，这里留个空位继续参与布局
                            val flying = coverFlight?.flying(sheetProgress()) == true
                            alpha = if (flying) 0f else 1f
                        },
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    modifier = tracked(flightExtras?.title),
                    color = foreground,
                    style = if (large) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    artist,
                    modifier = tracked(flightExtras?.artist),
                    color = foreground.copy(alpha = 0.72f),
                    style = if (large) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPrevious, modifier = Modifier.size(controlSize).then(tracked(flightExtras?.previous))) {
                    Icon(
                        Icons.Rounded.SkipPrevious,
                        stringResource(R.string.previous_track),
                        tint = foreground,
                        modifier = Modifier.size(iconSize),
                    )
                }
                Box(
                    Modifier
                        .size(controlSize)
                        .onGloballyPositioned { coords ->
                            // 起点只在完全收起时采样：展开过程中这条会被卡片一起拖上去
                            if (playFlight != null && sheetProgress() <= 0.002f) {
                                playFlight.fromRect = Rect(coords.positionInRoot(), coords.size.toSize())
                            }
                        }.graphicsLayer {
                            // 飞行中由最上层图层画按钮，这里留空位继续参与布局
                            if (playFlight != null) {
                                alpha = if (playFlight.flying(sheetProgress())) 0f else 1f
                            }
                        },
                ) {
                    IconButton(
                        onClick = onPlayPause,
                        modifier = Modifier.size(controlSize),
                    ) {
                        Icon(
                            if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            stringResource(if (isPlaying) R.string.pause else R.string.play),
                            // 按钮底色已去掉，图标跟随 mini 条前景色（传统/悬浮都适配）
                            tint = foreground,
                            // 与播放页按钮的图标比例保持一致：一镜到底交接时不缩一下
                            modifier = Modifier.size(playIconSize),
                        )
                    }
                }
                IconButton(onClick = onNext, modifier = Modifier.size(controlSize).then(tracked(flightExtras?.next))) {
                    Icon(
                        Icons.Rounded.SkipNext,
                        stringResource(R.string.next_track),
                        tint = foreground,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
        }
    }
}

@Preview(widthDp = 360)
@Composable
private fun MiniPlayerBarPreview() {
    MaterialTheme {
        MiniPlayerBar("Unsayable", "Brambles", null, true, {}, {}, {}, {})
    }
}
