package me.spica27.spicamusic.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

/**
 * 进程 CPU 占用采样（诊断用，读 /proc/self/stat，零权限）。
 *
 * /proc/self/stat 的第 14/15 字段是进程自启动以来消耗的 user/system CPU 时间，
 * 单位是 clock tick（Android 通常是 100Hz）。两次采样做差，除以墙钟时间与 CPU 核数，
 * 得到「占单核百分比」。例如返回 25 表示相当于用掉 1/4 个核。
 *
 * 这是整个 App 进程的占用，包含 UI、解码、DSP、频谱等所有线程；
 * 用来对比「DSP 开 / 关」时看的是同一进程在两态下的相对差异。
 */
object ProcessCpuSampler {
    // Android bionic 的 sysconf(_SC_CLK_TCK) 恒为 100，直接约定避免 fork 子进程。
    private const val clockTicksPerSecond = 100L

    private val cpuCount: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    private data class Snapshot(
        val clockTimeMs: Long,
        val cpuTicks: Long,
    )

    private fun readSnapshot(): Snapshot? {
        val line =
            runCatching { File("/proc/self/stat").bufferedReader().use { it.readLine() } }
                .getOrNull() ?: return null
        // 格式：pid (comm) state ppid ... utime stime ...
        // comm 可能含空格且带括号，从最后一个 ')' 之后拆分才安全。
        val afterComm = line.substringAfterLast(')', "").trim()
        val fields = afterComm.split(Regex("\\s+"))
        // afterComm 第 1 项是 state，对应原 stat 第 3 字段；utime 是原第 14 → 索引 11，stime 索引 12。
        if (fields.size < 13) return null
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return Snapshot(System.currentTimeMillis(), utime + stime)
    }

    /**
     * 采样 windowMs 内进程的平均 CPU 占用（占单核百分比）。
     * 例：单核满载 ≈100，双核各跑满但进程只用一个核 ≈100。
     */
    suspend fun sample(windowMs: Long = 3000L): Float =
        withContext(Dispatchers.IO) {
            val start = readSnapshot() ?: return@withContext 0f
            delay(windowMs)
            val end = readSnapshot() ?: return@withContext 0f
            val cpuDeltaTicks = end.cpuTicks - start.cpuTicks
            val wallMs = max(1L, end.clockTimeMs - start.clockTimeMs)
            // CPU 时间 / 墙钟时间 = 用了几个核；×100 = 占单核百分比。
            val coresUsed = cpuDeltaTicks.toDouble() * clockTicksPerSecond / 1000.0 / wallMs
            // 归一化到 0..100 的「单核等效百分比」：超过一核就显示 >100 也合理，
            // 但界面按占整机总核数的比例展示更直观，这里返回单核等效值。
            (coresUsed * 100.0).toFloat().coerceIn(0f, (cpuCount * 100).toFloat())
        }
}
