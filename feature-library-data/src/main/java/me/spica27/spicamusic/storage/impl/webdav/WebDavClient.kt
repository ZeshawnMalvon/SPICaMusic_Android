package me.spica27.spicamusic.storage.impl.webdav

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * WebDAV 目录扫描器。
 *
 * BFS 递归扫整个曲库根：每层一个 PROPFIND（Depth:1），音频文件组装成
 * [RemoteTrack] 交给 WebDavLibrary 入库。封面图按目录继承（/music/cover.jpg
 * 管所有子目录是常见组织方式），目录名当专辑名。
 */
object WebDavClient {

    /** 一个远端条目（文件或目录）。 */
    data class Entry(
        val url: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val mtime: Long
    )

    /** 扫描产出的一首远端歌（中性结构，入库映射由 WebDavLibrary 做）。 */
    data class RemoteTrack(
        val url: String,
        val title: String,
        val artist: String,
        val album: String,
        val size: Long,
        val mtimeSec: Long,
        val folderUrl: String,
        val coverUrl: String?,
    )

    private val AUDIO_EXTS = setOf("mp3", "flac", "m4a", "aac", "ogg", "wav", "opus")

    /** 目录里认作"这张专辑的封面"的文件名（不含扩展名，小写）。 */
    private val COVER_NAMES = setOf(
        "cover", "folder", "albumart", "album", "front", "artwork", "thumb"
    )

    /** 防御：目录数上限。递归遇到媒体根目录挂在 / 上时不至于把整个网盘走穿。 */
    private const val MAX_DIRS = 4_000

    private const val PROP_BODY =
        """<?xml version="1.0" encoding="utf-8"?>""" +
            """<d:propfind xmlns:d="DAV:"><d:prop>""" +
            """<d:displayname/><d:getcontentlength/><d:getlastmodified/>""" +
            """<d:resourcetype/><d:getcontenttype/>""" +
            """</d:prop></d:propfind>"""

    /** 列一层目录（Depth: 1）。失败抛异常，由调用方决定是跳过还是报错。 */
    suspend fun list(cfg: WebDavStore.Config, dirUrl: String): List<Entry> =
        withContext(Dispatchers.IO) {
            // PROPFIND 走 OkHttp（HttpURLConnection 发不出自定义方法，见 WebDavHttp 注释）
            val xml = WebDavHttp.propfind(cfg, dirUrl, PROP_BODY)
            parseMultiStatus(xml, dirUrl)
        }

    /** 连接自检：列一次根目录，用返回条数当"连接成功"的凭据。 */
    suspend fun test(cfg: WebDavStore.Config): String {
        val entries = list(cfg, cfg.rootUrl)
        val files = entries.count { !it.isDir }
        val dirs = entries.count { it.isDir }
        if (entries.isEmpty()) {
            // 认证过了、能进目录，但里面是空的——最常见的原因是「音乐目录」填错，
            // 或者地址停在了上一级。空列表说"连接成功"只会让人以为已经好了。
            return "连接成功，但这个目录是空的 —— 检查「音乐目录」是否填对"
        }
        return "连接成功 · $dirs 个文件夹 / $files 个文件"
    }

    /**
     * 递归扫描整个曲库根。时长一律为 0：PROPFIND 拿不到，
     * 由 WebDavLibrary 用 WebDavDurations 里「播过一次学到的」时长补上。
     *
     * 按层并发：WebDAV 没有增量列表 API，一次扫描至少要 PROPFIND 每个目录，
     * 串行时每层都要等一个 RTT，几百个专辑目录的库能拖到几十秒；
     * 同层目录互不依赖，限 [SCAN_CONCURRENCY] 路并发能把总耗时压到接近 1/N。
     */
    suspend fun scan(
        cfg: WebDavStore.Config,
        onProgress: (Int) -> Unit = {}
    ): List<RemoteTrack> = withContext(Dispatchers.IO) {
        val root = cfg.rootUrl
        val visited = java.util.Collections.synchronizedSet(HashSet<String>())
        val tracks = java.util.Collections.synchronizedList(ArrayList<RemoteTrack>(256))
        val dirCount = AtomicInteger(0)
        var frontier: List<Pair<String, String?>> = listOf(root to null)

        while (frontier.isNotEmpty() && dirCount.get() < MAX_DIRS) {
            val nextLists = coroutineScope {
                frontier
                    .map { (dir, inherited) ->
                        async { listDir(cfg, dir, inherited, root, visited, dirCount, tracks, onProgress) }
                    }.awaitAll()
            }
            frontier = nextLists.flatten()
        }
        tracks.toList()
    }

    /** 列一层目录并返回下一层待扫描的 (目录, 继承封面)。失败时抛根目录错误、跳过深层错误。 */
    private suspend fun listDir(
        cfg: WebDavStore.Config,
        dir: String,
        inherited: String?,
        root: String,
        visited: MutableSet<String>,
        dirCount: AtomicInteger,
        tracks: MutableList<RemoteTrack>,
        onProgress: (Int) -> Unit,
    ): List<Pair<String, String?>> {
        if (!visited.add(dir)) return emptyList()
        if (dirCount.incrementAndGet() > MAX_DIRS) return emptyList()
        val entries = try {
            scanSemaphore.withPermit { list(cfg, dir) }
        } catch (e: Throwable) {
            // 根目录就列不出来 = 地址 / 认证 / 网络有问题，必须把错误抛给用户，
            // 否则扫完得到 0 首、界面上却一片安静，只会被当成"服务器里没有歌"。
            // 深层某个子目录失败只是那一张专辑缺失，跳过即可。
            if (dir == root) throw e
            return emptyList()
        }
        if (entries.isEmpty()) return emptyList()

        // 本目录的封面图优先，没有就沿用上层的（/music/cover.jpg 管所有子目录的组织方式）
        val own = entries.firstOrNull {
            !it.isDir && it.name.substringBeforeLast('.', "").lowercase() in COVER_NAMES &&
                it.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS
        }?.url
        val cover = own ?: inherited

        val children = ArrayList<Pair<String, String?>>(8)
        for (e in entries) {
            if (e.isDir) {
                // PROPFIND 会把自己也列进来，跳过自身防死循环
                if (!e.url.trimEnd('/').equals(dir.trimEnd('/'), true)) {
                    children.add(e.url to cover)
                }
                continue
            }
            val ext = e.name.substringAfterLast('.', "").lowercase()
            if (ext !in AUDIO_EXTS) continue
            tracks.add(toTrack(e, dir, cover))
        }
        onProgress(tracks.size)
        return children
    }

    /** 同层目录的 PROPFIND 并发闸门：太高会被 NAS / Alist 限流。 */
    private const val SCAN_CONCURRENCY = 4
    private val scanSemaphore = Semaphore(SCAN_CONCURRENCY)

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")

    private fun toTrack(e: Entry, dirUrl: String, cover: String?): RemoteTrack {
        val (artist, title) = splitName(e.name)
        val dirName = decode(dirUrl.trimEnd('/').substringAfterLast('/')).ifEmpty { "WebDAV" }
        return RemoteTrack(
            url = e.url,
            title = title,
            artist = artist,
            album = dirName,
            size = e.size,
            mtimeSec = e.mtime / 1000,
            folderUrl = dirUrl,
            coverUrl = cover,
        )
    }

    /** 远程歌的 mediaStoreId：URL 稳定哈希取负。正数段归 MediaStore，负数段归 WebDAV。 */
    fun remoteId(url: String): Long {
        var h = 1125899906842597L
        val s = "webdav:" + url
        for (ch in s) h = 31 * h + ch.code
        return -(h and Long.MAX_VALUE)
    }

    fun isRemoteId(id: Long): Boolean = id < 0

    /**
     * 文件名 → (艺术家, 标题)。
     * 处理三种常见形态："01. 歌名"、"艺术家 - 歌名"、"歌名"。
     * 只按 " - " 这类带空格的短横拆，避免把 "B-Side" 拆坏。
     */
    private fun splitName(fileName: String): Pair<String, String> {
        var base = fileName.substringBeforeLast('.', fileName).trim()
        base = base.replace(Regex("^\\d{1,3}[\\s._\\-]+"), "").trim()
        if (base.isEmpty()) return "" to fileName
        for (sep in listOf(" - ", " – ", " — ", " ~ ")) {
            val i = base.indexOf(sep)
            if (i > 0 && i + sep.length < base.length) {
                val a = base.substring(0, i).trim()
                val t = base.substring(i + sep.length).trim()
                if (a.isNotEmpty() && t.isNotEmpty()) return a to t
            }
        }
        return "" to base
    }

    private fun decode(s: String): String = runCatching {
        URLDecoder.decode(s, "UTF-8")
    }.getOrDefault(s)

    /**
     * 解析 207 响应。
     *
     * [dirUrl] 必须是**这一次请求的那个目录**，不能传曲库根：Depth:1 里的相对 href
     * 是相对被请求目录解析的，拿根去拼会把子目录里的歌挂到错的路径上；同理
     * "把自己也列进来" 的那条要按 dirUrl 过滤，否则每个子目录都会被当成一张新专辑。
     */
    private fun parseMultiStatus(xml: String, dirUrl: String): List<Entry> {
        val out = ArrayList<Entry>(32)
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))

        var href: String? = null
        var isDir = false
        var size = 0L
        var mtime = 0L
        var inResponse = false

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser.name)) {
                        "response" -> {
                            inResponse = true
                            href = null; isDir = false; size = 0L; mtime = 0L
                        }
                        "href" -> if (inResponse) href = parser.nextText().trim()
                        "collection" -> if (inResponse) isDir = true
                        "getcontentlength" -> if (inResponse) {
                            size = parser.nextText().trim().toLongOrNull() ?: 0L
                        }
                        "getlastmodified" -> if (inResponse) {
                            mtime = parseHttpDate(parser.nextText().trim())
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (localName(parser.name) == "response") {
                        inResponse = false
                        val h = href
                        if (!h.isNullOrBlank()) {
                            val url = resolve(dirUrl, h)
                            val name = decode(url.trimEnd('/').substringAfterLast('/'))
                            // PROPFIND 的 Depth:1 一定把目录自己带回来，过滤掉
                            if (url.trimEnd('/') != dirUrl.trimEnd('/') && name.isNotEmpty()) {
                                out.add(Entry(url.trimEnd('/').let { if (isDir) "$it/" else it }, name, isDir, size, mtime))
                            }
                        }
                    }
                }
            }
            ev = parser.next()
        }
        return out
    }

    private fun localName(name: String?): String =
        name?.substringAfterLast(':')?.lowercase() ?: ""

    /** href 可能是绝对 URL、"/dav/x/" 这种绝对路径，或 "x/" 这种相对路径，统一补成完整 URL。 */
    private fun resolve(dirUrl: String, href: String): String {
        if (href.startsWith("http://", true) || href.startsWith("https://", true)) return href
        val base = runCatching { URL(dirUrl) }.getOrNull() ?: return href
        return runCatching {
            if (href.startsWith("/")) {
                // 绝对路径：只借主机，路径原样
                URL(base.protocol, base.host, base.port, href).toString()
            } else {
                // 相对路径相对**被请求的目录**解析（Depth:1 的语义），
                // 且目录要补结尾斜杠，否则 URL 基址会退到上一级
                URL(URL(dirUrl.trimEnd('/') + "/"), href).toString()
            }
        }.getOrDefault(href)
    }

    /** RFC 1123 日期（"Tue, 12 Mar 2024 08:00:00 GMT"）→ 毫秒。解析失败返回 0。 */
    private fun parseHttpDate(s: String): Long = runCatching {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        fmt.parse(s)?.time ?: 0L
    }.getOrDefault(0L)
}
