package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.storage.impl.db.AppDatabase
import me.spica27.spicamusic.storage.impl.entity.SongEntity
import me.spica27.spicamusic.storage.impl.entity.TagStatus
import me.spica27.spicamusic.storage.impl.index.IndexPolicy
import me.spica27.spicamusic.storage.impl.remote.RemoteSources
import me.spica27.spicamusic.storage.impl.remote.ReplayGainTags
import me.spica27.spicamusic.storage.impl.index.IndexText
import me.spica27.spicamusic.storage.impl.index.TagJson
import me.spica27.spicamusic.storage.impl.scanner.AndroidIndexText
import me.spica27.spicamusic.storage.impl.scanner.LibraryWriter
import me.spica27.spicamusic.storage.impl.scanner.SongRowBuilder
import timber.log.Timber

/**
 * WebDAV 曲库桥：扫描远端 → 写 Song 表（mediaStoreId 为负数稳定哈希）→
 * 播放时学习时长回写。
 *
 * 为什么用负 mediaStoreId 而不是加来源列：Song.mediaStoreId 是全项目播放 URI、
 * 收藏、歌单交叉引用（playlistsongcrossref.mediaId）、播放统计的统一键，
 * 加列要动整条映射链；负数段天然不与 MediaStore 的正数段冲突，
 * 本地扫描器只要把负 id 排除出 removed 就能安全共存。
 */
class WebDavLibrary(
    private val context: Context,
    private val database: AppDatabase,
) {
    private val songDao = database.songDao()
    private val libraryDao = database.libraryDao()
    private val text: IndexText = AndroidIndexText.instance

    private companion object {
        /** 标签一般都在开头；128KB 够覆盖 FLAC 的 VORBIS_COMMENT 和前几个 block。 */
        const val SNIFF_BYTES = 128 * 1024

        /** ID3v2 声明长度超过这个就不再补取：再大基本都是内嵌图，增益帧排在后面极少见。 */
        const val MAX_TAG_BYTES = 2 * 1024 * 1024

        /** 嗅探并发：和封面预热同一量级，别把 NAS 打出 429。 */
        const val SNIFF_CONCURRENCY = 3

        const val SNIFF_BATCH = 24
    }

    /** 关系重建入口：远端歌要和本地歌走同一套艺人 / 专辑索引。 */
    private val writer = LibraryWriter(database)

    /** 远端歌曲数量（设置页展示用）。 */
    suspend fun remoteSongCount(): Int =
        songDao.getRemoteRows().count { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }

    /**
     * 全量扫描远端目录并入库。
     * @return 成功时 Pair(收录数, 扫描目录数)；失败时抛异常（消息已是人话）。
     */
    suspend fun scan(onProgress: (Int) -> Unit = {}): Pair<Int, Int> {
        val cfg = WebDavStore.active(context)
            ?: throw IllegalStateException("请先启用 WebDAV 并填写服务器地址")
        val tracks = WebDavClient.scan(cfg, onProgress)
        // 歌曲封面映射随扫描整体替换；封面字节由 fetcher 按需认证下载并缓存
        WebDavCovers.replaceAll(
            context,
            tracks.mapNotNull { t -> t.coverUrl?.let { t.url to it } }.toMap(),
        )

        // 旧行按 mediaStoreId 建索引：继续存在的行保留 songId（保住艺人关系键）、
        // 喜欢 / 忽略 / 波形等用户状态；消失的行删除。
        // 归属按 id 命名空间判（见 RemoteSources.originOf），**不看主机名**：
        // 飞牛音乐的歌同样是负数 id 存在同一张表里，混进来就会被当成「本次没扫到」
        // 整个删掉；反过来，主机名判法会把「换过地址的旧行」漏在表里清不掉。
        val existing = songDao
            .getRemoteSongs()
            .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
            .associateBy { it.mediaStoreId }
        val seen = HashSet<Long>(tracks.size)
        val upserts = ArrayList<SongEntity>(tracks.size)
        var unchanged = 0
        for (t in tracks) {
            val id = WebDavClient.remoteId(t.url)
            if (!seen.add(id)) continue   // 同一 URL 重复出现只收一次
            val old = existing[id]
            // 增量：size + mtime（秒）+ 目录名 + 文件名都没变，说明这行不需要重写。
            // 大曲库重扫时这是主要的省事手段——PROPFIND 全量遍历不可避免，但写放大可以避免。
            if (old != null &&
                old.size == t.size &&
                old.dateModified == t.mtimeSec &&
                old.album == t.album &&
                old.displayName == t.title &&
                old.artist == t.artist.ifEmpty { "未知艺人" }
            ) {
                unchanged++
                continue
            }
            val learned = WebDavDurations.get(context, t.url)
            val artistName = t.artist.trim()
            upserts.add(
                SongEntity(
                    songId = old?.songId ?: 0,
                    mediaStoreId = id,
                    path = t.url,
                    size = t.size,
                    mimeType = mimeTypeOf(t.url),
                    dateModified = t.mtimeSec,
                    displayName = t.title,
                    artist = artistName.ifEmpty { "未知艺人" },
                    album = t.album,
                    // 关系重建的输入：远端歌没有标签读取，用文件名 / 目录名推断出的
                    // 艺人写进原始标签列，才能和本地歌一起进艺人页、专辑页
                    artistTags = if (artistName.isEmpty()) "[]" else TagJson.encode(listOf(artistName)),
                    albumArtistTags = if (artistName.isEmpty()) "[]" else TagJson.encode(listOf(artistName)),
                    duration = learned,
                    sampleRate = 0,
                    bitRate = 0,
                    channels = 0,
                    digit = 0,
                    codec = codecOf(t.url),
                    tagStatus = TagStatus.FALLBACK,
                    // 与本地扫描同版本，避免 hasStaleTags 把远端行当成待重提取
                    tagVersion = SongRowBuilder.TAG_VERSION,
                    albumId = old?.albumId,
                    sortName = text.sortName(t.title),
                    like = old?.like ?: false,
                    isIgnore = old?.isIgnore ?: false,
                    sort = old?.sort ?: 0,
                    waveformData = old?.waveformData,
                    // 远端文件的 mtime 变了才算换内容；否则沿用已算好的响度
                    lufs = if (old != null && old.size == t.size && old.dateModified == t.mtimeSec) {
                        old.lufs
                    } else {
                        null
                    },
                )
            )
        }
        val removed = existing.keys.filter { it !in seen }
        database.withTransaction {
            removed.chunked(500).forEach { songDao.deleteSongsByMediaStoreIds(it) }
            songDao.upsertSongs(upserts)
        }
        rebuildRelations()
        Timber
            .tag("WebDav")
            .i("扫描完成：新增/变更 %d 首，未变 %d 首，移除 %d 首", upserts.size, unchanged, removed.size)
        return upserts.size + unchanged to tracks.size
    }

    /**
     * 重建艺人 / 专辑关系。
     *
     * 远端歌的 album 是目录名、artist 是文件名推断值，都写在 Song 表的索引输入列里；
     * 索引器是纯函数、只看整张表，所以扫完调一次就能让远端歌出现在艺人页 / 专辑页，
     * 本地歌的关系同时被幂等刷新（只写差异）。
     *
     * 规则沿用上次保存的解释规则（与设置里的「拆分艺人名」保持一致），
     * 没有记录时用默认规则，避免把用户的设置冲掉。
     */
    private suspend fun rebuildRelations() {
        runCatching {
            val policy =
                IndexPolicy.parse(libraryDao.state()?.indexPolicy ?: "")
                    ?: IndexPolicy.DEFAULT
            writer.reindex(policy)
            Timber.tag("WebDav").i("艺人 / 专辑关系已重建")
        }.onFailure { Timber.tag("WebDav").w(it, "重建关系失败（不影响播放）") }
    }

    /**
     * 扫描后的封面预热：后台把每首歌的封面抽一遍（限并发、可取消）。
     * 首次滚动列表时就不会一张张慢慢冒出来。
     */
    suspend fun prewarmCovers(onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        val urls = songDao
            .getRemoteRows()
            .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
            .map { it.path }
        WebDavCovers.prewarm(context, urls, onProgress)
    }

    /**
     * 关闭 WebDAV 时清掉这份远端曲库（行 + 封面映射 / 字节缓存 + 歌词缓存）。
     *
     * 为什么必须删行而不是只把开关置 false：曲库行留着，列表照旧显示这些歌，
     * 点下去照样带凭据发请求（配置里的账号密码并没有被清掉），用户看到的就是
     * 「关了还在放」。本地这份曲库本来就是远端目录的镜像，源关了镜像就该走，
     * 与飞牛「退出登录」的 clearLocal 是同一语义。
     *
     * 判「属于 WebDAV」一律走 [RemoteSources.isWebDavRow]（id 命名空间），
     * **不再看主机名**。旧实现按主机判，用户改过地址之后旧主机那批行反而漏掉，
     * 正是最该清掉的一批；同一台 NAS 上 WebDAV 目录和飞牛曲库路径撞车时也会漏判。
     *
     * 删完再查一遍：剩下的同源行直接按 id 补删。删不掉就说不清是「没扫到」还是
     * 「漏判」了，日志里留个数字，下次排障不用再靠猜。
     *
     * 远端歌用负数 mediaStoreId，删行不会碰到本地曲库。喜欢 / 播放次数随行一起
     * 丢失，重新启用后需要再扫一次。
     *
     * @return 被删掉的歌曲地址，调用方拿去回收音频缓存分片
     */
    suspend fun purge(): List<String> {
        val targets = songDao
            .getRemoteRows()
            .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
        if (targets.isEmpty()) {
            // 没有行也要清映射：重扫换过地址、歌被手动删过，映射里可能还有孤儿条目
            WebDavCovers.replaceAll(context, emptyMap())
            WebDavCovers.clearBytes(context)
            WebDavLyrics.clear(context)
            Timber.tag("WebDav").i("关闭 WebDAV：曲库里没有它的歌")
            return emptyList()
        }
        deleteRows(targets.map { it.mediaStoreId })
        // 复核：还有漏网的就按 id 直接补删（打印出来，方便确认到底是不是漏判）
        var left = songDao
            .getRemoteRows()
            .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
        if (left.isNotEmpty()) {
            Timber.tag("WebDav").w("关闭 WebDAV：首轮删完还剩 %d 首，补删一次", left.size)
            deleteRows(left.map { it.mediaStoreId })
            left = songDao
                .getRemoteRows()
                .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
        }
        WebDavCovers.replaceAll(context, emptyMap())
        WebDavCovers.clearBytes(context)
        WebDavLyrics.clear(context)
        rebuildRelations()
        Timber
            .tag("WebDav")
            .i(
                "关闭 WebDAV：移除 %d 首远端歌曲（复核剩余 %d）",
                targets.size,
                left.size,
            )
        return (targets + left).map { it.path }.distinct()
    }

    private suspend fun deleteRows(ids: List<Long>) {
        database.withTransaction {
            ids.chunked(500).forEach { songDao.deleteSongsByMediaStoreIds(it) }
        }
    }

    /**
     * 启动对账：WebDAV 已经关掉，曲库里却还有它的歌 —— 就清掉。
     *
     * 「关闭」那条链路只有一次机会：用户关掉设置页、进程被杀、清理时抛异常，
     * prefs 里 enabled 已经是 false，行却还留在表里。此后开关显示「已关闭」，
     * 列表照样有歌、点了照样能放，而用户没有任何入口再触发一次清理
     * （再点开关时 `setEnabled` 看到状态没变会直接返回）。这里每次启动兜一次底，
     * 把这个不一致的状态自己修回来。
     *
     * WebDAV 处于启用状态时直接返回，不扫表。
     *
     * @return 清掉的歌曲地址（调用方回收音频缓存分片），没清到东西就是空
     */
    suspend fun purgeIfDisabled(): List<String> {
        if (WebDavStore.load(context).enabled) return emptyList()
        if (songDao.getRemoteRows().none { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }) {
            return emptyList()
        }
        Timber.tag("WebDav").i("WebDAV 已关闭但曲库里还有它的歌，启动对账清理")
        return purge()
    }

    /**
     * 参考响度嗅探：只读每首歌开头的一小段，从标签里取 ReplayGain。
     *
     * 远端文件在 NAS 上，为了一个增益值把整首下回来不划算（旧版预分析就是这么干的，
     * 一首歌几十 MB）。增益标签都在文件开头，一次 Range 足够；ID3v2 的标签体积
     * 写在头里，碰到塞了整张封面的 2MB 标签就按声明长度精确再取一次。
     *
     * 单趟扫过所有缺值的远端行：失败的行保持 NULL，下次扫描再试，
     * 不会为了「没有标签的歌」在原地死循环。
     *
     * @return 补上响度的曲目数
     */
    suspend fun sniffLoudness(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int =
        coroutineScope {
            val cfg = WebDavStore.active(context) ?: return@coroutineScope 0
            val targets =
                songDao
                    .getRemoteLufsTargets()
                    .filter { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
            if (targets.isEmpty()) return@coroutineScope 0
            val gate = Semaphore(SNIFF_CONCURRENCY)
            val done = java.util.concurrent.atomic.AtomicInteger()
            val filled = java.util.concurrent.atomic.AtomicInteger()
            for (chunk in targets.chunked(SNIFF_BATCH)) {
                chunk
                    .map { target ->
                        async(Dispatchers.IO) {
                            gate.withPermit {
                                val bytes = tagBytes(cfg, target.path)
                                val lufs = bytes?.let { ReplayGainTags.lufsFrom(it) }
                                if (lufs != null &&
                                    runCatching {
                                        songDao.updateLufsByMediaStoreId(target.mediaStoreId, lufs)
                                    }.isSuccess
                                ) {
                                    filled.incrementAndGet()
                                }
                            }
                            onProgress(done.incrementAndGet(), targets.size)
                        }
                    }.awaitAll()
            }
            Timber
                .tag("WebDav")
                .i("响度嗅探：%d / %d 首从标签读到 ReplayGain", filled.get(), targets.size)
            filled.get()
        }

    /** 取标签所在的字节：先 128KB，ID3v2 声明了更大的标签就按声明长度再取一次。 */
    private fun tagBytes(cfg: WebDavStore.Config, url: String): ByteArray? {
        val head = WebDavHttp.getRange(cfg, url, 0, SNIFF_BYTES) ?: return null
        val tagLength = ReplayGainTags.id3TagLength(head)
        if (tagLength <= head.size || tagLength > MAX_TAG_BYTES) return head
        return WebDavHttp.getRange(cfg, url, 0, tagLength) ?: head
    }

    /**
     * 播放学到一首远端歌的真实时长：写学习表 + 回写 Song 表，
     * 列表立刻从 0:00 变成真实时长，重扫后也不会丢。
     */
    suspend fun learnDuration(mediaStoreId: Long, url: String, ms: Long) {
        if (ms < 1_000L || !WebDavClient.isRemoteId(mediaStoreId)) return
        WebDavDurations.put(context, url, ms)
        songDao.updateDurationByMediaStoreId(mediaStoreId, ms)
    }

    /**
     * 封面诊断：抽曲库第一首远端歌，把完整封面链路（目录图映射 → 认证下载 →
     * 内嵌图抽取）逐环节跑一遍并给出人话结论。用户报"封面读不出来"时，
     * 这一段能直接区分是映射缺失、下载被拒还是文件里本来就没有图。
     */
    suspend fun diagnoseCover(): String = withContext(Dispatchers.IO) {
        val cfg = WebDavStore.active(context) ?: return@withContext "请先启用 WebDAV 并填写服务器地址"
        val song = songDao
            .getRemoteSongs()
            .firstOrNull { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
            ?: return@withContext "曲库里还没有远端歌曲 —— 先扫描一次"
        val url = song.path
        // 展示用文件名解一下码：URL 里存的是百分号编码，%20 直接怼脸上没法看
        fun pretty(s: String): String =
            runCatching { java.net.URLDecoder.decode(s.substringAfterLast('/'), "UTF-8") }.getOrDefault(s)
        buildString {
            append("曲目：").append(pretty(url)).append('\n')
            append("分段请求：").append(WebDavHttp.probeRange(cfg, url)).append('\n')
            // 放在请求之后：上面的探测可能刚完成 Digest 挑战，这里才看得到协商结果
            append("认证：").append(WebDavHttp.authMode(cfg)).append('\n')
            val mapped = WebDavCovers.mappedCoverUrl(context, url)
            if (mapped != null) {
                val b = WebDavHttp.getBytes(cfg, mapped)
                append("目录封面：").append(pretty(mapped)).append(" → ")
                    .append(if (b == null) "下载失败" else "${b.size / 1024}KB").append('\n')
            } else {
                append("目录封面：映射里没有（服务器目录里可能没有图片文件）\n")
            }
            val r = RemoteCover.coverEx(cfg, url)
            append("内嵌封面：").append(
                when {
                    r.bytes != null -> "${r.bytes.size / 1024}KB"
                    !r.networkOk -> "读取失败（网络层被拒）"
                    else -> "没找到（文件里没有内嵌图）"
                }
            )
        }
    }

    /**
     * 歌词诊断：优先诊断**正在播放的那首**（用户报的问题一定是手上这首，
     * 抽曲库第一首常常根本不是同一首歌，结论会误导），找不到才退回第一首。
     */
    suspend fun diagnoseLyrics(mediaStoreId: Long? = null): String = withContext(Dispatchers.IO) {
        val current =
            mediaStoreId
                ?.takeIf { WebDavClient.isRemoteId(it) }
                ?.let { songDao.getSongByMediaStoreId(it) }
                ?.takeIf { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
        val song =
            current
                ?: songDao
                    .getRemoteSongs()
                    .firstOrNull { RemoteSources.isWebDavRow(it.mediaStoreId, it.path) }
                ?: return@withContext "曲库里还没有远端歌曲 —— 先扫描一次"
        WebDavLyrics.diagnose(context, song.path)
    }

    private fun mimeTypeOf(url: String): String {
        val ext = url.substringBeforeLast('?').substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            else -> "audio/*"
        }
    }

    private fun codecOf(url: String): String =
        url.substringBeforeLast('?').substringAfterLast('.', "").lowercase().uppercase()
            .ifEmpty { "WEBDAV" }
}
