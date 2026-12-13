package me.spica27.spicamusic.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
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
import kotlin.math.roundToInt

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

    private lateinit var prevLine: LyricsLineView
    private lateinit var currentLine: LyricsLineView
    private lateinit var nextLine: LyricsLineView

    /** 当前曲目解析后的歌词；切歌时重建。 */
    private var lyrics: LyricsViewModel.ParsedLyrics? = null
    private var offsetMs: Long = 0L
    private var synced: Boolean = false

    /** 上一次算出的行索引，用于跳过无效更新。 */
    private var lastIndex = Int.MIN_VALUE

    /** 上一次画逐字高亮的播放位置；相同就跳过，暂停时不白刷。 */
    private var lastPaintedTime = Long.MIN_VALUE

    private var mediaJob: Job? = null

    /** 外观偏好：背景底开关、字号缩放（1.0 = 100%）、阴影深度/浓度（0~1）。由设置页写入，服务实时跟随。 */
    private var bgEnabled = true
    private var fontScale = 1f
    private var shadowDepth = DEFAULT_SHADOW_DEPTH
    private var shadowAlpha = DEFAULT_SHADOW_ALPHA

    /** 上一次布局出来的窗口宽度（px），宽度变化时用它把窗口拉回原来的中心点。 */
    private var lastLaidOutWidth = 0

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
                setPadding(dp(LINE_SIDE_PADDING_DP), dp(12f), dp(LINE_SIDE_PADDING_DP), dp(12f))
                // 左右透明区域点击穿透；只有歌词本体接收拖动
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }

        prevLine = makeLine(Color.argb(170, 255, 255, 255), false, PREV_NEXT_MAX_LINES)
        currentLine = makeLine(Color.WHITE, true, CURRENT_MAX_LINES)
        nextLine = makeLine(Color.argb(170, 255, 255, 255), false, PREV_NEXT_MAX_LINES)

        // 三行各自 wrap：窗口宽度 = 最长那一行，最长不超过屏幕宽（minus 左右内边距）。
        // 短句时不会缩成一小条（有 minWidth 兜着），长句能一路铺到屏幕两边。
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            container.addView(
                tv,
                LinearLayout
                    .LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = dp(2f)
                        bottomMargin = dp(2f)
                    },
            )
        }

        // 句子长短不同，窗口宽度会跟着变；宽度一变就把左边界补一半，视觉上以原中心为轴伸缩，
        // 否则长句会整体往右长、短句往左缩。
        container.addOnLayoutChangeListener { v, left, _, right, _, _, _, oldRight, _ ->
            val width = right - left
            if (width <= 0 || width == lastLaidOutWidth) return@addOnLayoutChangeListener
            val previous = lastLaidOutWidth
            lastLaidOutWidth = width
            if (previous <= 0) return@addOnLayoutChangeListener
            val lp = params ?: return@addOnLayoutChangeListener
            // 以中心为轴伸缩，再夹回屏幕内：贴在边上的歌词变长时不会顶出屏幕
            val screenWidth = resources.displayMetrics.widthPixels
            val target = lp.x + (previous - width) / 2
            lp.x = target.coerceIn(0, (screenWidth - width).coerceAtLeast(0))
            runCatching { wm().updateViewLayout(v, lp) }
        }

        attachDrag(container)
        return container
    }

    /**
     * 一行歌词。行宽内放不下就**换行**，不截断也不加省略号 —— 之前单行 + TruncateAt.END
     * 会把长句尾巴变成「…」，桌面歌词看不出完整意思。当前句多给一行，尽量整句露出。
     */
    private fun makeLine(
        color: Int,
        bold: Boolean,
        maxLines: Int,
    ): LyricsLineView =
        LyricsLineView(this).apply {
            setTextColor(color)
            gravity = Gravity.CENTER
            this.maxLines = maxLines
            ellipsize = null
            setLineSpacing(0f, 1.08f)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            // 阴影不在这里写死：由 applyShadow() 按用户设置统一刷（无背景时靠它保证浅色壁纸上仍能看清）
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
        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_DEPTH, DEFAULT_SHADOW_DEPTH)
                .collect {
                    shadowDepth = it
                    applyAppearance()
                }
        }
        scope.launch {
            settings
                .getFloat(SettingsUseCases.Keys.FLOATING_LYRICS_SHADOW_ALPHA, DEFAULT_SHADOW_ALPHA)
                .collect {
                    shadowAlpha = it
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
        // 行宽不再写死：上限放到屏幕宽（减左右内边距），下限保留基准行宽，短句不会缩成一小条。
        // 宽度由内容决定，TextView 只在超过 maxWidth 时才换行。
        val maxWidth = (resources.displayMetrics.widthPixels - dp(LINE_SIDE_PADDING_DP * 2)).coerceAtLeast(dp(120f))
        val minWidth = dp(BASE_LINE_WIDTH_DP * scale).coerceAtMost(maxWidth)
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            if (tv.minWidth != minWidth) tv.minWidth = minWidth
            if (tv.maxWidth != maxWidth) tv.maxWidth = maxWidth
        }
        applyShadow()
    }

    /**
     * 文字阴影：深度换算模糊半径（0 即彻底关掉，Android 对 radius<=0 不绘制阴影），
     * 浓度换算 alpha；浓度超过 100% 的部分交给 [LyricsLineView] 多画一遍来加强。
     * 半径越大小幅下沉越多，否则只是一圈发光描边，压在浅色壁纸上反而糊。
     */
    private fun applyShadow() {
        val radius = dp(SHADOW_MAX_RADIUS_DP * shadowDepth.coerceIn(0f, 1f)).toFloat()
        val concentration = shadowAlpha.coerceIn(0f, SHADOW_ALPHA_MAX)
        val alpha = (concentration.coerceAtMost(1f) * 255f).roundToInt()
        // 100%~150% 折成 0~1 的「额外一层」，由 LyricsLineView 用更大半径再画一遍
        val extra = (concentration - 1f).coerceAtLeast(0f) * 2f
        val color = Color.argb(alpha, 0, 0, 0)
        val dy = radius * SHADOW_DROP_RATIO
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            tv.shadowRadiusPx = radius
            tv.shadowDyPx = dy
            tv.shadowColorValue = color
            tv.extraPass = extra
            // 部分机型改阴影参数后要重绘才生效
            tv.invalidate()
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

    /** 每 100ms 跑一次：换行时切文本，句内更新逐字高亮。 */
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
        val time = player.currentPosition + offsetMs
        val index =
            if (!synced) {
                0
            } else {
                val i = items.findPlayingIndex(time)
                if (i == Int.MAX_VALUE) 0 else i
            }
        if (index != lastIndex) {
            lastIndex = index
            swapLine(prevLine, lineText(items.getOrNull(index - 1)), PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
            swapLine(currentLine, lineText(items.getOrNull(index)), CURRENT_RISE_DP, CURRENT_ANIM_MS)
            swapLine(nextLine, lineText(items.getOrNull(index + 1)), PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
        }
        // 逐字只认「当前句」；上下句保持整句，避免整块都在闪
        if (synced) paintWordProgress(currentLine, items.getOrNull(index), time)
    }

    /**
     * 逐字高亮：当前句每个字按时间插值成「未唱半透明 → 已唱纯白」。
     *
     * 纯 View 没有 Compose 的 AnnotatedString，用 SpannableString + ForegroundColorSpan 实现。
     * 每个 tick 重建一次（一句几十个 span，开销可忽略）；words 拼出来的文本和整句文本不一致时
     * 直接跳过，避免高亮错位——那种情况说明句子里还有未定时的补充文本。
     */
    private fun paintWordProgress(
        tv: TextView,
        item: LyricItem?,
        time: Long,
    ) {
        if (item !is LyricItem.WordsLyric) return
        // 暂停 / 缓冲区没动时 time 不变，没必要每 tick 重建一遍 span
        if (time == lastPaintedTime) return
        val words = item.words
        if (words.isEmpty()) return
        val joined = words.joinToString(separator = "") { it.content }
        if (joined.isEmpty() || joined != item.getSentenceContent()) return
        lastPaintedTime = time
        val spannable = SpannableString(joined)
        var offset = 0
        words.forEach { word ->
            val length = word.content.length
            if (length > 0) {
                val progress =
                    when {
                        time <= word.startTime -> 0f
                        time >= word.endTime -> 1f
                        else -> (time - word.startTime).toFloat() / (word.endTime - word.startTime).coerceAtLeast(1L).toFloat()
                    }
                val alpha = (WORD_UNSUNG_ALPHA + (1f - WORD_UNSUNG_ALPHA) * progress) * 255f
                spannable.setSpan(
                    ForegroundColorSpan(Color.argb(alpha.roundToInt(), 255, 255, 255)),
                    offset,
                    offset + length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                offset += length
            }
        }
        tv.setText(spannable)
    }

    /**
     * 换行时把新文字从下方浮上来并淡入（当前句位移更大、时间更长）。
     *
     * 只做「进入」不做「退出」：TextView 只有一份文本，先滑出再换字要两段动画串起来，
     * 快歌 / 拖进度条时容易串台；单纯浮入已经足够消除硬切，而且不会把上一次动画卡在半路。
     */
    private fun swapLine(
        tv: TextView,
        text: String,
        riseDp: Float,
        durationMs: Long,
    ) {
        if (tv.text.toString() == text) {
            // 内容没变，但上一次动画可能被打断，留了半透明/位移的残影：复位
            if (tv.alpha != 1f || tv.translationY != 0f) {
                tv.animate().cancel()
                tv.alpha = 1f
                tv.translationY = 0f
            }
            return
        }
        tv.animate().cancel()
        tv.text = text
        tv.alpha = 0f
        tv.translationY = dp(riseDp).toFloat()
        tv
            .animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun lineText(item: LyricItem?): String =
        when (item) {
            null -> ""
            is LyricItem.NormalLyric -> item.content
            is LyricItem.WordsLyric -> item.getSentenceContent()
        }

    private fun showPlaceholder() {
        swapLine(prevLine, "", PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
        swapLine(currentLine, getString(R.string.floating_lyrics_idle), CURRENT_RISE_DP, CURRENT_ANIM_MS)
        swapLine(nextLine, "", PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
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

        /** 100ms：逐字高亮要跟得上唱，200ms 会一顿一顿。 */
        private const val TICK_MS = 100L
        private const val PREFS = "floating_lyrics_pos"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"

        /** 100% 字号时的基准值；设置页只存缩放比例，服务按比例换算。 */
        private const val BASE_SIDE_TEXT_SP = 15f
        private const val BASE_CURRENT_TEXT_SP = 21f
        private const val BASE_LINE_WIDTH_DP = 260f
        private const val LINE_SIDE_PADDING_DP = 18f

        /** 换行上限：当前句多给一行，上下句两句够用；超出部分直接裁掉，不留省略号。 */
        private const val CURRENT_MAX_LINES = 3
        private const val PREV_NEXT_MAX_LINES = 2

        /** 阴影上限：深度 100% 时的模糊半径（dp）与下沉比例；默认值与设置页保持一致。 */
        private const val SHADOW_MAX_RADIUS_DP = 8f
        private const val SHADOW_DROP_RATIO = 0.3f
        private const val DEFAULT_SHADOW_DEPTH = 0.35f
        private const val DEFAULT_SHADOW_ALPHA = 0.7f

        /** 浓度上限 150%：0~100% 走 alpha，100%~150% 走额外一层，见 [LyricsLineView]。 */
        const val SHADOW_ALPHA_MAX = 1.5f

        /** 换行动效：新一行从下方浮上来并淡入，替代直接 setText 的生硬跳变。 */
        private const val CURRENT_RISE_DP = 10f
        private const val PREV_NEXT_RISE_DP = 6f
        private const val CURRENT_ANIM_MS = 200L
        private const val SIDE_ANIM_MS = 150L

        /** 逐字：还没唱到的字不透明度（1.0 = 纯白，已唱）。 */
        private const val WORD_UNSUNG_ALPHA = 0.42f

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

/**
 * 桌面歌词的单行 View。
 *
 * 「浓度」超过 100% 后 alpha 已经封顶（255），再抬没意义，所以把多出来的那部分换成**多画一遍**：
 * 先用更大半径、更实的阴影铺一层底，再画正文与正常阴影。视觉上光晕更厚、字缘更实，
 * 比单纯堆 alpha 更能压住浅色壁纸，也不会把白字糊成一团。
 */
private class LyricsLineView(
    context: Context,
) : TextView(context) {
    var shadowRadiusPx = 0f
    var shadowDyPx = 0f
    var shadowColorValue = Color.BLACK

    /** 0 = 只画一遍；>0 时先画一遍更强的阴影（0~1，对应浓度 100%~150%）。 */
    var extraPass = 0f

    override fun onDraw(canvas: Canvas) {
        if (extraPass > 0f && shadowRadiusPx > 0f) {
            paint.setShadowLayer(
                shadowRadiusPx * (1f + extraPass * 1.6f),
                0f,
                shadowDyPx * (1f + extraPass),
                shadowColorValue,
            )
            super.onDraw(canvas)
        }
        paint.setShadowLayer(shadowRadiusPx, 0f, shadowDyPx, shadowColorValue)
        super.onDraw(canvas)
    }
}
