package me.spica27.spicamusic.player.impl.utils

import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import me.spica27.spicamusic.common.entity.Song
import me.spica27.spicamusic.common.entity.getCoverUri

/**
 * Song 实体的扩展方法 - Player 模块专用
 */

fun Song.getSongUri(): Uri =
    if (path.startsWith("http://", true) || path.startsWith("https://", true)) {
        // WebDAV 远端歌曲：path 就是音频直链（mediaStoreId 为负数稳定哈希），
        // 认证头由 PlaybackService 挂的 WebDavDataSources 按 host 注入。
        path.toUri()
    } else {
        "content://media/external/audio/media/$mediaStoreId".toUri()
    }

fun Song.toMediaItem(): MediaItem =
    MediaItem.Builder().setMediaId(mediaStoreId.toString()).setUri(getSongUri())
        .setMimeType(mimeType)
        .setRequestMetadata(
            MediaItem.RequestMetadata.Builder()
                .setMediaUri(getSongUri()).build(),
        ).setMediaMetadata(
            MediaMetadata.Builder().setTitle(displayName).setDisplayTitle(displayName)
                .setArtist(artist)
                .setSubtitle(artist)
                .setExtras(Bundle().apply {
                    putLong("mediaStoreId", mediaStoreId)
                    putString("path", path)
                    putLong("size", size)
                    putInt("sampleRate", sampleRate)
                    putInt("bitRate", bitRate)
                    putInt("channels", channels)
                    putInt("digit", digit)
                    putString("waveformData", waveformData)
                    // 参考响度（ReplayGain 标签）：0 = 没有标签，播放时退回实时计量
                    putFloat("lufs", lufs ?: 0f)
                })
                .setDurationMs(duration).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setIsPlayable(true).setIsBrowsable(false).setArtworkUri(getCoverUri()).build(),
        )
        .setMimeType(mimeType)
        .build()
