package me.spica27.spicamusic.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import me.spcia.lyric_core.entity.SongLyrics
import me.spica27.spicamusic.feature.lyrics.domain.ExtraLyricsSource
import timber.log.Timber

/**
 * 把已启用的插件包装成播放器认识的歌词源。
 *
 * 多个插件并行请求：单个插件慢或挂掉都不该拖住其他源，
 * 引擎内部每个调用各用一个 JS 运行时，互不影响。
 */
class PluginLyricsSource(
    private val store: PluginStore,
    private val engine: PluginEngine,
) : ExtraLyricsSource {
    override suspend fun search(
        title: String,
        artist: String,
    ): List<SongLyrics> {
        if (title.isBlank()) return emptyList()
        val plugins =
            withContext(Dispatchers.IO) {
                store.installedEnabled().filter { it.manifest.supportsLyrics }
            }
        if (plugins.isEmpty()) return emptyList()

        return withContext(Dispatchers.IO) {
            coroutineScope {
                plugins
                    .map { plugin ->
                        async {
                            runCatching {
                                engine.getLyrics(plugin, PluginSongQuery(title = title, artist = artist))
                            }.onFailure { error ->
                                Timber.tag(TAG).w(error, "插件 ${plugin.manifest.id} 获取歌词失败")
                            }.getOrDefault(emptyList())
                        }
                    }.awaitAll()
                    .flatten()
                    .map { candidate -> candidate.toSongLyrics() }
            }
        }
    }

    private fun PluginLyricsCandidate.toSongLyrics(): SongLyrics =
        SongLyrics(
            id = stableId(),
            name = title.ifBlank { "$pluginName · $pluginId" },
            artist = artist,
            album = album,
            albumArt = "",
            duration = 0,
            lyrics = rawLyrics,
        )

    /**
     * 来源 ID 用负数：内置源的 id 是正数，这样两边不会在
     * 「正在使用的来源」匹配时撞车。同一插件对同一首歌的结果保持稳定。
     */
    private fun PluginLyricsCandidate.stableId(): Long {
        val hash = "$pluginId|$title|$artist".hashCode().toLong()
        return if (hash >= 0L) -hash - 1L else hash
    }

    private companion object {
        const val TAG = "PluginLyricsSource"
    }
}
