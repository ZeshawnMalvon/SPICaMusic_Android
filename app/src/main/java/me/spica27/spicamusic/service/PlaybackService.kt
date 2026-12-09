package me.spica27.spicamusic.service

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import me.spica27.spicamusic.dsp.InteractiveAudioTrackBufferSizeProvider
import me.spica27.spicamusic.player.api.IMusicPlayer
import me.spica27.spicamusic.player.impl.utils.MediaLibrary
import me.spica27.spicamusic.service.webdav.WebDavDataSources
import me.spica27.spicamusic.storage.impl.webdav.WebDavClient
import me.spica27.spicamusic.storage.impl.webdav.WebDavLibrary
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * 媒体播放后台服务
 * 使用 Media3 MediaLibraryService 实现后台播放
 * 通过 Rust/OxiMedia 引擎进行频谱分析、EQ 和响度处理
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {
    private companion object {
        /** 同一跳转键 DOWN→UP 事件的去重窗口（毫秒）。 */
        const val MEDIA_BUTTON_DEDUPE_MS = 700L

        /** 连续失败自动跳过的上限，防止整个列表都不可播时无限跳。 */
        const val MAX_AUTO_SKIP = 5
    }

    private val player: IMusicPlayer by inject()

    /** WebDAV 远端曲库桥：播放远端歌时学习真实时长回写曲库。 */
    private val webDavLibrary: WebDavLibrary by inject()

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 播放错误：连续失败计数与去重键。 */
    private var lastErrorMediaId: String? = null
    private var consecutiveErrorCount = 0

    private var mediaSession: MediaLibrarySession? = null
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var notificationProvider: SpicaNotificationProvider

    // 服务级别的协程作用域
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(ExperimentalApi::class)
    override fun onCreate() {
        super.onCreate()
        notificationProvider = SpicaNotificationProvider(this)
        setMediaNotificationProvider(notificationProvider)
        // 创建自定义渲染器工厂，在公共 PCM 输出层接入 Rust/OxiMedia 引擎。
        val renderersFactory =
            object : DefaultRenderersFactory(this) {
                init {
                    setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
                }

                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink =
                    player.wrapAudioSink(
                        DefaultAudioSink
                            .Builder(context)
                            .setEnableFloatOutput(true)
                            .setEnableAudioOutputPlaybackParameters(true)
                            .setAudioOutputProvider(
                                AudioTrackAudioOutputProvider
                                    .Builder(context)
                                    // 倍速上限与缓冲策略必须一致，否则加速时 AudioTrack 缓冲会欠载。
                                    .setMaxPlaybackSpeed(InteractiveAudioTrackBufferSizeProvider.MAX_PLAYBACK_SPEED)
                                    .setAudioTrackBufferSizeProvider(InteractiveAudioTrackBufferSizeProvider())
                                    .build(),
                            ).build(),
                    )
            }
        exoPlayer =
            ExoPlayer
                .Builder(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        createAttributionContext("audioPlayback")
                    } else {
                        this
                    },
                    renderersFactory,
                ).setWakeMode(C.WAKE_MODE_LOCAL)
                // 播过 3 秒后「上一曲」先回本曲开头（默认实现是无穷大 = 永远跳上一首）
                .setMaxSeekToPreviousPositionMs(3_000L)
                .experimentalSetDynamicSchedulingEnabled(false)
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
                        .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_ALL)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true,
                ).setUsePlatformDiagnostics(false)
                // WebDAV：http(s) 走 OkHttp 数据源（补认证头 + 可选缓存路由），
                // 本地 content:// / file:// 由 DefaultDataSource 原样处理。
                .setMediaSourceFactory(DefaultMediaSourceFactory(WebDavDataSources.factory(this)))
                .build()

        // 远端歌曲 PROPFIND 拿不到时长：播放 READY 后把 ExoPlayer 解析出的真实值
        // 学进 WebDavLibrary（学习表 + 曲库回写），列表不再长期显示 0:00。
        exoPlayer.addListener(
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState != Player.STATE_READY) return
                    val item = exoPlayer.currentMediaItem ?: return
                    val uri =
                        item.requestMetadata.mediaUri?.toString()
                            ?: item.localConfiguration?.uri?.toString()
                            ?: return
                    val mediaStoreId = item.mediaId.toLongOrNull() ?: return
                    val ms = exoPlayer.duration
                    if (WebDavClient.isRemoteId(mediaStoreId) && ms > 0) {
                        serviceScope.launch { runCatching { webDavLibrary.learnDuration(mediaStoreId, uri, ms) } }
                    }
                }

                // 播放失败此前完全静默：WebDAV 断网 / 服务器掉线 / 本地文件被删时，
                // 界面停在原地既不提示也不跳下一首，用户只会认为播放器坏了。
                override fun onPlayerError(error: PlaybackException) {
                    handlePlayerError(error)
                }
            },
        )

        mediaSession =
            MediaLibrarySession
                .Builder(
                    this,
                    exoPlayer,
                    object : MediaLibrarySession.Callback {
                        // 方控/耳机媒体键：显式翻译标准键码。部分车机 ROM 的派发
                        // 不经 Media3 默认翻译，或只送 DOWN / 只送 UP；这里统一
                        // 「首个有效事件立即动作（跳转键吃 DOWN、切换键 DOWN/UP 都能触发），
                        // 同键的配对事件在去重窗口内吞掉」，未匹配的按键交给默认实现。
                        private var lastKeyCode = 0
                        private var lastDownEventTime = 0L

                        override fun onMediaButtonEvent(
                            session: MediaSession,
                            controller: MediaSession.ControllerInfo,
                            intent: Intent,
                        ): Boolean {
                            val event =
                                @Suppress("DEPRECATION")
                                intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                            if (event == null) {
                                return super.onMediaButtonEvent(session, controller, intent)
                            }
                            Timber
                                .tag("MediaButton")
                                .d("onMediaButtonEvent: code=%d action=%d repeat=%d", event.keyCode, event.action, event.repeatCount)
                            val handled: Boolean? =
                                when (event.keyCode) {
                                    KeyEvent.KEYCODE_MEDIA_PLAY ->
                                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                                            if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
                                            exoPlayer.play()
                                            true
                                        } else {
                                            null
                                        }

                                    KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP ->
                                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                                            exoPlayer.pause()
                                            true
                                        } else {
                                            null
                                        }

                                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK ->
                                        // DOWN 立即切换（兼容只发 DOWN 的 ROM）；
                                        // UP 在窗口内视为配对事件吞掉，孤立 UP（只发 UP 的 ROM）也切换
                                        if (event.action == KeyEvent.ACTION_DOWN) {
                                            if (event.repeatCount == 0) {
                                                togglePlayPause()
                                                lastKeyCode = event.keyCode
                                                lastDownEventTime = event.eventTime
                                            }
                                            true
                                        } else if (lastKeyCode == event.keyCode &&
                                            event.eventTime - lastDownEventTime <= MEDIA_BUTTON_DEDUPE_MS
                                        ) {
                                            true
                                        } else {
                                            togglePlayPause()
                                            true
                                        }

                                    KeyEvent.KEYCODE_MEDIA_NEXT,
                                    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                                    KeyEvent.KEYCODE_MEDIA_REWIND,
                                    -> {
                                        if (event.action == KeyEvent.ACTION_DOWN) {
                                            if (event.repeatCount == 0) {
                                                applySkip(event.keyCode)
                                                lastKeyCode = event.keyCode
                                                lastDownEventTime = event.eventTime
                                            }
                                            // 长按重复事件直接吞掉，避免连续跳转
                                            true
                                        } else {
                                            // ACTION_UP：刚处理过同键 DOWN 就吞掉；否则视为只送 UP 的 ROM
                                            if (lastKeyCode == event.keyCode &&
                                                event.eventTime - lastDownEventTime <= MEDIA_BUTTON_DEDUPE_MS
                                            ) {
                                                true
                                            } else {
                                                applySkip(event.keyCode)
                                                true
                                            }
                                        }
                                    }

                                    else -> null
                                }
                            if (handled != null) return handled
                            Timber.tag("MediaButton").d("未匹配键码 %d，交给默认实现", event.keyCode)
                            return super.onMediaButtonEvent(session, controller, intent)
                        }

                        private fun togglePlayPause() {
                            if (exoPlayer.isPlaying) {
                                exoPlayer.pause()
                            } else {
                                // 服务重启后可能处于 IDLE，先 prepare 再播（音量淡入由播放器侧统一做）
                                if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
                                exoPlayer.play()
                            }
                        }

                        private fun applySkip(keyCode: Int) {
                            when (keyCode) {
                                KeyEvent.KEYCODE_MEDIA_NEXT -> exoPlayer.seekToNextMediaItem()
                                KeyEvent.KEYCODE_MEDIA_PREVIOUS ->
                                    // 播过 3 秒先回本曲开头，再按一次才跳上一首
                                    if (exoPlayer.currentPosition > 3_000L) {
                                        exoPlayer.seekTo(0)
                                    } else {
                                        exoPlayer.seekToPreviousMediaItem()
                                    }
                                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> exoPlayer.seekForward()
                                KeyEvent.KEYCODE_MEDIA_REWIND -> exoPlayer.seekBack()
                            }
                        }

                        override fun onGetLibraryRoot(
                            session: MediaLibrarySession,
                            browser: MediaSession.ControllerInfo,
                            params: LibraryParams?,
                        ): ListenableFuture<LibraryResult<MediaItem>> =
                            Futures.immediateFuture(
                                LibraryResult.ofItem(
                                    MediaItem
                                        .Builder()
                                        .setMediaId(MediaLibrary.ROOT)
                                        .setMediaMetadata(
                                            MediaMetadata
                                                .Builder()
                                                .setIsBrowsable(true)
                                                .setIsPlayable(false)
                                                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                                .build(),
                                        ).build(),
                                    params,
                                ),
                            )

                        override fun onGetItem(
                            session: MediaLibrarySession,
                            browser: MediaSession.ControllerInfo,
                            mediaId: String,
                        ): ListenableFuture<LibraryResult<MediaItem>> {
                            Timber.tag("PlaybackService").d("onGetItem: mediaId=$mediaId")
                            return serviceScope.future {
                                val item = MediaLibrary.getItem(mediaId)
                                if (item != null) {
                                    Timber
                                        .tag("PlaybackService")
                                        .d("onGetItem: Found item ${item.mediaMetadata.title}")
                                    LibraryResult.ofItem(item, null)
                                } else {
                                    Timber
                                        .tag("PlaybackService")
                                        .e("onGetItem: Item not found for mediaId=$mediaId")
                                    LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                                }
                            }
                        }

                        override fun onGetChildren(
                            session: MediaLibrarySession,
                            browser: MediaSession.ControllerInfo,
                            parentId: String,
                            page: Int,
                            pageSize: Int,
                            params: LibraryParams?,
                        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
                            serviceScope.future {
                                val children = MediaLibrary.getChildren(parentId)
                                LibraryResult.ofItemList(children, params)
                            }

//                        override fun onPlaybackResumption(
//                            session: MediaSession,
//                            controller: MediaSession.ControllerInfo,
//                        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
//                            Timber.tag("PlaybackService").d("onPlaybackResumption called")
//                            // 从播放历史恢复最后播放的歌曲列表
//                            val items = MediaLibrary.getChildren(MediaLibrary.ALL_SONGS)
//                            return Futures.immediateFuture(
//                                MediaSession.MediaItemsWithStartPosition(
//                                    items,
//                                    0,
//                                    0,
//                                ),
//                            )
//                        }
                    },
                ).setBitmapLoader(ArtworkBitmapLoader())
                .setSessionActivity(
                    android.app.PendingIntent.getActivity(
                        this,
                        0,
                        packageManager.getLaunchIntentForPackage(packageName),
                        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    // ==================== 播放错误 ====================

    /**
     * 播放失败：提示 + 尝试自动跳下一首。
     *
     * 之前的实现完全没有 onPlayerError，WebDAV 断网、服务器掉线、本地文件被删
     * 都表现为「停住不动、没有任何反馈」。这里给出可见提示，并跳过坏文件；
     * 连续失败达到上限就停手，避免整个列表都不可播时无限跳。
     */
    private fun handlePlayerError(error: PlaybackException) {
        val item = exoPlayer.currentMediaItem
        val mediaId = item?.mediaId
        val title =
            item?.mediaMetadata?.title?.toString()
                ?: item?.mediaMetadata?.displayTitle?.toString()
                ?: "当前歌曲"
        val remote = mediaId?.toLongOrNull()?.let { WebDavClient.isRemoteId(it) } ?: false
        Timber
            .tag("PlaybackError")
            .e(error, "播放失败 mediaId=%s code=%s remote=%s", mediaId, error.errorCodeName, remote)

        consecutiveErrorCount =
            if (mediaId != null && mediaId == lastErrorMediaId) {
                consecutiveErrorCount + 1
            } else {
                1
            }
        lastErrorMediaId = mediaId

        // 数据源在"源已关闭"时会抛带这句文案的 IOException（见 WebDavDataSources），
        // 原样透出来比"远端文件读取失败"有用得多：用户得知道去设置里重新启用。
        val blockedMessage =
            generateSequence(error.cause) { it.cause }
                .take(4)
                .mapNotNull { it.message }
                .firstOrNull { it.contains("已关闭") }

        val reason =
            when {
                blockedMessage != null -> blockedMessage
                remote && error.errorCode in NETWORK_ERROR_CODES -> "网络连接失败"
                remote -> "远端文件读取失败"
                error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "文件不存在"
                else -> "无法播放"
            }

        val canSkip = exoPlayer.hasNextMediaItem() && consecutiveErrorCount <= MAX_AUTO_SKIP
        val message = if (canSkip) "$reason，跳过《$title》" else "$reason：《$title》"
        mainHandler.post {
            // 车机上没有别的反馈渠道，Toast 是唯一能立刻被看见的
            runCatching { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        }

        if (canSkip) {
            exoPlayer.seekToNextMediaItem()
            exoPlayer.prepare()
            exoPlayer.play()
        } else {
            exoPlayer.pause()
        }
    }

    private val NETWORK_ERROR_CODES =
        setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )

    override fun onDestroy() {
        serviceScope.cancel()
        notificationProvider.cancel()
        exoPlayer.release()
        mediaSession?.run {
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
