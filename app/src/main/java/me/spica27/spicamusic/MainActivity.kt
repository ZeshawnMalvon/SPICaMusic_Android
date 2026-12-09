package me.spica27.spicamusic

import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import me.jessyan.autosize.internal.CustomAdapt
import me.spica27.spicamusic.ui.AppScaffold
import me.spica27.spicamusic.ui.adaptive.CarMode
import me.spica27.spicamusic.ui.audioeffects.AudioEffectsViewModel
import timber.log.Timber

/**
 * 主 Activity
 */
class MainActivity :
    ComponentActivity(),
    CustomAdapt {
    private val audioEffectsViewModel by viewModels<AudioEffectsViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 启用边缘到边缘显示
        enableEdgeToEdge(
            statusBarStyle =
                SystemBarStyle.auto(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                ),
            navigationBarStyle =
                SystemBarStyle.auto(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                ),
        )

        setContent {
            AppScaffold()
        }
    }

    // ── 方控媒体键兜底 ──────────────────────────────────────────────
    // 部分车机 ROM 不走 AudioManager 全局派发，而是把方控媒体键当成普通
    // 窗口按键直接发给前台 Activity（标准路由下媒体键到不了窗口，两者互斥
    // 不会重复触发）。这里转交系统派发到 MediaSession，避免按键丢失。

    private fun isMediaControlKey(keyCode: Int): Boolean =
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_HEADSETHOOK,
            -> true
            else -> false
        }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent?,
    ): Boolean {
        if (event != null && isMediaControlKey(keyCode)) {
            Timber.tag("MediaButton").d("Activity.onKeyDown: code=%d repeat=%d", keyCode, event.repeatCount)
            getSystemService(AudioManager::class.java).dispatchMediaKeyEvent(event)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent?,
    ): Boolean {
        if (event != null && isMediaControlKey(keyCode)) {
            Timber.tag("MediaButton").d("Activity.onKeyUp: code=%d", keyCode)
            getSystemService(AudioManager::class.java).dispatchMediaKeyEvent(event)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun isBaseOnWidth(): Boolean = true

    /**
     * 设计稿基准尺寸（dp），按设备分档：
     * - 手机 375dp：沿用原设计稿，视觉不变。
     * - 车机 / 大屏 720dp：1440x1920@182PPI 的竖屏车机若仍按 375dp 缩放，
     *   AutoSize 会把 density 拉到 1440/375≈3.84（系统约 1.14），元素物理尺寸
     *   被放大到手机的 3 倍多，一屏放不下几项；换成 720dp 稿后 density≈2.0，
     *   物理放大约 1.8 倍，适合驾驶时远距离观看。
     *
     * 判定走 [CarMode.isLargeScreen]（系统原始 density），不受 AutoSize 自身影响。
     */
    override fun getSizeInDp(): Float = if (CarMode.isLargeScreen) 720f else 375f
}
