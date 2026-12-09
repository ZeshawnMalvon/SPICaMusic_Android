package me.spica27.spicamusic.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.spica27.spicamusic.plugin.js.QuickJsRuntime
import me.spica27.spicamusic.plugin.model.InstalledPlugin
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** 一次歌词搜索的输入 */
data class PluginSongQuery(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val year: Int = 0,
)

/** 插件返回的歌词格式 */
enum class PluginLyricsFormat {
    /** 普通 LRC，逐行时间戳 */
    LRC,

    /** 增强 / 逐字 LRC */
    ENHANCED_LRC,

    /** AMLL TTML */
    TTML,
    ;

    val isTtml: Boolean get() = this == TTML
}

/** 归一化后的歌词候选 */
data class PluginLyricsCandidate(
    val pluginId: String,
    val pluginName: String,
    val title: String,
    val artist: String,
    val album: String,
    val year: String,
    val rawLyrics: String,
    val format: PluginLyricsFormat,
)

/**
 * 用 QuickJS 执行插件脚本并取回结果。
 *
 * 每次调用都新建一个运行时：插件之间互不可见，插件写过的全局变量也不会污染下一次搜索。
 * 脚本解析 + 执行的开销在几十毫秒量级，比缓存运行时带来的状态泄漏风险划算得多。
 */
class PluginEngine(
    private val store: PluginStore,
    private val hostFactory: (pluginId: String) -> PluginHostApi,
) {
    /**
     * 多个插件会被并行调用，所以用固定线程池而不是单线程。
     * 每次调用都新建 JS 运行时，同一线程上的相互污染问题不存在。
     */
    private val executor =
        Executors.newFixedThreadPool(MAX_CONCURRENT_PLUGINS) { runnable ->
            Thread(runnable, "lyrics-plugin").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "lyrics-plugin-watchdog").apply { isDaemon = true }
        }

    /**
     * 调用插件的 `getLyrics`。
     *
     * @return 候选列表；插件返回 `null` 或 `{notFound:true}` 时为空
     * @throws IOException 脚本执行失败或超时
     */
    fun getLyrics(
        plugin: InstalledPlugin,
        query: PluginSongQuery,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<PluginLyricsCandidate> =
        withRuntime(plugin, timeoutMs) { runtime ->
            val request = buildLyricsRequest(plugin, query)
            val response = runtime.call("getLyrics", request)
            val value = unwrap(response)
            parseCandidates(plugin, value)
        }

    /** 只做「插件能不能跑起来」的探测，用于管理页的状态展示 */
    fun probe(
        plugin: InstalledPlugin,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Result<Unit> =
        runCatching {
            withRuntime(plugin, timeoutMs) { runtime ->
                val info = runtime.eval("typeof getLyrics", "<probe>")
                unwrap(info)
            }
            Unit
        }

    // ── 执行 ────────────────────────────────────────────────────────────

    private fun <T> withRuntime(
        plugin: InstalledPlugin,
        timeoutMs: Long,
        block: (QuickJsRuntime) -> T,
    ): T {
        val runtimeRef = AtomicReference<QuickJsRuntime?>(null)
        val future =
            executor.submit(
                Callable {
                    val runtime = QuickJsRuntime()
                    runtimeRef.set(runtime)
                    try {
                        if (!runtime.open()) throw IOException("JS 引擎不可用")
                        runtime.attachHost(hostFactory(plugin.manifest.id))
                        unwrap(runtime.eval(JsBootstrap.SCRIPT, "bootstrap.js"))
                        store.readIncludes(plugin).forEach { (name, code) ->
                            unwrap(runtime.eval(code, name))
                        }
                        val entryCode = store.readEntryScript(plugin) ?: throw IOException("入口脚本缺失")
                        unwrap(runtime.eval(entryCode, plugin.manifest.entry))
                        block(runtime)
                    } finally {
                        // 必须在执行线程内释放：超时后主线程已经返回，此时关运行时会踩到野指针
                        runtime.close()
                    }
                },
            )
        // 到点先打中断标志，让脚本在字节码边界退出；再宽限一段时间给 get 收结果
        val watchdog =
            scheduler.schedule(
                { runCatching { runtimeRef.get()?.interrupt() } },
                timeoutMs,
                TimeUnit.MILLISECONDS,
            )
        return try {
            future.get(timeoutMs + WATCHDOG_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Timber.tag(TAG).w("插件执行超时: ${plugin.manifest.id}")
            throw IOException("插件执行超时")
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.message ?: "插件执行失败", e.cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("插件执行被中断", e)
        } finally {
            watchdog.cancel(false)
        }
    }

    /** 拆开 `{"ok":true,"value":...}` 信封；失败时抛异常让调用方跳过该插件 */
    private fun unwrap(envelope: String): JsonElement? {
        val element =
            runCatching { LENIENT.parseToJsonElement(envelope) }.getOrNull()
                ?: throw IOException("插件返回了无法解析的结果")
        val obj = element as? JsonObject ?: return element
        val ok = obj["ok"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        if (!ok) {
            val message = obj["error"]?.jsonPrimitive?.content ?: "插件执行失败"
            throw IOException(message)
        }
        return obj["value"]
    }

    // ── 请求构造 ────────────────────────────────────────────────────────

    private fun buildLyricsRequest(
        plugin: InstalledPlugin,
        query: PluginSongQuery,
    ): String =
        buildJsonObject {
            putJsonObject("song") {
                put("id", "")
                put("title", query.title)
                put("artist", query.artist)
                put("album", query.album)
                put("duration", query.durationMs)
                put("sourceId", plugin.manifest.id)
                put("pluginId", plugin.manifest.id)
                if (query.year > 0) {
                    putJsonObject("fields") { put("date", query.year.toString()) }
                }
            }
            put("page", 1)
            put("pageSize", MAX_CANDIDATES)
            putJsonObject("config") {
                plugin.config.forEach { (key, value) -> put(key, value) }
            }
        }.toString()

    // ── 结果解析 ────────────────────────────────────────────────────────

    private fun parseCandidates(
        plugin: InstalledPlugin,
        value: JsonElement?,
    ): List<PluginLyricsCandidate> {
        val items =
            when (value) {
                is JsonArray -> value
                is JsonObject -> if (value.containsKey("type")) JsonArray(listOf(value)) else JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
        return items
            .mapNotNull { parseCandidate(plugin, it) }
            .filter { it.rawLyrics.isNotBlank() }
            .take(MAX_CANDIDATES)
    }

    private fun parseCandidate(
        plugin: InstalledPlugin,
        element: JsonElement,
    ): PluginLyricsCandidate? {
        val obj = element as? JsonObject ?: return null
        if (obj["notFound"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true) return null

        val tags = obj["tags"] as? JsonObject
        val title = tags?.string("ti").orEmpty()
        val artist = tags?.string("ar").orEmpty()
        val album = tags?.string("al").orEmpty()
        val year = tags?.string("date").orEmpty()
        val type = obj.string("type").ifBlank { "structured" }

        val (raw, format) =
            when (type) {
                "rawPlainLrc" -> obj.string("rawPlainLrc") to PluginLyricsFormat.LRC
                "rawEnhancedLrc",
                "rawVerbatimLrc",
                "rawMultiPersonEnhancedLrc",
                -> obj.string(type) to PluginLyricsFormat.ENHANCED_LRC
                "rawTtml" -> obj.string("rawTtml") to PluginLyricsFormat.TTML
                else -> (structuredToLrc(obj) ?: return null) to PluginLyricsFormat.LRC
            }
        if (raw.isBlank()) return null

        return PluginLyricsCandidate(
            pluginId = plugin.manifest.id,
            pluginName = plugin.manifest.name,
            title = title,
            artist = artist,
            album = album,
            year = year,
            rawLyrics = raw,
            format = format,
        )
    }

    /**
     * 把 `structured`（逐词时间轴）压成普通 LRC。
     *
     * 逐字信息在文本管道里无法保留，但每一行的起止时间和翻译都完整保留，
     * 播放器侧按行滚动不受影响。
     */
    private fun structuredToLrc(obj: JsonObject): String? {
        val original = obj["original"] as? JsonArray ?: return null
        val translated =
            (obj["translated"] as? JsonArray)
                ?.mapNotNull { line ->
                    val array = line as? JsonArray ?: return@mapNotNull null
                    val start = array.longOrNull(0) ?: return@mapNotNull null
                    start to array.textAt(2)
                }?.toMap()
                .orEmpty()

        val builder = StringBuilder()
        original.forEach { line ->
            val array = line as? JsonArray ?: return@forEach
            val start = array.longOrNull(0) ?: return@forEach
            val content = array.lineText()
            if (content.isBlank()) return@forEach
            builder.append(formatLrcTime(start)).append(content).append('\n')
            translated[start]?.takeIf { it.isNotBlank() }?.let { text ->
                builder.append(formatLrcTime(start)).append(text).append('\n')
            }
        }
        return builder.toString().ifBlank { null }
    }

    /** 第三项既可能是 `"整行文本"`，也可能是 `[[start,end,"词"], ...]` */
    private fun JsonArray.lineText(): String =
        when (val third = getOrNull(2)) {
            is JsonArray ->
                third
                    .mapNotNull { word ->
                        (word as? JsonArray)?.textAt(2)?.takeIf(String::isNotBlank)
                    }.joinToString("")
            is JsonPrimitive -> third.content
            else -> ""
        }

    private fun JsonArray.textAt(index: Int): String = (getOrNull(index) as? JsonPrimitive)?.content.orEmpty()

    private fun JsonArray.longOrNull(index: Int): Long? = (getOrNull(index) as? JsonPrimitive)?.content?.toLongOrNull()

    private fun formatLrcTime(millis: Long): String {
        val totalSeconds = (millis.coerceAtLeast(0) / 1000)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val hundredths = (millis.coerceAtLeast(0) % 1000) / 10
        return "[%02d:%02d.%02d]".format(minutes, seconds, hundredths)
    }

    private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()

    private companion object {
        const val TAG = "PluginEngine"

        const val DEFAULT_TIMEOUT_MS = 15_000L

        const val MAX_CANDIDATES = 20

        /** 同时执行的插件数上限，避免多个插件同时解析大脚本把车机拖垮 */
        const val MAX_CONCURRENT_PLUGINS = 3

        /** 中断后等待脚本退出的宽限时间 */
        const val WATCHDOG_GRACE_MS = 3_000L

        val LENIENT =
            kotlinx.serialization.json.Json {
                ignoreUnknownKeys = true
                isLenient = true
            }
    }
}
