package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import timber.log.Timber
import java.io.File

/**
 * 远端歌曲封面。两级来源：
 *
 *  1. **目录图片**：扫描时按目录继承拿到的 cover.jpg 地址（[WebDavClient]），
 *     「歌曲 URL → 封面 URL」映射独立成 `webdav_covers.json`，与 [WebDavDurations]
 *     同一思路——重扫覆盖曲库表，映射跟着重扫整体替换。字节按封面 URL 的 SHA-1
 *     落盘：一个目录几十首歌共享同一张封面，只下载一次。
 *
 *  2. **内嵌封面**（目录里没有图片文件时回退）：用 [RemoteCover] 按 HTTP Range
 *     只读音频文件的标签区段抽内嵌图。按**歌曲**缓存（`emb_` 前缀）——每首歌
 *     第一次抽取后落盘，之后零网络；确认没有内嵌图时留一个 0 字节标记文件，
 *     不再对服务器反复发 Range 请求。缓存按文件数与总字节双预算淘汰。
 */
object WebDavCovers {
    private const val FILE = "webdav_covers.json"
    private const val DIR = "webdav_covers"
    private const val MAX_ENTRIES = 4_000
    private const val MAX_CACHE_FILES = 2_048

    /** 字节预算：内嵌图通常 100~500KB/张，512MB 对车机本地存储是安全上限。 */
    private const val MAX_CACHE_BYTES = 512L * 1024 * 1024
    private const val CACHE_TRIM_TO = 384L * 1024 * 1024

    /** 预热并发：与内嵌抽取一致，太高会被 NAS / Alist 限流。 */
    private const val PREWARM_CONCURRENCY = 3

    @Volatile private var mapCache: HashMap<String, String>? = null
    private val lock = Any()

    private fun file(c: Context) = File(c.applicationContext.filesDir, FILE)

    private fun cacheDir(c: Context) = File(c.applicationContext.filesDir, DIR)

    private fun map(c: Context): HashMap<String, String> {
        mapCache?.let { return it }
        return synchronized(lock) {
            mapCache?.let { return@synchronized it }
            val m = HashMap<String, String>()
            runCatching {
                val o = JSONObject(file(c).readText())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    o.optString(k).takeIf { it.isNotEmpty() }?.let { m[k] = it }
                }
            }
            mapCache = m
            m
        }
    }

    /** 重扫后整体替换映射：从 map 里消失的歌连带旧封面引用一起清掉。 */
    fun replaceAll(c: Context, entries: Map<String, String>) {
        synchronized(lock) {
            val m = HashMap(entries)
            mapCache = m
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            val f = file(c)
            val tmp = File(f.absolutePath + ".tmp")
            runCatching {
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) f.writeText(o.toString())
            }
        }
    }

    private fun coverUrlFor(c: Context, songUrl: String): String? =
        synchronized(lock) { map(c)[songUrl] }

    /** 诊断用：这首远端歌在映射里的目录封面地址（没有映射返回 null）。 */
    fun mappedCoverUrl(c: Context, songUrl: String): String? = coverUrlFor(c, songUrl)

    /**
     * 取一首远端歌的封面字节。须在 IO 线程调用（图片 fetcher 的 Dispatchers.IO 内）。
     * 任何一步失败返回 null，由 fetcher 的负缓存兜住不反复重试。
     */
    suspend fun loadBytes(c: Context, songUrl: String): ByteArray? {
        val cfg = WebDavStore.active(c)
        if (cfg == null) {
            Timber.tag("WebDav").d("封面跳过：WebDAV 未启用或没填地址")
            return null
        }
        // 1) 目录图片：映射 → 磁盘缓存 → 认证下载
        val cover = coverUrlFor(c, songUrl)
        if (cover != null) {
            bytesFromUrl(c, cfg, cover)?.let { return it }
            Timber.tag("WebDav").d("目录封面下载失败，回退内嵌：%s", cover)
        }
        // 2) 回退：音频文件内嵌封面（按目录缓存，同目录共享一张图）
        val r = embeddedBytes(c, cfg, songUrl)
        if (r == null) {
            Timber.tag("WebDav").d("内嵌封面没有：%s", songUrl.substringAfterLast('/'))
        }
        return r
    }

    private fun bytesFromUrl(c: Context, cfg: WebDavStore.Config, coverUrl: String): ByteArray? {
        val dir = cacheDir(c)
        val f = File(dir, RemoteCover.sha1(coverUrl))
        readCache(f)?.let { return it }
        val bytes = WebDavHttp.getBytes(cfg, coverUrl) ?: return null
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${f.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) f.writeBytes(bytes)
            prune(dir)
        }
        return bytes
    }

    /**
     * 内嵌封面抽取。缓存键是**歌曲 URL**：同目录的歌内嵌图不一定相同
     * （平铺曲库里一个目录塞几十张专辑是常态，按目录共享会把第一首的封面
     * 错扣到全目录头上）；每首歌第一次抽取后落盘，之后零网络。
     * 0 字节缓存文件 = 这首歌确认无内嵌图的负缓存标记。
     */
    private suspend fun embeddedBytes(c: Context, cfg: WebDavStore.Config, songUrl: String): ByteArray? {
        val dir = cacheDir(c)
        val key = songUrl.substringBefore('?').substringBefore('#')
        if (key.isBlank()) return null
        val f = File(dir, "emb_${RemoteCover.sha1(key)}")
        readCache(f)?.let { return it }
        if (f.isFile && f.length() == 0L) return null   // 已确认这首歌没有内嵌图
        val r = RemoteCover.coverEx(cfg, songUrl)
        if (!r.networkOk) return null                    // 网络抖动：不落结论，下次重试
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${f.name}.tmp")
            if (r.bytes != null) {
                tmp.writeBytes(r.bytes)
                if (!tmp.renameTo(f)) f.writeBytes(r.bytes)
                prune(dir)
            } else {
                tmp.writeBytes(ByteArray(0))
                if (!tmp.renameTo(f)) f.writeBytes(ByteArray(0))
            }
        }
        return r.bytes
    }

    private fun readCache(f: File): ByteArray? {
        if (!f.isFile || f.length() <= 0L) return null
        runCatching { f.setLastModified(System.currentTimeMillis()) }
        return runCatching { f.readBytes() }.getOrNull()
    }

    /** 「清空音频缓存」时一起清封面字节缓存；映射保留，重看只需重新下载一次。 */
    fun clearBytes(c: Context) {
        runCatching { cacheDir(c).deleteRecursively() }
        runCatching { mapCache = null }
    }

    /**
     * 后台预热：扫描完成后把每首歌的封面抽一遍（3 路并发，走同一套缓存）。
     *
     * 不预热的话第一次滚列表是「一张张慢慢冒出来」——每张内嵌封面都要几个
     * Range 请求。这里提前跑完，进列表就是现成的图。可取消：调用方 scope 取消即停。
     */
    suspend fun prewarm(
        c: Context,
        songUrls: List<String>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ) {
        if (songUrls.isEmpty()) return
        if (WebDavStore.active(c) == null) return
        val total = songUrls.size
        val sem = kotlinx.coroutines.sync.Semaphore(PREWARM_CONCURRENCY)
        var done = 0
        kotlinx.coroutines.coroutineScope {
            songUrls.forEach { url ->
                launch(Dispatchers.IO) {
                    sem.withPermit {
                        runCatching { loadBytes(c, url) }
                        val current = synchronized(lock) { ++done }
                        onProgress(current, total)
                    }
                }
            }
        }
    }

    /** 双预算淘汰：文件数超上限或总字节超预算时，按最后访问时间从旧到新删到预算内。 */
    private fun prune(dir: File) {
        val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (files.size <= MAX_CACHE_FILES && total <= MAX_CACHE_BYTES) return
        val target = minOf(CACHE_TRIM_TO, MAX_CACHE_BYTES)
        for (f in files.sortedBy { it.lastModified() }) {
            if (files.size <= MAX_CACHE_FILES / 2 && total <= target) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }
}
