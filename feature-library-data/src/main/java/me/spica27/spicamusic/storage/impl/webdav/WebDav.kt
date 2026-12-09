package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * WebDAV 音乐库。
 *
 * 只做"够用"的那一层：PROPFIND 递归列目录 → 找音频文件 → 写进曲库 Song 表，
 * 播放时把音频直链交给 ExoPlayer（它自带 HTTP 与 Range 分段，边下边播）。
 * 不做上传、不做文件管理、不做同步删除——这是播放器，不是网盘客户端。
 *
 * 认证支持 HTTP Basic 与 Digest（RFC 7616，见 DigestAuth）：前者由 [WebDavStore.authHeader]
 * 直接生成，后者由挂在 OkHttpClient 上的 Authenticator 处理 401 挑战。
 * 两条路径都只对配置里的那台主机发凭据，重定向到别处自动不带头。
 */
object WebDavStore {

    private const val PREFS = "spica_webdav"
    const val K_ENABLED = "webdav_enabled"
    const val K_URL = "webdav_url"
    const val K_USER = "webdav_user"
    const val K_PASS = "webdav_pass"
    const val K_PATH = "webdav_path"
    const val K_TLS = "webdav_allow_bad_tls"
    const val K_CACHE = "webdav_cache_enabled"

    /** 缓存上限档位（GB）。给了固定四档而不是自由输入：这是本地播放器，
     *  用户真正要回答的只是"占多少地方我能接受"，给数字键盘只会让人犹豫。 */
    val CACHE_TIERS = intArrayOf(5, 10, 15, 20)

    data class Config(
        val enabled: Boolean = false,
        val baseUrl: String = "",
        val user: String = "",
        val pass: String = "",
        val path: String = "",
        /** 忽略 HTTPS 证书校验（NAS 的自签名证书默认会被 Android 拒绝握手）。 */
        val allowBadTls: Boolean = false,
        /** 把听过的歌缓存到本机，重听不再走网络。 */
        val cacheEnabled: Boolean = true,
        /** 缓存上限（GB），取值见 [CACHE_TIERS]。 */
        val cacheGb: Int = 5
    ) {
        val hasServer: Boolean get() = baseUrl.isNotBlank()

        /** 缓存上限（字节）。档位不在白名单里时按最小值处理，避免历史数据把盘撑爆。 */
        val cacheCapBytes: Long
            get() = (if (cacheGb in CACHE_TIERS) cacheGb else CACHE_TIERS[0]) * 1024L * 1024 * 1024

        /**
         * 补全协议。用户填地址时几乎都会省略 "http://"（浏览器也是这么纵容的），
         * 少了它 URL 解析直接失败 → host 为空 → 播放时判断"不属于 WebDAV"，
         * 于是私有库能扫到歌却播不了，症状极难自查。这里统一补默认协议。
         */
        val normalizedBase: String
            get() {
                val b = baseUrl.trim().trimEnd('/')
                if (b.isEmpty()) return ""
                return if (b.startsWith("http://", true) || b.startsWith("https://", true)) b
                else "http://$b"
            }

        /** 曲库根 URL：normalizedBase + path，斜杠归一，避免 // 与结尾 /。 */
        val rootUrl: String
            get() {
                val b = normalizedBase
                val p = path.trim().trim('/')
                return if (p.isEmpty()) b else "$b/$p"
            }

        /** 主机名，用于"这个请求要不要带认证头"的判断。 */
        val host: String? get() = runCatching { URL(normalizedBase).host }.getOrNull()
    }

    fun load(c: Context): Config {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Config(
            enabled = p.getBoolean(K_ENABLED, false),
            baseUrl = p.getString(K_URL, "") ?: "",
            user = p.getString(K_USER, "") ?: "",
            pass = p.getString(K_PASS, "") ?: "",
            path = p.getString(K_PATH, "") ?: "",
            allowBadTls = p.getBoolean(K_TLS, false),
            cacheEnabled = p.getBoolean(K_CACHE, true),
            cacheGb = p.getInt("webdav_cache_gb", CACHE_TIERS[0])
        )
    }

    fun save(c: Context, cfg: Config) {
        val old = load(c)
        if (old.user != cfg.user || old.pass != cfg.pass ||
            old.baseUrl.trim() != cfg.baseUrl.trim() || old.allowBadTls != cfg.allowBadTls
        ) {
            WebDavHttp.invalidate()
        }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, cfg.enabled)
            .putString(K_URL, cfg.baseUrl.trim())
            .putString(K_USER, cfg.user)
            .putString(K_PASS, cfg.pass)
            .putString(K_PATH, cfg.path.trim())
            .putBoolean(K_TLS, cfg.allowBadTls)
            .putBoolean(K_CACHE, cfg.cacheEnabled)
            .putInt("webdav_cache_gb", cfg.cacheGb)
            .apply()
    }

    /** 已启用且填了地址时才参与扫描。 */
    fun active(c: Context): Config? = load(c).takeIf { it.enabled && it.hasServer }

    /** Basic 认证头的值；账号密码都空时返回 null（公开库）。 */
    fun authHeader(cfg: Config): String? {
        if (cfg.user.isEmpty() && cfg.pass.isEmpty()) return null
        val raw = "${cfg.user}:${cfg.pass}".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    /** 某个 URL 是否落在当前 WebDAV 主机上（播放/封面注入认证用）。 */
    fun owns(c: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val cfg = load(c)
        val h = cfg.host ?: return false
        val uh = runCatching { URL(url).host }.getOrNull() ?: return false
        return uh.equals(h, ignoreCase = true)
    }
}

/**
 * WebDAV 的 HTTP 传输层。
 *
 * **为什么不用 `HttpURLConnection`**：Android 的实现（内部是 OkHttp 2.x 的 fork）
 * 在 `setRequestMethod()` 里硬编码了一份方法白名单
 * `[OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH]`，碰到 WebDAV 必需的
 * `PROPFIND` 直接抛：
 * ```
 * ProtocolException: Expected one of [OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH] but was PROPFIND
 * ```
 * 这是平台层的校验，没有开关能绕过。所以带一个能发任意方法的客户端。
 *
 * 只服务两件事：PROPFIND 列目录、下载远端封面。**音频流不经过这里**——
 * 那是 ExoPlayer 自己的 HTTP 栈（见 app 模块的 WebDavDataSources）。
 */
object WebDavHttp {

    private const val TIMEOUT_CONNECT = 12L
    private const val TIMEOUT_READ = 20L
    private const val MAX_HOPS = 3

    /** 单次完整 GET 的上限：封面再大也就几 MB，超了说明这地址根本不是图。 */
    private const val MAX_BODY = 12 * 1024 * 1024

    /** 下载音频的缓冲：64KB 在车机网络下比 8KB 明显快，也不吃内存。 */
    private const val DOWNLOAD_BUFFER = 64 * 1024

    private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()

    // 按 (证书策略, 重定向策略, 服务器, 凭据) 缓存。凭据必须进 key：
    // Authenticator 捕获了 cfg，改密码后若复用旧 client 会一直拿旧密码挑战。
    // OkHttpClient 内部带连接池与线程池，反复 new 会把连接复用全废掉。
    private val clients = HashMap<String, OkHttpClient>()

    /**
     * @param followRedirects 播放要 true、列目录要 false，原因见 [build]。
     */
    fun client(cfg: WebDavStore.Config, followRedirects: Boolean = false): OkHttpClient =
        synchronized(clients) {
            val key = "${cfg.allowBadTls}|$followRedirects|${cfg.host}|${cfg.user}|${cfg.pass}"
            clients.getOrPut(key) { build(cfg, followRedirects) }
        }

    /** 配置改了（尤其密码）就丢掉旧客户端和协商缓存，否则会拿旧凭据一直挑战。 */
    fun invalidate() {
        synchronized(clients) { clients.clear() }
        DigestAuth.clear()
    }

    /** 自检里显示当前认证方式。首次连接 Digest 还没挑战过时显示"待协商"。 */
    fun authMode(cfg: WebDavStore.Config): String = when {
        cfg.user.isEmpty() && cfg.pass.isEmpty() -> "无（公开库）"
        DigestAuth.hasSession(cfg) -> "Digest（已协商）"
        else -> "Basic（首次连接，服务器若要求 Digest 会自动切换）"
    }

    /**
     * 统一的认证头：能主动预判 Digest 就带 Digest，否则退回 Basic。
     * 供 interceptor 和播放数据源共用，避免各拼各的。
     */
    fun authHeaderFor(cfg: WebDavStore.Config, method: String, url: String): String? {
        val h = cfg.host ?: return null
        val uh = runCatching { URL(url).host }.getOrNull() ?: return null
        // 跟随重定向时目标可能换主机，无条件带 Authorization 等于把凭据送给对方
        if (!uh.equals(h, ignoreCase = true)) return null
        return DigestAuth.preemptive(cfg, method, url) ?: WebDavStore.authHeader(cfg)
    }

    private fun build(cfg: WebDavStore.Config, followRedirects: Boolean): OkHttpClient {
        val trustAll = cfg.allowBadTls
        val b = OkHttpClient.Builder()
            // 认证只在 client 层做一次：PROPFIND / 封面 / Range / HEAD / 播放流
            // 全都经过这里，method 和 URI 拿得最准，逐个请求手拼必漏。
            .addInterceptor { chain ->
                val req = chain.request()
                // Authenticator 重试时自己会写好 Authorization，别用旧 challenge 覆盖
                if (req.header("Authorization") != null) return@addInterceptor chain.proceed(req)
                val auth = authHeaderFor(cfg, req.method, req.url.toString())
                val out = auth?.let { req.newBuilder().header("Authorization", it).build() } ?: req
                chain.proceed(out)
            }
            .authenticator(DigestAuth.authenticator(cfg))
            .connectTimeout(TIMEOUT_CONNECT, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_READ, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_READ, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // 重定向策略对两种用途必须相反：
            //  · 列目录（false）：OkHttp 按 RFC 会把 301/302 的方法改成 GET，
            //    那等于把 PROPFIND 降级成 GET —— 拿回来是一页 HTML，解析出 0 条，
            //    用户看到的是"连接成功但目录是空的"。所以自己按原方法跟（见 propfindInner）；
            //  · 播放（true）：media3 的 OkHttpDataSource 内部**没有**重定向逻辑，
            //    一旦这里关掉，音频地址遇到 301/302 就直接报 InvalidResponseCode。
            //    播放是 GET，跟随是安全的。
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
        if (trustAll) {
            // 群晖 / TrueNAS / Alist 的 HTTPS 默认多为自签名证书，Android 会直接
            // 拒绝握手。给一个默认关闭的显式开关，比让用户对着"证书校验失败"干瞪眼好。
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            @Suppress("DEPRECATION")
            b.sslSocketFactory(ssl.socketFactory, tm)
            b.hostnameVerifier { _, _ -> true }
        }
        return b.build()
    }

    /** PROPFIND 一层目录，返回 multistatus 的 XML 文本。失败抛带人话的异常。 */
    fun propfind(cfg: WebDavStore.Config, dirUrl: String, body: String): String = try {
        propfindInner(cfg, dirUrl, body)
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: Throwable) {
        throw IllegalStateException(friendly(e), e)
    }

    private fun propfindInner(cfg: WebDavStore.Config, dirUrl: String, body: String): String {
        var target = encode(dirUrl)
        repeat(MAX_HOPS) {
            val req = Request.Builder()
                .url(target)
                .method("PROPFIND", body.toRequestBody(XML_MEDIA))
                .header("Depth", "1")
                .header("Accept", "application/xml, text/xml")
            client(cfg).newCall(req.build()).execute().use { resp ->
                val code = resp.code
                // 207 Multi-Status 是正常返回，200 也有服务器这么给
                if (code in 200..299) return resp.body?.string().orEmpty()
                if (code in 300..399) {
                    val loc = resp.header("Location")
                        ?: throw IllegalStateException("服务器返回 $code 重定向，但没给 Location")
                    target = resolve(target, loc)
                    return@repeat
                }
                throw IllegalStateException(describe(code))
            }
        }
        throw IllegalStateException("重定向次数过多 —— 检查服务器地址是否少了结尾斜杠")
    }

    /** 下载一个完整文件（封面图之类），失败返回 null。超过 [maxBytes] 视为不是我们要的东西。 */
    fun getBytes(cfg: WebDavStore.Config, rawUrl: String, maxBytes: Long = MAX_BODY.toLong()): ByteArray? = try {
        var target = encode(rawUrl)
        var out: ByteArray? = null
        repeat(MAX_HOPS) {
            // identity：让服务器别 gzip。标签读取全是按字节偏移找魔数的，
            // 内容一旦被压缩，Content-Length 与真实字节都对不上。
            val req = Request.Builder().url(target).get()
                .header("Accept-Encoding", "identity")
            client(cfg).newCall(req.build()).execute().use { resp ->
                when {
                    resp.code in 200..299 -> {
                        out = resp.body?.let { readCapped(it, maxBytes.toInt()) }
                        return out
                    }
                    resp.code in 300..399 -> {
                        val loc = resp.header("Location") ?: return null
                        target = resolve(target, loc)
                    }
                    else -> return null
                }
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    /**
     * 把整首音频下载到 [target]（响度预分析要读全曲，不能用 Range 抽样）。
     *
     * 与 [getBytes] 的差别只有两点：不设体积上限、写文件而不是攒字节。
     * 依然自己跟随 3xx（见 [getRange] 的说明），并带 `Accept-Encoding: identity`。
     *
     * @param onProgress 已写入字节数回调，用来给设置页显示进度
     * @return 写入的字节数；失败返回 -1（已清理残留文件）
     */
    fun downloadToFile(
        cfg: WebDavStore.Config,
        rawUrl: String,
        target: File,
        onProgress: (Long) -> Unit = {},
    ): Long = try {
        var wrote = -1L
        var location = encode(rawUrl)
        repeat(MAX_HOPS) {
            val req = Request
                .Builder()
                .url(location)
                .get()
                .header("Accept-Encoding", "identity")
            client(cfg).newCall(req.build()).execute().use { resp ->
                when {
                    resp.code in 200..299 -> {
                        val body = resp.body ?: return -1L
                        target.parentFile?.mkdirs()
                        var total = 0L
                        target.outputStream().use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(DOWNLOAD_BUFFER)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                    total += read
                                    onProgress(total)
                                }
                            }
                        }
                        wrote = total
                        return total
                    }
                    resp.code in 300..399 -> {
                        val loc = resp.header("Location") ?: return -1L
                        location = resolve(location, loc)
                    }
                    else -> return -1L
                }
            }
        }
        wrote
    } catch (_: Throwable) {
        -1L
    } finally {
        // 失败时不要把半个文件留在磁盘上（调用方用它做缓存判断会误判）
        if (target.length() == 0L) runCatching { target.delete() }
    }

    /**
     * GET 一段字节（HTTP Range），用来只读音频文件的**头部或尾部**。
     *
     * 关键点（曾经踩过）：
     *  · **必须自己跟随 3xx**。`client(cfg)` 默认 `followRedirects = false`
     *    （列目录要保住 PROPFIND 方法），而这个函数直接拿它发 GET ——
     *    Alist / 部分 NAS 对文件下载先回 302 给一个直链，于是这里永远拿到 null。
     *  · 服务器忽略 Range 直接回 200 时，只有请求从 0 开始才用得上。
     *  · `Accept-Encoding: identity`：压缩会改写字节偏移，标签解析全废。
     */
    fun getRange(cfg: WebDavStore.Config, rawUrl: String, start: Long, len: Int): ByteArray? = try {
        var target = encode(rawUrl)
        var out: ByteArray? = null
        repeat(MAX_HOPS) {
            val req = Request.Builder()
                .url(target)
                .get()
                .header("Range", "bytes=$start-${start + len - 1}")
                .header("Accept-Encoding", "identity")
            client(cfg).newCall(req.build()).execute().use { resp ->
                val body = resp.body
                when {
                    resp.code == 206 -> {
                        out = body?.let { readCapped(it, len) }
                        return out
                    }
                    resp.code in 200..299 -> {
                        // 200 = 服务器忽略 Range 回了整个文件
                        if (start > 0L) return null
                        out = body?.let { readCapped(it, len) }
                        return out
                    }
                    resp.code in 300..399 -> {
                        val loc = resp.header("Location") ?: return null
                        target = resolve(target, loc)
                    }
                    // 少数服务器对 Range 直接 400/416/501 拒绝：从 0 开始的读取
                    // 还能退回普通 GET，非 0 起点没有意义
                    resp.code in 400..501 && start == 0L -> {
                        out = plainHead(cfg, rawUrl, len)
                        return out
                    }
                    else -> return null
                }
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    /** 不带 Range 的 GET，只读开头 [len] 字节就断开。供 Range 被拒时兜底。 */
    private fun plainHead(cfg: WebDavStore.Config, rawUrl: String, len: Int): ByteArray? = try {
        var target = encode(rawUrl)
        var out: ByteArray? = null
        repeat(MAX_HOPS) {
            val req = Request.Builder().url(target).get()
                .header("Accept-Encoding", "identity")
            client(cfg).newCall(req.build()).execute().use { resp ->
                when {
                    resp.code in 200..299 -> {
                        out = resp.body?.let { readCapped(it, len) }
                        return out
                    }
                    resp.code in 300..399 -> {
                        val loc = resp.header("Location") ?: return null
                        target = resolve(target, loc)
                    }
                    else -> return null
                }
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    /**
     * 文件长度（HEAD）。服务器不支持 HEAD 或没给 Content-Length 时返回 null。
     * 同样要自己跟随重定向 —— 否则 302 会被当成"拿不到长度"。
     */
    fun contentLength(cfg: WebDavStore.Config, rawUrl: String): Long? = try {
        var target = encode(rawUrl)
        repeat(MAX_HOPS) {
            val req = Request.Builder().url(target).head()
            client(cfg).newCall(req.build()).execute().use { resp ->
                when {
                    resp.code in 200..299 -> {
                        val n = resp.header("Content-Length")?.toLongOrNull()
                            ?: resp.body?.contentLength()
                        return n?.takeIf { it > 0 }
                    }
                    resp.code in 300..399 -> {
                        val loc = resp.header("Location") ?: return null
                        target = resolve(target, loc)
                    }
                    // 405 = 不支持 HEAD，退成 Range 取一个字节再读 Content-Range 的总长
                    resp.code == 405 -> return lengthByRange(cfg, rawUrl)
                    else -> return null
                }
            }
        }
        null
    } catch (_: Throwable) {
        null
    }

    /** 用 `Range: bytes=0-0` 拿 Content-Range 里的总长度（HEAD 不可用时的兜底）。 */
    private fun lengthByRange(cfg: WebDavStore.Config, rawUrl: String): Long? = try {
        val target = encode(rawUrl)
        val req = Request.Builder().url(target).get()
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
        client(cfg).newCall(req.build()).execute().use { resp ->
            resp.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 诊断用：发一次 12 字节的 Range 请求，把状态码 / 是否支持分段 / 文件大小
     * 拼成一句人话。用户报"封面歌词读不出来"时，这一行就能区分是网络层被拒
     * 还是文件里本来就没有标签。
     */
    fun probeRange(cfg: WebDavStore.Config, rawUrl: String): String = try {
        var target = encode(rawUrl)
        var hops = 0
        var text = "重定向超过 $MAX_HOPS 次"
        while (hops <= MAX_HOPS) {
            val req = Request.Builder().url(target).get()
                .header("Range", "bytes=0-11")
                .header("Accept-Encoding", "identity")
            client(cfg).newCall(req.build()).execute().use { resp ->
                val code = resp.code
                if (code in 300..399) {
                    val loc = resp.header("Location")
                    if (loc == null) {
                        text = "HTTP $code 重定向，但没有 Location"
                        return text
                    }
                    target = resolve(target, loc)
                    hops++
                } else {
                    val n = resp.body?.let { readCapped(it, 12) }?.size ?: 0
                    val total = resp.header("Content-Range")?.substringAfterLast('/')
                        ?: resp.header("Content-Length")
                    text = buildString {
                        append("HTTP ").append(code)
                        when (code) {
                            206 -> append(" · 支持分段")
                            200 -> append(" · 忽略 Range（整文件返回）")
                        }
                        append(" · 取回 ").append(n).append("B")
                        total?.trim()?.toLongOrNull()?.let { append(" · 文件 ").append(humanSize(it)) }
                    }
                    return text
                }
            }
        }
        text
    } catch (e: Throwable) {
        "请求失败：" + friendly(e)
    }

    fun humanSize(n: Long): String = when {
        n >= 1024L * 1024 * 1024 -> "%.1fGB".format(n / 1024.0 / 1024 / 1024)
        n >= 1024L * 1024 -> "%.1fMB".format(n / 1024.0 / 1024)
        n >= 1024L -> "${n / 1024}KB"
        else -> "${n}B"
    }

    /** 读取流但最多读 [limit] 字节：防止服务器无视 Range/体积声明，把整个文件倒过来。 */
    private fun readCapped(body: okhttp3.ResponseBody, limit: Int): ByteArray? {
        val stream = body.byteStream()
        val out = java.io.ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buf = ByteArray(32 * 1024)
        var left = limit
        while (left > 0) {
            val n = stream.read(buf, 0, minOf(buf.size, left))
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
        return out.toByteArray()
    }

    private fun resolve(base: String, location: String): String =
        runCatching { URL(URL(base), location).toString() }.getOrDefault(location)

    /** 路径里的空格/中文直接塞进 URL 会被拒，统一百分号编码。 */
    fun encode(u: String): String {
        if (u.none { it == ' ' || it.code > 127 }) return u
        val sb = StringBuilder(u.length + 16)
        for (ch in u) {
            when {
                ch == ' ' -> sb.append("%20")
                ch.code > 127 -> for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    sb.append('%').append("%02X".format(b))
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun describe(code: Int): String = when (code) {
        401 -> "认证失败（HTTP 401）—— 用户名或密码不对"
        403 -> "没有权限（HTTP 403）"
        404 -> "目录不存在（HTTP 404）—— 检查「音乐目录」是否填对"
        405 -> "服务器不接受 PROPFIND（HTTP 405）—— 这个地址不像 WebDAV 端点"
        409 -> "服务器拒绝请求（HTTP 409）"
        423 -> "目录被锁定（HTTP 423）"
        in 500..599 -> "服务器内部错误（HTTP $code）"
        else -> "HTTP $code"
    }

    private fun friendly(e: Throwable): String = when (e) {
        is java.net.SocketTimeoutException ->
            "连接超时 —— 检查地址、端口，以及设备是否和服务器在同一网络"
        is java.net.UnknownHostException ->
            "找不到主机「${e.message ?: ""}」—— 检查地址有没有拼错"
        is java.net.ConnectException ->
            "连不上服务器 —— 端口没开，或 WebDAV 服务没启动"
        is javax.net.ssl.SSLException ->
            "TLS 握手失败：${e.message ?: ""}\n若是自签名证书，打开下面的「忽略证书校验」"
        is java.io.IOException ->
            "网络错误：${e.message ?: e::class.simpleName}"
        else -> e.message ?: e::class.simpleName ?: "未知错误"
    }
}

/**
 * 远端歌曲时长学习表。
 *
 * WebDAV 的 PROPFIND 不返回音频时长，不下载整首歌就只能等 ExoPlayer 解析出来。
 * 播过一次之后把「URL → 毫秒」记下来，之后重新扫描入库带着它，列表显示不再长期 0:00。
 *
 * 单独一份文件：重新扫描会覆盖曲库表，把学来的时长混进扫描流程等于每次重扫都忘光。
 */
object WebDavDurations {
    private const val FILE = "webdav_durations.json"
    private const val MAX_ENTRIES = 8_000

    @Volatile private var cache: MutableMap<String, Long>? = null
    private val lock = Any()

    private fun file(c: Context) = File(c.applicationContext.filesDir, FILE)

    private fun map(c: Context): MutableMap<String, Long> {
        cache?.let { return it }
        return synchronized(lock) {
            cache?.let { return@synchronized it }
            val m = HashMap<String, Long>()
            runCatching {
                val o = JSONObject(file(c).readText())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    o.optLong(k).takeIf { v -> v > 0L }?.let { v -> m[k] = v }
                }
            }
            cache = m
            m
        }
    }

    fun get(c: Context, url: String): Long = synchronized(lock) { map(c)[url] ?: 0L }

    /** 记住一次学到的时长。调用方放在 IO 线程；值没变就不写盘。 */
    fun put(c: Context, url: String, ms: Long) {
        if (ms < 1_000L) return
        synchronized(lock) {
            val m = map(c)
            if (m[url] == ms) return
            m[url] = ms
            if (m.size > MAX_ENTRIES) {
                m.keys.take(m.size - MAX_ENTRIES).forEach { m.remove(it) }
            }
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            // 先写临时文件再改名：写到一半被杀不会把整份表毁成半截 JSON
            val f = file(c)
            val tmp = File(f.absolutePath + ".tmp")
            runCatching {
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) f.writeText(o.toString())
            }
        }
    }
}
