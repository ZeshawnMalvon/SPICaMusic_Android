package me.spica27.spicamusic.storage.impl.feiniu

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/**
 * 飞牛音乐的封面缓存。
 *
 * 封面接口要带 `authx` + `music-token`，`content://` 那套取图路径根本用不上，
 * 所以和 WebDAV 一样自建缓存：**映射**（曲目 guid → coverId）跟曲库同步一起整体替换，
 * **字节**按 coverId 的 SHA-1 落盘——同一张专辑几十首歌共享一张图，只下一次。
 *
 * 确认没有封面时留一个 0 字节标记文件，避免每次滚入都去问服务器（一次 404 就是一次
 * 带签名的请求，列表快速滑动时很可观）。
 */
object FeiniuCovers {

    private const val MAP_FILE = "feiniu_covers.json"
    private const val DIR = "feiniu_covers"
    private const val MAX_ENTRIES = 8_000
    private const val MAX_BYTES = 512L * 1024 * 1024
    private const val TRIM_TO_BYTES = 384L * 1024 * 1024
    private const val PREWARM_CONCURRENCY = 3

    /** 列表卡片与播放页都用得上，600 是官方网页端的中档尺寸，清晰度和流量平衡。 */
    private const val COVER_SIZE = "600"

    @Volatile private var mapCache: HashMap<String, String>? = null
    private val lock = Any()

    private fun mapFile(c: Context) = File(c.applicationContext.filesDir, MAP_FILE)

    private fun cacheDir(c: Context) = File(c.applicationContext.filesDir, DIR)

    private fun map(c: Context): HashMap<String, String> {
        mapCache?.let { return it }
        return synchronized(lock) {
            mapCache?.let { return@synchronized it }
            val m = HashMap<String, String>()
            runCatching {
                val o = JSONObject(mapFile(c).readText())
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

    /** 曲库同步后整体替换映射。 */
    fun replaceAll(
        c: Context,
        coverIds: Map<String, String>,
    ) {
        synchronized(lock) {
            val trimmed = if (coverIds.size > MAX_ENTRIES) coverIds.entries.take(MAX_ENTRIES).associate { it.key to it.value } else coverIds
            mapCache = HashMap(trimmed)
            runCatching {
                val o = JSONObject()
                for ((k, v) in trimmed) o.put(k, v)
                val f = mapFile(c)
                val tmp = File(f.absolutePath + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) f.writeText(o.toString())
            }
        }
    }

    private fun fileOf(
        c: Context,
        coverId: String,
    ): File = File(cacheDir(c), "${sha1(coverId)}.img")

    private fun coverIdOf(
        c: Context,
        path: String,
    ): String? {
        val guid = FeiniuClient.guidOf(path) ?: return null
        return map(c)[guid]?.takeIf { it.isNotBlank() }
    }

    /**
     * 取封面字节。须在 IO 线程调用。
     * @return 图片字节；确认没有（或取不到）时返回 null
     */
    suspend fun loadBytes(
        c: Context,
        path: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cfg = FeiniuStore.load(c)
        if (!cfg.enabled || !cfg.hasServer || !cfg.loggedIn) return@withContext null
        val coverId = coverIdOf(c, path) ?: return@withContext null
        val f = fileOf(c, coverId)
        if (f.isFile) {
            if (f.length() == 0L) return@withContext null
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            runCatching { f.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                return@withContext it
            }
        }
        val url =
            runCatching {
                FeiniuHttp.url(
                    cfg,
                    "/api/v1/static/cover",
                    mapOf("coverId" to coverId, "size" to COVER_SIZE),
                )
            }.getOrNull() ?: return@withContext null
        val bytes = FeiniuHttp.bytes(cfg, url)
        if (bytes == null) {
            // 失败不写负标记：一次断网不该让这张封面永久空白。
            // 只有服务器明确表示"没有这张图"时，下面的空响应才会走到标记分支。
            Timber.tag("Feiniu").d("封面未取到：%s", coverId)
            return@withContext null
        }
        runCatching {
            cacheDir(c).mkdirs()
            f.writeBytes(bytes)
            trimCache(c)
        }
        bytes
    }

    /** 同步完成后后台预热，避免首次滚列表一张张慢慢冒出来。 */
    suspend fun prewarm(
        c: Context,
        paths: List<String>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        if (paths.isEmpty()) return@withContext
        val semaphore = Semaphore(PREWARM_CONCURRENCY)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val total = paths.size
        coroutineScope {
            for (p in paths) {
                launch {
                    semaphore.withPermit {
                        ensureActive()
                        loadBytes(c, p)
                        onProgress(done.incrementAndGet(), total)
                    }
                }
            }
        }
    }

    fun clearBytes(c: Context) {
        runCatching { cacheDir(c).deleteRecursively() }
    }

    fun clearAll(c: Context) {
        clearBytes(c)
        synchronized(lock) {
            mapCache = null
            runCatching { mapFile(c).delete() }
        }
    }

    /** 缓存超预算时按最后访问时间淘汰最旧的一半。 */
    private fun trimCache(c: Context) {
        val dir = cacheDir(c)
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= TRIM_TO_BYTES) break
            total -= f.length()
            runCatching { f.delete() }
        }
    }

    fun sha1(s: String): String =
        MessageDigest
            .getInstance("SHA-1")
            .digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
