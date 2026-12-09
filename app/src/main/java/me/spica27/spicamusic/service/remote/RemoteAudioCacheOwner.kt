package me.spica27.spicamusic.service.remote

import android.content.Context
import androidx.media3.datasource.cache.SimpleCache

/**
 * 一个音源缓存的对外契约。
 *
 * 播放数据源只能拿到"当前这个 URL 归哪个音源"，然后要同一个类型去问缓存实例、
 * 回报命中统计。两个缓存对象（WebDAV / 飞牛）各自实现它，路由处就不必写 when。
 */
interface RemoteAudioCacheOwner {
    fun current(ctx: Context): SimpleCache?

    fun onHit(bytes: Long)

    fun onIgnored(reason: Int)
}
