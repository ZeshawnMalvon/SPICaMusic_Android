package me.spica27.spicamusic.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.MainActivity
import me.spica27.spicamusic.R
import me.spica27.spicamusic.common.entity.LyricItem
import me.spica27.spicamusic.common.entity.findPlayingIndex
import me.spica27.spicamusic.common.entity.getSentenceContent
import me.spica27.spicamusic.feature.lyrics.domain.LyricsUseCases
import me.spica27.spicamusic.feature.player.domain.PlayerUseCases
import me.spica27.spicamusic.feature.settings.domain.SettingsUseCases
import me.spica27.spicamusic.ui.player.LyricsViewModel
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * 桌面歌词：把当前曲目歌词以悬浮窗浮在系统桌面上，可拖动。
 *
 * 用纯 Android View 而不是 Compose：服务里挂 ComposeView 要额外接管 lifecycle /
 * savedState owner，坑多；三行文本 + 拖动用 TextView 足够，且常驻更省电。
 *
 * 数据全部来自进程单例 [PlayerUseCases]（播放器）与 [LyricsUseCases]（歌词仓库）：
 * 切歌时读缓存歌词并解析，播放中定时按 position 算出「上一句 / 当前 / 下一句」。
 * 不依赖任何 Activity 的 ViewModel，退到桌面 / 切到别的 App 照常更新。
 */
class FloatingLyricsService : Service() {
    private val player: PlayerUseCases by inject()
    private val lyricsUseCases: LyricsUseCases by inject()
    private val settings: SettingsUseCases by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null

    private lateinit var prevLine: TextView
    private lateinit var currentLine: TextView
    private lateinit var nextLine: TextView

    /** 当前曲目解析后的歌词；切歌时重建。 */
    private var lyrics: LyricsViewModel.ParsedLyrics? = null
    private var offsetMs: Long = 0L
    private var synced: Boolean = false

    /** 上一次算出的行索引，用于跳过无效更新。 */
    private var lastIndex = Int.MIN_VALUE

    private var mediaJob: Job? = null

    /** 外观偏好：背景底开关、字号缩放（1.0 = 100%）。由设置页写入，服务实时跟随。 */
    private var bgEnabled = true
    private var fontScale = 1f

    override fun onCreate() {
        super.onCreate()
        if (!canOverlay()) {
            Timber.w("FloatingLyrics: 无悬浮窗权限，服务退出")
            stopSelf()
            return
        }
        ensureChannel()
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        buildWindow()
        applyAppearance()
        observeAppearance()
        observeMedia()
        mainHandler.post(tick)
        Timber.i("FloatingLyrics: 服务启动")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    /** 悬浮窗权限：Android O 起统一走 TYPE_APPLICATION_OVERLAY。 */
    private fun canOverlay(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    // ── 悬浮窗 ────────────────────────────────────────────────────────

    private fun buildWindow() {
        val lp = initialParams()
        params = lp
        val view = buildView()
        rootView = view
        wm().addView(view, lp)
    }

    private fun wm(): WindowManager = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also { windowManager = it }

    private fun buildView(): LinearLayout {
        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
                // 左右透明区域点击穿透；只有歌词本体接收拖动
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }

        prevLine = makeLine(Color.argb(170, 255, 255, 255), false)
        currentLine = makeLine(Color.WHITE, true)
        nextLine = makeLine(Color.argb(170, 255, 255, 255), false)

        // 三行等宽居中；整个容器宽度由行宽撑开，字号变化时由 applyAppearance 同步调整
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            container.addView(
                tv,
                LinearLayout
                    .LayoutParams(
                        dp(BASE_LINE_WIDTH_DP),
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = dp(2f)
                        bottomMargin = dp(2f)
                    },
            )
        }

        attachDrag(container)
        return container
    }

    private fun makeLine(
        color: Int,
        bold: Boolean,
    ): TextView =
        TextView(this).apply {
            setTextColor(color)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            // 无背景时靠阴影保证在浅色壁纸上仍能看清
            setShadowLayer(4f, 0f, 0f, Color.argb(180, 0, 0, 0))
        }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    // ── 外观 ──────────────────────────────────────────────────────────

    /** 设置页改外观时，服务与 UI 同进程共用同一个 DataStore，写值后这里立刻收到。 */
    private fun observeAppearance() {
        scope.launch {
            settings
                .getBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_BG_ENABLED, true)
                .collect {
                    bgEnabled = it
                    applyAppearance()
                }
        }
        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_FONT_SCALE, 1f)
                .collect {
                    fontScale = it
                    applyAppearance()
                }
        }
    }

    /** 把当前外观一次性应用到已挂载的 View，不重建窗口、不打断拖动。 */
    private fun applyAppearance() {
        val view = rootView ?: return
        view.background = if (bgEnabled) backgroundDrawable() else null
        val scale = fontScale.coerceIn(0.6f, 2f)
        prevLine.textSize = BASE_SIDE_TEXT_SP * scale
        currentLine.textSize = BASE_CURRENT_TEXT_SP * scale
        nextLine.textSize = BASE_SIDE_TEXT_SP * scale
        val width = dp(BASE_LINE_WIDTH_DP * scale)
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            (tv.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != width) {
                    lp.width = width
                    tv.layoutParams = lp
                }
            }
        }
    }

    private fun backgroundDrawable(): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setColor(Color.argb(150, 12, 12, 14))
            setStroke(dp(1f), Color.argb(60, 255, 255, 255))
        }

    /** 拖动：只认歌词本体，抬手保存位置。 */
    private fun attachDrag(view: View) {
        var downX = 0f
        var downY = 0f
        var paramX = 0
        var paramY = 0
        view.setOnTouchListener { v, event ->
            val p = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    paramX = p.x
                    paramY = p.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    p.x = paramX + (event.rawX - downX).toInt()
                    p.y = paramY + (event.rawY - downY).toInt()
                    runCatching { wm().updateViewLayout(v, p) }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    savePosition(p.x, p.y)
                    true
                }

                else -> false
            }
        }
    }

    private fun initialParams(): WindowManager.LayoutParams {
        val lp =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            )
        lp.gravity = Gravity.TOP or Gravity.START
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 默认落在屏幕上方居中的歌词位：水平居中、垂直约 1/4 高度，避开状态栏
        val centeredX = ((resources.displayMetrics.widthPixels - dp(BASE_LINE_WIDTH_DP + 36f)) / 2f).toInt()
        lp.x = prefs.getInt(KEY_X, centeredX.coerceAtLeast(0))
        lp.y = prefs.getInt(KEY_Y, resources.displayMetrics.heightPixels / 4)
        return lp
    }

    private fun savePosition(
        x: Int,
        y: Int,
    ) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_X, x)
            .putInt(KEY_Y, y)
            .apply()
    }

    // ── 数据 ──────────────────────────────────────────────────────────

    /** 切歌时重新读歌词：只认已缓存 / 已选的来源，不联网搜索（悬浮窗不该拖慢换曲）。 */
    private fun observeMedia() {
        mediaJob =
            scope.launch {
                player.currentMediaItem
                    .map { it?.mediaId?.toLongOrNull() ?: 0L }
                    .distinctUntilChanged()
                    .collect { id ->
                        lastIndex = Int.MIN_VALUE
                        if (id == 0L) {
                            lyrics = null
                            withContext(Dispatchers.Main) { showPlaceholder() }
                            return@collect
                        }
                        val cached = withContext(Dispatchers.IO) { lyricsUseCases.getSelectedOfflineLyrics(id) }
                        val text = cached?.lyrics
                        if (text.isNullOrBlank()) {
                            lyrics = null
                            withContext(Dispatchers.Main) { showPlaceholder() }
                            return@collect
                        }
                        val parsed =
                            withContext(Dispatchers.Default) {
                                LyricsViewModel.parseAnyLyrics(text)
                            }
                        offsetMs = cached.delay
                        synced = parsed.isSynced
                        lyrics = parsed
                        withContext(Dispatchers.Main) { showPlaceholder() }
                    }
            }
    }

    /** 每 200ms 更新一次当前行；只在行索引变化时改 TextView，避免逐帧重绘。 */
    private val tick =
        object : Runnable {
            override fun run() {
                updateLines()
                mainHandler.postDelayed(this, TICK_MS)
            }
        }

    private fun updateLines() {
        val data = lyrics
        val items = data?.items
        if (items.isNullOrEmpty()) {
            showPlaceholder()
            return
        }
        val index =
            if (!synced) {
                0
            } else {
                val t = player.currentPosition + offsetMs
                val i = items.findPlayingIndex(t)
                if (i == Int.MAX_VALUE) 0 else i
            }
        if (index == lastIndex) return
        lastIndex = index
        prevLine.text = lineText(items.getOrNull(index - 1))
        currentLine.text = lineText(items.getOrNull(index))
        nextLine.text = lineText(items.getOrNull(index + 1))
    }

    private fun lineText(item: LyricItem?): String =
        when (item) {
            null -> ""
            is LyricItem.NormalLyric -> item.content
            is LyricItem.WordsLyric -> item.getSentenceContent()
        }

    private fun showPlaceholder() {
        prevLine.text = ""
        currentLine.text = getString(R.string.floating_lyrics_idle)
        nextLine.text = ""
    }

    // ── 前台通知 ──────────────────────────────────────────────────────

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.floating_lyrics_title), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): android.app.Notification {
        val intent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val pi =
            PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.floating_lyrics_title))
            .setContentText(getString(R.string.floating_lyrics_notification))
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    override fun onDestroy() {
        mediaJob?.cancel()
        mainHandler.removeCallbacks(tick)
        rootView?.let { runCatching { wm().removeView(it) } }
        rootView = null
        scope.cancel()
        super.onDestroy()
        Timber.i("FloatingLyrics: 服务停止")
    }

    companion object {
        private const val CHANNEL = "floating_lyrics"
        private const val NOTIFICATION_ID = 2401
        private const val TICK_MS = 200L
        private const val PREFS = "floating_lyrics_pos"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"

        /** 100% 字号时的基准值；设置页只存缩放比例，服务按比例换算。 */
        private const val BASE_SIDE_TEXT_SP = 15f
        private const val BASE_CURRENT_TEXT_SP = 21f
        private const val BASE_LINE_WIDTH_DP = 260f

        /** 供设置页调用：启动 / 停止悬浮歌词。 */
        fun start(context: Context) {
            val intent = Intent(context, FloatingLyricsService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingLyricsService::class.java))
        }

        fun canDraw(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }
}
