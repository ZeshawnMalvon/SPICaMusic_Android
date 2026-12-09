package me.spica27.spicamusic.storage.impl.feiniu

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

/**
 * 飞牛音乐接口客户端。
 *
 * 只覆盖播放器真正需要的读接口：登录、曲目、歌单、收藏、播放历史、歌词。
 * 写接口（建歌单 / 点赞 / 上报播放）没有接——这个应用的本职是播放，
 * 在车里改 NAS 上的歌单只会让人误操作。
 *
 * 所有方法都会在令牌过期（code 99999）时静默重登一次并回写新令牌：
 * 飞牛音乐是 30 分钟级短令牌，不重登的话隔天打开必然是满屏"登录已失效"。
 */
object FeiniuClient {

    /** 一页最多拉多少条。官方网页端也是 500，再大服务器会截断。 */
    private const val PAGE_SIZE = 500

    /** 分页防御：几万首的库也不会拉到 40 页以上（20k 首）。 */
    private const val MAX_PAGES = 40

    /** 远端歌曲 id 段：-2.0e9 ~ -3.0e9。与 WebDAV 的任意负数哈希基本不会相遇。 */
    private const val ID_BASE = 2_000_000_000L
    private const val ID_SPAN = 1_000_000_000L

    data class Track(
        val guid: String,
        val title: String,
        val artists: List<String>,
        val album: String,
        val albumGuid: String,
        val coverId: String,
        val durationMs: Long,
        val favorite: Boolean,
        val codec: String,
        val bitRateKbps: Int,
        val sampleRate: Int,
        val bitDepth: Int,
        val year: Int,
        val trackNo: Int,
        val discNo: Int,
        /** 播放历史里可能带的时间戳（毫秒）；没有就是 0 */
        val playedAt: Long,
        /** 文件大小（字节）；接口通常不给，0 表示未知 */
        val size: Long,
        /** 相对路径，仅用来取扩展名 */
        val filePath: String,
    ) {
        val artistText: String get() = artists.joinToString(" / ")
    }

    data class Playlist(
        val guid: String,
        val name: String,
        val trackCount: Int,
    )

    data class Login(
        val token: String,
        val deviceId: String,
        /** 登录接口顺手给的用户名，用来显示"已登录：xxx"；拿不到就是空串 */
        val name: String = "",
    )

    /** 曲目 guid → 稳定的负数 id。以 guid 为准，改服务器地址不会让整库重新洗牌。 */
    fun remoteId(guid: String): Long {
        var h = 1125899906842597L
        val s = "feiniu:$guid"
        for (ch in s) h = 31 * h + ch.code
        return -(ID_BASE + (h and Long.MAX_VALUE) % ID_SPAN)
    }

    fun isFeiniuId(id: Long): Boolean = id <= -ID_BASE && id > -(ID_BASE + ID_SPAN)

    /** 音频流地址。签名与 Cookie 由播放数据源在 open 时现挂（见 WebDavDataSources）。 */
    fun streamUrl(
        cfg: FeiniuStore.Config,
        guid: String,
    ): String = "${cfg.base}/api/v1/track/stream?guid=$guid"

    /** 从曲目地址里取回 guid。 */
    fun guidOf(path: String): String? =
        runCatching {
            val query = path.substringAfter('?', "")
            query
                .split('&')
                .firstOrNull { it.startsWith("guid=") }
                ?.substringAfter('=')
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()

    // ── 登录与会话 ──────────────────────────────────────────────────────────

    suspend fun login(
        cfg: FeiniuStore.Config,
        user: String,
        pass: String,
        deviceId: String,
    ): Login =
        withContext(Dispatchers.IO) {
            val url = FeiniuHttp.url(cfg, "/api/v1/user/password-login")
            val body =
                JSONObject()
                    .put("username", user)
                    .put("password", FeiniuSign.sha256(pass))
                    .put("deviceId", deviceId)
                    .toString()
            // 用 cfg.copy(token = "")：登录接口不该带旧令牌，否则服务器可能按旧会话拒绝
            val clean = cfg.copy(token = "")
            val data: JSONObject
            val probe: FeiniuHttp.Probe
            try {
                val r = FeiniuHttp.callProbe(clean, "POST", url, body)
                data = r.first
                probe = r.second
            } catch (e: FeiniuException) {
                // 拿到 HTML 说明地址指错了，这时候"用户名或密码错误"之类的话都是误导。
                // 顺手自检一下，把结论直接写进错误里，省得用户在车里来回猜。
                if (!e.notJson) {
                    // 120001 是飞牛明确的"账号或密码错误"，原文是英文，翻一下
                    throw when {
                        e.code == 120001 ->
                            FeiniuException("账号或密码错误 —— 这里要的是飞牛音乐的账号密码", e.code, status = e.status)
                        e.auth -> FeiniuException(authRejected(e, clean), e.code, status = e.status)
                        else -> e
                    }
                }
                throw FeiniuException(e.message + selfCheck(clean), e.code, notJson = true)
            }
            // 飞牛的令牌字段是 userToken（有的版本会给 token / 只在 Set-Cookie 里下发），全认
            val token =
                data.optString("userToken")
                    .ifBlank { data.optString("token") }
                    .ifBlank { FeiniuHttp.setCookie(probe, "music-token").orEmpty() }
            if (token.isBlank()) {
                Timber.tag("Feiniu").w("登录成功但没有令牌，data 字段：${data.keys().asSequence().toList()}")
                throw FeiniuException("登录成功但没拿到令牌 —— 服务器返回的字段与预期不同", -1)
            }
            Login(
                token = token,
                deviceId = data.optString("deviceId").ifBlank { deviceId },
                name = data.optJSONObject("user")?.optString("name").orEmpty(),
            )
        }

    /**
     * 自检用：拿当前账号密码真登一次。
     *
     * 和 [login] 的差别只有一点：不落库、不回写配置 —— 排查时不能污染用户的
     * 登录状态。异常里带着服务器的原话（`msg` 或 HTTP 状态），直接抄进报告。
     */
    suspend fun probeLogin(
        cfg: FeiniuStore.Config,
        user: String,
        pass: String,
        deviceId: String,
    ): String = login(cfg.copy(token = ""), user, pass, deviceId).token

    /**
     * 登录失败时的一次性自检：`/music/api/v1/sys/config` 与根路径下的同名接口各探一次。
     *
     * 这一句能直接区分两种完全不同的故障：
     *  · 两条都回网页 → 地址/端口不对，或者 NAS 上根本没有飞牛音乐；
     *  · `/music` 回网页、根路径正常 → 这个服务不是挂在 `/music` 下的飞牛音乐。
     */
    private fun selfCheck(cfg: FeiniuStore.Config): String {
        val root = "${cfg.serverAddress}/api/v1/sys/config"
        val primary = "${cfg.base}/api/v1/sys/config"
        val a = verdict(cfg, primary)
        if (root == primary) return "\n自检：$primary → $a"
        return "\n自检：$primary → $a；$root → ${verdict(cfg, root)}"
    }

    private fun verdict(
        cfg: FeiniuStore.Config,
        urlText: String,
    ): String {
        val url = FeiniuHttp.absolute(urlText) ?: return "地址无效"
        return runCatching {
            val p = FeiniuHttp.raw(cfg.copy(token = ""), "GET", url)
            val json = FeiniuHttp.parse(p.body)
            when {
                json == null ->
                    if (p.type.contains("html", true) || p.body.trimStart().startsWith("<")) {
                        "返回网页"
                    } else {
                        "非 JSON（HTTP ${p.status}）"
                    }
                json.optInt("code", -1) != 0 -> "code=${json.optInt("code", -1)}"
                else -> {
                    val d = json.optJSONObject("data")
                    val name = d?.optString("serverName").orEmpty()
                    val ver = d?.optString("serverVersion").orEmpty()
                    "正常（${listOf(name, ver).filter { it.isNotBlank() }.joinToString(" ")
                        .ifBlank { "飞牛音乐" }}）"
                }
            }
        }.getOrElse { FeiniuHttp.friendly(it) }
    }

    /**
     * 开机静默续期。
     *
     * 飞牛音乐的令牌会过期（接口回 99999）。不主动续的话，用户隔天打开应用、
     * 直接点一首歌，播放器拿到的就是一个过期 Cookie —— 那一步没有重试机会，
     * 表现成"歌放着没反应"。所以在应用启动时打一次 `/user/me`，过期就顺带重登。
     *
     * @return 会话可用（或本来就没配置）
     */
    suspend fun ensureSession(context: Context): Boolean {
        val cfg = FeiniuStore.active(context) ?: return false
        if (!cfg.loggedIn) return false
        return runCatching { me(cfg) }.isSuccess
            .also { ok -> if (!ok) Timber.tag("Feiniu").w("会话续期失败（可能密码已改）") }
    }

    /** 会话校验。顺手把用户拉到的名字返回去，设置页可以显示"已登录：xxx"。 */
    suspend fun me(cfg: FeiniuStore.Config): String =
        withAuth(cfg) { active ->
            val data = FeiniuHttp.call(active, "GET", FeiniuHttp.url(active, "/api/v1/user/me"))
            listOf(
                data.optString("nickname"),
                data.optString("username"),
                data.optString("name"),
                data.optJSONObject("user")?.optString("name").orEmpty(),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
        }

    // ── 曲库 ────────────────────────────────────────────────────────────────

    /** 全量曲目。分页拉到底，[onPage] 用来给设置页显示进度。 */
    suspend fun allTracks(
        cfg: FeiniuStore.Config,
        onPage: (Int) -> Unit = {},
    ): List<Track> =
        withAuth(cfg) { active ->
            val out = ArrayList<Track>(1024)
            var page = 1
            while (page <= MAX_PAGES) {
                val data =
                    FeiniuHttp.call(
                        active,
                        "GET",
                        FeiniuHttp.url(
                            active,
                            "/api/v1/track/list",
                            mapOf("page" to "$page", "size" to "$PAGE_SIZE", "sort" to "createdAt,desc"),
                        ),
                    )
                val list = data.optJSONArray("list") ?: break
                if (list.length() == 0) break
                for (i in 0 until list.length()) {
                    list.optJSONObject(i)?.let { trackOf(it) }?.let(out::add)
                }
                val total = data.optInt("total", 0)
                onPage(out.size)
                if (out.size >= total || list.length() < PAGE_SIZE) break
                page++
            }
            out
        }

    suspend fun playlists(cfg: FeiniuStore.Config): List<Playlist> =
        withAuth(cfg) { active ->
            val data =
                FeiniuHttp.call(
                    active,
                    "GET",
                    FeiniuHttp.url(active, "/api/v1/playlist/list", mapOf("page" to "1", "size" to "200")),
                )
            val list = data.optJSONArray("list") ?: return@withAuth emptyList()
            buildList {
                for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    val guid = o.optString("guid")
                    if (guid.isBlank()) continue
                    add(
                        Playlist(
                            guid = guid,
                            name = o.optString("name").ifBlank { "未命名歌单" },
                            trackCount = o.optInt("trackCount", 0),
                        ),
                    )
                }
            }
        }

    /** 歌单内曲目（顺序即歌单顺序）。 */
    suspend fun playlistTracks(
        cfg: FeiniuStore.Config,
        guid: String,
    ): List<Track> = pagedTracks(cfg, "/api/v1/track/playlist-detail/list", "playlistGUID", guid)

    suspend fun favorites(cfg: FeiniuStore.Config): List<Track> =
        pagedTracks(cfg, "/api/v1/favorite-track/list", null, null, extra = mapOf("sort" to "favoriteAt,desc"))

    suspend fun history(cfg: FeiniuStore.Config): List<Track> =
        pagedTracks(cfg, "/api/v1/play-history/list", null, null)

    private suspend fun pagedTracks(
        cfg: FeiniuStore.Config,
        path: String,
        keyParam: String?,
        keyValue: String?,
        extra: Map<String, String> = emptyMap(),
    ): List<Track> =
        withAuth(cfg) { active ->
            val out = ArrayList<Track>()
            var page = 1
            while (page <= MAX_PAGES) {
                val query =
                    buildMap {
                        if (keyParam != null && keyValue != null) put(keyParam, keyValue)
                        putAll(extra)
                        put("page", "$page")
                        put("size", "$PAGE_SIZE")
                    }
                val data = FeiniuHttp.call(active, "GET", FeiniuHttp.url(active, path, query))
                val list = data.optJSONArray("list") ?: break
                if (list.length() == 0) break
                for (i in 0 until list.length()) {
                    list.optJSONObject(i)?.let { trackOf(unwrap(it)) }?.let(out::add)
                }
                val total = data.optInt("total", 0)
                if (out.size >= total || list.length() < PAGE_SIZE) break
                page++
            }
            out
        }

    /** 歌词：接口返回 LRC 原文，取第一条非空内容。 */
    suspend fun lyric(
        cfg: FeiniuStore.Config,
        guid: String,
    ): String? =
        withAuth(cfg) { active ->
            val data =
                FeiniuHttp.call(
                    active,
                    "GET",
                    FeiniuHttp.url(active, "/api/v1/lyric/list", mapOf("trackGUID" to guid)),
                )
            val list = data.optJSONArray("list") ?: return@withAuth null
            for (i in 0 until list.length()) {
                val content = list.optJSONObject(i)?.optString("content").orEmpty()
                if (content.isNotBlank()) return@withAuth content
            }
            null
        }

    // ── 内部 ────────────────────────────────────────────────────────────────

    /**
     * 带令牌执行；令牌过期时用存下来的密码重登一次再重试。
     * 第二次仍失败就把错误抛给调用方 —— 那多半是密码改了。
     *
     * 统一在这里切到 IO：接口调用全是阻塞的 OkHttp，放在调用方各个方法里逐处
     * withContext 容易漏，漏一个就会在主线程上打网络。
     */
    private suspend fun <T> withAuth(
        cfg: FeiniuStore.Config,
        block: suspend (FeiniuStore.Config) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            try {
                block(cfg)
            } catch (e: FeiniuException) {
                // 不只是 99999：任何「没被认成已登录」的返回都值得换一个令牌再试。
                // 以前只认 99999，于是别的版本回 401 / "unauthorized, please login
                // again" 时，客户端连重登都不试，直接把服务器原话丢给用户。
                if (!e.auth) throw e
                val fresh = relogin(cfg) ?: throw FeiniuException(authHint(e, cfg), e.code, status = e.status)
                try {
                    block(fresh)
                } catch (again: FeiniuException) {
                    throw if (again.auth) FeiniuException(authHint(again, cfg), again.code, status = again.status) else again
                }
            }
        }

    /** 上一次登录失败的原因，用来在"自动重登也没成功"时给出真实原因。 */
    @Volatile private var lastLoginError: String? = null

    /**
     * 「服务器不认我」时给用户看的话。
     *
     * 这句话必须能指导下一步：访问码没填是**唯一一个用户自己能一两秒解决**的原因，
     * 所以没填访问码时优先提它；填了还失败，就把自动重登的失败原因带上。
     */
    private fun authHint(
        e: FeiniuException,
        cfg: FeiniuStore.Config,
    ): String =
        buildString {
            append("飞牛音乐拒绝了这次请求：").append(e.message)
            if (cfg.accessCode.isBlank()) {
                append("\n如果 NAS 上给飞牛音乐设过「访问码」，请在下面那一栏填上再试——")
                append("设了访问码之后，不带它的请求一律返回 unauthorized。")
            } else {
                append("\n已经带了访问码，可能是访问码不对，或账号没有音乐库权限。")
            }
            lastLoginError?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                append("\n自动重新登录也没成功：").append(it)
            }
        }

    /** 登录接口本身被拒（多半就是访问码）。 */
    private fun authRejected(
        e: FeiniuException,
        cfg: FeiniuStore.Config,
    ): String =
        buildString {
            append("服务器拒绝了登录请求：").append(e.message)
            if (cfg.accessCode.isBlank()) {
                append("\n这颗 NAS 很可能给飞牛音乐设了「访问码」——在下面那一栏填上，再点登录。")
            } else {
                append("\n已经带了访问码，检查一下是不是填错了。")
            }
        }

    @Volatile private var appContext: Context? = null

    /** 由 [FeiniuLibrary] 在初始化时注入，重登后才知道把新令牌写回哪里。 */
    fun bind(context: Context) {
        appContext = context.applicationContext
    }

    private suspend fun relogin(cfg: FeiniuStore.Config): FeiniuStore.Config? {
        if (cfg.user.isBlank() || cfg.pass.isBlank()) {
            lastLoginError = "本地没存账号或密码，无法自动重登"
            return null
        }
        val deviceId = cfg.deviceId.ifBlank { FeiniuSign.newDeviceId() }
        return runCatching {
            val result = login(cfg, cfg.user, cfg.pass, deviceId)
            appContext?.let { FeiniuStore.saveToken(it, result.token, result.deviceId) }
            cfg.copy(token = result.token, deviceId = result.deviceId)
        }.onSuccess { lastLoginError = null }
            .onFailure { lastLoginError = it.message ?: it.toString() }
            .getOrNull()
    }

    /** 播放历史里常见 `{ track: {...}, playedAt }` 的包一层结构，统一拆开。 */
    private fun unwrap(o: JSONObject): JSONObject = o.optJSONObject("track") ?: o.optJSONObject("music") ?: o

    private fun trackOf(o: JSONObject): Track? {
        val guid = o.optString("guid").ifBlank { o.optString("trackGUID") }
        if (guid.isBlank()) return null
        val artists =
            o.optJSONArray("artists")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }.orEmpty()
        // 有的接口只给单个 artist 字符串
        val artistFallback = o.optString("artist").ifBlank { o.optString("artistName") }
        val album = o.optJSONObject("album")
        val spec = o.optJSONObject("audioSpec") ?: o.optJSONObject("audio")
        val bitRate = spec?.optDouble("bitrate", 0.0) ?: 0.0
        return Track(
            guid = guid,
            title = o.optString("title").ifBlank { "未知歌曲" },
            artists = artists.ifEmpty { if (artistFallback.isBlank()) emptyList() else listOf(artistFallback) },
            album = album?.optString("name").orEmpty().ifBlank { o.optString("albumName") },
            albumGuid = album?.optString("guid").orEmpty(),
            // 部分接口把裸 GUID 塞进 coverId，封面接口对它只会返回 400，按无效处理
            coverId = coverOf(o.optString("coverId")).ifBlank { coverOf(album?.optString("coverId").orEmpty()) },
            durationMs = o.optLong("duration", 0L),
            favorite = o.optBoolean("isFavorite", false),
            codec = spec?.optString("codec").orEmpty().uppercase(),
            bitRateKbps = if (bitRate > 0) (bitRate / 1000).toInt() else 0,
            sampleRate = spec?.optInt("sampleRate", 0) ?: 0,
            bitDepth = spec?.optInt("bitDepth", 0) ?: 0,
            year = o.optInt("year", 0),
            trackNo = o.optInt("trackNo", 0),
            discNo = o.optInt("discNo", 0),
            playedAt =
                o.optLong("playedAt", 0L)
                    .takeIf { it > 0 }
                    ?: o.optLong("occurredAt", 0L)
                    .takeIf { it > 0 }
                    ?: o.optLong("lastPlayedAt", 0L),
            size = o.optLong("size", 0L),
            filePath = spec?.optString("path").orEmpty(),
        )
    }

    /** 合法的封面 ID 形如 `album_<hex>` / `track_<hex>` / `artist_<hex>`。 */
    private fun coverOf(raw: String): String = if (Regex("^[a-zA-Z]+_").containsMatchIn(raw)) raw else ""
}
