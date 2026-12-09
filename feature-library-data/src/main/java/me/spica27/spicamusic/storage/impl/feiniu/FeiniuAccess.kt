package me.spica27.spicamusic.storage.impl.feiniu

import okhttp3.Request
import timber.log.Timber

/**
 * 飞牛音乐的「访问码」探测。
 *
 * 服务器有一个专门的握手端点 `GET /music/access_code_verify`：
 *  · **204** → 这台 NAS 没开访问码，正常登录即可；
 *  · **401 / 403 / 429** → 开了访问码（且当前请求没带或带错）；
 *  · 其它 → 网络/网关异常，当作"不知道"。
 *
 * 这个端点为什么重要：开了访问码之后，**包括登录在内的每个接口**都回
 * `401 unauthorized, please login again`。这句话和"令牌过期""密码错误"长得
 * 完全不一样，用户无从判断，我们以前也只能把原话丢给他。现在先问一次，
 * 就能直接说"这颗 NAS 要访问码，填在下面那一栏"。
 *
 * 请求头与官方客户端一致：`x-access-code: base64(utf8(code))` + `x-access-source: app`；
 * 走中继时还要 `Cookie: mode=relay`，否则网关会 302 走掉，拿不到校验结果。
 */
object FeiniuAccess {

    private const val PATH = "/access_code_verify"

    /** 探测结论。 */
    enum class State {
        /** 204：不需要访问码（或者带上的访问码是对的）。 */
        OK,

        /** 401/403/429：需要访问码，且当前没带/带错。 */
        REQUIRED,

        /** 连不上、被重定向、返回了别的东西 —— 不下结论，交给后续流程报错。 */
        UNKNOWN,
    }

    /**
     * 用 `cfg` 里当前的访问码问一次服务器。
     *
     * 阻塞调用，务必在 IO 线程。失败一律返回 [State.UNKNOWN]：探测本身不该
     * 阻断登录，它只负责在能判断的时候把话说准。
     */
    fun probe(cfg: FeiniuStore.Config): State {
        val root = cfg.serverAddress.trimEnd('/')
        // 这个端点属于 fnOS 网关而不是 `/music/api/v1` 那套业务接口，所以按
        // **根路径**找；但不同版本的挂载方式不一样（可能整个音乐服务被反代到
        // 子路径），两个都试一遍，谁先给出明确答案听谁的。
        val urls =
            listOf("$root$PATH", "${cfg.base}$PATH")
                .mapNotNull { FeiniuHttp.absolute(it) }
                .distinct()
        var verdict = State.UNKNOWN
        for (url in urls) {
            when (once(cfg, url)) {
                State.OK -> return State.OK
                State.REQUIRED -> verdict = State.REQUIRED
                State.UNKNOWN -> Unit
            }
        }
        return verdict
    }

    private fun once(
        cfg: FeiniuStore.Config,
        url: okhttp3.HttpUrl,
    ): State {
        val builder =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
        // 只带 mode=relay，不带 music-token：这一步是"握手前"的探测，
        // 带着过期令牌反而可能被网关先拦成 401，得出错误结论。
        if (cfg.relay) builder.header("Cookie", "mode=relay")
        cfg.accessHeaders.forEach { (k, v) -> builder.header(k, v) }
        return try {
            FeiniuHttp.client(cfg, followRedirects = false).newCall(builder.build()).execute().use { r ->
                Timber.tag("Feiniu").i("访问码探测 $url → HTTP ${r.code}")
                when {
                    r.code in 200..299 -> State.OK
                    r.code == 401 || r.code == 403 || r.code == 429 -> State.REQUIRED
                    else -> State.UNKNOWN
                }
            }
        } catch (e: Throwable) {
            Timber.tag("Feiniu").w(e, "访问码探测失败")
            State.UNKNOWN
        }
    }
}
