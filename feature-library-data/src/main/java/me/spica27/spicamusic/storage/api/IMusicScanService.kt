package me.spica27.spicamusic.storage.api

import kotlinx.coroutines.flow.Flow

/**
 * 音乐扫描结果
 */
data class ScanResult(
    val totalScanned: Int,
    val newAdded: Int,
    val updated: Int,
    val removed: Int,
)

/**
 * 扫描进度
 */
data class ScanProgress(
    val current: Int,
    val total: Int,
    val currentFile: String,
)

/**
 * 音乐扫描服务接口 - 支持多种扫描来源
 */
interface IMusicScanService {
    /**
     * 扫描媒体库（默认使用 MediaStore）
     * @param forceRescan 为 true 时忽略 dateModified 增量判断，强制对每个文件重新提取，
     *                    用于扫描 schema 版本升级后回填新增字段
     * @return 扫描结果
     */
    suspend fun scanMediaStore(forceRescan: Boolean = false): ScanResult

    /**
     * 启动检查：数据库升级后的重建、提取版本升级时执行完整扫描；
     * 艺人拆分等解释规则变化时只重建艺人与专辑关系。没有媒体权限时直接返回。
     */
    suspend fun ensureLibraryUpToDate()

    /**
     * 失效歌曲检测：对账库内本地歌曲与磁盘事实，移除文件已不存在歌曲。
     *
     * 两档：MediaStore 集合比对（便宜，可高频调用）+ 逐个 stat 磁盘（内部 10 分钟限流）。
     * 调用时机是「应用回前台」和「前台每半分钟轮询」——车机上应用常年不退出，
     * 只在启动时查一次等于永远不查。
     * 无权限 / 正在扫描 / 查询失败时返回 0（不误删）。
     * @return 移除的歌曲数
     */
    suspend fun verifyLocalFiles(): Int

    /**
     * 扫描用户添加的所有额外文件夹（基于 SAF tree URI）
     * - 会自动跳过权限已失效的文件夹并标记 isAccessible=false
     * - 会跳过路径匹配"忽略文件夹"的文件
     * - 未被 MediaStore 收录的音频文件将通过 MediaScannerConnection 注册后入库
     * @return 扫描结果
     */
    suspend fun scanExtraFolders(): ScanResult

    /**
     * 重新读取指定歌曲的文件标签并更新曲库。
     *
     * 用于外部改动文件后（例如在应用内改完标签）让专辑、排序名、艺人关系等派生数据
     * 与磁盘重新对齐——直接写数据库会漏掉这些派生字段。
     *
     * @return 扫描结果
     */
    suspend fun rescanSongs(mediaStoreIds: Set<Long>): ScanResult

    /**
     * 扫描指定文件夹（预留接口，用于后续扩展）
     */
    suspend fun scanFolder(folderPath: String): ScanResult

    /**
     * 扫描多个文件夹
     */
    suspend fun scanFolders(folderPaths: List<String>): ScanResult

    /**
     * 获取扫描进度 Flow
     */
    fun getScanProgress(): Flow<ScanProgress?>

    /**
     * 是否正在扫描
     */
    fun isScanning(): Flow<Boolean>

    /**
     * 取消当前扫描
     */
    fun cancelScan()

    /**
     * 启动 MediaStore 变更监听
     * 当系统媒体库发生变化时自动触发增量扫描
     */
    fun startMediaStoreObserver()

    /**
     * 停止 MediaStore 变更监听
     */
    fun stopMediaStoreObserver()

    /**
     * 媒体库变更事件 Flow
     * 当监听到变更时发出事件
     */
    fun getMediaStoreChanges(): Flow<MediaStoreChangeEvent>
}

/**
 * MediaStore 变更事件类型
 */
enum class MediaStoreChangeType {
    /** 有新文件添加或文件被修改 */
    CONTENT_CHANGED,
    /** 文件被删除 */
    CONTENT_DELETED,
    /** 未知变更 */
    UNKNOWN
}

/**
 * MediaStore 变更事件
 */
data class MediaStoreChangeEvent(
    val type: MediaStoreChangeType,
    val timestamp: Long = System.currentTimeMillis()
)
