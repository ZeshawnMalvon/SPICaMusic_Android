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
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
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
import kotlin.math.ceil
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

    /**
     * 播放位置的外推锚点。
     *
     * `player.currentPosition` 底层是 MediaController 的跨进程同步调用，每帧去问一次
     * 会把主线程拖死（悬浮窗掉帧的主因之一）。所以每 [POSITION_SAMPLE_MS] 采一次真值，
     * 帧内按经过时间自己往前推；ExoPlayer 的位置本来就来自系统时钟，推进误差在一帧量级。
     */
    private var anchorPositionMs = 0L
    private var anchorElapsedMs = 0L
    private var lastSampleElapsedMs = 0L
    private var playingNow = false
    private var speedNow = 1f

    /** 逐字高亮的解析缓存：同一条歌词不重复拼字符串、不重复算偏移。 */
    private var wordCache: WordCache? = null

    private var mediaJob: Job? = null

    /** 外观偏好：背景底开关、字号缩放（1.0 = 100%）、阴影深度/浓度（0~1）。由设置页写入，服务实时跟随。 */
    private var bgEnabled = true
    private var fontScale = 1f
    private var shadowDepth = DEFAULT_SHADOW_DEPTH
    private var shadowAlpha = DEFAULT_SHADOW_ALPHA

    /** 上一次布局出来的窗口宽度（px），宽度变化时用它把窗口拉回原来的中心点。 */
    private var lastLaidOutWidth = 0

    /** 「暂无歌词」占位文案：每帧都要比较一次内容，别反复查资源。 */
    private val idleText: String by lazy { getString(R.string.floating_lyrics_idle) }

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
            lineColor = color
            this.bold = bold
            maxLineCount = maxLines
            textSizePx = sp(BASE_SIDE_TEXT_SP)
            // 阴影不在这里写死：由 applyShadow() 按用户设置统一刷（无背景时靠它保证浅色壁纸上仍能看清）
        }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity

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
        currentLine.textSizePx = sp(BASE_CURRENT_TEXT_SP * scale)
        prevLine.textSizePx = sp(BASE_SIDE_TEXT_SP * scale)
        nextLine.textSizePx = sp(BASE_SIDE_TEXT_SP * scale)
        // 行宽不再写死：上限放到屏幕宽（减左右内边距），下限保留基准行宽，短句不会缩成一小条。
        // 宽度由内容决定，TextView 只在超过 maxWidth 时才换行。
        val maxWidth = (resources.displayMetrics.widthPixels - dp(LINE_SIDE_PADDING_DP * 2)).coerceAtLeast(dp(120f))
        val minWidth = dp(BASE_LINE_WIDTH_DP * scale).coerceAtMost(maxWidth)
        listOf(prevLine, currentLine, nextLine).forEach { tv ->
            if (tv.minWidthPx != minWidth) tv.minWidthPx = minWidth
            if (tv.maxWidthPx != maxWidth) tv.maxWidthPx = maxWidth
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
                        wordCache = null
                        lastPaintedTime = Long.MIN_VALUE
                        resetAnchor()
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
                        // 新曲目：丢掉旧曲的外推锚点，避免第一句按上一首的进度算
                        resetAnchor()
                        withContext(Dispatchers.Main) { showPlaceholder() }
                    }
            }
        scope.launch {
            player.isPlaying.collect { playingNow = it }
        }
        scope.launch {
            player.playbackSpeed.collect { speedNow = it.coerceIn(0.25f, 4f) }
        }
    }

    /** 丢掉外推锚点；下一次 [currentLyricTime] 会重新取真值。 */
    private fun resetAnchor() {
        lastSampleElapsedMs = 0L
        anchorElapsedMs = 0L
    }

    /**
     * 当前应该用于对齐歌词的时间（含用户偏移）。
     *
     * 真值每 [POSITION_SAMPLE_MS] 采一次，中间按经过时间外推：逐字高亮要 60fps，
     * 但播放器的位置读一次是一次跨进程同步调用，只能这样折中。暂停时不推进。
     */
    private fun currentLyricTime(): Long {
        val now = SystemClock.elapsedRealtime()
        if (lastSampleElapsedMs == 0L || now - lastSampleElapsedMs >= POSITION_SAMPLE_MS) {
            lastSampleElapsedMs = now
            anchorElapsedMs = now
            anchorPositionMs = player.currentPosition
            return anchorPositionMs + offsetMs
        }
        if (!playingNow) return anchorPositionMs + offsetMs
        val delta = ((now - anchorElapsedMs) * speedNow).toLong()
        return anchorPositionMs + delta + offsetMs
    }

    /**
     * 逐字歌词在唱的时候按帧跑（[FRAME_MS]），其余时候按 [TICK_MS] 慢跑。
     *
     * 普通 LRC 只需要在换行时动一次，按帧轮询纯属浪费电；逐字要跟得上唱才需要帧率。
     */
    private val tick =
        object : Runnable {
            override fun run() {
                val perFrame = updateLines()
                mainHandler.postDelayed(this, if (perFrame) FRAME_MS else TICK_MS)
            }
        }

    /** @return true 表示当前句是逐字歌词，下一轮要用帧间隔继续跑。 */
    private fun updateLines(): Boolean {
        val data = lyrics
        val items = data?.items
        if (items.isNullOrEmpty()) {
            showPlaceholder()
            return false
        }
        val time = currentLyricTime()
        val index =
            if (!synced) {
                0
            } else {
                val i = items.findPlayingIndex(time)
                if (i == Int.MAX_VALUE) 0 else i
            }
        if (index != lastIndex) {
            lastIndex = index
            lastPaintedTime = Long.MIN_VALUE
            swapLine(prevLine, lineText(items.getOrNull(index - 1)), PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
            swapLine(currentLine, lineText(items.getOrNull(index)), CURRENT_RISE_DP, CURRENT_ANIM_MS)
            swapLine(nextLine, lineText(items.getOrNull(index + 1)), PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
        }
        // 逐字只认「当前句」；上下句保持整句，避免整块都在闪
        if (!synced) {
            currentLine.clearHighlight()
            return false
        }
        return paintWordProgress(currentLine, items.getOrNull(index), time)
    }

    /**
     * 逐字高亮：当前句每个字按时间插值成「未唱半透明 → 已唱纯白」。
     *
     * **不走 setText**：以前每 100ms 塞一个 SpannableString 进去，TextView 每次都要
     * 重新测量排版，直接把帧率压到个位数。现在只更新每字符的 alpha 数组再 invalidate，
     * 由 [LyricsLineView] 自己按行分段 drawText，排版结果全程复用。
     *
     * @return true 表示这一句支持逐字，需要继续按帧刷新。
     */
    private fun paintWordProgress(
        tv: LyricsLineView,
        item: LyricItem?,
        time: Long,
    ): Boolean {
        if (item !is LyricItem.WordsLyric) {
            tv.clearHighlight()
            return false
        }
        val cache = wordCache?.takeIf { it.item === item } ?: buildWordCache(item)
        if (cache == null) {
            tv.clearHighlight()
            return false
        }
        wordCache = cache
        if (time == lastPaintedTime) return true
        lastPaintedTime = time
        tv.ensureContent(cache.text)
        val alphas = cache.alphas
        val words = item.words
        for (w in words.indices) {
            val word = words[w]
            val length = word.content.length
            if (length <= 0) continue
            val progress =
                when {
                    time <= word.startTime -> 0f
                    time >= word.endTime -> 1f
                    else -> (time - word.startTime).toFloat() / (word.endTime - word.startTime).coerceAtLeast(1L).toFloat()
                }
            val alpha = ((WORD_UNSUNG_ALPHA + (1f - WORD_UNSUNG_ALPHA) * progress) * 255f).roundToInt()
            val start = cache.starts[w]
            val end = (start + length).coerceAtMost(alphas.size)
            for (k in start until end) alphas[k] = alpha
        }
        tv.setHighlight(alphas)
        return true
    }

    /**
     * 解析一条逐字歌词：拼出整句文本 + 每个词在文本里的起始偏移。
     *
     * words 拼出来的文本与整句文本不一致时放弃逐字（句子里夹了未定时的补充文本，
     * 硬套会让高亮错位），返回 null 让调用方退回整句。
     */
    private fun buildWordCache(item: LyricItem.WordsLyric): WordCache? {
        val words = item.words
        if (words.isEmpty()) return null
        val builder = StringBuilder()
        val starts = IntArray(words.size)
        words.forEachIndexed { i, word ->
            starts[i] = builder.length
            builder.append(word.content)
        }
        val text = builder.toString()
        if (text.isEmpty() || text != item.getSentenceContent()) return null
        return WordCache(item, text, starts, IntArray(text.length))
    }

    /**
     * 换行时把新文字从下方浮上来并淡入（当前句位移更大、时间更长）。
     *
     * 只做「进入」不做「退出」：TextView 只有一份文本，先滑出再换字要两段动画串起来，
     * 快歌 / 拖进度条时容易串台；单纯浮入已经足够消除硬切，而且不会把上一次动画卡在半路。
     */
    private fun swapLine(
        tv: LyricsLineView,
        text: String,
        riseDp: Float,
        durationMs: Long,
    ) {
        if (tv.textContent == text) {
            // 内容没变，但上一次动画可能被打断，留了半透明/位移的残影：复位
            if (tv.alpha != 1f || tv.translationY != 0f) {
                tv.animate().cancel()
                tv.alpha = 1f
                tv.translationY = 0f
            }
            return
        }
        tv.animate().cancel()
        tv.setContent(text)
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
        currentLine.clearHighlight()
        swapLine(prevLine, "", PREV_NEXT_RISE_DP, SIDE_ANIM_MS)
        swapLine(currentLine, idleText, CURRENT_RISE_DP, CURRENT_ANIM_MS)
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

        /** 慢速轮询：只有换行判断需要它，普通 LRC 够用。 */
        private const val TICK_MS = 100L

        /** 逐字歌词按帧跑，≈60fps。 */
        private const val FRAME_MS = 16L

        /** 播放位置真值的采样间隔：读一次是一次跨进程同步调用，不能每帧都问。 */
        private const val POSITION_SAMPLE_MS = 400L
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
 * 不用 TextView 的原因有两个，都在帧率上：
 * 1. 逐字高亮原来靠 `setText(SpannableString)`，每次都要重新测量排版，10fps 就顶天了；
 *    这里排版（[StaticLayout]）只在文本 / 字号 / 宽度变化时重建，逐字只改每字符 alpha
 *    再 invalidate，一次绘制才能压到毫秒级。
 * 2. 「浓度」超过 100% 后 alpha 已封顶（255），多出来的部分换成**多画一遍**更大半径的阴影：
 *    光晕更厚、字缘更实，比堆 alpha 更能压住浅色壁纸，也不会把白字糊成一团。
 */
private class LyricsLineView(
    context: Context,
) : View(context) {
    private val textPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT
        }

    private var content: String = ""
    private var staticLayout: StaticLayout? = null

    /** 每字符 alpha（0~255），与 [content] 等长；null 表示整句同色。 */
    private var charAlphas: IntArray? = null

    /** 整句颜色；逐字时只取它的 RGB 和 alpha，逐字 alpha 再乘上去。 */
    var lineColor: Int = Color.WHITE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var bold: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            textPaint.typeface = if (value) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            rebuildLayout()
        }

    var textSizePx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            textPaint.textSize = value
            rebuildLayout()
        }

    var maxLineCount: Int = 3
        set(value) {
            if (field == value) return
            field = value
            rebuildLayout()
        }

    var minWidthPx: Int = 0
        set(value) {
            if (field == value) return
            field = value
            rebuildLayout()
        }

    var maxWidthPx: Int = 0
        set(value) {
            if (field == value) return
            field = value
            rebuildLayout()
        }

    var shadowRadiusPx = 0f
    var shadowDyPx = 0f
    var shadowColorValue = Color.BLACK

    /** 0 = 只画一遍；>0 时先画一遍更强的阴影（0~1，对应浓度 100%~150%）。 */
    var extraPass = 0f

    val textContent: String get() = content

    fun setContent(text: String) {
        if (content == text) return
        content = text
        charAlphas = null
        rebuildLayout()
    }

    /** 逐字文本与整句文本一致时不该再重建排版；不一致才同步（多一层保险）。 */
    fun ensureContent(text: String) {
        if (content != text) setContent(text)
    }

    /**
     * 逐字进度：直接换掉 alpha 数组（调用方复用同一个数组改值），只重画不重排。
     */
    fun setHighlight(alphas: IntArray?) {
        charAlphas = alphas
        invalidate()
    }

    /** 退回整句：本来就没有高亮时不要白刷一帧。 */
    fun clearHighlight() {
        if (charAlphas == null) return
        charAlphas = null
        invalidate()
    }

    private fun rebuildLayout() {
        if (textSizePx <= 0f) {
            staticLayout = null
            requestLayout()
            return
        }
        val width = desiredWidth()
        staticLayout =
            StaticLayout.Builder
                .obtain(content, 0, content.length, textPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(maxLineCount)
                .setLineSpacing(0f, 1.08f)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
        requestLayout()
        invalidate()
    }

    /** 宽度随内容伸展：下限是基准行宽（短句不缩成一条），上限是屏幕宽（长句换行）。 */
    private fun desiredWidth(): Int {
        val min = minWidthPx.coerceAtLeast(1)
        if (content.isEmpty()) return min
        val wanted = ceil(Layout.getDesiredWidth(content, textPaint).toDouble()).toInt()
        return wanted.coerceIn(min, maxWidthPx.coerceAtLeast(min))
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val sl = staticLayout
        setMeasuredDimension(
            resolveSize(maxOf(sl?.width ?: 0, minWidthPx), widthMeasureSpec),
            resolveSize(sl?.height ?: 0, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val sl = staticLayout ?: return
        if (content.isEmpty()) return
        if (extraPass > 0f && shadowRadiusPx > 0f) {
            textPaint.setShadowLayer(
                shadowRadiusPx * (1f + extraPass * 1.6f),
                0f,
                shadowDyPx * (1f + extraPass),
                shadowColorValue,
            )
            drawLines(canvas, sl)
        }
        textPaint.setShadowLayer(shadowRadiusPx, 0f, shadowDyPx, shadowColorValue)
        drawLines(canvas, sl)
    }

    /**
     * 按行分段绘制：行内连续的相同 alpha 合并成一次 drawText。
     *
     * 一句 30~40 个字通常只有「已唱 / 正在渐变的那个字 / 未唱」三段，阴影也就画三次，
     * 比原来每个字一个 span 各画一遍省得多。
     */
    private fun drawLines(
        canvas: Canvas,
        sl: StaticLayout,
    ) {
        val alphas = charAlphas?.takeIf { it.size == content.length }
        val base = lineColor
        val red = Color.red(base)
        val green = Color.green(base)
        val blue = Color.blue(base)
        val baseAlpha = Color.alpha(base)
        for (line in 0 until sl.lineCount) {
            val lineStart = sl.getLineStart(line)
            val lineEnd = sl.getLineVisibleEnd(line)
            if (lineEnd <= lineStart) continue
            val baseline = sl.getLineBaseline(line).toFloat()
            var x = sl.getLineLeft(line)
            var i = lineStart
            while (i < lineEnd) {
                val alpha = if (alphas == null) baseAlpha else scaleAlpha(alphas[i], baseAlpha)
                var j = i + 1
                if (alphas == null) {
                    j = lineEnd
                } else {
                    while (j < lineEnd && scaleAlpha(alphas[j], baseAlpha) == alpha) j++
                }
                textPaint.color = Color.argb(alpha, red, green, blue)
                canvas.drawText(content, i, j, x, baseline, textPaint)
                x += textPaint.measureText(content, i, j)
                i = j
            }
        }
    }

    /** 逐字 alpha 乘整句 alpha（上下句本身就是半透明的）。 */
    private fun scaleAlpha(
        wordAlpha: Int,
        baseAlpha: Int,
    ): Int = if (baseAlpha == 255) wordAlpha else (wordAlpha * baseAlpha + 127) / 255
}

/** 逐字歌词的解析缓存：拼接好的整句、每个词的起始偏移、复用的 alpha 数组。 */
private class WordCache(
    val item: LyricItem.WordsLyric,
    val text: String,
    val starts: IntArray,
    val alphas: IntArray,
)
