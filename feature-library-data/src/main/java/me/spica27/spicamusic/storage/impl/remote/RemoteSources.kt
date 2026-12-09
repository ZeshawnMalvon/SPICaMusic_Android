package me.spica27.spicamusic.storage.impl.remote

import android.content.Context
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuClient
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuStore
import me.spica27.spicamusic.storage.impl.webdav.WebDavStore

/**
 * 远端音源（WebDAV / 飞牛音乐）共用的判定。
 *
 * 存在意义只有一个：播放、封面、歌词三条链路都要先回答「这个地址归谁」，
 * 各自写一遍判断迟早会写歪（曾经的做法是 `path.startsWith("http")` 就当 WebDAV，
 * 加了第二个音源之后这个假设立刻不成立）。
 */
object RemoteSources {

    /** 远程 HTTP(S) 资源 —— 本地文件/MediaStore 一律不在此列。 */
    fun isRemote(url: String?): Boolean =
        url != null &&
            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

    /**
     * 这个**地址**属于飞牛音乐（主机 + `/music` 路径都要对上）。
     *
     * 只用于「这次请求该带谁家的认证头」这类**实时**判断：认证必须跟当前配置走，
     * 拿老地址去套新配置没有意义。判断一行歌属于谁的曲库请用 [originOf]。
     */
    fun isFeiniu(
        c: Context,
        url: String?,
    ): Boolean = FeiniuStore.owns(c, url)

    /** 这个地址属于这台设备上配置过的任一远端音源。 */
    fun owns(
        c: Context,
        url: String?,
    ): Boolean = FeiniuStore.owns(c, url) || WebDavStore.owns(c, url)

    /**
     * 曲库分类用的来源标签 —— 只有「本地 / WebDAV / 飞牛」三种。
     */
    enum class SongOrigin { LOCAL, WEBDAV, FEINIU }

    /**
     * 一行歌属于哪个音源。**以 mediaStoreId 的命名空间为准**，不看主机名。
     *
     * 三段的划分：
     *  · 正数 → 本地 MediaStore（远端歌一律用负数 id，就是为了不占这一段）；
     *  · `-3_000_000_000 ~ -2_000_000_000` → 飞牛（guid 哈希，[FeiniuClient.isFeiniuId]）；
     *  · 其余负数 → WebDAV（`-hash("webdav:" + url)`）。
     *
     * 为什么不按主机名 / 路径判：那两样是**扫描那一刻**的配置快照，之后用户改地址、
     * 从内网直连切到 FN Connect 中继、或者把 WebDAV 目录和飞牛曲库放在同一台 NAS
     * 的同一路径下，历史行就和当前配置对不上了。id 是写行时定死的，跟配置无关，
     * 永远判得准 —— 「关了 WebDAV 曲库还在」当初就是按主机判漏掉的。
     */
    fun originOf(mediaStoreId: Long, url: String?): SongOrigin = when {
        !isRemote(url) -> SongOrigin.LOCAL
        FeiniuClient.isFeiniuId(mediaStoreId) -> SongOrigin.FEINIU
        else -> SongOrigin.WEBDAV
    }

    /** 这一行是不是 WebDAV 的歌（曲库增删用；主机名不参与判断）。 */
    fun isWebDavRow(mediaStoreId: Long, url: String?): Boolean =
        originOf(mediaStoreId, url) == SongOrigin.WEBDAV

    /** 这一行是不是飞牛的歌（曲库增删用；主机名不参与判断）。 */
    fun isFeiniuRow(mediaStoreId: Long, url: String?): Boolean =
        originOf(mediaStoreId, url) == SongOrigin.FEINIU
}
