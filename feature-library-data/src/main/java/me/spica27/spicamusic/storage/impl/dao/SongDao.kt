package me.spica27.spicamusic.storage.impl.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Query
import androidx.room.RewriteQueriesToDropUnusedColumns
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import me.spica27.spicamusic.storage.impl.entity.SongEntity

@Dao
interface SongDao {
    @Query("UPDATE song SET `like` = (CASE WHEN `like` == 1 THEN 0 ELSE 1 END) WHERE (songId == :id)")
    suspend fun toggleLike(id: Long)

    @Query("UPDATE song SET `like` = (CASE WHEN `like` == 1 THEN 0 ELSE 1 END) WHERE (mediaStoreId == :mediaStoreId)")
    suspend fun toggleLikeByMediaStoreId(mediaStoreId: Long)

    @Query("UPDATE song SET `like` = :like WHERE( songId == :id)")
    suspend fun likeSongs(id: Long, like: Boolean)

    @Query("UPDATE song SET `like` = :like WHERE( songId IN (:ids))")
    suspend fun likeSongs(ids: List<Long>, like: Boolean)

    @Query("UPDATE song SET `like` = :like WHERE( mediaStoreId IN (:mediaStoreIds))")
    suspend fun likeSongsByMediaStoreIds(mediaStoreIds: List<Long>, like: Boolean)

    @Query("SELECT * FROM song WHERE displayName LIKE '%' ||:name|| '%' OR artist LIKE '%' ||:name|| '%'")
    fun getsSongsFromName(name: String): Flow<List<SongEntity>>

    @Query("SELECT * FROM song WHERE displayName LIKE '%' ||:name|| '%' OR artist LIKE '%' ||:name|| '%' AND (isIgnore == 0)")
    fun getsSongsFromNameSync(name: String): List<SongEntity>

    @Query("SELECT * FROM song WHERE songId == :id")
    fun getSongWithId(id: Long): SongEntity?

    @Query("SELECT * FROM song WHERE mediaStoreId == :id")
    fun getSongWithMediaStoreId(id: Long): SongEntity?

    @Query("UPDATE song SET waveformData = :waveformData WHERE mediaStoreId == :mediaStoreId")
    suspend fun updateWaveformDataByMediaStoreId(mediaStoreId: Long, waveformData: String)

    @Query("SELECT COALESCE(`like`, 0) FROM song WHERE mediaStoreId == :mediaStoreId")
    fun getSongLikeFlowWithMediaId(mediaStoreId: Long): Flow<Int>

    @Query("SELECT * FROM song WHERE mediaStoreId == :id AND (isIgnore == 0)")
    fun getSongFlowWithMediaStoreId(id: Long): Flow<SongEntity?>

    /**
     * 批量根据 MediaStore ID 获取歌曲
     * 用于解决 N+1 查询问题
     */
    @Query("SELECT * FROM song WHERE mediaStoreId IN (:ids) AND (isIgnore == 0)")
    suspend fun getSongsByMediaStoreIds(ids: List<Long>): List<SongEntity>

    @Query("SELECT * FROM song WHERE songId == :id")
    fun getSongFlowWithId(id: Long): Flow<SongEntity?>

    @Query("SELECT `like` FROM song WHERE songId == :id")
    fun getSongIsLikeFlowWithId(id: Long): Flow<Int>

    @Query("SELECT * FROM song WHERE (isIgnore == 0)")
    fun getAll(): Flow<List<SongEntity>>

    @Query("SELECT * FROM song WHERE (isIgnore == 0) LIMIT :limit")
    fun getAllLimited(limit: Int): Flow<List<SongEntity>>

    @Query("SELECT COUNT(*) FROM song WHERE isIgnore == 0")
    fun getSongsCountFlow(): Flow<Int>

    @Query("SELECT * FROM song WHERE (isIgnore == 0)")
    fun getAllSync(): List<SongEntity>

    @Query("SELECT * FROM song WHERE `like` == 1")
    fun getAllLikeSong(): Flow<List<SongEntity>>

    @Query("SELECT * FROM song WHERE `like` == 1 LIMIT 10")
    fun getAllLikeSong10(): Flow<List<SongEntity>>

    @Query("SELECT * FROM song WHERE mediaStoreId NOT IN (SELECT mediaId FROM playlistsongcrossref WHERE playlistId = :playlistId) AND (isIgnore == 0)")
    fun getSongsNotInPlayListFlow(playlistId: Long): Flow<List<SongEntity>>

    @Query("SELECT * FROM song WHERE mediaStoreId NOT IN (SELECT mediaId FROM playlistsongcrossref WHERE playlistId = :playlistId) AND (isIgnore == 0)")
    fun getSongsNotInPlayList(playlistId: Long): List<SongEntity>

    // 改读按歌聚合的 SongPlayStat（每首歌一行），去掉对整张 PlayHistory 的
    // GROUP BY 全表扫描——成本从 O(播放事件数) 降到 O(曲库大小)，不随历史累计变慢。
    @RewriteQueriesToDropUnusedColumns
    @Query(
        """
        SELECT s.*, COALESCE(sps.playCount, 0) as play_count
        FROM song s
        LEFT JOIN SongPlayStat sps ON s.mediaStoreId = sps.mediaId
        WHERE s.isIgnore == 0
        ORDER BY play_count DESC
    """
    )
    fun getOftenListenSongs(): Flow<List<SongEntity>>

    @RewriteQueriesToDropUnusedColumns
    @Query(
        """
        SELECT s.*, COALESCE(sps.playCount, 0) as play_count
        FROM song s
        LEFT JOIN SongPlayStat sps ON s.mediaStoreId = sps.mediaId
        WHERE s.isIgnore == 0
        ORDER BY play_count DESC
        LIMIT 10
    """
    )
    fun getOftenListenSong10(): Flow<List<SongEntity>>

    // ===== 扫描写入 =====

    /**
     * 增量扫描判断所需的最少字段，以及 upsert 时要保留的用户状态
     */
    data class SongScanInfo(
        val songId: Long,
        val mediaStoreId: Long,
        val albumId: Long?,
        val dateModified: Long,
        val size: Long,
        val tagVersion: Int,
        val waveformData: String?,
        val like: Boolean,
        val isIgnore: Boolean,
        val isImported: Boolean,
        val sort: Int,
        val lufs: Float?,
    )

    @Query(
        "SELECT songId, mediaStoreId, albumId, dateModified, size, tagVersion, waveformData, `like`, isIgnore, isImported, sort, lufs FROM song",
    )
    suspend fun getAllScanInfo(): List<SongScanInfo>

    @Query(
        "SELECT songId, mediaStoreId, albumId, dateModified, size, tagVersion, waveformData, `like`, isIgnore, isImported, sort, lufs " +
            "FROM song WHERE mediaStoreId IN (:mediaStoreIds)",
    )
    suspend fun getScanInfoByMediaStoreIds(mediaStoreIds: List<Long>): List<SongScanInfo>

    /** 标签编辑页取原始多值字段用；单曲，不走整表投影 */
    @Query("SELECT * FROM song WHERE mediaStoreId = :mediaStoreId LIMIT 1")
    suspend fun getEntityByMediaStoreId(mediaStoreId: Long): SongEntity?

    /**
     * 只取本地曲库的 MediaStore id：失效检测用不到其余列。
     * 全字段投影会把每首的 waveformData（TEXT）一起读进内存，几千首就是数 MB 的临时对象。
     */
    @Query("SELECT mediaStoreId FROM song WHERE mediaStoreId > 0")
    suspend fun getLocalMediaStoreIds(): List<Long>

    // ── 参考响度（ReplayGain 标签） ─────────────────────────────────

    /**
     * 写入参考响度（LUFS）。标签里的值在扫描 / 同步时解析，远端曲目由标签嗅探补写；
     * 再也没有"整曲预分析"这条路径，这里只负责落库。
     */
    @Query("UPDATE song SET lufs = :lufs WHERE mediaStoreId = :mediaStoreId")
    suspend fun updateLufsByMediaStoreId(mediaStoreId: Long, lufs: Float)

    @Query("SELECT lufs FROM song WHERE mediaStoreId = :mediaStoreId LIMIT 1")
    suspend fun getLufsByMediaStoreId(mediaStoreId: Long): Float?

    /** 还没有参考响度的远端行（只取定位字段，省掉 waveform 之类的长文本）。 */
    @Query(
        "SELECT mediaStoreId, path FROM song WHERE lufs IS NULL AND isIgnore = 0 " +
            "AND mediaStoreId < 0 ORDER BY songId",
    )
    suspend fun getRemoteLufsTargets(): List<RemoteLufsTarget>

    data class RemoteLufsTarget(
        val mediaStoreId: Long,
        val path: String,
    )

    /**
     * 远端行的 (id, 参考响度, 标题, 地址) 轻量投影：响度自检统计用。
     *
     * 不能直接拿 `getRemoteSongs()`：那会把每首的 waveformData（TEXT）一起读进来，
     * 几千首只为数一个 NULL 不值当。
     */
    @Query(
        "SELECT mediaStoreId, lufs, displayName, path, codec FROM song " +
            "WHERE mediaStoreId < 0 AND isIgnore = 0 ORDER BY songId",
    )
    suspend fun getRemoteLufsRows(): List<RemoteLufsRow>

    data class RemoteLufsRow(
        val mediaStoreId: Long,
        val lufs: Float?,
        val displayName: String,
        val path: String,
        val codec: String,
    )

    @Query("SELECT EXISTS(SELECT 1 FROM song WHERE tagVersion < :tagVersion)")
    suspend fun hasStaleTags(tagVersion: Int): Boolean

    /**
     * 按 songId 主键 upsert（新歌 songId = 0 时插入）。
     * 不能改成 REPLACE：REPLACE 先删旧行，会级联删除这首歌的艺人关系
     */
    @Upsert
    suspend fun upsertSongs(songs: List<SongEntity>)

    @Query("DELETE FROM song WHERE mediaStoreId IN (:mediaStoreIds)")
    suspend fun deleteSongsByMediaStoreIds(mediaStoreIds: List<Long>)

    // ── WebDAV 远端歌曲（mediaStoreId 为负数稳定哈希） ──────────────────

    @Query("SELECT * FROM song WHERE mediaStoreId < 0")
    suspend fun getRemoteSongs(): List<SongEntity>

    /**
     * 远端行的轻量投影：只取定位字段。
     *
     * 判归属 / 删库 / 预热封面只需要 id 和地址，而 [getRemoteSongs] 会把每首的
     * waveformData 一起读进内存（几千首就是几 MB 的临时对象），启动对账时没必要。
     */
    @Query("SELECT mediaStoreId, path FROM song WHERE mediaStoreId < 0")
    suspend fun getRemoteRows(): List<RemoteRow>

    data class RemoteRow(
        val mediaStoreId: Long,
        val path: String,
    )

    /** 按 mediaStoreId 取一行（远端歌的歌词读取要拿 path 拼地址）。 */
    @Query("SELECT * FROM song WHERE mediaStoreId = :mediaStoreId LIMIT 1")
    suspend fun getSongByMediaStoreId(mediaStoreId: Long): SongEntity?

    @Query("UPDATE song SET duration = :durationMs WHERE mediaStoreId == :mediaStoreId AND mediaStoreId < 0")
    suspend fun updateDurationByMediaStoreId(mediaStoreId: Long, durationMs: Long)

    /**
     * 这批 mediaStoreId 里哪些真的在曲库中。
     *
     * 远端歌单 / 收藏 / 历史里可能引用到没进过曲目表（或被扫描规则过滤掉）的歌，
     * 直接写进歌单会变成点不开的空行，所以先过滤一遍。
     */
    @Query("SELECT mediaStoreId FROM song WHERE mediaStoreId IN (:mediaStoreIds)")
    suspend fun filterExistingMediaIds(mediaStoreIds: List<Long>): List<Long>

    /** 服务器端「收藏」→ 本地「喜欢」。只加不减：不覆盖用户本地点过的赞。 */
    @Query("UPDATE song SET like = 1 WHERE mediaStoreId IN (:mediaStoreIds)")
    suspend fun markLikeByMediaStoreIds(mediaStoreIds: List<Long>)

    /** 明确导入的歌曲不受扫描规则过滤 */
    @Query("UPDATE song SET isImported = 1 WHERE songId = :songId")
    suspend fun markImported(songId: Long)

    @Query("SELECT * FROM song WHERE songId IN (SELECT songId FROM song ORDER BY RANDOM() LIMIT 15) AND (isIgnore == 0)")
    fun randomSong(): Flow<List<SongEntity>>

    /** 随机取 [limit] 首歌曲，不含已忽略 */
    @Query("SELECT * FROM song WHERE isIgnore == 0 ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomSongs(limit: Int): List<SongEntity>

    /** 随机取 [limit] 首歌曲，排除 [excludeIds] 中的 mediaStoreId，不含已忽略 */
    @Query("SELECT * FROM song WHERE mediaStoreId NOT IN (:excludeIds) AND isIgnore == 0 ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomSongsExcluding(excludeIds: List<Long>, limit: Int): List<SongEntity>

    @Query("SELECT * FROM song WHERE isIgnore == 1")
    fun getIgnoreSongsFlow(): Flow<List<SongEntity>>

    @Query("SELECT COUNT(*) FROM song WHERE isIgnore == 1")
    fun getIgnoredSongsCountFlow(): Flow<Int>

    @Query("SELECT * FROM song WHERE isIgnore == 1")
    fun getIgnoreSongs(): List<SongEntity>

    @Query("UPDATE song SET isIgnore = :isIgnore WHERE songId == :id")
    fun ignore(id: Long, isIgnore: Boolean)


    @Query("UPDATE song SET isIgnore = :isIgnore WHERE mediaStoreId == :mediaStoreId")
    fun ignoreByMediaStoreId(mediaStoreId: Long, isIgnore: Boolean)

    @Query("UPDATE song SET isIgnore = :isIgnore WHERE songId IN (:ids)")
    fun ignoreSongs(ids: List<Long>,isIgnore: Boolean)

    @Query("UPDATE song SET isIgnore = :isIgnore WHERE mediaStoreId IN (:mediaStoreIds)")
    fun ignoreSongsByMediaStoreIds(mediaStoreIds: List<Long>, isIgnore: Boolean)

    /**
     * 搜索歌曲（关键词匹配）
     * 注意：排序需要在应用层处理
     */
    @Query(
        """
        SELECT * FROM song 
        WHERE (displayName LIKE '%' || :keyword || '%' OR artist LIKE '%' || :keyword || '%')
        AND (:excludeIgnored = 0 OR isIgnore == 0)
        AND (:onlyLiked = 0 OR `like` == 1)
    """
    )
    fun searchSongs(
        keyword: String,
        onlyLiked: Int = 0,
        excludeIgnored: Int = 1
    ): Flow<List<SongEntity>>

    @Query(
        """
        SELECT * FROM song 
        WHERE (displayName LIKE '%' || :keyword || '%' OR artist LIKE '%' || :keyword || '%')
        AND (:excludeIgnored = 0 OR isIgnore == 0)
        AND (:onlyLiked = 0 OR `like` == 1)
    """
    )
    fun searchSongsSync(
        keyword: String,
        onlyLiked: Int = 0,
        excludeIgnored: Int = 1
    ): List<SongEntity>

    /**
     * 获取按 sortName 分组的歌曲（用于搜索页面分组展示）
     * 在数据库层面按 sortName 分组并排序
     * @param keyword 模糊查询关键字（可选），搜索歌曲名称、艺术家
     */
    @Query(
        """
        SELECT * FROM song 
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY 
            CASE 
                WHEN sortName = '#' THEN 1
                ELSE 0
            END,
            sortName ASC,
            displayName COLLATE NOCASE ASC
    """
    )
    fun getSongsGroupedBySortName(keyword: String? = null): Flow<List<SongEntity>>

    @Query(
        """
        SELECT * FROM song 
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY 
            CASE 
                WHEN sortName = '#' THEN 1
                ELSE 0
            END,
            sortName ASC,
            displayName COLLATE NOCASE ASC
    """
    )
    suspend fun getSongsGroupedBySortNameSync(keyword: String? = null): List<SongEntity>

    // ===== 分页查询 =====

    /**
     * 分页获取歌曲（支持关键词过滤）
     * 用于 AllSongsScreen 和 SongPickerSheet
     */
    @Query(
        """
        SELECT * FROM song 
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY displayName COLLATE NOCASE ASC
    """
    )
    fun getFilteredSongsPaging(keyword: String? = null): PagingSource<Int, SongEntity>

    /**
     * 分页获取歌曲（按 sortName 排序，用于 SearchPage 分组）
     * 匹配歌名、歌手和专辑，与搜索框提示文案一致
     */
    @Query(
        """
        SELECT * FROM song
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%'
            OR artist LIKE '%' || :keyword || '%'
            OR album LIKE '%' || :keyword || '%'
        )
        ORDER BY 
            CASE 
                WHEN sortName = '#' THEN 1
                ELSE 0
            END,
            sortName ASC,
            displayName COLLATE NOCASE ASC
    """
    )
    fun getSongsBySortNamePaging(keyword: String? = null): PagingSource<Int, SongEntity>

    /**
     * 获取所有符合条件的歌曲 ID（用于全选功能）
     */
    @Query(
        """
        SELECT songId FROM song 
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    suspend fun getFilteredSongIds(keyword: String? = null): List<Long>

    /**
     * 获取所有符合条件的歌曲 ID（用于全选功能）
     */
    @Query(
        """
        SELECT mediaStoreId FROM song 
        WHERE isIgnore == 0
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    suspend fun getFilteredMediaStoreIds(keyword: String? = null): List<Long>

    // ===== 歌曲选择器分页查询（排除指定歌单已有歌曲） =====

    /**
     * 分页获取不在指定歌单中的歌曲（支持关键词过滤）
     * 用于 SongPickerSheet
     */
    @Query(
        """
        SELECT * FROM song 
        WHERE isIgnore == 0
        AND mediaStoreId NOT IN (SELECT mediaId FROM playlistsongcrossref WHERE playlistId = :playlistId)
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY displayName COLLATE NOCASE ASC
    """
    )
    fun getSongsNotInPlaylistPaging(
        playlistId: Long,
        keyword: String? = null,
    ): PagingSource<Int, SongEntity>

    /**
     * 获取不在指定歌单中的符合条件歌曲总数（条件须与 [getSongsNotInPlaylistPaging] 一致）
     * 歌单条目的 mediaId 存的是 MediaStore ID，要与 mediaStoreId 比较，不能用 songId
     */
    @Query(
        """
        SELECT COUNT(*) FROM song
        WHERE isIgnore == 0
        AND mediaStoreId NOT IN (SELECT mediaId FROM playlistsongcrossref WHERE playlistId = :playlistId)
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    fun countSongsNotInPlaylist(
        playlistId: Long,
        keyword: String? = null,
    ): Flow<Int>

    /**
     * 获取不在指定歌单中的所有符合条件歌曲 ID（用于全选）
     */
    @Query(
        """
        SELECT mediaStoreId FROM song 
        WHERE isIgnore == 0
        AND mediaStoreId NOT IN (SELECT mediaId FROM playlistsongcrossref WHERE playlistId = :playlistId)
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%' 
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    suspend fun getSongIdsNotInPlaylist(
        playlistId: Long,
        keyword: String? = null,
    ): List<Long>

    // ===== 收藏歌曲分页查询 =====

    /**
     * 分页获取喜欢的歌曲（支持关键词过滤）
     */
    @Query(
        """
        SELECT * FROM song
        WHERE `like` == 1
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%'
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY displayName COLLATE NOCASE ASC
    """
    )
    fun getLikeSongsPaging(keyword: String? = null): PagingSource<Int, SongEntity>

    /**
     * 获取喜欢的歌曲总数（支持关键词过滤）
     */
    @Query(
        """
        SELECT COUNT(*) FROM song
        WHERE `like` == 1
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%'
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    fun countLikeSongs(keyword: String? = null): Flow<Int>

    /**
     * 获取所有喜欢的歌曲 ID（用于全选）
     */
    @Query(
        """
        SELECT songId FROM song
        WHERE `like` == 1
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%'
            OR artist LIKE '%' || :keyword || '%'
        )
    """
    )
    suspend fun getLikeSongIds(keyword: String? = null): List<Long>

    /**
     * 获取所有喜欢的歌曲 mediaStoreId（用于播放）
     */
    @Query(
        """
        SELECT mediaStoreId FROM song
        WHERE `like` == 1
        AND (
            :keyword IS NULL OR :keyword = ''
            OR displayName LIKE '%' || :keyword || '%'
            OR artist LIKE '%' || :keyword || '%'
        )
        ORDER BY displayName COLLATE NOCASE ASC
    """,
    )
    suspend fun getLikeMediaStoreIds(keyword: String? = null): List<Long>
}
