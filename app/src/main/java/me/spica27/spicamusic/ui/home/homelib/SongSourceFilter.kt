package me.spica27.spicamusic.ui.home.homelib

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.spica27.spicamusic.R
import me.spica27.spicamusic.storage.impl.remote.RemoteSources.SongOrigin

/**
 * 歌曲列表的来源筛选：全部 / 本地 / WebDAV / 飞牛。
 *
 * [origin] 为 null 表示不过滤（「全部」）。判定本身交给
 * [RemoteSources.OriginClassifier]，这里只负责 UI 语义。
 */
@Immutable
internal enum class SongSourceFilter(
    val id: String,
    val labelRes: Int,
    val icon: ImageVector,
    val origin: SongOrigin?,
) {
    ALL("all", R.string.song_source_all, Icons.AutoMirrored.Rounded.QueueMusic, null),
    LOCAL("local", R.string.song_source_local, Icons.Rounded.Smartphone, SongOrigin.LOCAL),
    WEBDAV("webdav", R.string.song_source_webdav, Icons.Rounded.Cloud, SongOrigin.WEBDAV),
    FEINIU("feiniu", R.string.song_source_feiniu, Icons.Rounded.Storage, SongOrigin.FEINIU),
    ;

    companion object {
        fun fromId(id: String?): SongSourceFilter = entries.firstOrNull { it.id == id } ?: ALL
    }
}

private val ChipShape = RoundedCornerShape(50)

/**
 * 来源筛选条：横向一排胶囊，选中项用主色描边 + 淡底，后面跟该分类的歌曲数。
 *
 * 数量为 0 的分类**不显示**：一个「WebDAV 0」的胶囊点进去只有一句空态提示，
 * 既占位置又容易让人以为还有歌没加载出来（关掉 WebDAV 之后尤其明显）。
 * 「全部」永远保留 —— 它是唯一的退出筛选入口，哪怕整个曲库为空也要在。
 */
@Composable
internal fun SongSourceBar(
    selected: SongSourceFilter,
    total: Int,
    counts: Map<SongOrigin, Int>,
    onSelect: (SongSourceFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SongSourceFilter.entries.forEach { filter ->
            val count = filter.origin?.let { counts[it] ?: 0 } ?: total
            // forEach 是 inline，RowScope 内的非局部返回要绕开：判断写在 if 里
            if (filter.origin == null || count > 0) {
                SourceChip(
                    filter = filter,
                    count = count,
                    selected = filter == selected,
                    onClick = { onSelect(filter) },
                )
            }
        }
    }
}

@Composable
private fun SourceChip(
    filter: SongSourceFilter,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val content = if (selected) colors.primary else colors.onSurfaceVariant
    Box(
        modifier =
            Modifier
                .height(34.dp)
                .alpha(if (!selected && count == 0) 0.55f else 1f)
                .clip(ChipShape)
                .background(if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceVariant.copy(alpha = 0.35f))
                .border(
                    width = 1.dp,
                    color = if (selected) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.5f),
                    shape = ChipShape,
                ).clickable(onClick = onClick)
                .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = filter.icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = stringResource(filter.labelRes),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = content,
                maxLines = 1,
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = content.copy(alpha = 0.65f),
                maxLines = 1,
            )
        }
    }
}

private val FeiniuTint = Color(0xFF00897B)
private val WebDavTint = Color(0xFF1E88E5)

/**
 * 歌曲行里的小来源角标。
 *
 * 只标远端：一屏几十首本地歌全挂个「本地」纯属噪音，而「这首在 NAS 上、
 * 没网就播不了」才是需要提前知道的信息。
 */
@Composable
internal fun SongOriginTag(
    origin: SongOrigin,
    modifier: Modifier = Modifier,
) {
    val labelRes =
        when (origin) {
            SongOrigin.FEINIU -> R.string.song_source_feiniu
            SongOrigin.WEBDAV -> R.string.song_source_webdav
            SongOrigin.LOCAL -> return
        }
    val tint = if (origin == SongOrigin.FEINIU) FeiniuTint else WebDavTint
    Text(
        text = stringResource(labelRes),
        style = MaterialTheme.typography.labelSmall,
        color = tint,
        maxLines = 1,
        modifier =
            modifier
                .clip(RoundedCornerShape(4.dp))
                .background(tint.copy(alpha = 0.14f))
                .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}
