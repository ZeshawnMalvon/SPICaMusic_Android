package me.spica27.spicamusic.ui.home.homelib

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.spica27.spicamusic.R
import me.spica27.spicamusic.artwork.artwork
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.ui.home.HomeViewModel
import me.spica27.spicamusic.ui.listeningstats.ListeningStatsViewModel
import me.spica27.spicamusic.ui.navigation.AlbumDetailRoute
import me.spica27.spicamusic.ui.navigation.ArtistDetailRoute
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import me.spica27.spicamusic.ui.navigation.PlaylistCreatorRoute
import me.spica27.spicamusic.ui.navigation.PlaylistDetailRoute
import me.spica27.spicamusic.ui.navigation.PlaylistPickerRoute
import me.spica27.spicamusic.ui.navigation.SongMenuRoute
import me.spica27.spicamusic.ui.player.LocalPlayerViewModel
import me.spica27.spicamusic.ui.playlist.PlaylistViewModel
import me.spica27.spicamusic.ui.widget.AudioCover
import me.spica27.spicamusic.ui.widget.PlaylistCoverView
import me.spica27.spicamusic.ui.widget.artistDisplay
import me.spica27.spicamusic.ui.widget.displayName
import org.koin.compose.viewmodel.koinActivityViewModel
import java.util.concurrent.TimeUnit
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items as listItems

// ── 专辑 ──────────────────────────────────────────────────────────────────

@Composable
internal fun AlbumsPane(bottomContentPadding: Dp) {
    val backStack = LocalBackStack.current
    val homeViewModel: HomeViewModel = koinActivityViewModel()
    val albums by homeViewModel.albums.collectAsStateWithLifecycle()
    val sorted =
        remember(albums) {
            albums.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        }

    Column(modifier = Modifier.fillMaxSize()) {
        PaneHeader(title = stringResource(R.string.music_tab_albums))
        if (sorted.isEmpty()) {
            PaneEmptyState(
                icon = Icons.Rounded.MusicNote,
                text = stringResource(R.string.music_no_albums_title),
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        start = PaneHorizontalPadding,
                        end = PaneHorizontalPadding,
                        top = 4.dp,
                        bottom = bottomContentPadding + 16.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                gridItems(
                    items = sorted,
                    key = { "lib-album:${it.id}" },
                    contentType = { "album" },
                ) { album ->
                    Column(
                        modifier =
                            Modifier
                                .clip(MaterialTheme.shapes.large)
                                .clickable { backStack.add(AlbumDetailRoute(album)) },
                    ) {
                        AudioCover(
                            artwork = album.artwork(),
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(MaterialTheme.shapes.large),
                        )
                        Text(
                            text = album.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Text(
                            text =
                                listOf(
                                    album.artistDisplay(),
                                    stringResource(R.string.songs_count_format, album.numberOfSongs),
                                ).filter(String::isNotBlank).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

// ── 艺术家 ────────────────────────────────────────────────────────────────

@Composable
internal fun ArtistsPane(bottomContentPadding: Dp) {
    val backStack = LocalBackStack.current
    val homeViewModel: HomeViewModel = koinActivityViewModel()
    val artists by homeViewModel.artists.collectAsStateWithLifecycle()
    val sorted =
        remember(artists) {
            artists.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }

    Column(modifier = Modifier.fillMaxSize()) {
        PaneHeader(title = stringResource(R.string.music_tab_artists))
        if (sorted.isEmpty()) {
            PaneEmptyState(
                icon = Icons.Rounded.Person,
                text = stringResource(R.string.music_no_artists_title),
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        start = PaneHorizontalPadding,
                        end = PaneHorizontalPadding,
                        top = 4.dp,
                        bottom = bottomContentPadding + 16.dp,
                    ),
            ) {
                listItems(
                    items = sorted,
                    key = { "lib-artist:${it.artistId}" },
                    contentType = { "artist" },
                ) { artist ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable { backStack.add(ArtistDetailRoute(artist)) }
                                .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AudioCover(
                            artwork = artist.artwork(),
                            modifier =
                                Modifier
                                    .size(52.dp)
                                    .clip(CircleShape),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = artist.displayName(),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.songs_count_format, artist.songCount),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

// ── 文件夹 ────────────────────────────────────────────────────────────────

/** 按歌曲所在目录分组（只对本地文件有意义）。 */
private fun Song.folderPath(): String = path.substringBeforeLast('/', "")

/**
 * 目录页只列本地歌曲。
 *
 * 远端曲目（WebDAV / 飞牛音乐）的 path 是接口地址，按 URL 切目录会把整个远端曲库
 * 折叠成一行「http://nas:5666/music/api/v1/track」——点进去是全部远端歌，
 * 对「按文件夹找歌」这件事毫无意义。远端曲库走专辑 / 艺人页。
 */
private fun Song.isLocalFile(): Boolean = !path.startsWith("http://", ignoreCase = true) && !path.startsWith("https://", ignoreCase = true)

@Composable
internal fun FoldersPane(bottomContentPadding: Dp) {
    val backStack = LocalBackStack.current
    val homeViewModel: HomeViewModel = koinActivityViewModel()
    val playerViewModel = LocalPlayerViewModel.current
    val allSongs by homeViewModel.allSongs.collectAsStateWithLifecycle()

    val localSongs = remember(allSongs) { allSongs.filter { it.isLocalFile() } }

    val folders =
        remember(localSongs) {
            localSongs
                .groupBy { it.folderPath() }
                .map { (path, songs) ->
                    Triple(path, songs, songs.minOfOrNull { it.displayName.lowercase() } ?: "")
                }.sortedBy { (_, _, sortKey) -> sortKey }
        }
    var selectedFolder by rememberSaveable { mutableStateOf<String?>(null) }

    val folderSongs =
        remember(localSongs, selectedFolder) {
            val songs = localSongs.filter { it.folderPath() == selectedFolder }
            songs.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        }

    val currentFolder = selectedFolder
    when (currentFolder) {
        null -> {
            Column(modifier = Modifier.fillMaxSize()) {
                PaneHeader(title = stringResource(R.string.folders_title))
                if (folders.isEmpty()) {
                    PaneEmptyState(
                        icon = Icons.Rounded.Folder,
                        text = stringResource(R.string.music_no_songs_title),
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding =
                            PaddingValues(
                                start = PaneHorizontalPadding,
                                end = PaneHorizontalPadding,
                                top = 4.dp,
                                bottom = bottomContentPadding + 16.dp,
                            ),
                    ) {
                        listItems(
                            items = folders,
                            key = { (path, _, _) -> "lib-folder:$path" },
                            contentType = { "folder" },
                        ) { (path, songs, _) ->
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { selectedFolder = path }
                                        .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier =
                                        Modifier
                                            .size(44.dp)
                                            .clip(MaterialTheme.shapes.medium)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Folder,
                                        contentDescription = null,
                                        tint = Color(0xFF1E88E5),
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = path.substringAfterLast('/').ifBlank { path },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = path,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.songs_count_format, songs.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        else -> {
            Column(modifier = Modifier.fillMaxSize()) {
                PaneHeader(
                    title = currentFolder.substringAfterLast('/').ifBlank { currentFolder },
                    trailing = {
                        IconButton(onClick = { selectedFolder = null }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.back),
                            )
                        }
                    },
                )
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding =
                        PaddingValues(
                            start = PaneHorizontalPadding,
                            end = PaneHorizontalPadding,
                            top = 4.dp,
                            bottom = bottomContentPadding + 16.dp,
                        ),
                ) {
                    itemsIndexed(
                        items = folderSongs,
                        key = { _, song -> "lib-folder-song:${song.mediaStoreId}" },
                        contentType = { _, _ -> "song" },
                    ) { _, song ->
                        LibrarySongRow(
                            song = song,
                            isPlaying = false,
                            onClick = {
                                playerViewModel.updatePlaylistWithSongs(
                                    songs = folderSongs,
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
            }
        }
    }
}

// ── 歌单 ──────────────────────────────────────────────────────────────────

@Composable
internal fun PlaylistsPane(bottomContentPadding: Dp) {
    val backStack = LocalBackStack.current
    val viewModel: PlaylistViewModel = koinActivityViewModel()
    val playlistsWithCover by viewModel.playlistsWithCover.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize()) {
        PaneHeader(
            title = stringResource(R.string.my_playlists),
            trailing = {
                IconButton(onClick = { backStack.add(PlaylistCreatorRoute) }) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.create_playlist_title),
                    )
                }
            },
        )
        if (playlistsWithCover.isEmpty()) {
            PaneEmptyState(
                icon = Icons.Rounded.MusicNote,
                text = stringResource(R.string.no_playlists_yet),
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 140.dp),
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        start = PaneHorizontalPadding,
                        end = PaneHorizontalPadding,
                        top = 4.dp,
                        bottom = bottomContentPadding + 16.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                gridItems(
                    items = playlistsWithCover,
                    key = {
                        it.playlist.playlistId ?: it.playlist.playlistName
                            .hashCode()
                            .toLong()
                    },
                    contentType = { "playlist" },
                ) { item ->
                    Column(
                        modifier =
                            Modifier
                                .clip(MaterialTheme.shapes.large)
                                .clickable { backStack.add(PlaylistDetailRoute(item.playlist)) },
                    ) {
                        PlaylistCoverView(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(MaterialTheme.shapes.large),
                            coverMediaStoreIds = item.coverMediaStoreIds,
                        )
                        Text(
                            text = item.playlist.playlistName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Text(
                            text = stringResource(R.string.songs_count, item.songCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

// ── 统计 ──────────────────────────────────────────────────────────────────

@Composable
internal fun StatsPane(bottomContentPadding: Dp) {
    val viewModel: ListeningStatsViewModel = koinActivityViewModel()
    val weeklyStats by viewModel.weeklyStats.collectAsStateWithLifecycle()
    val allTimeStats by viewModel.allTimeStats.collectAsStateWithLifecycle()
    val topSongs by viewModel.topSongs.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding =
            PaddingValues(
                start = PaneHorizontalPadding,
                end = PaneHorizontalPadding,
                bottom = bottomContentPadding + 16.dp,
            ),
    ) {
        item(key = "stats-header") {
            PaneHeader(title = stringResource(R.string.listening_stats))
        }
        item(key = "stats-weekly") {
            StatsCard(
                title = stringResource(R.string.stats_last_week),
                stats = weeklyStats,
            )
        }
        item(key = "stats-all-time") {
            StatsCard(
                title = stringResource(R.string.stats_all_time),
                stats = allTimeStats,
            )
        }
        if (topSongs.isNotEmpty()) {
            item(key = "stats-top-title") {
                Text(
                    text = stringResource(R.string.stats_top_songs),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                )
            }
            itemsIndexed(
                items = topSongs,
                key = { _, item -> "stats-top:${item.songId}" },
                contentType = { _, _ -> "top-song" },
            ) { index, item ->
                val song = item.song
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = (index + 1).toString(),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    AudioCover(
                        artwork = song?.artwork(),
                        modifier =
                            Modifier
                                .size(44.dp)
                                .clip(MaterialTheme.shapes.medium),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = song?.displayName ?: stringResource(R.string.unknown_song),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text =
                                listOfNotNull(
                                    song?.artist?.takeIf(String::isNotBlank),
                                    stringResource(R.string.play_count_format, item.playCount.toInt()),
                                ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatsCard(
    title: String,
    stats: me.spica27.spicamusic.common.entity.PlayStats?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(16.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (stats == null || stats.playEventCount <= 0L) {
            Text(
                text = stringResource(R.string.no_stats_data),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                StatsCell(
                    value = formatDuration(stats.totalPlayedDuration),
                    label = stringResource(R.string.stats_total_time),
                )
                StatsCell(
                    value = stats.playEventCount.toString(),
                    label = stringResource(R.string.play_count),
                )
                StatsCell(
                    value = stats.uniqueSongCount.toString(),
                    label = stringResource(R.string.unique_songs),
                )
            }
        }
    }
}

@Composable
private fun StatsCell(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 毫秒 → 「x小时x分 / x分钟 / 少于1分钟」，与专辑详情页同一套字符串 */
@Composable
private fun formatDuration(ms: Long): String {
    val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(ms)
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return when {
        hours > 0 -> stringResource(R.string.hours_minutes, hours, minutes)
        minutes > 0 -> stringResource(R.string.minutes, minutes)
        else -> stringResource(R.string.less_than_1_minute)
    }
}
