package me.spica27.spicamusic.service.feiniu

import android.content.Context
import androidx.media3.datasource.cache.SimpleCache
import me.spica27.spicamusic.service.remote.RemoteAudioCacheCore
import me.spica27.spicamusic.service.remote.RemoteAudioCacheOwner
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuStore
import java.io.File

/**
 * 飞牛音乐的音频缓存（目录 `feiniu_audio`）。
 *
 * 飞牛播放地址是 `/api/v1/track/stream?guid=…`，**恒原音质、无转码**，所以缓存下来
 * 就是源文件本身：重听时完全不走网络，断网也能放。
 *
 * 与 WebDAV 分开目录、分开开关与上限：两边可以同时启用，关掉一边按歌回收分片时
 * 不会误删另一边的数据。实现在 [RemoteAudioCacheCore]。
 */
object FeiniuAudioCache : RemoteAudioCacheOwner {
    private val core =
        RemoteAudioCacheCore(dirName = "feiniu_audio", tag = "Feiniu") { ctx ->
            val cfg = FeiniuStore.load(ctx)
            RemoteAudioCacheCore.Config(cfg.cacheEnabled, cfg.cacheCapBytes)
        }

    override fun current(ctx: Context): SimpleCache? = core.current(ctx)

    override fun onHit(bytes: Long) = core.onHit(bytes)

    override fun onIgnored(reason: Int) = core.onIgnored(reason)

    /** 本次会话从缓存读出的字节数。 */
    val hitBytes: Long get() = core.hitBytes

    /** 本次会话被跳过缓存的请求次数。 */
    val ignoredCount: Int get() = core.ignoredCount

    /** 缓存实例建不起来时的原因（null = 正常）。 */
    val lastError: String? get() = core.lastError

    fun usedBytes(ctx: Context): Long = core.usedBytes(ctx)

    fun cachedCount(ctx: Context): Int = core.cachedCount(ctx)

    suspend fun diskBytes(ctx: Context): Long = core.diskBytes(ctx)

    fun applyCap(ctx: Context) = core.applyCap(ctx)

    fun clear(ctx: Context) = core.clear(ctx)

    fun removeKeys(
        ctx: Context,
        keys: Collection<String>,
    ): Int = core.removeKeys(ctx, keys)

    fun completeFile(
        ctx: Context,
        url: String,
    ): File? = core.completeFile(ctx, url)

    fun cacheDir(ctx: Context): File = core.cacheDir(ctx)
}
