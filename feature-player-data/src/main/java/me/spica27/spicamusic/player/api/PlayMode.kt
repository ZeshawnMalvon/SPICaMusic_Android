package me.spica27.spicamusic.player.api

import androidx.compose.runtime.Immutable

/**
 * 播放模式
 */
@Immutable
sealed class PlayMode(val name: String) {
    /**
     * 列表循环
     */
    data object LOOP : PlayMode("LOOP")

    /**
     * 单曲循环
     */
    data object LIST : PlayMode("LIST")

    /**
     * 随机播放
     */
    data object SHUFFLE : PlayMode("SHUFFLE")

    /**
     * 顺序播放：一首接一首往下放，到列表末尾停止（不循环）
     */
    data object SEQUENCE : PlayMode("SEQUENCE")

    companion object {
        fun from(string: String?): PlayMode =
            when (string) {
                LOOP.name -> LOOP
                LIST.name -> LIST
                SHUFFLE.name -> SHUFFLE
                SEQUENCE.name -> SEQUENCE
                else -> LOOP
            }
    }
}
