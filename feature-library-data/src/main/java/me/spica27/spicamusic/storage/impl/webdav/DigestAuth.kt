package me.spica27.spicamusic.storage.impl.webdav

import okhttp3.Authenticator
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import timber.log.Timber
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * HTTP Digest 认证（RFC 7616 / RFC 2617），给 WebDAV 用。
 *
 * 走 OkHttp 的 [Authenticator] 而不是在每个请求里手拼 Authorization：
 * Digest 的 response 和「方法 + 请求 URI + nonce 计数」绑死，只有拿到
 * `Request` 本身才算得对；而 PROPFIND / 封面 GET / Range / HEAD / 播放流
 * 五条路径的 method 都不一样，逐个手拼必漏。挂在 OkHttpClient 上一次覆盖全部。
 *
 * 支持 MD5 / MD5-sess / SHA-256 / SHA-256-sess 与 qop=auth。
 * **不支持 auth-int**：它要把请求体一起算进 HA2，而 PROPFIND 是带 body 的，
 * 且主流 WebDAV 服务器（Apache mod_auth_digest、群晖、Nextcloud 前置）都会
 * 同时给出 auth；只给 auth-int 的极端情况退回 RFC 2069 老式公式，不行就 401 报错。
 *
 * 401 之后把 challenge 按 host:port 缓存下来，后续请求由 [preemptive] 主动带上
 * Digest 头，省掉每次一去一回的挑战往返——递归扫几百个目录时这一下很关键。
 */
internal object DigestAuth {

    private class Challenge(
        val realm: String,
        val nonce: String,
        val opaque: String?,
        val algorithm: String,
        val qop: Set<String>,
        val stale: Boolean
    )

    private class Session(val challenge: Challenge) {
        /** nonce 计数，qop=auth 必须每次递增且格式化成 8 位十六进制 */
        val nc = AtomicInteger(0)
    }

    /** key = host:port。同一主机多 realm 极少见，真碰上 401 时会刷新成新的那个。 */
    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()

    /**
     * 主动预判：已有 challenge 就直接算出 Digest 头；没有（首次连接 / 密码改过 /
     * nonce 过期被清掉）返回 null，由调用方退回 Basic，让 401 去触发新一轮挑战。
     */
    fun preemptive(cfg: WebDavStore.Config, method: String, rawUrl: String): String? {
        val url = rawUrl.toHttpUrlOrNull() ?: return null
        if (!owned(cfg, url)) return null
        val session = sessions[key(url)] ?: return null
        return header(cfg, method, url, session)
    }

    /** 清掉某台主机缓存的 challenge（密码改了 / 服务器重启换 nonce 时用）。 */
    fun forget(hostPort: String) {
        sessions.remove(hostPort)
    }

    /** 401 挑战处理器。返回 null = 交给调用方按普通 401 报错，绝不无限重试。 */
    fun authenticator(cfg: WebDavStore.Config): Authenticator = Authenticator { _, response ->
        val req = response.request
        if (!owned(cfg, req.url)) return@Authenticator null
        if (attempts(response) > 3) return@Authenticator null

        val ch = parseChallenge(response.headers("WWW-Authenticate")) ?: return@Authenticator null
        val k = key(req.url)
        val prev = req.header("Authorization")

        // 已经带 Digest 还 401：密码错、nonce 过期、或同主机重定向后 uri 变了
        // 都会这样，光看 nonce / stale 区分不了（不少服务器压根不标 stale）。
        // 一律允许重试，只靠 priorResponse 链长度封顶——OkHttp 会反复回调
        // Authenticator，不设上限就是死循环；密码错也不过多两次往返。
        if (prev?.startsWith("Digest", ignoreCase = true) == true && attempts(response) >= 3) {
            sessions.remove(k)
            Timber.tag("WebDav").e("WebDAV 认证失败 · 401（Digest 重试仍未通过，多半是用户名或密码不对）")
            return@Authenticator null
        }

        // 同一 nonce 必须复用同一个 session：并发请求各自把 nc 重置成 1，
        // 服务器会按重放拒掉。putIfAbsent 是 Java 5 API，比 compute 更保险（minSdk 24）。
        val fresh = Session(ch)
        val old = sessions.putIfAbsent(k, fresh)
        val session = if (old != null && old.challenge.nonce == ch.nonce) old
        else {
            sessions[k] = fresh
            Timber.tag("WebDav").i("WebDAV Digest 挑战 · algorithm=%s qop=%s host=%s", ch.algorithm, ch.qop, k)
            fresh
        }
        val h = header(cfg, req.method, req.url, session) ?: return@Authenticator null
        req.newBuilder().header("Authorization", h).build()
    }

    /** 这台服务器是否已经协商出 Digest challenge（自检用，不参与认证计算）。 */
    fun hasSession(cfg: WebDavStore.Config): Boolean {
        val h = cfg.host ?: return false
        return sessions.keys.any { it.startsWith("$h:", ignoreCase = true) }
    }

    fun clear() {
        sessions.clear()
    }

    /** 算一条完整的 Authorization: Digest ...。 */
    private fun header(
        cfg: WebDavStore.Config,
        method: String,
        url: HttpUrl,
        session: Session
    ): String? {
        val ch = session.challenge
        val algo = normalizeAlgorithm(ch.algorithm)
        val digest = hashName(algo)
        val cnonce = newCnonce()
        val nc = "%08X".format(session.nc.incrementAndGet())
        val uri = digestUri(url)

        val ha1Raw = hash(digest, "${cfg.user}:${ch.realm}:${cfg.pass}")
            ?: return null
        val ha1 = if (algo.endsWith("-sess", ignoreCase = true)) {
            hash(digest, "$ha1Raw:${ch.nonce}:$cnonce") ?: return null
        } else ha1Raw
        val ha2 = hash(digest, "$method:$uri") ?: return null

        val qop = if ("auth" in ch.qop) "auth" else null
        val response = if (qop != null) {
            hash(digest, "$ha1:${ch.nonce}:$nc:$cnonce:$qop:$ha2")
        } else {
            // RFC 2069 老式：没有 qop，也就没有 nc / cnonce
            hash(digest, "$ha1:${ch.nonce}:$ha2")
        } ?: return null

        return buildString {
            append("Digest username=\"").append(escape(cfg.user)).append('"')
            append(", realm=\"").append(escape(ch.realm)).append('"')
            append(", nonce=\"").append(escape(ch.nonce)).append('"')
            append(", uri=\"").append(escape(uri)).append('"')
            append(", response=\"").append(response).append('"')
            append(", algorithm=").append(algo)
            if (qop != null) {
                append(", qop=").append(qop)
                append(", nc=").append(nc)
                append(", cnonce=\"").append(cnonce).append('"')
            }
            ch.opaque?.let { append(", opaque=\"").append(escape(it)).append('"') }
        }
    }

    /** 从若干条 WWW-Authenticate 里挑出 Digest 那份。Basic / Bearer 混排也不怕。 */
    private fun parseChallenge(headers: List<String>): Challenge? {
        val scheme = Regex("(?i)(?:^|,)\\s*Digest\\s+")
        val nextScheme = Regex("(?i),\\s*(?:Basic|Bearer|Negotiate|NTLM|Digest)\\s+")
        for (h in headers) {
            val m = scheme.find(h) ?: continue
            var tail = h.substring(m.range.last + 1)
            // 一行里塞了多个 challenge 时，别把下一个 scheme 的参数读进来
            nextScheme.find(tail)?.let { tail = tail.substring(0, it.range.first) }
            val p = parseParams(tail)
            val realm = p["realm"] ?: continue
            val nonce = p["nonce"] ?: continue
            return Challenge(
                realm = realm,
                nonce = nonce,
                opaque = p["opaque"],
                algorithm = p["algorithm"] ?: "MD5",
                // qop="auth,auth-int" 里的逗号在引号内，parseParams 已整段取回
                qop = p["qop"]?.split(',')?.map { it.trim().lowercase(Locale.US) }?.toSet()
                    ?: emptySet(),
                stale = p["stale"].equals("true", ignoreCase = true)
            )
        }
        return null
    }

    /**
     * 抽 `key=value` 对。用正则而不是按逗号切：qop="auth,auth-int" 的引号内
     * 也有逗号，按逗号切会把 auth-int 当成下一个参数，解析直接散架。
     */
    private fun parseParams(s: String): Map<String, String> {
        val out = HashMap<String, String>()
        val re = Regex("([A-Za-z][A-Za-z0-9_-]*)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]+))")
        for (m in re.findAll(s)) {
            val v = m.groupValues[2].takeIf { m.groupValues[2].isNotEmpty() }
                ?: m.groupValues[3]
            out[m.groupValues[1].lowercase(Locale.US)] = v
        }
        return out
    }

    private fun normalizeAlgorithm(s: String): String = when (s.trim().lowercase(Locale.US)) {
        "md5-sess" -> "MD5-sess"
        "sha-256" -> "SHA-256"
        "sha-256-sess" -> "SHA-256-sess"
        else -> "MD5"
    }

    private fun hashName(algo: String): String =
        if (algo.startsWith("SHA-256", ignoreCase = true)) "SHA-256" else "MD5"

    private fun hash(algo: String, s: String): String? = runCatching {
        val md = MessageDigest.getInstance(algo)
        // Byte 直接喂给 %x 有符号扩展风险（负字节可能打成 ffffffff），
        // 整串 hex 一错 Digest 必然 401，所以先显式掩到 0..255。
        md.digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }.getOrNull()

    private fun newCnonce(): String {
        val b = ByteArray(8)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Digest 的 uri 是「编码后的路径 + ?query」，不是完整 URL，也不含 fragment。 */
    private fun digestUri(url: HttpUrl): String {
        val q = url.encodedQuery
        return if (q.isNullOrEmpty()) url.encodedPath else "${url.encodedPath}?$q"
    }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun key(url: HttpUrl): String = "${url.host.lowercase(Locale.US)}:${url.port}"

    /** 只给配置里那台主机算 Digest —— 重定向到别处时绝不能把凭据送过去。 */
    private fun owned(cfg: WebDavStore.Config, url: HttpUrl): Boolean {
        val h = cfg.host ?: return false
        return url.host.equals(h, ignoreCase = true)
    }

    /** 数一下这是第几次挑战响应，用来给死循环兜底。 */
    private fun attempts(response: Response): Int {
        var n = 1
        var r = response.priorResponse
        while (r != null) {
            n++
            r = r.priorResponse
        }
        return n
    }
}
