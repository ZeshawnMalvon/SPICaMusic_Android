package me.spica27.spicamusic.storage.impl.feiniu

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/**
 * 飞牛音乐的歌词。
 *
 * 比 WebDAV 那条链路省事得多：飞牛有 `/lyric/list` 接口，直接返回 LRC 原文，
 * 不用按 "同名 .lrc" 去猜、也不用读远端文件标签。
 *
 * 按曲目 guid 落盘缓存，0 字节文件表示「这首歌确认没有歌词」，避免每次开局都问一次。
 */
object FeiniuLyrics {
    private const val DIR = "feiniu_lyrics"

    private fun cacheDir(c: Context) = File(c.applicationContext.filesDir, DIR)

    private fun fileOf(
        c: Context,
        guid: String,
    ): File {
        val sha =
            MessageDigest
                .getInstance("SHA-1")
                .digest(guid.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        return File(cacheDir(c), "$sha.lrc")
    }

    /**
     * 取歌词文本。须在 IO 线程调用。
     * @return LRC 原文；没有（或取不到）时返回 null
     */
    suspend fun load(
        c: Context,
        path: String,
    ): String? = withContext(Dispatchers.IO) {
        val cfg = FeiniuStore.load(c)
        if (!cfg.enabled || !cfg.hasServer || !cfg.loggedIn) return@withContext null
        val guid = FeiniuClient.guidOf(path) ?: return@withContext null
        val f = fileOf(c, guid)
        if (f.isFile) {
            if (f.length() == 0L) return@withContext null
            runCatching { f.setLastModified(System.currentTimeMillis()) }
            runCatching { f.readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                return@withContext it
            }
        }
        val text =
            try {
                FeiniuClient.lyric(cfg, guid)
            } catch (e: Throwable) {
                Timber.tag("Feiniu").d(e, "歌词接口失败 guid=%s", guid)
                null
            }
        runCatching {
            cacheDir(c).mkdirs()
            val tmp = File(f.absolutePath + ".tmp")
            tmp.writeText(text.orEmpty())
            if (!tmp.renameTo(f)) f.writeText(text.orEmpty())
        }
        text?.takeIf { it.isNotBlank() }
    }

    fun clear(c: Context) {
        runCatching { cacheDir(c).deleteRecursively() }
    }
}
