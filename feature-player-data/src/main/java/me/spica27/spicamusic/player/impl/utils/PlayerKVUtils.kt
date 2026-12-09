package me.spica27.spicamusic.player.impl.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.WorkerThread
import androidx.core.content.edit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.player.api.PlayMode
import me.spica27.spicamusic.storage.api.ISongRepository
import org.koin.java.KoinJavaComponent.getKoin

class PlayerKVUtils(
    context: Context,
) {
    private val sharedPreferences = context.getSharedPreferences("player", Context.MODE_PRIVATE)

    private val songRepository = getKoin().get<ISongRepository>()

    companion object {
      private const val KEY_HISTORY_IDS = "history_ids"
      private const val KEY_LAST_MEDIA_ID = "last_media_id"
      private const val KEY_LAST_POSITION_MS = "last_position_ms"
      private const val KEY_PLAY_MODE = "play_mode"
      private const val KEY_PLAYBACK_SPEED = "playback_speed"
      private const val KEY_RESUME_ON_START = "resume_on_start"

      /** 倍速上下限，与 AudioTrack 缓冲策略的上限保持一致。 */
      const val MIN_SPEED = 0.5f
      const val MAX_SPEED = 2.0f
    }

    /**
     * 历史播放的id
     */
    fun setHistoryIds(ids: List<Long>) {
        sharedPreferences.edit { putString("history_ids", ids.joinToString(",")) }
    }

    /**
     * 获取历史播放歌曲列表
     * 使用批量查询优化，避免 N+1 问题
     */
    @WorkerThread
    suspend fun getHistoryItems(): List<Song> {
        val ids = getHistoryIds()
        if (ids.isEmpty()) return emptyList()
        
        // 使用批量查询而非循环单独查询
        val songs = songRepository.getSongsByMediaStoreIds(ids)
        
        // 按历史顺序返回结果
        val songMap = songs.associateBy { it.mediaStoreId }
        return ids.mapNotNull { songMap[it] }
    }

    /**
     * 获取历史播放的id
     */
    fun getHistoryIds(): List<Long> {
        val ids = sharedPreferences.getString(KEY_HISTORY_IDS, "")
        return ids?.split(",")?.mapNotNull { it.toLongOrNull() } ?: emptyList()
    }

    /**
     * 记忆播放：保存上次正在播放的歌曲与歌曲内进度。
     * 周期性调用（播放中每 5 秒）+ 暂停/切歌/seek 时即时调用，进程被杀也能恢复。
     */
    fun setLastPlayback(mediaId: String, positionMs: Long) {
        sharedPreferences.edit {
            putString(KEY_LAST_MEDIA_ID, mediaId)
            putLong(KEY_LAST_POSITION_MS, positionMs.coerceAtLeast(0L))
        }
    }

    /** 上次播放的歌曲 mediaId，无记录返回 null */
    fun getLastMediaId(): String? = sharedPreferences.getString(KEY_LAST_MEDIA_ID, null)

    /** 上次播放的歌曲内进度，无记录返回 0 */
    fun getLastPositionMs(): Long = sharedPreferences.getLong(KEY_LAST_POSITION_MS, 0L)

    /**
     * 播放模式
     */
    fun setPlayMode(mode: String) {
        sharedPreferences.edit { putString(KEY_PLAY_MODE, mode) }
    }

    /**
     * 获取播放模式
     */
    fun getPlayMode(): String = sharedPreferences.getString(KEY_PLAY_MODE, null) ?: PlayMode.LOOP.name

    fun getPlayModeFlow(): Flow<PlayMode> =
        callbackFlow {
            val listener =
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == KEY_PLAY_MODE) {
                        trySend(parsePlayMode(getPlayMode()))
                    }
                }
            if (sharedPreferences.contains(KEY_PLAY_MODE)) {
                trySend(parsePlayMode(getPlayMode()))
            }
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
            awaitClose { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }.buffer(Channel.CONFLATED)  // 使用 CONFLATED 替代 UNLIMITED，只保留最新值

    private fun parsePlayMode(mode: String): PlayMode =
        when (mode) {
            "LOOP" -> PlayMode.LOOP
            "SHUFFLE" -> PlayMode.SHUFFLE
            "SEQUENCE" -> PlayMode.SEQUENCE
            else -> PlayMode.LIST
        }

    // ==================== 倍速 ====================

    /** 播放速度，0.5x ~ 2.0x，默认 1.0x。 */
    fun getPlaybackSpeed(): Float =
        sharedPreferences.getFloat(KEY_PLAYBACK_SPEED, 1f).coerceIn(MIN_SPEED, MAX_SPEED)

    fun setPlaybackSpeed(speed: Float) {
        sharedPreferences.edit { putFloat(KEY_PLAYBACK_SPEED, speed.coerceIn(MIN_SPEED, MAX_SPEED)) }
    }

    fun getPlaybackSpeedFlow(): Flow<Float> =
        callbackFlow {
            trySend(getPlaybackSpeed())
            val listener =
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == KEY_PLAYBACK_SPEED) trySend(getPlaybackSpeed())
                }
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
            awaitClose { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }.buffer(Channel.CONFLATED)

    // ==================== 记忆播放：启动后自动继续 ====================

    fun getResumeOnStart(): Boolean = sharedPreferences.getBoolean(KEY_RESUME_ON_START, false)

    fun setResumeOnStart(enabled: Boolean) {
        sharedPreferences.edit { putBoolean(KEY_RESUME_ON_START, enabled) }
    }

    fun getResumeOnStartFlow(): Flow<Boolean> =
        callbackFlow {
            trySend(getResumeOnStart())
            val listener =
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == KEY_RESUME_ON_START) trySend(getResumeOnStart())
                }
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
            awaitClose { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }.buffer(Channel.CONFLATED)
}
