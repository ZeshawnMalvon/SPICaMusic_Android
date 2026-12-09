package me.spica27.spicamusic.storage.impl.feiniu

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.storage.impl.dao.SongDao
import me.spica27.spicamusic.storage.impl.db.AppDatabase
import me.spica27.spicamusic.storage.impl.entity.PlayHistoryEntity
import me.spica27.spicamusic.storage.impl.entity.PlaylistEntity
import me.spica27.spicamusic.storage.impl.entity.PlaylistSongCrossRefEntity
import me.spica27.spicamusic.storage.impl.entity.SongEntity
import me.spica27.spicamusic.storage.impl.entity.TagStatus
import me.spica27.spicamusic.storage.impl.index.IndexPolicy
import me.spica27.spicamusic.storage.impl.index.IndexText
import me.spica27.spicamusic.storage.impl.index.TagJson
import me.spica27.spicamusic.storage.impl.remote.ReplayGainTags
import me.spica27.spicamusic.storage.impl.scanner.AndroidIndexText
import me.spica27.spicamusic.storage.impl.scanner.LibraryWriter
import me.spica27.spicamusic.storage.impl.scanner.SongRowBuilder
import org.json.JSONObject
import timber.log.Timber
import java.io.File

/**
 * 飞牛音乐 → 本地曲库的桥。
 *
 * 和 WebDAV 走同一套约定：远端歌写进 Song 表、`mediaStoreId` 是负数稳定哈希
 * （这里以曲目 guid 为种子），于是播放器、队列、歌单、喜欢、统计、艺人 / 专辑页
 * 全都不用改——它们只认 `mediaStoreId` 这个键。
 *
 * 与 WebDAV 的差别只有来源本身：飞牛给的信息（时长、码率、采样率、位深、codec、
 * 专辑、多艺人和封面）全都是结构化字段，不用再从文件名和目录名猜。
 */
class FeiniuLibrary(
    private val context: Context,
    private val database: AppDatabase,
) {
    private val songDao = database.songDao()
    private val playlistDao = database.playlistDao()
    private val playHistoryDao = database.playHistoryDao()
    private val libraryDao = database.libraryDao()
    private val text: IndexText = AndroidIndexText.instance
    private val writer = LibraryWriter(database)

    init {
        // 令牌会过期，重登后要能写回配置
        FeiniuClient.bind(context)
    }

    data class SyncResult(
        val tracks: Int,
        val removed: Int,
        val playlists: Int,
        val favorites: Int,
        val historyImported: Int,
        /** 这一轮从标签里读到参考响度的曲目数（0 意味着这首歌群基本没有 ReplayGain）。 */
        val gains: Int = 0,
    )

    /** 曲库里现有的飞牛曲目数（设置页展示用）。按 id 段认领，见 sync 里的说明。 */
    suspend fun songCount(): Int = songDao.getRemoteSongs().count { FeiniuClient.isFeiniuId(it.mediaStoreId) }

    /** 登录并把令牌存下来；返回昵称（拿不到就返回用户名）。 */
    suspend fun login(
        server: String,
        user: String,
        pass: String,
        accessCode: String = "",
        onStep: (String) -> Unit = {},
    ): String {
        val deviceId = FeiniuSign.newDeviceId()
        val draft =
            FeiniuStore.Config(
                server = server,
                user = user,
                pass = pass,
                deviceId = deviceId,
                accessCode = accessCode,
            )
        if (!draft.hasServer) throw IllegalStateException("请先填写服务器地址或 FN ID")
        if (user.isBlank() || pass.isBlank()) throw IllegalStateException("请填写飞牛音乐账号和密码")
        FeiniuHttp.invalidate()
        // 填的是 FN ID：先问云端要连接参数、并行探出哪条链路现在能通，
        // 再拿这条地址去登录 —— 用户就不必知道端口该填 5666 还是 5667。
        // 解析不出来就退回当普通地址试一次：局域网主机名（`nas2024`）也长这样。
        var fnidError: Throwable? = null
        var target = draft
        var alternates = emptyList<FeiniuStore.Config>()
        if (FeiniuFnid.looksLike(server)) {
            try {
                val route = FeiniuFnid.connect(draft, server, onStep)
                target = route.config
                alternates = route.alternates
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                fnidError = e
                Timber.tag("Feiniu").w(e, "FN ID 解析失败，按服务器地址再试一次")
                onStep("按服务器地址重试…")
            }
        }
        // 只填了 IP/域名、没写端口：直接打到 80 是必然失败的（飞牛 HTTP 在 8000、
        // 音乐在 5666），先并行试一轮常见端口，选中能回 JSON 的那个。
        if (!FeiniuFnid.hasPort(target.serverAddress)) {
            FeiniuFnid.pickPort(target, onStep)?.let { target = it }
        }
        // 用户直接粘了中继域名（`xxx.5ddd.com`）时，`mode=relay` 必须补上，
        // 否则中继会当成直连拒绝 —— 这一条不做，登录一定是 401
        if (!target.relay && FeiniuFnid.isRelayHost(target.serverAddress)) {
            target = target.copy(relay = true)
        }
        // 先问一句"这颗 NAS 要不要访问码"。
        // 开了访问码之后，连 password-login 都会回 401 `unauthorized, please login
        // again` —— 那句话看起来像密码错、又像令牌过期，用户根本无从判断。
        // 与其把这个原话丢出去，不如自己问一次 `/access_code_verify` 把结论说准。
        onStep("正在检查访问码…")
        when (withContext(Dispatchers.IO) { FeiniuAccess.probe(target) }) {
            FeiniuAccess.State.REQUIRED ->
                throw FeiniuException(
                    if (accessCode.isBlank()) {
                        "这颗 NAS 的飞牛音乐开启了「访问码」—— 在下面「访问码」那一栏填上再登录。\n" +
                            "访问码在 NAS 的飞牛音乐设置里可以查看、修改或关闭；不填的话，" +
                            "包括登录在内的每个请求都会被拒为 unauthorized。"
                    } else {
                        "访问码不正确 —— 请在 NAS 的飞牛音乐设置里核对，或把访问码关掉。"
                    },
                    401,
                )
            else -> Unit
        }
        // 首选链路失败（而且是网络层失败）就按顺序换下一条。FN ID 往往能解析出
        // 好几条地址（内网 / 公网 / 中继），「探测有响应」不等于这条路此刻能登录。
        val tried = ArrayList<String>()
        var lastError: Throwable? = null
        var winner: FeiniuStore.Config? = null
        var result: FeiniuClient.Login? = null
        for (candidate in listOf(target) + alternates) {
            try {
                result = FeiniuClient.login(candidate, user, pass, deviceId)
                winner = candidate
                break
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Throwable) {
                lastError = e
                val why = e.message?.lineSequence()?.firstOrNull().orEmpty()
                tried += "${candidate.serverAddress}${if (candidate.relay) "（中继）" else ""} —— $why"
                // 服务器已经回过话（账号密码错）时换地址没有意义；但「鉴权被拒」
                // 值得换一条再试——中继链路可能不放行，内网直连却认。
                val authRejected = e is FeiniuException && e.auth
                if (!isNetworkish(e) && !authRejected) break
                onStep("这条不通，换下一条…")
            }
        }
        val done = result
        val okBase = winner
        if (done == null || okBase == null) {
            val err = lastError ?: IllegalStateException("登录失败")
            val head =
                buildString {
                    append(err.message ?: err.toString())
                    if (tried.size > 1) append("\n试过的地址：\n").append(tried.joinToString("\n") { "· $it" })
                    fnidError?.let { fn ->
                        append("\n云端按 FN ID 查询也没成功：").append(fn.message?.lineSequence()?.firstOrNull())
                        append("\n如果这是 NAS 的主机名，车机多半解析不了 —— 换成 NAS 的 IP（如 192.168.1.10）；")
                        append("如果这是 FN ID，确认飞牛 App 里 FN Connect 已开启。")
                    }
                }
            // 地址能连上、回来的却是网页：多半是这个端口上的服务不对，
            // 顺手扫一遍其它端口，把"能用哪个地址"直接写进报错。
            if (err is FeiniuException && err.notJson) {
                val hint =
                    try {
                        FeiniuFnid.diagnose(draft, onStep)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        ""
                    }.lines().firstOrNull { it.contains("可用") }
                if (hint != null) {
                    throw FeiniuException("$head\n$hint —— 把服务器地址改成它再试", err.code, notJson = true)
                }
                throw FeiniuException(head, err.code, notJson = true)
            }
            // 连不上时别只丢一句"端口没开"：自动扫一遍这台机器的常见端口，
            // 直接告诉用户到底哪个端口有服务、那个服务是不是飞牛音乐。
            if (isNetworkish(err)) {
                val extra =
                    try {
                        FeiniuFnid.diagnose(draft, onStep)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        ""
                    }
                if (extra.isNotBlank()) throw FeiniuException("$head\n$extra", -1)
            }
            throw err
        }
        // 登录是一次性的"纠正输入"机会：把粘进来的 /music、#/ 之类尾巴收干净再存，
        // 免得下次同步又拿着一条网页地址去请求接口。
        //
        // 输入是 FN ID 时，server 保留 FN ID 原文（设置页里看到的还是自己填的那个 ID，
        // 不会被探测出的链路地址顶掉），链路另存 resolvedServer 供 serverAddress 使用。
        val inputWasFnId = FeiniuFnid.looksLike(server)
        val cfg =
            okBase.copy(
                server = if (inputWasFnId) FeiniuFnid.normalizeId(server) else okBase.serverAddress,
                resolvedServer = if (inputWasFnId) okBase.serverAddress else "",
                enabled = true,
                token = done.token,
                deviceId = done.deviceId,
            )
        FeiniuStore.save(context, cfg)
        val who =
            done.name.ifBlank {
                runCatching { FeiniuClient.me(cfg) }.getOrDefault("")
            }
        return who.ifBlank { user }
    }

    /**
     * 完整自检：把「输入 → 云端解析 → 每条链路 → 真登一次」跑一遍，返回可复制的报告。
     *
     * 车机上拿不到 logcat，这段文字就是现场；它不改配置、不落库、不动登录状态。
     */
    suspend fun diagnose(
        server: String,
        user: String,
        pass: String,
        accessCode: String = "",
        onStep: (String) -> Unit = {},
    ): String {
        val draft =
            FeiniuStore.load(context).copy(
                server = server,
                user = user,
                pass = pass,
                accessCode = accessCode,
            )
        if (!draft.hasServer) return "还没填服务器地址或 FN ID"
        FeiniuHttp.invalidate()
        return FeiniuFnid.report(draft, onStep)
    }

    /** 异常链里有没有网络层失败（连不上 / 超时 / 证书），有的话值得跑一次端口自检。 */
    private fun isNetworkish(e: Throwable): Boolean {
        var c: Throwable? = e
        var depth = 0
        while (c != null && depth++ < 8) {
            if (c is java.io.IOException) return true
            c = c.cause
        }
        return false
    }

    /**
     * 全量同步：曲目 → 歌单 → 收藏 → 播放历史 → 关系重建。
     *
     * @param onStep 阶段性文字（"正在读取曲目 500 首…"），给设置页显示进度
     */
    suspend fun sync(onStep: (String) -> Unit = {}): SyncResult =
        withContext(Dispatchers.IO) {
            val cfg = FeiniuStore.active(context)
                ?: throw IllegalStateException("请先填写服务器地址并登录飞牛音乐")
            if (!cfg.loggedIn) throw IllegalStateException("登录已失效，请重新登录")

            onStep("正在读取曲目…")
            val tracks = FeiniuClient.allTracks(cfg) { n -> onStep("正在读取曲目 $n 首…") }
            if (tracks.isEmpty()) throw IllegalStateException("服务器上没有曲目 —— 检查 NAS 上飞牛音乐是否已导入音乐")

            // 封面映射随同步整体替换：一个 coverId 对应整张专辑，字节按 coverId 缓存
            FeiniuCovers.replaceAll(context, tracks.mapNotNull { t -> t.coverId.takeIf { it.isNotBlank() }?.let { t.guid to it } }.toMap())

            onStep("正在写入曲库…")
            // 飞牛行按 id 段认领，**不能按 path 的 host 认领**：mediaStoreId 是 guid 的
            // 稳定哈希，与链路无关；而 path 里写的是上次同步时的地址 —— 切了链路
            // （内网 <-> 中继）host 就对不上，旧行全部漏认。后果是双重的：
            //   1) removed 算不出来，旧行永不清；
            //   2) upsert 的新行带着 songId=0 撞 mediaStoreId 唯一索引，Room 回退成
            //      UPDATE ... WHERE songId=0 —— 静默 0 行，同步报成功库里却没变化。
            // 按 id 段过滤与 WebDAV 行（其余负数域）天然互斥，改地址也不受影响。
            val existing = songDao.getRemoteSongs()
                .filter { FeiniuClient.isFeiniuId(it.mediaStoreId) }
                .associateBy { it.mediaStoreId }
            val seen = HashSet<Long>(tracks.size)
            val upserts = ArrayList<SongEntity>(tracks.size)
            for (t in tracks) {
                val id = FeiniuClient.remoteId(t.guid)
                if (!seen.add(id)) continue
                val old = existing[id]
                upserts.add(rowOf(cfg, t, id, old))
            }
            val removed = existing.keys.filter { it !in seen }
            database.withTransaction {
                removed.chunked(500).forEach { songDao.deleteSongsByMediaStoreIds(it) }
                upserts.chunked(500).forEach { songDao.upsertSongs(it) }
            }

            onStep("正在同步歌单…")
            val playlistCount = syncPlaylists(cfg, onStep)

            onStep("正在同步收藏…")
            val favorites = syncFavorites(cfg)
            onStep("正在导入播放历史…")
            val history = importHistoryOnce(cfg)

            onStep("正在重建艺人 / 专辑…")
            rebuildRelations()

            // 参考响度：飞牛不提供这个字段，只能从文件标签里读（按 Range 取开头一段）
            onStep("正在读取响度标签…")
            val gains = runCatching { sniffLoudness() }
                .onFailure { Timber.tag("Feiniu").w(it, "响度标签读取失败（不影响同步）") }
                .getOrDefault(0)

            Timber
                .tag("Feiniu")
                .i(
                    "同步完成：曲目 %d，移除 %d，歌单 %d，收藏 %d，历史 %d，响度 %d",
                    tracks.size,
                    removed.size,
                    playlistCount,
                    favorites,
                    history,
                    gains,
                )
            SyncResult(
                tracks = tracks.size,
                removed = removed.size,
                playlists = playlistCount,
                favorites = favorites,
                historyImported = history,
                gains = gains,
            )
        }

    private fun rowOf(
        cfg: FeiniuStore.Config,
        t: FeiniuClient.Track,
        id: Long,
        old: SongEntity?,
    ): SongEntity {
        val artistTags = t.artists.filter { it.isNotBlank() }
        val artistText = artistTags.joinToString(" / ")
        val ext = t.filePath.substringAfterLast('.', "").lowercase()
        return SongEntity(
            songId = old?.songId ?: 0,
            mediaStoreId = id,
            path = FeiniuClient.streamUrl(cfg, t.guid),
            size = t.size,
            mimeType = mimeOf(ext),
            // 远端没有文件 mtime；guid 稳定即内容稳定，不做增量判断
            dateModified = 0,
            displayName = t.title,
            artist = artistText.ifEmpty { UNKNOWN_ARTIST },
            album = t.album,
            // 关系重建的输入：多艺人直接进这两个列，索引器会按设置里的规则再拆一次
            artistTags = if (artistTags.isEmpty()) "[]" else TagJson.encode(artistTags),
            albumArtistTags = if (artistTags.isEmpty()) "[]" else TagJson.encode(artistTags),
            trackNumber = t.trackNo,
            discNumber = t.discNo,
            year = t.year,
            duration = t.durationMs,
            sampleRate = t.sampleRate,
            bitRate = t.bitRateKbps,
            channels = 0,
            digit = t.bitDepth,
            codec = t.codec.ifEmpty { ext.uppercase().ifEmpty { "FEINIU" } },
            // 元数据由服务器从标签解析而来，不是文件名兜底
            tagStatus = TagStatus.TAGLIB,
            tagVersion = SongRowBuilder.TAG_VERSION,
            albumId = old?.albumId,
            sortName = text.sortName(t.title),
            // 服务器端收藏与本地喜欢取并集：本地点过的赞不会因为服务器没有而消失
            like = t.favorite || (old?.like == true),
            isIgnore = old?.isIgnore ?: false,
            sort = old?.sort ?: 0,
            waveformData = old?.waveformData,
            // 同一 guid 内容不变，已算好的响度继续沿用
            lufs = old?.lufs,
        )
    }

    /**
     * 歌单：飞牛歌单 → 本地歌单（靠 `feiniu_playlists.json` 记住 guid 与 playlistId 的对应）。
     *
     * 用映射而不是按名字匹配：用户很可能本地就有一个同名歌单，按名字找会把两边的歌
     * 混到一起；映射文件丢了最多是重建一批歌单，也不会动到用户自己建的那些。
     */
    private suspend fun syncPlaylists(
        cfg: FeiniuStore.Config,
        onStep: (String) -> Unit,
    ): Int {
        val playlists = runCatching { FeiniuClient.playlists(cfg) }.getOrElse {
            Timber.tag("Feiniu").w(it, "读取歌单失败（继续同步其余内容）")
            return 0
        }
        if (playlists.isEmpty()) return 0
        val mapping = loadPlaylistMap()
        var done = 0
        for (p in playlists) {
            onStep("正在同步歌单 ${p.name}…")
            val tracks =
                runCatching { FeiniuClient.playlistTracks(cfg, p.guid) }.getOrElse {
                    Timber.tag("Feiniu").w(it, "歌单 %s 读取失败", p.guid)
                    emptyList()
                }
            if (tracks.isEmpty()) continue
            val mediaIds = tracks.map { FeiniuClient.remoteId(it.guid) }
            // 曲目表里没有的歌（歌单里有、/track/list 却没有）不要写进歌单，
            // 否则歌单页会显示一批点不开的空行
            val known = existingIds(mediaIds)
            val valid = mediaIds.filter { it in known }
            if (valid.isEmpty()) continue
            val playlistId = mapping.idFor(p.guid, p.name)
            playlistDao.deleteAllItems(playlistId)
            val now = System.currentTimeMillis()
            playlistDao.insertListItems(
                valid.mapIndexed { index, mediaId ->
                    PlaylistSongCrossRefEntity(
                        playlistId = playlistId,
                        mediaId = mediaId,
                        insertTime = now,
                        // 列表按 sortOrder 倒序，第一首要排在最后插入的位置
                        sortOrder = (valid.size - index).toLong() * 1_000_000L,
                    )
                },
            )
            done++
        }
        mapping.save()
        return done
    }

    /** 收藏：把服务器 `isFavorite` 的歌在本地标成喜欢。只加不减，避免覆盖用户本地点赞。 */
    private suspend fun syncFavorites(cfg: FeiniuStore.Config): Int {
        val favs =
            runCatching { FeiniuClient.favorites(cfg) }.getOrElse {
                Timber.tag("Feiniu").w(it, "读取收藏失败（跳过）")
                return 0
            }
        if (favs.isEmpty()) return 0
        val ids = favs.map { FeiniuClient.remoteId(it.guid) }
        val known = existingIds(ids)
        val targets = ids.filter { it in known }
        if (targets.isEmpty()) return 0
        for (chunk in targets.chunked(SQL_CHUNK)) songDao.markLikeByMediaStoreIds(chunk)
        return targets.size
    }

    /**
     * 播放历史：只在首次同步时导入一次。
     *
     * 接口不保证给稳定的事件 ID 或时间戳，每次同步都重导会把这个应用的播放统计
     * （近 7 天、Top20）冲成假的。所以做一次性导入，记一个标记文件。
     */
    private suspend fun importHistoryOnce(cfg: FeiniuStore.Config): Int {
        if (Meta.isHistoryImported(context)) return 0
        val history =
            runCatching { FeiniuClient.history(cfg) }.getOrElse {
                Timber.tag("Feiniu").w(it, "读取播放历史失败（跳过）")
                return 0
            }
        if (history.isEmpty()) {
            Meta.markHistoryImported(context)
            return 0
        }
        val ids = history.map { FeiniuClient.remoteId(it.guid) }
        val known = existingIds(ids)
        val rows = history.mapIndexedNotNull { index, t ->
            val mediaId = FeiniuClient.remoteId(t.guid)
            if (mediaId !in known) return@mapIndexedNotNull null
            // 有真实时间就用真实时间，没有就按顺序往回推（每首 3 分钟），
            // 保证"最近播放"里第 1 首确实是最新的
            val time = t.playedAt.takeIf { it > 0 } ?: (System.currentTimeMillis() - index * 180_000L)
            PlayHistoryEntity(
                mediaId = mediaId,
                title = t.title,
                artist = t.artistText,
                album = t.album,
                duration = t.durationMs,
                position = 0,
                actionType = 0,
                source = "feiniu",
                time = time,
            )
        }
        database.withTransaction {
            // 用 insert 而不是 recordEvent：这是一次性导入，不该伪造播放时长统计
            rows.take(200).forEach { playHistoryDao.insert(it) }
        }
        Meta.markHistoryImported(context)
        return rows.size.coerceAtMost(200)
    }

    private suspend fun rebuildRelations() {
        runCatching {
            val policy = IndexPolicy.parse(libraryDao.state()?.indexPolicy ?: "") ?: IndexPolicy.DEFAULT
            writer.reindex(policy)
            Timber.tag("Feiniu").i("艺人 / 专辑关系已重建")
        }.onFailure { Timber.tag("Feiniu").w(it, "重建关系失败（不影响播放）") }
    }

    /**
     * 参考响度嗅探：只读每首歌开头的一小段，从标签里取 ReplayGain。
     *
     * 飞牛的接口不提供响度字段，文件本身在 NAS 上，所以和 WebDAV 走同一套办法：
     * Range 读 128KB，ID3v2 声明更长就按声明长度再补一次。没打过 ReplayGain 的
     * 歌保持 NULL —— 播放时退回实时计量，不会再为了一个数字去解码整首。
     *
     * @return 补上响度的曲目数
     */
    suspend fun sniffLoudness(): Int =
        coroutineScope {
            val cfg = FeiniuStore.active(context) ?: return@coroutineScope 0
            val targets = songDao.getRemoteLufsTargets().filter { FeiniuClient.isFeiniuId(it.mediaStoreId) }
            if (targets.isEmpty()) return@coroutineScope 0
            val gate = Semaphore(SNIFF_CONCURRENCY)
            val filled = java.util.concurrent.atomic.AtomicInteger()
            // 「没读到」有两种完全不同的原因：文件取不回来，和文件里根本没有标签。
            // 以前两者都静默 return，同步只报一个数字，现场没法区分；分开计数后，
            // 日志里一眼能看出该修链路还是该承认这首歌群没有 ReplayGain。
            val noBytes = java.util.concurrent.atomic.AtomicInteger()
            val noTag = java.util.concurrent.atomic.AtomicInteger()
            for (chunk in targets.chunked(SNIFF_BATCH)) {
                chunk
                    .map { target ->
                        async(Dispatchers.IO) {
                            gate.withPermit {
                                val bytes = tagBytes(cfg, target.path)
                                if (bytes == null) {
                                    noBytes.incrementAndGet()
                                    return@withPermit
                                }
                                val lufs = ReplayGainTags.lufsFrom(bytes)
                                if (lufs == null) {
                                    noTag.incrementAndGet()
                                    return@withPermit
                                }
                                runCatching {
                                    songDao.updateLufsByMediaStoreId(target.mediaStoreId, lufs)
                                }.onSuccess { filled.incrementAndGet() }
                            }
                        }
                    }.awaitAll()
            }
            Timber
                .tag("Feiniu")
                .i(
                    "响度嗅探：%d / %d 首读到 ReplayGain（%d 首取不到文件，%d 首无标签）",
                    filled.get(),
                    targets.size,
                    noBytes.get(),
                    noTag.get(),
                )
            filled.get()
        }

    /** 取标签所在的字节：先 128KB，ID3v2 声明了更大的标签就按声明长度再取一次。 */
    private fun tagBytes(cfg: FeiniuStore.Config, url: String): ByteArray? {
        val head = FeiniuHttp.headBytes(cfg, url, SNIFF_BYTES) ?: return null
        val tagLength = ReplayGainTags.id3TagLength(head)
        if (tagLength <= head.size || tagLength > MAX_TAG_BYTES) return head
        return FeiniuHttp.headBytes(cfg, url, tagLength) ?: head
    }

    /**
     * 响度自检：回答「为什么飞牛的歌听起来没有归一化」。
     *
     * 归一化对所有音源是同一套链路（同一个 ExoPlayer、同一个 DSP 引擎），唯一的输入是
     * Song 表里的 `lufs`；而飞牛的接口不提供这个字段，只能从文件开头的标签里读
     * ReplayGain。于是这里做三件事：数清有多少首真的有值、抽查几首说明「为什么读不到」、
     * 给出下一步该动哪儿。车机上拿不到 logcat，这段文字就是现场。
     */
    suspend fun diagnoseLoudness(): String =
        withContext(Dispatchers.IO) {
            val cfg =
                FeiniuStore.active(context)
                    ?: return@withContext "飞牛未启用 —— 先在设置里填地址并登录"
            val rows = songDao.getRemoteLufsRows().filter { FeiniuClient.isFeiniuId(it.mediaStoreId) }
            if (rows.isEmpty()) return@withContext "曲库里还没有飞牛歌曲 —— 先同步一次"

            val have = rows.count { it.lufs != null }
            val missing = rows.size - have
            val pool = rows.filter { it.lufs == null }.ifEmpty { rows }

            // 抽样优先按容器各取一首：ID3v2 / Vorbis / MP4 的标签位置不同，
            // 只看 mp3 会漏掉「flac 全都没标签」这种情况；容器不够再按顺序补。
            // 飞牛给的是流地址（`.../track/stream`，没有扩展名），容器只能取曲库里的 codec。
            val picked = LinkedHashSet<SongDao.RemoteLufsRow>()
            val codecs = HashSet<String>()
            for (row in pool) {
                if (picked.size >= LOUDNESS_SAMPLE) break
                if (codecs.add(row.container())) picked += row
            }
            for (row in pool) {
                if (picked.size >= LOUDNESS_SAMPLE) break
                picked += row
            }

            var hits = 0
            var fails = 0
            val lines = StringBuilder()
            picked.forEachIndexed { index, row ->
                lines.append("${index + 1}. ${row.displayName}（${row.container()}）\n")
                val probe = FeiniuHttp.probeHead(cfg, row.path, SNIFF_BYTES)
                if (!probe.ok) {
                    fails++
                    lines
                        .append("   取字节失败：")
                        .append(probe.error.ifBlank { "HTTP ${probe.status}" })
                        .append('\n')
                    return@forEachIndexed
                }
                val head = probe.bytes!!
                val kb = head.size / 1024
                lines
                    .append("   分段请求：")
                    .append(
                        when {
                            probe.partial -> "HTTP 206 · 取到 ${kb}KB / 文件 ${mb(fileSize(probe))}"
                            probe.status == 200 ->
                                "HTTP 200（服务器忽略了 Range）· 只读前 ${kb}KB / 文件 ${mb(fileSize(probe))}"
                            else -> "HTTP ${probe.status} · 取到 ${kb}KB"
                        },
                    )
                    .append('\n')
                val tagLength = ReplayGainTags.id3TagLength(head)
                val full =
                    if (tagLength > head.size && tagLength <= MAX_TAG_BYTES) {
                        FeiniuHttp.headBytes(cfg, row.path, tagLength) ?: head
                    } else {
                        head
                    }
                if (tagLength > 0) {
                    lines.append("   ID3v2 标签：").append(tagLength / 1024).append("KB\n")
                }
                val gain = ReplayGainTags.gainDb(full)
                val lufs = gain?.let { ReplayGainTags.lufsFrom(full) }
                if (gain == null || lufs == null) {
                    lines.append("   ReplayGain：没找到（标签里没有 TRACK_GAIN / ALBUM_GAIN）\n")
                } else {
                    hits++
                    lines
                        .append("   ReplayGain：")
                        .append(twoDecimals(gain))
                        .append(" dB → ")
                        .append(oneDecimal(lufs))
                        .append(" LUFS\n")
                }
                // 峰值决定「正增益推不推得动」：母带顶到 1.0 时余量为 0，任何提升都会被
                // 零前瞻限幅整块削回去，只剩负增益（衰减）有效。
                val peak = ReplayGainTags.peak(full)
                if (peak != null) {
                    val headroom = if (peak >= 1f) 0.0 else -20.0 * kotlin.math.log10(peak.toDouble())
                    lines
                        .append("   峰值：")
                        .append(String.format(java.util.Locale.US, "%.3f", peak))
                        .append("（余量 ")
                        .append(oneDecimal(headroom.toFloat()))
                        .append(" dB → 正增益最多只能加 ")
                        .append(signedOneDecimal(headroom.toFloat()))
                        .append(" dB）\n")
                }
            }

            // 曲库内部的响度跨度决定「归一化有没有戏」：跨度只有几 dB 的曲库，
            // 目标电平落在中间时每首的调整量都在 ±2 dB 内，听感上就是「没什么变化」。
            val valued = rows.mapNotNull { it.lufs }
            val minLufs = valued.minOrNull()
            val maxLufs = valued.maxOrNull()
            val span = if (minLufs != null && maxLufs != null) maxLufs - minLufs else 0f

            val verdict =
                when {
                    picked.isEmpty() -> "结论：没有可抽样的曲目"
                    fails == picked.size ->
                        "结论：文件根本取不回来（见上面的状态码 / 异常）→ 先修链路，响度不是这里的问题。"
                    hits == 0 ->
                        "结论：文件能取到，但抽样的这几首都没有 ReplayGain 标签。飞牛接口不提供响度、" +
                            "文件标签也没有 → 归一化拿不到参考值，播放时只剩实时计量（切歌后约 400ms 才收敛），" +
                            "听感就是「没变化」。要让飞牛真正归一化，需要按需整曲分析并把结果存库。"
                    else ->
                        "结论：标签能读到（抽样 $hits/${picked.size} 命中），取值这层没有断点。" +
                            "这 ${valued.size} 首的参考响度跨度只有 ${oneDecimal(span)} dB，说明它们本来就录得比较整齐：" +
                            "目标电平落在跨度中间时，每首只需要调整 0~2 dB，而 1 dB 以内人耳基本听不出来 —— " +
                            "这就是「感觉没起作用」的常见原因。真正生效与否看下面「播放引擎」的实际增益。"
                }

            buildString {
                append("飞牛响度自检\n")
                append("曲库 ").append(rows.size).append(" 首 · 有参考响度 ").append(have)
                append(" 首 · 缺 ").append(missing).append(" 首\n")
                if (minLufs != null && maxLufs != null) {
                    append("参考响度 ")
                    append(oneDecimal(minLufs)).append(" ~ ").append(oneDecimal(maxLufs))
                    append(" LUFS（跨度 ").append(oneDecimal(span)).append(" dB）\n")
                }
                append("────────────────\n")
                append(lines)
                append("────────────────\n")
                append(verdict)
            }
        }

    /** 曲库记录的容器（飞牛的流地址没有扩展名，不能从 URL 猜）。 */
    private fun SongDao.RemoteLufsRow.container(): String = codec.ifBlank { "格式未知" }

    /**
     * 文件总长：206 的 Content-Length 只是这一段的长度，真正的总长在
     * Content-Range 的 `/` 后面（`bytes 0-131071/8123456`）。
     */
    private fun fileSize(probe: FeiniuHttp.HeadProbe): Long =
        probe.contentRange.substringAfterLast('/', "").toLongOrNull()
            ?: if (probe.status == 200) probe.contentLength else -1L

    private fun mb(bytes: Long): String =
        if (bytes <= 0) "未知大小" else String.format(java.util.Locale.US, "%.1fMB", bytes / 1048576.0)

    private fun oneDecimal(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)

    private fun twoDecimals(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    private fun signedOneDecimal(v: Float): String =
        (if (v > 0f) "+" else "") + String.format(java.util.Locale.US, "%.1f", v)

    /** 同步后的封面预热（限并发、可取消）。 */
    suspend fun prewarmCovers(onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        val paths = songDao.getRemoteSongs()
            .filter { FeiniuClient.isFeiniuId(it.mediaStoreId) }
            .map { it.path }
        FeiniuCovers.prewarm(context, paths, onProgress)
    }

    /** 清掉本地这份飞牛曲库（歌单映射一起丢，下次同步重建）。 */
    suspend fun clearLocal() {
        val ids =
            songDao.getRemoteSongs()
                .filter { FeiniuClient.isFeiniuId(it.mediaStoreId) }
                .map { it.mediaStoreId }
        database.withTransaction {
            ids.chunked(500).forEach { songDao.deleteSongsByMediaStoreIds(it) }
        }
        FeiniuCovers.clearAll(context)
        FeiniuLyrics.clear(context)
        runCatching { File(context.applicationContext.filesDir, FILE).delete() }
        Meta.clear(context)
        rebuildRelations()
    }

    /** 退出登录：清配置与本地曲库。 */
    suspend fun logout() {
        clearLocal()
        FeiniuHttp.invalidate()
        FeiniuStore.save(context, FeiniuStore.Config())
    }

    /**
     * 这批 id 里哪些真的在曲库里。
     *
     * 必须分批：Android 11 上 SQLite 的 `SQLITE_MAX_VARIABLE_NUMBER` 是 999，
     * 一个几千首的远端歌单直接塞进 `IN (...)` 会抛 "too many SQL variables"，
     * 而且报错点在被包了一层的同步流程里，看起来像"同步莫名失败"。
     */
    private suspend fun existingIds(ids: List<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val out = HashSet<Long>(ids.size)
        for (chunk in ids.chunked(SQL_CHUNK)) out += songDao.filterExistingMediaIds(chunk)
        return out
    }

    private fun mimeOf(ext: String): String =
        when (ext) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wav" -> "audio/wav"
            "dsf" -> "audio/x-dsf"
            "ape" -> "audio/x-ape"
            else -> "audio/*"
        }

    /** 飞牛歌单 guid → 本地 playlistId 的小映射表。 */
    private inner class PlaylistMap(
        private val map: MutableMap<String, Long> = HashMap(),
    ) {
        suspend fun idFor(
            guid: String,
            name: String,
        ): Long {
            val existing = map[guid]
            if (existing != null && runCatching { playlistDao.getPlayListById(existing) }.isSuccess) {
                return existing
            }
            val id = playlistDao.insertPlaylistAndGetId(PlaylistEntity(playlistName = name))
            map[guid] = id
            return id
        }

        fun save() {
            runCatching {
                val o = JSONObject()
                for ((k, v) in map) o.put(k, v)
                val f = File(context.applicationContext.filesDir, FILE)
                val tmp = File(f.absolutePath + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) f.writeText(o.toString())
            }
        }
    }

    private companion object {
        const val UNKNOWN_ARTIST = "未知艺人"
        const val FILE = "feiniu_playlists.json"

        /** 单次 SQL 的绑定变量上限（Android 11 是 999），留余量。 */
        const val SQL_CHUNK = 500

        /** 响度嗅探：标签通常在前 128KB；ID3v2 声明更长时按声明长度补取，上限 2MB。 */
        const val SNIFF_BYTES = 128 * 1024
        const val MAX_TAG_BYTES = 2 * 1024 * 1024
        const val SNIFF_CONCURRENCY = 3
        const val SNIFF_BATCH = 24

        /** 响度自检的抽样条数：够分辨「个别没标签」和「全都没有」，又不用等太久。 */
        const val LOUDNESS_SAMPLE = 3
    }

    private fun loadPlaylistMap(): PlaylistMap {
        val m = HashMap<String, Long>()
        runCatching {
            val f = File(context.applicationContext.filesDir, FILE)
            if (!f.isFile) return@runCatching
            val o = JSONObject(f.readText())
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optLong(k, 0L)
                if (v > 0L) m[k] = v
            }
        }
        return PlaylistMap(m)
    }

    /** 一次性导入的标记。 */
    private object Meta {
        private const val FILE = "feiniu_meta.json"
        private const val K_HISTORY = "history_imported"

        fun isHistoryImported(context: Context): Boolean =
            runCatching {
                val f = File(context.applicationContext.filesDir, FILE)
                if (!f.isFile) return@runCatching false
                JSONObject(f.readText()).optBoolean(K_HISTORY, false)
            }.getOrDefault(false)

        fun markHistoryImported(context: Context) {
            runCatching {
                val f = File(context.applicationContext.filesDir, FILE)
                val o = if (f.isFile) JSONObject(f.readText()) else JSONObject()
                o.put(K_HISTORY, true)
                f.writeText(o.toString())
            }
        }

        fun clear(context: Context) {
            runCatching { File(context.applicationContext.filesDir, FILE).delete() }
        }
    }
}
