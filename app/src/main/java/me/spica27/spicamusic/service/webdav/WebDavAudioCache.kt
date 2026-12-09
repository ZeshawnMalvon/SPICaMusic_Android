package me.spica27.spicamusic.service.webdav

import android.content.Context
import androidx.media3.datasource.cache.SimpleCache
import me.spica27.spicamusic.service.remote.RemoteAudioCacheCore
import me.spica27.spicamusic.service.remote.RemoteAudioCacheOwner
import me.spica27.spicamusic.storage.impl.webdav.WebDavStore
import java.io.File

/**
 * WebDAV 音频的本地缓存（目录 `webdav_audio`）。
 *
 * 实现在 [RemoteAudioCacheCore]，这里只负责把 WebDAV 的配置接进去：
 * 开关与上限都来自 [WebDavStore.Config]，飞牛那套配置不会影响这里。
 */
object WebDavAudioCache : RemoteAudioCacheOwner {
    private val core =
        RemoteAudioCacheCore(dirName = "webdav_audio", tag = "WebDav") { ctx ->
            val cfg = WebDavStore.load(ctx)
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
