package me.spica27.spicamusic.service.webdav

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import me.spica27.spicamusic.service.feiniu.FeiniuAudioCache
import me.spica27.spicamusic.service.remote.RemoteAudioCacheOwner
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuHttp
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuSign
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuStore
import me.spica27.spicamusic.storage.impl.remote.RemoteSources
import me.spica27.spicamusic.storage.impl.webdav.WebDavHttp
import me.spica27.spicamusic.storage.impl.webdav.WebDavStore

/**
 * 给 ExoPlayer 的数据源套一层"按 URL 补认证头"，并让 HTTP 走 OkHttp。
 *
 * 认证头由 [WebDavHttp.authHeaderFor] 统一生成：Basic 直接给，Digest 则在
 * 已缓存 challenge 后主动带上；首次 Digest 由 OkHttpClient 的 Authenticator
 * 处理 401 挑战。这里不能自己拼 Basic，否则会把 Digest 头覆盖掉。
 *
 * **为什么必须在这一层做认证**：私有 WebDAV 的音频直链要 `Authorization: Basic ...`
 * 才肯给数据，而 media3 的数据源不会自己带凭据。三个看起来能省事的做法都不行：
 *  · 把 user:pass@host 写进 URL —— media3 不解析 userinfo，凭据会被当成 authority
 *    的一部分，请求直接畸形；
 *  · 全局 defaultRequestProperties —— 会把非 WebDAV 主机的请求也带上密码；
 *  · 每次播放前先下载到本地 —— 就失去了"流式播放"的意义。
 *
 * **为什么 http 段换成 OkHttp**：`DefaultHttpDataSource` 内部是 HttpURLConnection，
 * 没有注入 SSLContext 的口子，自签名证书的 NAS 上会出现"测试连接成功、一播放就失败"。
 * 和 PROPFIND 共用一个客户端（[WebDavHttp]），证书策略、认证头、重定向规则只有一处。
 * 本地文件（file:// / content://）仍由 [DefaultDataSource] 自己处理，不经过网络栈。
 *
 * ResolvingDataSource 正好卡在"已经知道要请求哪个 URL、还没建好具体 DataSource"
 * 的时机：只对同一主机的请求补头，其余原样放行。Range 分段、seek 由数据源照常处理。
 */
object WebDavDataSources {
    fun factory(context: Context): DataSource.Factory {
        val app = context.applicationContext

        // 每次真正开流才解析一次配置：用户在设置页改了「忽略证书校验」，
        // 不必重启播放器就能生效。
        val httpFactory =
            object : DataSource.Factory {
                override fun createDataSource(): DataSource {
                    val cfg = WebDavStore.load(app)
                    // followRedirects = true：media3 的 OkHttpDataSource 自己不跟重定向
                    return OkHttpDataSource
                        .Factory(WebDavHttp.client(cfg, followRedirects = true))
                        // 关键：禁止透明 gzip。OkHttp 会自动加 Accept-Encoding: gzip 并把
                        // 响应解压，同时抹掉 Content-Encoding / Content-Length —— 音频流
                        // 一旦这样，长度和字节偏移全错，进度条与 seek 会乱跳。
                        .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))
                        .createDataSource()
                }
            }

        val upstream = DefaultDataSource.Factory(app, httpFactory)
        val plain =
            ResolvingDataSource.Factory(upstream) { spec ->
                val extra = remoteHeaders(app, spec.uri.toString(), spec.httpRequestHeaders)
                if (extra.isEmpty()) {
                    spec
                } else {
                    val headers = HashMap<String, String>(spec.httpRequestHeaders)
                    headers.putAll(extra)
                    spec.buildUpon().setHttpRequestHeaders(headers).build()
                }
            }
        return object : DataSource.Factory {
            override fun createDataSource(): DataSource = RoutingDataSource(app, plain)
        }
    }

    /**
     * 按实际打开的 URI 决定要不要走缓存。
     *
     * 为什么不能在 [DataSource.Factory.createDataSource] 里决定：那个时机还拿不到
     * URI，而同一个工厂同时服务本地文件和远端流。无差别套 CacheDataSource 会把
     * 本地的歌原样复制进缓存目录——白吃 5~20G 预算，还会把远端缓存挤出去。
     */
    private class RoutingDataSource(
        private val app: Context,
        private val plain: DataSource.Factory,
    ) : DataSource {
        private var delegate: DataSource? = null
        private val listeners = ArrayList<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            listeners.add(transferListener)
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            runCatching { delegate?.close() }
            val d = choose(dataSpec)
            delegate = d
            // 监听器是在 open 之前挂上的，新实例必须补挂一遍，
            // 否则这个数据源在播放统计里就"不存在"了
            listeners.forEach { runCatching { d.addTransferListener(it) } }
            return d.open(dataSpec)
        }

        private fun choose(spec: DataSpec): DataSource {
            val scheme = spec.uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return plain.createDataSource()
            // 关掉 WebDAV 之后一律不许再放。曲库行在关闭时已经清掉了，但播放队列
            // 里可能还挂着旧条目、缓存里也还留着音频，不在这儿拦就是"关了还在放"。
            // 抛 IOException 而不是 IllegalStateException：media3 只把 IOException
            // 收敛成 PlaybackException（会走"跳过这首歌"的既有逻辑），其他异常会
            // 从播放线程里冒出去。
            if (blocked(app, spec.uri.toString())) {
                throw java.io.IOException("WebDAV 已关闭 —— 重新启用并扫描后才能播放")
            }
            // 两个远端音源各有一份缓存（目录、开关、上限都独立），按 URL 归属选：
            // 飞牛与 WebDAV 可以同时启用、甚至装在同一台 NAS 上，混用一份缓存会
            // 让「关掉其中一个源时按歌回收分片」变成拆弹。
            if (!RemoteSources.owns(app, spec.uri.toString())) return plain.createDataSource()
            val url = spec.uri.toString()
            val owner: RemoteAudioCacheOwner =
                if (RemoteSources.isFeiniu(app, url)) FeiniuAudioCache else WebDavAudioCache
            val cache = owner.current(app) ?: return plain.createDataSource()
            val builder =
                CacheDataSource
                    .Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(plain)
                    // 只开这一个标志：缓存条目坏了（上次播放中途被杀）就绕开它直连，
                    // 不能让一次缓存损坏变成"这首歌永远放不了"。
                    //
                    // **绝对不要加 FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS。**
                    // media3 里这个标志的语义是"请求长度未知时整个请求跳过缓存"，
                    // 而 ProgressiveMediaSource 构造 DataSpec 时**从不设置 length**，
                    // 加了它等于全量禁用缓存，且没有任何日志。
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            if (owner === FeiniuAudioCache) {
                // 飞牛的缓存 key 归一到 guid：内网直连（nas:5666）与 FN Connect 中继
                // （xxx.5ddd.com）的完整 URL 不同，但同一首歌的 guid 相同——按 URL 做
                // key 会让切一次链路就多存一整份（上限被白吃一半）。guid 是每首歌的
                // 唯一标识，用它做 key 两条链路共用同一份缓存。
                builder.setCacheKeyFactory { feiniuSpec ->
                    feiniuSpec.uri
                        .getQueryParameter("guid")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "feiniu://track/$it" }
                        // 没有 guid 的飞牛请求（封面等）退回默认按 URL 做 key
                        ?: feiniuSpec.key ?: feiniuSpec.uri.toString()
                }
            }
            return builder
                .setEventListener(
                    object : CacheDataSource.EventListener {
                        override fun onCachedBytesRead(
                            cacheSizeBytes: Long,
                            cachedBytesRead: Long,
                        ) {
                            owner.onHit(cachedBytesRead)
                        }

                        override fun onCacheIgnored(reason: Int) {
                            owner.onIgnored(reason)
                        }
                    },
                ).createDataSource()
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            val d = delegate ?: throw IllegalStateException("DataSource 尚未 open")
            return d.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = delegate?.uri

        override fun close() {
            runCatching { delegate?.close() }
            delegate = null
        }
    }

    /**
     * 这个远端地址现在是否处于「源已关闭」状态。
     *
     * 不要求主机与当前配置一致：用户改过 WebDAV 地址后，队列里旧主机的条目
     * 也是同一个源的东西，一样不该再放。判据反过来写——只要不是飞牛的远端，
     * 就归 WebDAV 管。
     */
    private fun blocked(
        app: Context,
        url: String,
    ): Boolean {
        if (!RemoteSources.isRemote(url)) return false
        if (RemoteSources.isFeiniu(app, url)) return false
        return !WebDavStore.load(app).enabled
    }

    /**
     * 这个请求该带什么认证头。
     *
     * 两条来源共存时的顺序很关键：飞牛音乐和 WebDAV 可能就装在同一台 NAS 上，
     * 而 [WebDavStore.owns] 只看主机名。所以先判飞牛（主机 + `/music` 路径都验），
     * 命中就只挂飞牛那套，不要让 Basic 头跟着一起发过去。
     */
    private fun remoteHeaders(
        app: Context,
        url: String,
        existing: Map<String, String>,
    ): Map<String, String> {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") return emptyMap()
        if (existing.keys.any { it.equals("Authorization", ignoreCase = true) }) return emptyMap()

        if (RemoteSources.isFeiniu(app, url)) {
            // authx 里的 nonce/timestamp 每次都要新算：沿用旧签名会被服务器判为重放。
            // 数据源在每次 open（含 seek 后的 Range 请求）都会走到这里，正是需要的时机。
            val headers = HashMap<String, String>(4)
            FeiniuSign.authxFor("GET", url)?.let { headers["authx"] = it }
            // 走 FN Connect 中继时必须带 mode=relay，音频流也一样 —— 否则中继
            // 网关会当成直连访问而拒绝。
            val cfg = FeiniuStore.load(app)
            // 用 cookieFor：它把「服务器下发的会话 cookie + music-token + mode=relay」
            // 合成一个头。中继下少了前半段，接口能列歌、一播就 401。
            val cookie = FeiniuHttp.cookieFor(cfg)
            if (cookie.isNotBlank()) headers["Cookie"] = cookie
            // 设了访问码的 NAS，连音频流也要靠它过鉴权
            headers.putAll(cfg.accessHeaders)
            return headers
        }

        if (!WebDavStore.owns(app, url)) return emptyMap()
        // 关掉之后不再发凭据：请求反正会在 choose() 被拦下，别把密码送出去
        val cfg = WebDavStore.load(app)
        if (!cfg.enabled) return emptyMap()
        val auth = WebDavHttp.authHeaderFor(cfg, "GET", url) ?: return emptyMap()
        return mapOf("Authorization" to auth)
    }
}
