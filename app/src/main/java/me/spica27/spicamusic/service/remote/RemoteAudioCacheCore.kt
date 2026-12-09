package me.spica27.spicamusic.service.remote

import android.content.Context
import androidx.media3.common.C
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 远端音源（WebDAV / 飞牛音乐）共用的音频缓存内核。
 *
 * 用 media3 自带的 [SimpleCache] 而不是自己写一套：流式播放的缓存要处理
 * 分段写入、seek 打洞、并发读写同一文件、崩溃后索引修复——这些 SimpleCache
 * 都做了，自己实现的版本一定会在某个 seek 上把文件写坏。
 *
 * **每个音源一份实例、一个目录**：WebDAV 与飞牛可以同时启用，共用一个目录会让
 * 「关掉其中一个源时按歌回收分片」这种操作变成拆弹（两边 key 混在一起，判错就
 * 误删对方的数据）。分开之后各自的开关、上限、清理互不影响。
 *
 * **上限做成可变，而不是重建缓存实例**：`SimpleCache` 的淘汰策略在构造时固化，
 * 换实例要先 release 掉旧的，而正在播放的 `CacheDataSource` 手里还拿着旧引用，
 * 一 release 立刻抛 IllegalStateException。用户改档位时十有八九正在放歌，
 * 这条路径必须无感。所以自带的 LRU 淘汰器改成"上限是个 @Volatile 变量"，
 * 换档只改一个数字，播放器完全不知道。
 *
 * @param dirName 缓存目录名（外部私有目录下）
 * @param tag 日志标签
 * @param config 从 SharedPreferences 读当前开关与上限；每次开流都会调用，
 *   用户改了配置不必重启
 */
internal class RemoteAudioCacheCore(
    private val dirName: String,
    private val tag: String,
    private val config: (Context) -> Config,
) {
    /** 一个音源的缓存配置。 */
    data class Config(
        val enabled: Boolean,
        val capBytes: Long,
    )

    private val io = CoroutineScope(Dispatchers.IO)
    private val lock = Any()

    private var cache: SimpleCache? = null
    private var evictor: SizeCapEvictor? = null

    // ---------- 运行期观测（用来判断"缓存到底有没有参与"） ----------

    private val hit = AtomicLong(0L)
    private val ignored = AtomicInteger(0)

    /** 本次会话从缓存读出的字节数。 */
    val hitBytes: Long get() = hit.get()

    /** 本次会话被跳过缓存的请求次数。 */
    val ignoredCount: Int get() = ignored.get()

    /**
     * 缓存实例建不起来时的原因（null = 正常）。
     *
     * 没有这个字段的话，"SimpleCache 初始化失败"和"缓存功能没生效"在界面上
     * 完全一样：都是占用一直 0、目录一直空。必须能区分。
     */
    @Volatile
    var lastError: String? = null
        private set

    fun onHit(bytes: Long) {
        if (bytes > 0) hit.addAndGet(bytes)
    }

    @Suppress("UNUSED_PARAMETER")
    fun onIgnored(reason: Int) {
        ignored.incrementAndGet()
    }

    /**
     * 当前生效的缓存实例；未开启缓存时返回 null（调用方退回直连）。
     *
     * 每次调用都会把上限同步成配置里的档位——用户刚改完档位，下一次开流就该
     * 按新上限淘汰，不必等重启。
     */
    fun current(ctx: Context): SimpleCache? {
        val cfg = config(ctx)
        if (!cfg.enabled) return null
        return instance(ctx, cfg.capBytes)
    }

    /**
     * 打开（或复用）缓存实例，**不看** `enabled`。
     *
     * 只给清理用：用户关掉音源时要回收这些歌的缓存分片，而"缓存开关"和
     * "源开关"是两件事——把缓存开关关掉了，磁盘上的旧分片不会自己消失，
     * 关闭音源时照样得清掉。正常播放路径一律走 [current]。
     */
    private fun instance(
        ctx: Context,
        cap: Long,
    ): SimpleCache? {
        synchronized(lock) {
            val existing = cache
            if (existing != null) {
                if (evictor?.maxBytes != cap) {
                    evictor?.maxBytes = cap
                    Timber.tag(tag).i("音频缓存 · 档位调整为 %dGB", cap / (1024L * 1024 * 1024))
                    io.launch { runCatching { trim(existing, cap) } }
                }
                return existing
            }
            val dir = cacheDir(ctx)
            runCatching { dir.mkdirs() }
            val ev = SizeCapEvictor(cap)
            var firstError = ""
            val created =
                try {
                    SimpleCache(dir, ev)
                } catch (e1: Throwable) {
                    // 目录里残留了别的进程留下的锁 / 索引损坏：清掉重建。
                    // 宁可丢一次缓存，也不能让整个播放器起不来。
                    firstError = "初始化失败：" + (e1.message ?: e1.javaClass.simpleName)
                    runCatching { SimpleCache.delete(dir, null) }
                    runCatching { dir.mkdirs() }
                    try {
                        SimpleCache(dir, ev)
                    } catch (e2: Throwable) {
                        // 建不起来就是"缓存永久失效"，此时必须让用户看见原因，
                        // 否则表现和"缓存完全没用"一模一样，没法区分。
                        lastError = "$firstError / 重建失败：" + (e2.message ?: e2.javaClass.simpleName)
                        Timber.tag(tag).e("音频缓存 · %s", lastError)
                        return null
                    }
                }
            lastError = null
            cache = created
            evictor = ev
            Timber.tag(tag).i("音频缓存 · 就绪 %s 上限 %dGB", dir.name, cap / (1024L * 1024 * 1024))
            // 启动时按当前上限清一次：上次可能停在更大的档位上，或者用户直接把
            // 20G 改成了 5G。这一步在后台做，不挡首帧。
            io.launch { runCatching { trim(created, cap) } }
            return created
        }
    }

    /** 已用字节数。缓存没建起来（未开启）时为 0。 */
    fun usedBytes(ctx: Context): Long = runCatching { current(ctx)?.cacheSpace ?: 0L }.getOrDefault(0L)

    /** 已缓存的歌曲数。 */
    fun cachedCount(ctx: Context): Int = runCatching { current(ctx)?.keys?.size ?: 0 }.getOrDefault(0)

    /**
     * 缓存目录的**实际**占用（含正在写、还没提交的 `.exo` 临时分片）。
     *
     * [usedBytes] 读的是索引里已提交的分片——一首歌听到一半时它是 0，而磁盘上
     * 已经有几十 MB 了。排查"缓存到底有没有在写"只能看磁盘。
     */
    suspend fun diskBytes(ctx: Context): Long =
        withContext(Dispatchers.IO) {
            var total = 0L
            runCatching {
                cacheDir(ctx).walkTopDown().forEach { if (it.isFile) total += it.length() }
            }
            total
        }

    /** 档位变化后立即按新上限清一次（不等下一次写入）。 */
    fun applyCap(ctx: Context) {
        val cfg = config(ctx)
        val c =
            synchronized(lock) {
                evictor?.maxBytes = cfg.capBytes
                cache
            } ?: return
        io.launch { runCatching { trim(c, cfg.capBytes) } }
    }

    /**
     * 清空缓存。不删目录、不重建实例，正在播放的那首也不会被打断
     * （删的是缓存分片文件，已打开的流在 Linux 上删掉文件照样能读完）。
     *
     * **阻塞调用**，必须在 IO 线程上跑：歌曲多时要逐个 removeResource。
     */
    fun clear(ctx: Context) {
        val c = current(ctx) ?: return
        runCatching { for (key in c.keys.toList()) c.removeResource(key) }
    }

    /**
     * 只删这些地址的缓存分片（关闭音源时按歌回收，不误伤另一边）。
     *
     * 缓存 key 就是音频 URL，所以调用方直接把手上的 path 丢进来即可。
     * 不看 `enabled`：关了缓存开关，磁盘上的旧分片照样要清。
     *
     * **阻塞调用**，放 IO 线程。
     *
     * @return 真正删掉分片的条目数
     */
    fun removeKeys(
        ctx: Context,
        keys: Collection<String>,
    ): Int {
        if (keys.isEmpty()) return 0
        // 目录都没建过说明从来没缓存过，不必为了"清理"去 New 一个 SimpleCache
        if (!cacheDir(ctx).isDirectory) return 0
        val c = instance(ctx, config(ctx).capBytes) ?: return 0
        var removed = 0
        for (key in keys) {
            val spans = runCatching { c.getCachedSpans(key) }.getOrNull() ?: continue
            if (spans.isEmpty()) continue
            if (runCatching { c.removeResource(key) }.isSuccess) removed++
        }
        return removed
    }

    /**
     * 已**完整**缓存的音频文件；没开缓存、只下了一半时返回 null。
     *
     * 响度预分析要读整首，走这条路能省掉一次完整下载（用户放过的歌通常已在缓存里）。
     * 只有 `isCached` 的分片才是可直接解码的裸音频：未下完的分片带 `.exo` 头，
     * 直接丢给 MediaExtractor 会解析失败。
     */
    fun completeFile(
        ctx: Context,
        url: String,
    ): File? {
        val c = current(ctx) ?: return null
        val spans = runCatching { c.getCachedSpans(url) }.getOrNull() ?: return null
        val span = spans.singleOrNull() ?: return null
        if (!span.isCached) return null
        // 空洞分片（只有位置没有数据）同样不可解码
        val file = span.file ?: return null
        return file.takeIf { it.isFile && it.length() == span.length }
    }

    /** 缓存目录。优先放外部私有目录——20G 放 /data 里基本不可能活下来。 */
    fun cacheDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, dirName)
    }

    /**
     * 按 LRU 清到上限以内。
     *
     * 为什么不指望淘汰器自己搞定：`SimpleCache` 启动时只会把**新写入**的分片
     * 报给淘汰器，磁盘上原有的分片不在它的 LRU 集合里。也就是说进程重启之后
     * 把档位从 20G 调到 5G，光靠 onSpanAdded 是清不掉的，必须按 key 自己扫一遍。
     */
    private fun trim(
        cache: Cache,
        cap: Long,
    ) {
        if (cache.cacheSpace <= cap) return
        val entries = ArrayList<Pair<String, Long>>()
        for (key in cache.keys) {
            val touched = cache.getCachedSpans(key)?.firstOrNull()?.lastTouchTimestamp ?: 0L
            entries.add(key to touched)
        }
        entries.sortBy { it.second } // 最久没碰的排前面
        var used = cache.cacheSpace
        for ((key, _) in entries) {
            if (used <= cap) break
            val size = cache.getCachedSpans(key)?.sumOf { it.length } ?: 0L
            runCatching { cache.removeResource(key) }
            used -= size
        }
    }

    /**
     * 带可调上限的 LRU 淘汰器（逻辑同 media3 的 LeastRecentlyUsedCacheEvictor，
     * 区别只有 maxBytes 可以在运行期改变）。
     */
    private class SizeCapEvictor(
        @Volatile var maxBytes: Long,
    ) : CacheEvictor {
        // 时间戳可能撞车，加 position 兜底：TreeSet 用比较器判等，
        // 只比时间戳会把"同一毫秒写入的两个分片"当成同一个元素吞掉。
        private val lru =
            TreeSet<CacheSpan>(
                compareByDescending<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.position },
            )

        override fun requiresCacheSpanTouches(): Boolean = true

        override fun onCacheInitialized() = Unit

        override fun onStartFile(
            cache: Cache,
            key: String,
            position: Long,
            length: Long,
        ) {
            if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
        }

        override fun onSpanAdded(
            cache: Cache,
            span: CacheSpan,
        ) {
            lru.add(span)
            evict(cache, 0)
        }

        override fun onSpanRemoved(
            cache: Cache,
            span: CacheSpan,
        ) {
            lru.remove(span)
        }

        override fun onSpanTouched(
            cache: Cache,
            oldSpan: CacheSpan,
            newSpan: CacheSpan,
        ) {
            lru.remove(oldSpan)
            lru.add(newSpan)
        }

        private fun evict(
            cache: Cache,
            required: Long,
        ) {
            while (cache.cacheSpace + required > maxBytes && lru.isNotEmpty()) {
                cache.removeSpan(lru.first())
            }
        }
    }
}
