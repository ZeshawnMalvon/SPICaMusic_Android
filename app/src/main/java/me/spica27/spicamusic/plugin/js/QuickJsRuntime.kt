package me.spica27.spicamusic.plugin.js

import timber.log.Timber
import java.io.Closeable

/**
 * QuickJS（quickjs-ng）运行时的一次会话。
 *
 * **不是线程安全的**：同一时刻只能有一个线程使用，所有 `eval` / `call`
 * 都应由同一串行执行器发起。唯一允许跨线程调用的是 [interrupt]，用来打断插件里的死循环。
 *
 * 宿主能力（网络、XML、加解密等）不在这里实现，统一由 [HostBridge] 回调到 Kotlin 侧，
 * 原生层只提供 `__host_call` 这一个出口。
 */
class QuickJsRuntime : Closeable {
    /** 0 表示未创建或已释放 */
    private var handle: Long = 0L

    /** 原生库是否加载成功；失败时所有能力静默降级 */
    val isAvailable: Boolean
        get() = isLoaded && handle != 0L

    fun open(): Boolean {
        if (handle != 0L) return true
        if (!isLoaded) return false
        handle = nativeCreate()
        return handle != 0L
    }

    /**
     * 绑定宿主桥。桥对象的 `call` 方法会在插件发起网络等操作时被同步回调，
     * 因此实现里不能阻塞太久，也不要做界面操作。
     */
    fun attachHost(bridge: HostBridge): Boolean {
        if (handle == 0L) return false
        return nativeAttachHost(handle, bridge)
    }

    /** 执行脚本。返回统一信封 `{"ok":true,"value":...}` 或 `{"ok":false,"error":"..."}` */
    fun eval(
        code: String,
        filename: String = "<plugin>",
    ): String {
        if (handle == 0L) return ERROR_NO_RUNTIME
        return nativeEval(handle, code, filename)
    }

    /** 调用插件导出的全局函数。返回统一信封 */
    fun call(
        functionName: String,
        argsJson: String,
    ): String {
        if (handle == 0L) return ERROR_NO_RUNTIME
        return nativeCall(handle, functionName, argsJson)
    }

    /** 从任意线程请求打断当前脚本执行 */
    fun interrupt() {
        if (handle != 0L) nativeInterrupt(handle)
    }

    override fun close() {
        if (handle == 0L) return
        nativeDestroy(handle)
        handle = 0L
    }

    /** 宿主能力出口，由原生层在插件调用 `Platform.*` 时同步回调 */
    fun interface HostBridge {
        /** @return JSON 文本；插件侧会自行 `JSON.parse` */
        fun call(
            module: String,
            method: String,
            argsJson: String,
        ): String
    }

    private external fun nativeCreate(): Long

    private external fun nativeDestroy(handle: Long)

    private external fun nativeAttachHost(
        handle: Long,
        bridge: HostBridge,
    ): Boolean

    private external fun nativeEval(
        handle: Long,
        code: String,
        filename: String,
    ): String

    private external fun nativeCall(
        handle: Long,
        functionName: String,
        argsJson: String,
    ): String

    private external fun nativeInterrupt(handle: Long)

    companion object {
        private const val TAG = "QuickJsRuntime"

        private const val ERROR_NO_RUNTIME = """{"ok":false,"error":"JS runtime is not available"}"""

        /** 加载结果只探测一次；缺少原生库时不影响其他功能 */
        val isLoaded: Boolean =
            runCatching {
                System.loadLibrary("jsplugin")
                true
            }.onFailure { Timber.tag(TAG).w(it, "JS 引擎不可用") }
                .getOrDefault(false)
    }
}
