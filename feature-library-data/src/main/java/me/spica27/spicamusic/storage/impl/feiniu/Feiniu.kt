package me.spica27.spicamusic.storage.impl.feiniu

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 飞牛私有云「飞牛音乐」的接入配置。
 *
 * 飞牛音乐挂在 NAS 的 5666 端口、路径前缀 `/music`，接口是自研私有协议
 * （不是 Subsonic）。所有请求都要带两样东西：
 *  · `authx: nonce=…&timestamp=…&sign=…` —— 与官方网页端一致的 MD5 三级签名（见 [FeiniuSign]）
 *  · `Cookie: music-token=…` —— 登录拿到的会话令牌
 *
 * 令牌会过期（接口回 code 99999），所以密码要一起留着，用来静默重登。
 */
object FeiniuStore {

    private const val PREFS = "spica_feiniu"
    private const val K_ENABLED = "feiniu_enabled"
    private const val K_SERVER = "feiniu_server"
    private const val K_USER = "feiniu_user"
    private const val K_PASS = "feiniu_pass"
    private const val K_TOKEN = "feiniu_token"
    private const val K_DEVICE = "feiniu_device"
    private const val K_TLS = "feiniu_allow_bad_tls"
    private const val K_RELAY = "feiniu_relay"
    private const val K_FNID = "feiniu_fnid"
    private const val K_RESOLVED = "feiniu_resolved_server"
    private const val K_ACCESS = "feiniu_access_code"
    private const val K_CACHE = "feiniu_cache_enabled"
    private const val K_CACHE_GB = "feiniu_cache_gb"

    /** 缓存上限档位（GB）。与 WebDAV 各自独立，互不挤占。 */
    val CACHE_TIERS = intArrayOf(2, 5, 10, 20)

    data class Config(
        val enabled: Boolean = false,
        val server: String = "",
        val user: String = "",
        val pass: String = "",
        val token: String = "",
        val deviceId: String = "",
        /**
         * 飞牛音乐的「访问码」（安全码）。
         *
         * 在 NAS 的飞牛音乐设置里开了它之后，**每个请求**（包括登录）都必须带
         * `x-access-code`，否则服务器一律回 401 —— 表现就是这句
         * `unauthorized, please login again`，和账号密码一点关系都没有。
         * 值按官方客户端的做法做 Base64（UTF-8 原文）再发。
         */
        val accessCode: String = "",
        /** 忽略 HTTPS 证书校验（自签名 / 域名没配好证书时用）。 */
        val allowBadTls: Boolean = false,
        /**
         * 走 FN Connect 中继。
         *
         * 中继链路要求每个请求都带 `Cookie: mode=relay`（否则会被当成直连访问而拒绝），
         * 音频流与封面也一样 —— 所以它是配置的一部分，而不是某次请求的临时头。
         */
        val relay: Boolean = false,
        /** 用 FN ID 登录时记下的那个 ID（形如 `abc123`），仅供设置页显示与重新解析。 */
        val fnId: String = "",
        /**
         * FN ID 登录时探测胜出的链路地址。
         *
         * [server] 保留用户输入的 FN ID（设置页显示的就是它），真正的请求全部走
         * [serverAddress] —— 有解析结果时优先用它，否则按 [server] 当地址算。
         */
        val resolvedServer: String = "",
        /**
         * 把听过的歌缓存到本机，重听不再走网络。
         *
         * 飞牛一律原音质直连（`/api/v1/track/stream`，见 FeiniuClient.streamUrl），
         * 所以缓存下来的就是源文件本身；无损歌一首几十 MB，档位别给太小。
         */
        val cacheEnabled: Boolean = true,
        /** 缓存上限（GB），取值见 [CACHE_TIERS]。 */
        val cacheGb: Int = 2,
    ) {
        /** 缓存上限（字节）。档位不在白名单里时按最小值处理，避免历史数据把盘撑爆。 */
        val cacheCapBytes: Long
            get() = (if (cacheGb in CACHE_TIERS) cacheGb else CACHE_TIERS[0]) * 1024L * 1024 * 1024

        val hasServer: Boolean get() = server.trim().isNotEmpty()

        val loggedIn: Boolean get() = token.isNotBlank()

        /**
         * 该带的 Cookie。
         *
         * 顺序与官方前端一致（令牌在前、`mode=relay` 在后）；中继未登录时只有后半段。
         * 两段必须合成**一个** Cookie 头，拆成两个键会互相覆盖，`mode=relay` 就丢了。
         */
        val cookie: String
            get() =
                buildList {
                    if (token.isNotBlank()) add("music-token=$token")
                    if (relay) add("mode=relay")
                }.joinToString("; ")

        /**
         * 访问码请求头。没设置访问码时是空 Map（不加任何头）。
         *
         * 官方客户端的做法是 `base64(utf8(code))` + `x-access-source: app`，
         * 这里逐字对齐 —— 它同时用来区分「手机 App」与「网页端」两套鉴权策略。
         */
        val accessHeaders: Map<String, String>
            get() {
                val code = accessCode.trim()
                if (code.isEmpty()) return emptyMap()
                val encoded =
                    android.util.Base64.encodeToString(
                        code.toByteArray(Charsets.UTF_8),
                        android.util.Base64.NO_WRAP,
                    )
                return mapOf("x-access-code" to encoded, "x-access-source" to "app")
            }

        /**
         * 用户输入还原出来的「服务器地址」：带协议、**不带** `/music`、无尾斜杠。
         *
         * 用户经常把浏览器地址栏整条粘进来（`http://nas:5666/music/#/home`），
         * 直接拼 `/api/v1` 会得到 `/music/#/home/api/v1/...` —— 服务器把它当成网页
         * 路由，回一个 200 的 HTML，表现就是「响应不是 JSON」。这里把网页尾巴全部剪掉。
         */
        val serverAddress: String
            get() {
                // FN ID 登录时 server 存的是 ID 而不是地址，真正连的是探测出来的链路；
                // server 被改成普通地址形态（带点/端口/协议）时立即失效，按地址算法走
                if (FeiniuFnid.looksLike(server)) {
                    resolvedServer.trim().takeIf { it.isNotEmpty() }?.let { return it.trimEnd('/') }
                }
                var s = server.trim()
                if (s.isEmpty()) return ""
                // 先砍 #fragment 与 ?query：这两样一定不是接口的一部分
                s = s.substringBefore('#').substringBefore('?').trim()
                s = s.replace(Regex("(?i)/index\\.html?$"), "")
                s = s.replace(Regex("(?i)/api/v1.*$"), "")
                s = s.replace(Regex("(?i)/music/*$"), "")
                s = s.trimEnd('/')
                if (!s.startsWith("http://", ignoreCase = true) &&
                    !s.startsWith("https://", ignoreCase = true)
                ) {
                    s = "http://$s"
                }
                return s.trimEnd('/')
            }

        /**
         * API 根地址：补协议、补 `/music` 后缀、去尾部斜杠。
         *
         * 官方网页端是 `http://<NAS>:5666/music/#/…`，接口全在其下。
         * 用户基本只会填 `192.168.1.10:5666` 或一个域名，协议与路径都由这里补全——
         * 少了 `/music` 会让签名里的 pathname 与服务器预期不一致，请求一律 401。
         */
        val base: String
            get() {
                val s = serverAddress
                return if (s.isEmpty()) "" else "$s/music"
            }

        val host: String? get() = runCatching { URL(base).host }.getOrNull()

        /** `base` 的路径部分，用来判断某个 URL 是不是飞牛接口。 */
        val basePath: String get() = runCatching { URL(base).path.trimEnd('/') }.getOrDefault("/music")
    }

    fun load(c: Context): Config {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Config(
            enabled = p.getBoolean(K_ENABLED, false),
            server = p.getString(K_SERVER, "") ?: "",
            user = p.getString(K_USER, "") ?: "",
            pass = p.getString(K_PASS, "") ?: "",
            token = p.getString(K_TOKEN, "") ?: "",
            deviceId = p.getString(K_DEVICE, "") ?: "",
            allowBadTls = p.getBoolean(K_TLS, false),
            relay = p.getBoolean(K_RELAY, false),
            fnId = p.getString(K_FNID, "") ?: "",
            resolvedServer = p.getString(K_RESOLVED, "") ?: "",
            accessCode = p.getString(K_ACCESS, "") ?: "",
            cacheEnabled = p.getBoolean(K_CACHE, true),
            cacheGb = p.getInt(K_CACHE_GB, CACHE_TIERS[0]),
        )
    }

    fun save(c: Context, cfg: Config) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, cfg.enabled)
            .putString(K_SERVER, cfg.server.trim())
            .putString(K_USER, cfg.user)
            .putString(K_PASS, cfg.pass)
            .putString(K_TOKEN, cfg.token)
            .putString(K_DEVICE, cfg.deviceId)
            .putBoolean(K_TLS, cfg.allowBadTls)
            .putBoolean(K_RELAY, cfg.relay)
            .putString(K_FNID, cfg.fnId)
            .putString(K_RESOLVED, cfg.resolvedServer.trim())
            .putString(K_ACCESS, cfg.accessCode)
            .putBoolean(K_CACHE, cfg.cacheEnabled)
            .putInt(K_CACHE_GB, cfg.cacheGb)
            .apply()
    }

    /** 只更新令牌（静默重登后回写），不动其余配置。 */
    fun saveToken(c: Context, token: String, deviceId: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_TOKEN, token)
            .putString(K_DEVICE, deviceId)
            .apply()
    }

    /** 已启用且填了地址时才参与同步。 */
    fun active(c: Context): Config? = load(c).takeIf { it.enabled && it.hasServer }

    /**
     * 某个 URL 是否落在飞牛音乐上。
     *
     * 比 WebDAV 的判断更严格：飞牛和 WebDAV 可能就装在同一台 NAS 上（同 host、不同端口/路径），
     * 只看主机名会把两边的认证头互相污染。所以要求主机一致 **且** 路径带 `/music` 前缀。
     */
    fun owns(c: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val cfg = load(c)
        val h = cfg.host ?: return false
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        if (!parsed.host.equals(h, ignoreCase = true)) return false
        return parsed.path.startsWith(cfg.basePath + "/", ignoreCase = true)
    }
}

/**
 * 飞牛音乐网页端那套 `authx` 签名。
 *
 * 算法（与官方前端逐字一致，取自公开的第三方客户端实现）：
 * ```
 * payload = GET  ? md5(按 key 排序后的查询串)  : md5(请求体)
 * sign    = md5(PREFIX + "_" + pathname + "_" + nonce + "_" + timestamp + "_" + payload + "_" + KEY)
 * 头      = "nonce=<nonce>&timestamp=<ts>&sign=<sign>"
 * ```
 * 三个容易踩的点：
 *  · 签名用的是**解码后**的查询串，所以拼的时候不要做百分号编码；
 *  · 排序按 key，同名 key 的多个值保持原顺序；
 *  · `pathname` 必须包含 `/music` 前缀（服务器按完整路径校验）。
 */
object FeiniuSign {

    private const val PREFIX = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
    private const val KEY = "6D5602D4-A342-4799-A0F0-BB795E7167D0"

    /** 5ddd.com 云接口（FN ID 解析）用的另一把 key，签名结构完全相同。 */
    private const val CLOUD_KEY = "zIGtkc3dqZnJpd29qZXJqa2w7c"

    private val random = SecureRandom()

    fun md5(input: String): String =
        MessageDigest
            .getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun sha256(input: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun newDeviceId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** GET 的 payload：排序后的查询串（键排序、值按原顺序、不做编码）。 */
    private fun sortedQuery(url: HttpUrl): String {
        val sb = StringBuilder()
        for (name in url.queryParameterNames.sorted()) {
            for (value in url.queryParameterValues(name).orEmpty()) {
                if (value == "undefined" || value == "null") continue
                if (sb.isNotEmpty()) sb.append('&')
                sb.append(name).append('=').append(value)
            }
        }
        return sb.toString()
    }

    /**
     * 生成 `authx` 头的值。
     * @param body 非 GET 请求的 JSON 原文；GET 传 null
     */
    fun authx(
        method: String,
        url: HttpUrl,
        body: String? = null,
    ): String {
        val payload =
            if (method.equals("GET", ignoreCase = true)) {
                md5(sortedQuery(url))
            } else {
                md5(body.orEmpty())
            }
        val nonce = (100_000 + random.nextInt(900_000)).toString()
        val ts = System.currentTimeMillis().toString()
        val sign = md5("${PREFIX}_${url.encodedPath}_${nonce}_${ts}_${payload}_$KEY")
        return "nonce=$nonce&timestamp=$ts&sign=$sign"
    }

    /**
     * 按 URL 字符串生成 `authx` 头。播放数据源在 app 模块，那边不该再依赖 okhttp 的
     * URL 类型，所以留一个"传字符串进来"的入口。
     */
    fun authxFor(
        method: String,
        url: String,
        body: String? = null,
    ): String? = url.toHttpUrlOrNull()?.let { authx(method, it, body) }

    /**
     * 云接口（`https://5ddd.com/api/v1/fn/con`）的签名。
     *
     * 结构与本地接口一致，只是末尾换成了云那把 key；path 必须传**相对路径**，
     * 云端按路径字符串校验，带上域名就对不上。
     */
    fun cloudAuthx(
        path: String,
        body: String,
    ): String {
        val nonce = (100_000 + random.nextInt(900_000)).toString()
        val ts = System.currentTimeMillis().toString()
        val sign = md5("${PREFIX}_${path}_${nonce}_${ts}_${md5(body)}_$CLOUD_KEY")
        return "nonce=$nonce&timestamp=$ts&sign=$sign"
    }
}

/** 飞牛接口返回的业务错误（HTTP 200 但 code != 0）。 */
class FeiniuException(
    message: String,
    val code: Int,
    /** 返回体根本不是 JSON —— 基本只有一种原因：地址指到了网页，而不是接口。 */
    val notJson: Boolean = false,
    /** HTTP 状态码（业务码在正文里的情况常见为 200）。 */
    val status: Int = 0,
) : Exception(message) {
    /**
     * 是不是「鉴权被拒」。
     *
     * 飞牛不同版本给的说法不一样：HTTP 401、业务码 401、msg 里写
     * `unauthorized, please login again` / `invalid token`，都指向同一件事 ——
     * 这个请求没被认成已登录。**必须统一识别**，否则就会像以前那样把服务器
     * 的原话直接弹给用户，而客户端自己连"重登一次"都不试。
     */
    val auth: Boolean get() = FeiniuHttp.isAuthFailure(code, message.orEmpty(), status)
}

/**
 * 飞牛的 HTTP 传输层。
 *
 * 只做三件事：拼带签名的请求、把 `{code, msg, data}` 拆成 JSONObject、把异常翻成人话。
 * 客户端按 (主机, 证书策略) 缓存 —— OkHttpClient 自带连接池与线程池，反复 new 会把
 * 连接复用全废掉；而飞牛曲库同步是几百次连发的请求，这个差别很实在。
 */
object FeiniuHttp {

    private const val TIMEOUT_CONNECT = 12L
    private const val TIMEOUT_READ = 30L
    private const val MAX_BODY = 12 * 1024 * 1024

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val clients = HashMap<String, OkHttpClient>()

    /**
     * 哪些主机要求必须带 `authx`。
     *
     * 飞牛音乐接口**不要求**签名：官方第三方客户端（kuilei0926/FeiNiuMusic）全程
     * 只发 `Cookie: music-token`，从来不发 `authx`。而签名一旦有一处对不上
     * （查询串编码、中继改写路径、不同 fnOS 版本），服务器会直接拒绝 —— 表现就是
     * 「地址明明是对的却一直登录不上」。所以默认**不带**签名，只有服务器用 401/403
     * 明确要求时才补上，并记住这台主机需要它（学习只在本进程内有效）。
     */
    private val signHosts = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 服务器在响应里 `Set-Cookie` 下来的那些 cookie（按主机存）。
     *
     * 我们不带 CookieJar —— 认证 cookie 是手动拼的，让 OkHttp 再塞一份进来会互相
     * 覆盖。但中继网关和反代会在 302 里下发自己的会话 cookie（`relay-*` 之类），
     * 丢掉它，后续每个请求都会被当成"没登录"回 401 unauthorized。所以这里只
     * **接收**服务器给的，和 `music-token` / `mode=relay` 合成同一个 Cookie 头。
     */
    private val extraCookies = HashMap<String, MutableMap<String, String>>()

    fun requiresSign(cfg: FeiniuStore.Config): Boolean = cfg.host?.let { signHosts.contains(it) } == true

    fun markSignRequired(cfg: FeiniuStore.Config) {
        cfg.host?.let { signHosts.add(it) }
    }

    /**
     * 完整 Cookie 头：服务器下发的 + 令牌 + `mode=relay`。
     *
     * 音频流那条路（[me.spica27.spicamusic.storage.impl.feiniu.FeiniuStore.Config.cookie]）
     * 也要走这里，否则中继下"接口能列歌、一播就 401"。
     */
    fun cookieFor(cfg: FeiniuStore.Config): String {
        val host = cfg.host
        val stored =
            if (host == null) {
                ""
            } else {
                synchronized(extraCookies) {
                    extraCookies[host]?.entries?.joinToString("; ") { "${it.key}=${it.value}" }.orEmpty()
                }
            }
        return listOf(stored, cfg.cookie).filter { it.isNotBlank() }.joinToString("; ")
    }

    /** 记住服务器下发的 cookie；`music-token` 由我们自己的登录流程管，不在这里动。 */
    private fun noteCookies(
        cfg: FeiniuStore.Config,
        p: Probe,
    ) {
        if (p.setCookies.isEmpty()) return
        val host = cfg.host ?: return
        synchronized(extraCookies) {
            val map = extraCookies.getOrPut(host) { HashMap() }
            for (line in p.setCookies) {
                val pair = line.substringBefore(';').trim()
                val name = pair.substringBefore('=', "").trim()
                val value = pair.substringAfter('=', "").trim()
                if (name.isEmpty() || name.equals("music-token", ignoreCase = true)) continue
                if (value.isEmpty()) map.remove(name) else map[name] = value
            }
        }
    }

    /** 从响应里取某个 cookie 的值（登录有些版本只给 Cookie、不在 JSON 里）。 */
    fun setCookie(
        p: Probe,
        name: String,
    ): String? =
        p.setCookies
            .asSequence()
            .map { it.substringBefore(';').trim() }
            .firstOrNull { it.substringBefore('=', "").trim().equals(name, ignoreCase = true) }
            ?.substringAfter('=', "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /**
     * 这个业务错误是不是「没被认成已登录」。
     *
     * 判据故意放宽：HTTP 401/403、常见业务码、msg 里的关键词，命中任一即算。
     * 宽判的代价只是多重登一次（几百毫秒），漏判的代价是用户永远卡在这句话上。
     */
    fun isAuthFailure(
        code: Int,
        msg: String,
        status: Int = 0,
    ): Boolean {
        if (status == 401 || status == 403) return true
        if (code in AUTH_CODES) return true
        return AUTH_MSG.containsMatchIn(msg)
    }

    /** 会话被拒的业务码。99999 是飞牛明确的「令牌过期」，其余是各版本的变体。 */
    private val AUTH_CODES = setOf(401, 403, 1001, 10001, 100001, 10401, 99_999)

    private val AUTH_MSG =
        Regex(
            "unauthor|invalid.?token|token.?(expired|invalid)|please.?login|login.?again|" +
                "请重新登录|登录已失效|未登录|重新登陆",
            RegexOption.IGNORE_CASE,
        )

    fun client(
        cfg: FeiniuStore.Config,
        followRedirects: Boolean = true,
        timeoutSec: Long = 0L,
    ): OkHttpClient =
        synchronized(clients) {
            val key = "${cfg.allowBadTls}|$followRedirects|$timeoutSec|${cfg.host}"
            clients.getOrPut(key) { build(cfg, followRedirects, timeoutSec) }
        }

    fun invalidate() {
        synchronized(clients) { clients.clear() }
        // 一次新的登录就是一次干净握手：把上一轮服务器给的会话 cookie 丢掉，
        // 免得拿着一个已经作废的网关会话去撞 unauthorized。
        synchronized(extraCookies) { extraCookies.clear() }
    }

    /** 一个已经拼好的响应，保留原始文本与 Content-Type —— 排障就靠这两样。 */
    data class Probe(
        val status: Int,
        val body: String,
        val type: String,
        /** 服务器下发的 Set-Cookie 原文，用来补会话 cookie / 取令牌。 */
        val setCookies: List<String> = emptyList(),
    )

    /** 把一段文本当成 JSON 解析；去掉 BOM，失败返回 null（不抛）。 */
    fun parse(text: String): JSONObject? =
        runCatching { JSONObject(text.removePrefix("\uFEFF").trimStart()) }.getOrNull()

    /**
     * 发一次请求，原样返回响应。
     *
     * 和 [call] 的差别是**不判断成功与否**：自检时要看到「返回的其实是 HTML」这种
     * 失败现场，[call] 会直接抛，这里不会。
     */
    fun raw(
        cfg: FeiniuStore.Config,
        method: String,
        url: HttpUrl,
        body: String? = null,
        withSign: Boolean = false,
    ): Probe {
        val builder =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
        if (withSign) builder.header("authx", FeiniuSign.authx(method, url, body))
        val cookie = cookieFor(cfg)
        if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        cfg.accessHeaders.forEach { (k, v) -> builder.header(k, v) }
        if (body != null) {
            builder.method(method, body.toRequestBody(JSON_MEDIA))
        } else {
            builder.method(method, null)
        }
        client(cfg).newCall(builder.build()).execute().use { resp ->
            val p =
                Probe(
                    status = resp.code,
                    body = resp.body?.string().orEmpty(),
                    type = resp.header("Content-Type").orEmpty(),
                    setCookies = resp.headers("Set-Cookie"),
                )
            noteCookies(cfg, p)
            return p
        }
    }

    /**
     * 一次 Range 探测的结果：比 [headBytes] 多带「为什么没拿到」。
     *
     * 响度嗅探里失败是常态（NAS 上的歌大多没打 ReplayGain），可"没标签"和
     * "取不到文件"在用户看来是同一件事 —— 都是"没变化"。自检要能把这两者分开，
     * 所以状态码、实际字节数、Content-Range 都得留着。
     */
    data class HeadProbe(
        val status: Int = 0,
        /** 实际读到的字节；服务器忽略 Range 时会截断到请求的长度。 */
        val bytes: ByteArray? = null,
        /** 响应头声明的文件总长，服务器没给就是 -1。 */
        val contentLength: Long = -1,
        /** `bytes 0-131071/8123456`：能看出服务器是否真按分段返回。 */
        val contentRange: String = "",
        val error: String = "",
    ) {
        val ok: Boolean get() = status in 200..299 && bytes != null

        /** 服务器确实按 Range 只回了开头一段（206 + Content-Range）。 */
        val partial: Boolean get() = status == 206 && contentRange.isNotBlank()
    }

    /**
     * 只读文件开头的一段字节（HTTP Range），给参考响度的标签嗅探用。
     *
     * 和 [raw] 的区别：这里要的是二进制音频，不是 JSON。服务器忽略 Range 直接回
     * 整个文件时只读前 [maxBytes] 就断开——一段标签不值得为它攒下几十 MB。
     */
    fun headBytes(
        cfg: FeiniuStore.Config,
        url: String,
        maxBytes: Int,
    ): ByteArray? = probeHead(cfg, url, maxBytes).bytes

    /** 与 [headBytes] 同一次请求，但把状态码 / 长度 / 异常一起带回来。 */
    fun probeHead(
        cfg: FeiniuStore.Config,
        url: String,
        maxBytes: Int,
    ): HeadProbe {
        return try {
            val builder =
                Request
                    .Builder()
                    .url(url)
                    .get()
                    .header("Range", "bytes=0-${maxBytes - 1}")
                    .header("Accept-Encoding", "identity")
            FeiniuSign.authxFor("GET", url)?.let { builder.header("authx", it) }
            val cookie = cookieFor(cfg)
            if (cookie.isNotBlank()) builder.header("Cookie", cookie)
            cfg.accessHeaders.forEach { (k, v) -> builder.header(k, v) }
            client(cfg).newCall(builder.build()).execute().use { resp ->
                val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val range = resp.header("Content-Range").orEmpty()
                if (resp.code !in 200..299) {
                    return HeadProbe(
                        status = resp.code,
                        contentLength = length,
                        contentRange = range,
                        error = "HTTP ${resp.code}",
                    )
                }
                // OkHttp 对 GET 的响应体声明为非空，这里不需要兜底
                val body = resp.body
                val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                body.byteStream().use { input ->
                    val buf = ByteArray(32 * 1024)
                    var left = maxBytes
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, left))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                HeadProbe(resp.code, out.toByteArray(), length, range)
            }
        } catch (e: Throwable) {
            // 超时 / 连接被拒 / 证书：原文比 "null" 有用得多
            HeadProbe(error = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 非 JSON 响应的诊断文案。
     *
     * 「不是 JSON（HTTP 200）」这句本身没法排障 —— 真正有用的是**它到底返回了什么**：
     * 一个带 `<title>` 的 HTML 就说明地址指到了网页（飞牛桌面 / 反向代理首页），
     * 跟账号密码一点关系都没有。所以这里把类型、网页标题、正文前 120 字都带上。
     */
    fun explain(p: Probe): String {
        val html = p.type.contains("html", ignoreCase = true) ||
            p.body.trimStart().startsWith("<")
        val flat = p.body
            .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("<[^>]*>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val title =
            Regex("(?is)<title[^>]*>(.*?)</title>")
                .find(p.body)
                ?.groupValues
                ?.get(1)
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
        val head = flat.take(120)
        val type = p.type.substringBefore(';').ifBlank { "无类型" }
        return if (html) {
            buildString {
                append("服务器返回的是网页，不是接口（HTTP ${p.status}，$type")
                if (!title.isNullOrBlank()) append("，标题「$title」")
                append("）。\n")
                append("地址只需填到端口（如 http://192.168.1.10:5666），不要带 /music 或 #/ 之类的网页路径；")
                append("并确认这台 NAS 上「飞牛音乐」已安装并启动。")
                if (head.isNotBlank()) append("\n返回片段：$head")
            }
        } else {
            buildString {
                append("服务器响应不是 JSON（HTTP ${p.status}，$type）。")
                if (head.isNotBlank()) append("\n返回片段：$head")
            }
        }
    }

    /** 自检用：把一个完整 URL 字符串解析成 HttpUrl（地址写错时返回 null）。 */
    fun absolute(url: String): HttpUrl? = url.toHttpUrlOrNull()

    /** 拼一个带查询参数的完整 URL。 */
    fun url(
        cfg: FeiniuStore.Config,
        path: String,
        query: Map<String, String?> = emptyMap(),
    ): HttpUrl {
        val base = cfg.base.toHttpUrlOrNull()
            ?: throw IllegalStateException("服务器地址无效：${cfg.server}")
        val b = (base.toString().trimEnd('/') + path).toHttpUrlOrNull()
            ?: throw IllegalStateException("接口地址无效：$path")
        val builder = b.newBuilder()
        for ((k, v) in query) {
            if (v != null) builder.addQueryParameter(k, v)
        }
        return builder.build()
    }

    /**
     * 发一次请求并拆包。
     * @return `data` 字段（接口成功时恒为对象；缺失时返回空对象）
     */
    fun call(
        cfg: FeiniuStore.Config,
        method: String,
        url: HttpUrl,
        body: String? = null,
    ): JSONObject = callProbe(cfg, method, url, body).first

    /**
     * 同 [call]，但把原始响应一起返回。
     *
     * 登录要用它：有的 fnOS 版本不在 JSON 里给 `userToken`，而是靠
     * `Set-Cookie: music-token=…` 下发会话 —— 只读 JSON 会误判成"没拿到令牌"。
     */
    fun callProbe(
        cfg: FeiniuStore.Config,
        method: String,
        url: HttpUrl,
        body: String? = null,
    ): Pair<JSONObject, Probe> {
        val signed = requiresSign(cfg)
        return try {
            callOnce(cfg, method, url, body, signed)
        } catch (e: FeiniuException) {
            // 服务器只认带 authx 的请求（少见，但不是没有）：补一次并记住这台主机
            if (!signed && e.auth && !e.notJson) {
                Timber.tag("Feiniu").i("${cfg.host} 要求 authx，后续请求自动带上")
                markSignRequired(cfg)
                callOnce(cfg, method, url, body, withSign = true)
            } else {
                throw e
            }
        }
    }

    private fun callOnce(
        cfg: FeiniuStore.Config,
        method: String,
        url: HttpUrl,
        body: String?,
        withSign: Boolean,
    ): Pair<JSONObject, Probe> {
        try {
            val p = raw(cfg, method, url, body, withSign)
            if (p.body.isBlank()) {
                throw FeiniuException(
                    if (p.status in 200..299) {
                        "服务器返回了空响应（HTTP ${p.status}）—— 地址可能指向了首页"
                    } else {
                        "HTTP ${p.status}"
                    },
                    p.status,
                    status = p.status,
                )
            }
            val json =
                parse(p.body)
                    ?: throw FeiniuException(explain(p), p.status, notJson = true, status = p.status)
            val code = json.optInt("code", -1)
            if (code != 0) {
                val raw = json.optString("msg").ifBlank { "接口返回 code=$code" }
                // 鉴权被拒时把 code / HTTP 状态一并带上：这句话本身没有任何线索，
                // 但 code=401 和 code=120001（账号密码错）是完全不同的两件事。
                val auth = isAuthFailure(code, raw, p.status)
                val msg =
                    if (auth) {
                        "$raw（code=$code${if (p.status != 0 && p.status != 200) "，HTTP ${p.status}" else ""}）"
                    } else {
                        raw
                    }
                throw FeiniuException(msg, code, status = p.status)
            }
            return (json.optJSONObject("data") ?: JSONObject()) to p
        } catch (e: FeiniuException) {
            throw e
        } catch (e: Throwable) {
            throw IllegalStateException(friendly(e, "$url"), e)
        }
    }

    /** 下载一个完整的小文件（封面 / 歌词），失败返回 null。 */
    fun bytes(
        cfg: FeiniuStore.Config,
        url: HttpUrl,
        maxBytes: Int = MAX_BODY,
    ): ByteArray? =
        try {
            val builder =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity")
            val cookie = cookieFor(cfg)
            if (cookie.isNotBlank()) builder.header("Cookie", cookie)
            cfg.accessHeaders.forEach { (k, v) -> builder.header(k, v) }
            if (requiresSign(cfg)) builder.header("authx", FeiniuSign.authx("GET", url))
            val req = builder.get().build()
            client(cfg).newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return null
                val stream = resp.body?.byteStream() ?: return null
                val out = java.io.ByteArrayOutputStream(64 * 1024)
                val buf = ByteArray(32 * 1024)
                var left = maxBytes
                while (left > 0) {
                    val n = stream.read(buf, 0, minOf(buf.size, left))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (_: Throwable) {
            null
        }

    private fun build(
        cfg: FeiniuStore.Config,
        followRedirects: Boolean,
        timeoutSec: Long,
    ): OkHttpClient {
        val b =
            OkHttpClient
                .Builder()
                .connectTimeout(TIMEOUT_CONNECT, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_READ, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_READ, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                // 音频流与接口都是普通 GET/POST，跟随重定向是安全的；
                // 反向代理（Nginx / 域名跳转）后不给跟就会直接 3xx 失败。
                .followRedirects(followRedirects)
                .followSslRedirects(followRedirects)
        // FN ID 探测要同时探好几条链路，单条必须能被硬性掐断，否则一条不通的
        // 公网 IP 会把整轮探测拖到十几秒。
        if (timeoutSec > 0) b.callTimeout(timeoutSec, TimeUnit.SECONDS)
        if (cfg.allowBadTls) {
            val tm =
                object : X509TrustManager {
                    override fun checkClientTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) = Unit

                    override fun checkServerTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) = Unit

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

    /**
     * 把异常翻成人话。
     *
     * @param target 这次请求的完整 URL。带上它很重要：「连不上服务器」这句话
     *   看不出是连哪个地址、哪个端口，等于没说 —— 用户只会一头雾水。
     */
    fun friendly(
        e: Throwable,
        target: String? = null,
    ): String {
        val where =
            target
                ?.toHttpUrlOrNull()
                ?.let { "${it.scheme}://${it.host}${if (it.port == 80 || it.port == 443) "" else ":${it.port}"}" }
        return when (e) {
            is java.net.SocketTimeoutException ->
                "连接${where?.let { " $it" } ?: ""}超时 —— 检查端口、防火墙，以及设备能不能访问这台 NAS"
            is java.net.UnknownHostException ->
                "找不到主机「${e.message ?: ""}」—— 检查域名有没有拼错、DNS 是否可达"
            is java.net.ConnectException ->
                "连不上${where?.let { " $it" } ?: ""} —— 端口没开，或飞牛音乐服务没启动"
            is javax.net.ssl.SSLException ->
                "TLS 握手失败：${e.message ?: ""}\n若是自签名证书，打开下面的「忽略证书校验」"
            is java.io.IOException ->
                if (e.message?.contains("Cleartext", ignoreCase = true) == true) {
                    "系统拦截了明文 HTTP 请求 —— 改用 https 地址（端口一般是 5667 / 8001）"
                } else {
                    "网络错误：${e.message ?: e::class.simpleName}"
                }
            else -> e.message ?: e::class.simpleName ?: "未知错误"
        }
    }
}
