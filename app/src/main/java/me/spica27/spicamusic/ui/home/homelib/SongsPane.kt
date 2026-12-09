package me.spica27.spicamusic.ui.home.homelib

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SortByAlpha
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.artwork
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.storage.impl.remote.RemoteSources
import me.spica27.spicamusic.storage.impl.remote.RemoteSources.SongOrigin
import me.spica27.spicamusic.ui.dialog.SortMenuOption
import me.spica27.spicamusic.ui.home.HomeViewModel
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.navigation.PlaylistPickerRoute
import me.spica27.spicamusic.ui.navigation.PopupAnchor
import me.spica27.spicamusic.ui.navigation.SearchRoute
import me.spica27.spicamusic.ui.navigation.SongMenuRoute
import me.spica27.spicamusic.ui.navigation.SortMenuDialogRoute
import me.spica27.spicamusic.ui.player.LocalPlayerViewModel
import me.spica27.spicamusic.ui.theme.LocalReducedMotion
import me.spica27.spicamusic.ui.widget.AlphabetIndexer
import me.spica27.spicamusic.ui.widget.AudioCover
import me.spica27.spicamusic.ui.widget.AudioQualityBadges
import org.koin.compose.viewmodel.koinActivityViewModel

/** 歌曲列表排序方式：与曲库页同款选项，标题排序用 sortName，方便 A–Z 定位。 */
@Immutable
private enum class SongListSortMode(
    val option: SortMenuOption,
    val comparator: Comparator<Song>,
) {
    TitleAsc(
        SortMenuOption("title_asc", R.string.sort_song_title_az, Icons.Default.SortByAlpha),
        compareBy<Song, String>(String.CASE_INSENSITIVE_ORDER) { song -> song.sortName.ifBlank { song.displayName } },
    ),
    TitleDesc(
        SortMenuOption("title_desc", R.string.sort_song_title_za, Icons.Default.SortByAlpha),
        compareBy<Song, String>(String.CASE_INSENSITIVE_ORDER) { song -> song.sortName.ifBlank { song.displayName } }.reversed(),
    ),
    ArtistAsc(
        SortMenuOption("artist_asc", R.string.sort_song_artist_az, Icons.Default.Person),
        compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist },
    ),
    ArtistDesc(
        SortMenuOption("artist_desc", R.string.sort_song_artist_za, Icons.Default.Person),
        compareBy(String.CASE_INSENSITIVE_ORDER, Song::artist).reversed(),
    ),
    DurationAsc(
        SortMenuOption("duration_asc", R.string.sort_song_duration_asc, Icons.Default.Schedule),
        compareBy { it.duration },
    ),
    DurationDesc(
        SortMenuOption("duration_desc", R.string.sort_song_duration_desc, Icons.Default.Schedule),
        compareByDescending { it.duration },
    ),
}

private val DefaultSongSortMode = SongListSortMode.TitleAsc

private val IndexerLetters: List<String> = ('A'..'Z').map(Char::toString) + "#"

/** 歌曲 → 索引条字母：非 A–Z 的首字（数字、日文、中文等）统一归入 # */
internal fun Song.indexerLetter(): String {
    val c = sortName.trim().uppercase().firstOrNull() ?: return "#"
    return if (c in 'A'..'Z') c.toString() else "#"
}

/**
 * 双栏主页右侧的歌曲列表：标题 + 搜索、随机播放 + 计数、排序、队列入口、
 * 带 SQ/HQ 角标与「加入歌单 / 更多」的歌曲行，以及右缘 A–Z 快速滚动条。
 */
@Composable
internal fun SongsPane(
    bottomContentPadding: Dp,
    onOpenQueue: () -> Unit,
) {
    val backStack = LocalBackStack.current
    val homeViewModel: HomeViewModel = koinActivityViewModel()
    val playerViewModel = LocalPlayerViewModel.current
    val scope = rememberCoroutineScope()

    val allSongs by homeViewModel.allSongs.collectAsStateWithLifecycle()
    val currentMediaItem by playerViewModel.currentMediaItem.collectAsStateWithLifecycle()
    val playingMediaId = currentMediaItem?.mediaId

    var sortMode by rememberSaveable { mutableStateOf(DefaultSongSortMode) }
    var sourceFilter by rememberSaveable { mutableStateOf(SongSourceFilter.ALL) }

    // 来源只算一遍，按 mediaStoreId 存起来：列表滚动时每行直接查表，不再解析 URL。
    // 判定看 id 命名空间（RemoteSources.originOf），不看主机 —— 主机是扫描那一刻的
    // 配置快照，改过地址或从直连切到中继之后，历史行就会跑到错的分类里。
    val originById =
        remember(allSongs) {
            allSongs.associate { it.mediaStoreId to RemoteSources.originOf(it.mediaStoreId, it.path) }
        }
    val sourceCounts =
        remember(originById) {
            originById.values.groupingBy { it }.eachCount()
        }
    val visibleSongs =
        remember(allSongs, originById, sourceFilter) {
            val origin = sourceFilter.origin
            if (origin == null) allSongs else allSongs.filter { originById[it.mediaStoreId] == origin }
        }

    val sortedSongs =
        remember(visibleSongs, sortMode) {
            visibleSongs.sortedWith(sortMode.comparator)
        }

    // 选中的音源变成 0 首（关掉 WebDAV、退出飞牛登录、歌被删光）时胶囊本身会隐藏，
    // 不能让界面停在一个看不见的筛选上：直接退回「全部」，列表跟着恢复。
    LaunchedEffect(sourceCounts) {
        val origin = sourceFilter.origin
        if (origin != null && (sourceCounts[origin] ?: 0) == 0) {
            sourceFilter = SongSourceFilter.ALL
        }
    }

    // 字母 → 首个条目下标，用于快滚条定位；index → 字母，用于反向高亮
    val sectionStart =
        remember(sortedSongs) {
            val map = mutableMapOf<String, Int>()
            sortedSongs.forEachIndexed { index, song ->
                map.putIfAbsent(song.indexerLetter(), index)
            }
            map.toMap()
        }
    val letterByIndex =
        remember(sortedSongs) {
            sortedSongs.map { it.indexerLetter() }
        }
    val listState = rememberLazyListState()
    val activeLetter by remember {
        derivedStateOf {
            letterByIndex.getOrNull(listState.firstVisibleItemIndex)
        }
    }
    val enabledLetters = remember(sectionStart) { sectionStart.keys.toSet() }

    Column(modifier = Modifier.fillMaxSize()) {
        // 标题行：歌曲 + 搜索
        PaneHeader(
            title = stringResource(R.string.music_tab_songs),
            trailing = {
                IconButton(onClick = { backStack.add(SearchRoute) }) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = stringResource(R.string.search),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
        // 控制行：随机播放 + 计数 / 排序 / 队列
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PaneHorizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PaneIconGap),
        ) {
            IconButton(onClick = {
                val songs = sortedSongs
                if (songs.isEmpty()) return@IconButton
                // 随机播放 = 把当前列表打乱后整列交给播放器。
                // 只随机起始曲不够：队列仍按 A–Z 原序，下一首就是字母相邻的那首，
                // 听起来完全不像随机（尤其播放模式不是「随机」时，后续全按原序走）。
                val shuffled = songs.shuffled()
                playerViewModel.updatePlaylistWithSongs(
                    songs = shuffled,
                    startSong = shuffled.first(),
                    autoStart = true,
                )
            }) {
                Icon(
                    imageVector = Icons.Rounded.Shuffle,
                    contentDescription = stringResource(R.string.shuffle_play),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = sortedSongs.size.toString(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            PaneSortButton(
                active = sortMode != DefaultSongSortMode,
                onClick = { anchor ->
                    backStack.add(
                        SortMenuDialogRoute(
                            anchorIcon = Icons.AutoMirrored.Filled.Sort,
                            options = SongListSortMode.entries.map { it.option },
                            selectedId = sortMode.option.id,
                            onSelect = { id ->
                                SongListSortMode.entries
                                    .firstOrNull { it.option.id == id }
                                    ?.let { sortMode = it }
                            },
                            anchor = anchor,
                        ),
                    )
                },
            )
            IconButton(onClick = onOpenQueue) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.QueueMusic,
                    contentDescription = stringResource(R.string.queue_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 来源分类：全部 / 本地 / WebDAV / 飞牛（带每类歌曲数）
        SongSourceBar(
            selected = sourceFilter,
            total = allSongs.size,
            counts = sourceCounts,
            onSelect = { sourceFilter = it },
            modifier =
                Modifier.padding(
                    start = PaneHorizontalPadding,
                    end = PaneHorizontalPadding,
                    top = 4.dp,
                    bottom = 4.dp,
                ),
        )

        if (sortedSongs.isEmpty()) {
            PaneEmptyState(
                icon = Icons.Rounded.MusicNote,
                text =
                    stringResource(
                        if (sourceFilter == SongSourceFilter.ALL) {
                            R.string.music_no_songs_title
                        } else {
                            R.string.song_source_empty
                        },
                    ),
                modifier = Modifier.weight(1f),
            )
        } else {
            Box(modifier = Modifier.weight(1f)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding =
                        PaddingValues(
                            start = PaneHorizontalPadding,
                            end = 36.dp,
                            top = 4.dp,
                            bottom = bottomContentPadding + 16.dp,
                        ),
                ) {
                    itemsIndexed(
                        items = sortedSongs,
                        key = { _, song -> "lib-song:${song.mediaStoreId}" },
                        contentType = { _, _ -> "song" },
                    ) { _, song ->
                        LibrarySongRow(
                            song = song,
                            origin = originById[song.mediaStoreId],
                            isPlaying = playingMediaId == song.mediaStoreId.toString(),
                            onClick = {
                                playerViewModel.updatePlaylistWithSongs(
                                    songs = sortedSongs,
                                    startSong = song,
                                    autoStart = true,
                                )
                            },
                            onLongClick = { backStack.add(SongMenuRoute(song)) },
                            onAddToPlaylist = { backStack.add(PlaylistPickerRoute(song)) },
                            onOpenMenu = { backStack.add(SongMenuRoute(song)) },
                        )
                    }
                }
                AlphabetIndexer(
                    letters = IndexerLetters,
                    enabledLetters = enabledLetters,
                    activeLetter = activeLetter,
                    onLetterSelected = { letter ->
                        sectionStart[letter]?.let { index ->
                            scope.launch { listState.scrollToItem(index) }
                        }
                    },
                    modifier =
                        Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 4.dp)
                            .fillMaxHeight()
                            .padding(vertical = 32.dp),
                )
            }
        }
    }
}

/** 歌曲行：封面 + 标题 + 音质角标 · 歌手·专辑 + 加入歌单 + 更多 */
@Composable
internal fun LibrarySongRow(
    song: Song,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onOpenMenu: () -> Unit,
    modifier: Modifier = Modifier,
    /** 音源来源；非本地的会在第二行前面显示一个小标签 */
    origin: SongOrigin? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AudioCover(
            artwork = song.artwork(),
            modifier =
                Modifier
                    .size(52.dp)
                    .clip(MaterialTheme.shapes.medium),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = song.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (isPlaying) colors.primary else colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AudioQualityBadges(song = song, modifier = Modifier.padding(start = 0.dp))
                if (origin != null && origin != SongOrigin.LOCAL) {
                    SongOriginTag(origin)
                }
                Text(
                    text =
                        listOf(
                            song.artist.ifBlank { stringResource(R.string.unknown_artist) },
                            song.album,
                        ).filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            trailing != null -> trailing()
            isPlaying -> PlayingIndicator()
        }
        IconButton(onClick = onAddToPlaylist, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = stringResource(R.string.add_to_playlist),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(onClick = onOpenMenu, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Rounded.MoreVert,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** 播放中的三根律动条（reducedMotion 时静止） */
@Composable
internal fun PlayingIndicator(modifier: Modifier = Modifier) {
    val reducedMotion = LocalReducedMotion.current
    val transition = rememberInfiniteTransition(label = "libPlayingBars")
    val heights =
        List(3) { i ->
            transition.animateFloat(
                initialValue = 4f,
                targetValue = 14f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(420 + i * 130, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                label = "bar$i",
            )
        }
    val static = listOf(8f, 13f, 6f)
    Row(
        modifier = modifier.height(16.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
        verticalAlignment = Alignment.Bottom,
    ) {
        heights.forEachIndexed { index, anim ->
            Box(
                Modifier
                    .width(3.dp)
                    .height((if (reducedMotion) static[index] else anim.value).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

/** 排序按钮：复用 SortMenuDialogRoute 的锚点协议 */
@Composable
internal fun PaneSortButton(
    active: Boolean,
    onClick: (PopupAnchor) -> Unit,
    modifier: Modifier = Modifier,
) {
    var anchor by remember { mutableStateOf<PopupAnchor?>(null) }
    val tint =
        if (active) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    val label = stringResource(R.string.music_sort_cd)
    Box(
        modifier =
            modifier
                .size(40.dp)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInWindow()
                    anchor =
                        PopupAnchor(
                            x = pos.x,
                            y = pos.y,
                            width = coords.size.width.toFloat(),
                            height = coords.size.height.toFloat(),
                        )
                }.clip(CircleShape)
                .clickable { anchor?.let(onClick) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.Sort,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** 图标占位空态 */
@Composable
internal fun PaneEmptyState(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.size(40.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
