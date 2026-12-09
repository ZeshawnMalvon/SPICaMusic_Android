package me.spica27.spicamusic.storage.impl.feiniu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * FN ID 快速连接。
 *
 * 用户不用记 IP 和端口，只填飞牛 App 里那一串 FN ID（形如 `abc123`），
 * 这里负责把它变成「一个现在就能连上的地址」：
 *
 * 1. 问云端要连接参数：`POST https://5ddd.com/api/v1/fn/con {fnId}`，
 *    拿到内网 IP、公网 IPv4/IPv6、各端口，以及中继域名；
 * 2. 把这些组合成若干候选地址，**并行**逐个探一遍，内网优先、中继最后兜底；
 * 3. 走中继的那条要给每个请求带 `Cookie: mode=relay`，所以选中结果里
 *    一并把 `relay` 标记写回配置。
 *
 * 探测的判据是「**拿到 HTTP 响应就算通**」，只有确实连不上（拒绝连接、超时、
 * 证书被拒）才算失败。早先要求"必须回 JSON"是错的：换一个 fnOS 版本、换一台
 * 中继，`sys/config` 完全可能回 401 或者干脆回一段 HTML，这时候地址本身是好
 * 的，把链路判死只会让人对着"都连不上"发呆。
 */
object FeiniuFnid {

    private const val CLOUD = "https://5ddd.com"
    private const val CON_PATH = "/api/v1/fn/con"
    private const val RELAY_DOMAIN = ".5ddd.com"

    /** 单条链路探测上限。一条不通的公网 IP 不能拖住整轮。 */
    private const val PROBE_TIMEOUT_SEC = 4L

    /** 整轮探测上限，兜底用。 */
    private const val TOTAL_TIMEOUT_MS = 12_000L

    /** 探测时先敲这个接口：它能回 JSON 就说明「这就是飞牛音乐的接口」。 */
    private const val PROBE_PATH = "/music/api/v1/sys/config"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** 链路评级：0 = 接口通了；1 = 有 HTTP 响应但不是接口；2 = 连不上。 */
    private const val RANK_API = 0
    private const val RANK_HTTP = 1
    private const val RANK_DEAD = 2

    data class Params(
        val internalIPv4: List<String>,
        val publicIPv4: List<String>,
        val publicIPv6: List<String>,
        val httpPort: Int,
        val httpsPort: Int,
        val relay: List<String>,
    )

    /**
     * 一条候选链路。
     * @param relay 是否走 FN Connect 中继（决定要不要 `mode=relay`）
     */
    data class Candidate(
        val address: String,
        val relay: Boolean,
        val label: String,
    )

    /** 单条链路的探测结论。 */
    data class Link(
        val candidate: Candidate,
        val rank: Int,
        val note: String,
        val ms: Long,
        val status: Int = 0,
    ) {
        val usable: Boolean get() = rank <= RANK_HTTP
    }

    /** 解析结果：首选配置 + 其余「有响应」的链路（登录失败时按序再试）。 */
    data class Route(
        val config: FeiniuStore.Config,
        val alternates: List<FeiniuStore.Config>,
        val links: List<Link>,
    )

    /**
     * 用户输入的是不是 FN ID。
     *
     * 判据只排除**明确不是**的东西：带协议、带端口、带路径、带点（域名/IP）。
     * 剩下的一律先当 FN ID 去云端问一次 —— 因为 FN ID **可能是纯字母**
     * （`malvon` 这种自定义的），用"必须含数字"当门槛会把它们挡在门外，然后
     * 退化成 `http://malvon`（80 端口）四连失败。问不到也没关系：调用方会在
     * 云端失败后原样按地址再试一次，代价只是一次几百毫秒的查询。
     */
    fun looksLike(raw: String): Boolean {
        // 先剪掉可能粘贴进来的 `.5ddd.com` 后缀，再判断——否则「malvon.5ddd.com」
        // 会因为"带点"被判成普通域名，中继那种要带的 mode=relay 就丢了
        val s = normalizeInput(raw).removeSuffix(RELAY_DOMAIN)
        if (s.isEmpty() || s.length > 64) return false
        if (s.contains('/') || s.contains(':') || s.contains('.')) return false
        return s.length >= 2 && s.matches(Regex("[A-Za-z0-9_-]{2,40}"))
    }

    /** 这个地址是不是走 FN Connect 中继（域名后缀就是那句话）。 */
    fun isRelayHost(serverAddress: String): Boolean {
        val host = runCatching { java.net.URL(serverAddress).host }.getOrNull() ?: return false
        return host.endsWith(RELAY_DOMAIN, ignoreCase = true)
    }

    /**
     * 把用户粘贴进来的东西尽量修成 FN ID。
     *
     * 车里打字本来就难，粘贴时更容易带上一堆东西：「FN ID: abc123」、末尾空格、
     * `abc123.5ddd.com`、`…/#/login`。这些都只影响这一处，剪干净就好。
     */
    fun normalizeInput(raw: String): String {
        var s = raw.trim().substringBefore('#').substringBefore('?').trim()
        s = s.replace(Regex("(?i)^(fn\\s*id|fnid|id|账号|标识)\\s*[:：=]\\s*"), "").trim()
        s = s.substringAfterLast(' ').trim()
        return s.trimEnd('/')
    }

    fun normalizeId(raw: String): String = normalizeInput(raw).removeSuffix(RELAY_DOMAIN)

    // ── 云端解析 ────────────────────────────────────────────────────────────

    /** 问云端要连接参数。阻塞调用，务必在 IO 线程。 */
    fun fetchParams(
        cfg: FeiniuStore.Config,
        fnId: String,
    ): Params {
        val id = normalizeId(fnId)
        val body = JSONObject().put("fnId", id).toString()
        val url = "$CLOUD$CON_PATH"
        val req =
            Request
                .Builder()
                .url(url)
                .header("authx", FeiniuSign.cloudAuthx(CON_PATH, body))
                .header("Accept", "application/json")
                .post(body.toRequestBody(JSON_MEDIA))
                .build()
        val p =
            runCatching {
                FeiniuHttp.client(cfg, timeoutSec = 12).newCall(req).execute().use { r ->
                    FeiniuHttp.Probe(r.code, r.body?.string().orEmpty(), r.header("Content-Type").orEmpty())
                }
            }.getOrElse { throw FeiniuException("查询 FN ID 失败：${FeiniuHttp.friendly(it)}", -1) }
        val json =
            FeiniuHttp.parse(p.body)
                ?: throw FeiniuException("查询 FN ID 失败：${FeiniuHttp.explain(p)}", p.status, notJson = true)
        val code = json.optInt("code", -1)
        if (code != 0) {
            val msg = json.optString("msg").ifBlank { "查不到这个 FN ID（code=$code）" }
            throw FeiniuException("FN ID 解析失败：$msg", code)
        }
        val d = json.optJSONObject("data") ?: throw FeiniuException("FN ID 解析失败：服务器没返回连接参数", -1)
        val port = d.optJSONObject("port")
        return Params(
            internalIPv4 = strings(d, "ipv4"),
            publicIPv4 = strings(d, "publicIpv4"),
            publicIPv6 = strings(d, "publicIpv6"),
            httpPort = port?.optInt("httpPort", 0)?.takeIf { it > 0 } ?: 5666,
            httpsPort = port?.optInt("httpsPort", 0)?.takeIf { it > 0 } ?: 5667,
            relay = strings(d, "fn"),
        )
    }

    fun describe(p: Params): String =
        buildString {
            append("内网 ").append(p.internalIPv4.joinToString("、").ifBlank { "—" })
            append("｜公网 ").append(p.publicIPv4.joinToString("、").ifBlank { "—" })
            append("｜IPv6 ").append(p.publicIPv6.joinToString("、").ifBlank { "—" })
            append("｜端口 ").append(p.httpPort).append("/").append(p.httpsPort)
            append("｜中继 ").append(p.relay.joinToString("、").ifBlank { "—" })
        }

    private fun strings(
        o: JSONObject,
        key: String,
    ): List<String> {
        val arr: JSONArray = o.optJSONArray(key) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() && it != "null" }?.let(::add)
            }
        }
    }

    /**
     * 候选链路，按「优先级从高到低」排列。
     *
     * 内网直连延迟最低；公网 IPv6 / IPv4 次之；中继链路最长但只要有网就通，
     * 所以放最后。每条都试 http 与 https：内网多半是 http:5666，开了强制
     * HTTPS 的则是 https:5667 —— 猜错一次只是多花几百毫秒。
     */
    fun candidates(
        fnId: String,
        p: Params,
    ): List<Candidate> =
        buildList {
            fun add(
                address: String,
                relay: Boolean,
                label: String,
            ) = add(Candidate(address.trimEnd('/'), relay, label))

            for (ip in p.internalIPv4) {
                add("http://$ip:${p.httpPort}", false, "内网 $ip")
                add("https://$ip:${p.httpsPort}", false, "内网 $ip（HTTPS）")
            }
            for (raw in p.publicIPv6) {
                val ip = raw.removePrefix("[").removeSuffix("]")
                add("https://[$ip]:${p.httpsPort}", false, "公网 IPv6")
                add("http://[$ip]:${p.httpPort}", false, "公网 IPv6（HTTP）")
            }
            for (ip in p.publicIPv4) {
                add("http://$ip:${p.httpPort}", false, "公网 $ip")
                add("https://$ip:${p.httpsPort}", false, "公网 $ip（HTTPS）")
            }
            val id = normalizeId(fnId)
            val relays = (p.relay + "$id$RELAY_DOMAIN").distinct()
            for (raw in relays) {
                val domain = raw
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .replace(Regex(":\\d+$"), "")
                    .trimEnd('/')
                if (domain.isBlank()) continue
                add("https://$domain", true, "中继 $domain")
            }
        }

    // ── 单条探测 ────────────────────────────────────────────────────────────

    private class Fetch(val probe: FeiniuHttp.Probe?, val error: String?)

    private fun fetch(
        cfg: FeiniuStore.Config,
        url: HttpUrl,
        relay: Boolean,
        withSign: Boolean,
    ): Fetch =
        try {
            val builder =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "identity")
            if (withSign) builder.header("authx", FeiniuSign.authx("GET", url))
            if (relay) builder.header("Cookie", "mode=relay")
            // 设了访问码的 NAS 连探活都要它，不带的话每条链路都是 401
            cfg.accessHeaders.forEach { (k, v) -> builder.header(k, v) }
            FeiniuHttp.client(cfg, timeoutSec = PROBE_TIMEOUT_SEC).newCall(builder.build()).execute()
                .use { r ->
                    Fetch(
                        FeiniuHttp.Probe(
                            r.code,
                            r.body?.string().orEmpty(),
                            r.header("Content-Type").orEmpty(),
                            r.headers("Set-Cookie"),
                        ),
                        null,
                    )
                }
        } catch (e: Throwable) {
            Fetch(null, reasonOf(e))
        }

    /**
     * 探一条链路。
     *
     * 先按「服务器要不要签名」的已知结论发一次（默认不要，和官方客户端一致）；
     * 回的不是 JSON 时再补一次带签名的 —— 有的 fnOS 版本就是只认签名。两次都
     * 不是 JSON 也算通了（[RANK_HTTP]），因为地址与端口确实有服务在应答。
     */
    fun probe(
        cfg: FeiniuStore.Config,
        c: Candidate,
    ): Link {
        val t0 = System.currentTimeMillis()
        val urlText = "${c.address}$PROBE_PATH"
        val url =
            FeiniuHttp.absolute(urlText)
                ?: return Link(c, RANK_DEAD, "地址无效", 0)
        val signed = FeiniuHttp.requiresSign(cfg)
        var f = fetch(cfg, url, c.relay, signed)
        val firstErr = f.error
        if (f.probe == null) {
            return Link(c, RANK_DEAD, firstErr ?: "连不上", System.currentTimeMillis() - t0)
        }
        var json = FeiniuHttp.parse(f.probe!!.body)
        if (json == null && !signed) {
            val retry = fetch(cfg, url, c.relay, true)
            val rp = retry.probe
            if (rp != null) {
                val rj = FeiniuHttp.parse(rp.body)
                if (rj != null) {
                    // 签名确实是必须的：记住，后续同步的几百个请求就不用各试两次了
                    FeiniuHttp.markSignRequired(cfg)
                    Timber.tag("Feiniu").i("${c.label} 需要 authx 签名")
                    json = rj
                    f = retry
                }
            }
        }
        val p = f.probe!!
        val ms = System.currentTimeMillis() - t0
        return when {
            json != null -> Link(c, RANK_API, "code=${json.optInt("code", -1)}", ms, p.status)
            p.type.contains("html", true) || p.body.trimStart().startsWith("<") ->
                Link(c, RANK_HTTP, "有响应，但是网页（HTTP ${p.status}）", ms, p.status)
            p.body.isBlank() -> Link(c, RANK_HTTP, "有响应，但正文为空（HTTP ${p.status}）", ms, p.status)
            else -> Link(c, RANK_HTTP, "有响应，但不是 JSON（HTTP ${p.status}）", ms, p.status)
        }
    }

    /** 一句话说明为什么连不上，别把 Java 异常名丢给用户。 */
    private fun reasonOf(e: Throwable): String =
        when (e) {
            is java.net.ConnectException -> "端口没开"
            is java.net.SocketTimeoutException -> "超时（可能被防火墙丢包）"
            is java.net.UnknownHostException -> "域名解析失败"
            is javax.net.ssl.SSLException -> "证书被拒"
            is java.io.IOException -> "网络错误"
            else -> e::class.java.simpleName
        }

    // ── 解析 + 探测 ────────────────────────────────────────────────────────

    /**
     * 解析 + 探测，返回一条可直接登录的配置（以及备选链路）。
     *
     * @param draft 用户当前的配置（只用到 TLS 策略），返回的副本里
     *   `server` 是探测胜出的地址、`relay` 表明是否走中继
     */
    suspend fun connect(
        draft: FeiniuStore.Config,
        fnId: String,
        onStep: (String) -> Unit = {},
    ): Route =
        coroutineScope {
            onStep("正在解析 FN ID…")
            val params = withContext(Dispatchers.IO) { fetchParams(draft, fnId) }
            val list = candidates(fnId, params)
            if (list.isEmpty()) throw FeiniuException("这个 FN ID 没有可用的连接地址", -1)
            Timber.tag("Feiniu").i("FN ID $fnId 候选：${list.joinToString { it.label }}")

            onStep("正在探测 ${list.size} 条链路…")
            val links = probeAll(draft, list)

            // 首选：接口通了的第一条；退一步：有 HTTP 响应的第一条。
            // 二者都没有才算"全部连不上"——这样就不会因为接口换了路径而误判。
            val best = links.firstOrNull { it.rank == RANK_API } ?: links.firstOrNull { it.usable }
            if (best == null) {
                val detail =
                    links.take(6).joinToString("\n") { l ->
                        "· ${l.candidate.label}（${l.candidate.address}）—— ${l.note}"
                    }
                throw FeiniuException(
                    "FN ID 解析成功，但 ${links.size} 条链路都连不上：\n$detail\n" +
                        "检查 NAS 是否开机、FN Connect 是否开启；如果 NAS 就在身边，也可以直接填它的地址",
                    -1,
                )
            }
            Timber.tag("Feiniu").i("FN ID $fnId 选用 ${best.candidate.label}（${best.candidate.address}）")
            onStep("已连接 ${best.candidate.label}")
            val winner = draft.copy(
                server = best.candidate.address,
                relay = best.candidate.relay,
                fnId = normalizeId(fnId),
            )
            Route(
                config = winner,
                alternates =
                    links
                        .filter { it.usable && it.candidate !== best.candidate }
                        .map { draft.copy(server = it.candidate.address, relay = it.candidate.relay, fnId = normalizeId(fnId)) },
                links = links,
            )
        }

    /** 并行探测，结果顺序与传入顺序一致（也就是优先级顺序）。 */
    suspend fun probeAll(
        cfg: FeiniuStore.Config,
        list: List<Candidate>,
    ): List<Link> =
        coroutineScope {
            val jobs = list.map { c -> async(Dispatchers.IO) { probe(cfg, c) } }
            val done = withTimeoutOrNull(TOTAL_TIMEOUT_MS) { jobs.awaitAll() }.orEmpty()
            jobs.forEach { if (it.isActive) it.cancel() }
            list.map { c ->
                done.firstOrNull { it.candidate === c }
                    ?: Link(c, RANK_DEAD, "没等到结果（超时）", TOTAL_TIMEOUT_MS)
            }
        }

    // ── 自检报告 ────────────────────────────────────────────────────────────

    /**
     * 一次性把「输入 → 云端 → 每条链路 → 登录」全跑一遍，做成一段可复制的文字。
     *
     * 车里排障没法接 adb，只能靠这段文字把现场带走 —— 所以它必须自带答案：
     * 云端给了哪些地址、哪条通了、服务器到底回的是网页还是错误码。
     */
    suspend fun report(
        draft: FeiniuStore.Config,
        onStep: (String) -> Unit = {},
    ): String =
        coroutineScope {
            val input = draft.server.trim()
            if (input.isEmpty()) return@coroutineScope "还没填服务器地址或 FN ID"
            val sb = StringBuilder()
            val isId = looksLike(input)
            sb.append("① 输入：$input").append(if (isId) "（当成 FN ID）" else "（当成服务器地址）")

            var base = draft
            // FN ID 这条路走通了就不必再按地址试；没走通就继续当主机名扫端口 ——
            // 一个只由字母组成的输入既可能是 FN ID，也可能是局域网主机名。
            var resolved = false
            if (isId) {
                onStep("正在解析 FN ID…")
                val params =
                    try {
                        withContext(Dispatchers.IO) { fetchParams(draft, input) }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        sb.append("\n② 云端解析失败：${e.message}")
                        null
                    }
                if (params != null) {
                    sb.append("\n② 云端返回：").append(describe(params))
                    val list = candidates(input, params)
                    onStep("正在探测 ${list.size} 条链路…")
                    val links = probeAll(draft, list)
                    sb.append("\n③ 链路探测：")
                    links.forEach { l ->
                        sb.append("\n  · ").append(l.candidate.label)
                            .append(" ").append(l.candidate.address)
                            .append(" —— ").append(l.note).append("（${l.ms}ms）")
                    }
                    links.firstOrNull { it.usable }?.let { l ->
                        base = draft.copy(server = l.candidate.address, relay = l.candidate.relay)
                        resolved = true
                    }
                }
            }
            if (!resolved) {
                // 普通地址：没写端口就把四个常见端口全试一遍，报告里直接给结论
                val host = runCatching { java.net.URL(base.serverAddress).host }.getOrNull()
                if (host != null) {
                    // 先把名字解析出来看一眼：解析到错误的地址（运营商劫持、路由器
                    // 通配 DNS）和多端口都不通，是两种完全不同的毛病
                    val addrs =
                        withContext(Dispatchers.IO) {
                            runCatching { java.net.InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }.getOrNull()
                        }
                    sb.append("\nDNS ").append(host).append(" → ")
                        .append(addrs?.joinToString("、") ?: "解析失败")
                }
                if (host != null && !hasPort(base.serverAddress)) {
                    onStep("正在试常见端口…")
                    val probes =
                        listOf(
                            "http://$host:5666" to "5666（飞牛音乐 HTTP）",
                            "https://$host:5667" to "5667（飞牛音乐 HTTPS）",
                            "http://$host:8000" to "8000（fnOS 桌面 HTTP）",
                            "https://$host:8001" to "8001（fnOS 桌面 HTTPS）",
                        ).map { (a, l) -> Candidate(a, false, l) }
                    val links = probeAll(draft, probes)
                    sb.append("\n端口（按主机名 $host 试）：")
                    links.forEach { sb.append("\n  · ").append(it.candidate.label).append(" —— ").append(it.note) }
                    links.firstOrNull { it.rank == RANK_API }?.let { l ->
                        base = draft.copy(server = l.candidate.address)
                        sb.append("\n  → 用 ").append(l.candidate.address)
                    }
                }
            }

            // 倒数第二步：访问码。开了的话，连登录都会回 unauthorized，必须先看这个
            onStep("正在检查访问码…")
            val access = withContext(Dispatchers.IO) { FeiniuAccess.probe(base) }
            sb.append("\n④ 访问码：").append(
                when (access) {
                    FeiniuAccess.State.OK ->
                        if (base.accessCode.isBlank()) "不需要" else "已通过（填对了）"
                    FeiniuAccess.State.REQUIRED ->
                        if (base.accessCode.isBlank()) "需要，但没填 —— 这就是 unauthorized 的来源" else "填了但不对"
                    FeiniuAccess.State.UNKNOWN -> "无法判断（端点没回应）"
                },
            )

            // 最后一步：用当前账号密码真登一次，把服务器的原话抄回来
            if (base.user.isNotBlank() && base.pass.isNotBlank()) {
                onStep("正在试登录…")
                sb.append("\n⑤ 登录 ").append(base.serverAddress).append(if (base.relay) "（中继）" else "")
                    .append(if (base.accessCode.isNotBlank()) "（带访问码）" else "（未填访问码）").append("：")
                val line =
                    try {
                        val r = withContext(Dispatchers.IO) {
                            FeiniuClient.probeLogin(base, base.user, base.pass, draft.deviceId.ifBlank { FeiniuSign.newDeviceId() })
                        }
                        "成功，拿到令牌（${r.take(6)}…）"
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        e.message ?: e.toString()
                    }
                sb.append("\n  ").append(line)
            } else {
                sb.append("\n⑤ 登录：还没填账号或密码，跳过")
            }
            sb.toString()
        }

    /**
     * 填的是地址、又连不上时的端口自检。
     *
     * 这是最省事的排障路径：同一台机器上飞牛的 Web 服务既可能在 5666（飞牛音乐
     * 自己的端口），也可能在 8000（fnOS 桌面默认端口）。用户记不清，我们就把
     * 四个常见端口全试一遍，直接告诉他哪个通、通的那个是不是接口。
     */
    suspend fun diagnose(
        draft: FeiniuStore.Config,
        onStep: (String) -> Unit = {},
    ): String =
        coroutineScope {
            val host =
                runCatching { java.net.URL(draft.serverAddress).host }.getOrNull()
                    ?: return@coroutineScope ""
            if (host.isBlank()) return@coroutineScope ""
            onStep("正在自检端口…")
            val probes =
                listOf(
                    "http://$host:5666" to "5666（飞牛音乐 HTTP）",
                    "https://$host:5667" to "5667（飞牛音乐 HTTPS）",
                    "http://$host:8000" to "8000（fnOS 桌面 HTTP）",
                    "https://$host:8001" to "8001（fnOS 桌面 HTTPS）",
                ).map { (address, label) -> Candidate(address, false, label) }
            val links = probeAll(draft, probes)
            val ok = links.filter { it.rank == RANK_API }
            buildString {
                append("端口自检（$host）：")
                links.forEach { l ->
                    append("\n· ").append(l.candidate.address).append(" —— ")
                    append(if (l.rank == RANK_API) "可用 ✅" else l.note)
                }
                when {
                    ok.isNotEmpty() ->
                        append("\n建议把服务器地址改成 ${ok.first().candidate.address}")
                    links.all { it.rank == RANK_DEAD } ->
                        append("\n四个端口都不通：这台机器上没找到飞牛音乐，或不在同一网段")
                }
            }
        }

    /**
     * 地址里有没有写端口。
     *
     * 没有端口时 `http://host` 会打到 80 —— 飞牛从来不监听 80（HTTP 是 8000，
     * 音乐是 5666），于是表现成「连不上服务器」。这时宁可直接试一轮常见端口，
     * 也不要让用户在"端口没开"这句话里猜。
     */
    fun hasPort(serverAddress: String): Boolean {
        val authority = serverAddress.substringAfter("://").substringBefore('/')
        if (authority.startsWith("[")) return authority.substringAfter("]").contains(':')
        return authority.contains(':')
    }

    /**
     * 没写端口时自动挑一个：并行试 5666 / 5667 / 8000 / 8001，优先接口能回 JSON 的。
     *
     * 只在 `hasPort` 为 false 时调用。全都不通就返回 null —— 交给调用方照原地址
     * 继续（域名可能真有 80 反代），失败时再走端口自检把话说清楚。
     */
    suspend fun pickPort(
        draft: FeiniuStore.Config,
        onStep: (String) -> Unit = {},
    ): FeiniuStore.Config? =
        coroutineScope {
            val host =
                runCatching { java.net.URL(draft.serverAddress).host }.getOrNull()
                    ?: return@coroutineScope null
            if (host.isBlank()) return@coroutineScope null
            onStep("地址没写端口，正在试 5666 / 8000…")
            val probes =
                listOf(
                    "http://$host:5666" to "5666",
                    "https://$host:5667" to "5667",
                    "http://$host:8000" to "8000",
                    "https://$host:8001" to "8001",
                ).map { (address, label) -> Candidate(address, false, label) }
            val links = probeAll(draft, probes)
            val hit = links.firstOrNull { it.rank == RANK_API } ?: links.firstOrNull { it.usable }
            val picked = hit?.candidate?.address
            if (picked != null) Timber.tag("Feiniu").i("地址没写端口，自动选用 $picked")
            picked?.let { draft.copy(server = it) }
        }
}
