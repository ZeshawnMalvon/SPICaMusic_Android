package me.spica27.spicamusic.ui.feiniu

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.R
import me.spica27.spicamusic.player.api.IMusicPlayer
import me.spica27.spicamusic.service.feiniu.FeiniuAudioCache
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuLibrary
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuStore
import me.spica27.spicamusic.ui.component.CacheTierRow
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import timber.log.Timber

/**
 * 飞牛音乐设置页的状态机。
 *
 * 只有四件事：登录（换令牌）、同步（把曲库拉进来）、清空本地、退出。
 * 同步本身是长任务（几千首要几十秒），所以状态用一句人话 [status] 表达，
 * 而不是进度条 —— 车机上盯着百分比没有意义，能看到"正在写入曲库"就够了。
 */
class FeiniuViewModel(
    private val app: Application,
    private val library: FeiniuLibrary,
    private val player: IMusicPlayer,
) : ViewModel() {
    private val _config = MutableStateFlow(FeiniuStore.load(app))
    val config: StateFlow<FeiniuStore.Config> = _config

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** 曲库里现有的飞牛曲目数；-1 = 还没数过。 */
    private val _songCount = MutableStateFlow(-1)
    val songCount: StateFlow<Int> = _songCount

    /** 音频缓存的实际磁盘占用（含正在写的临时分片）；-1 = 还没算过。 */
    private val _cacheUsed = MutableStateFlow(-1L)
    val cacheUsed: StateFlow<Long> = _cacheUsed

    init {
        refreshCount()
        refreshCacheUsed()
    }

    fun update(transform: (FeiniuStore.Config) -> FeiniuStore.Config) {
        val prev = _config.value
        val next = transform(prev)
        FeiniuStore.save(app, next)
        _config.value = FeiniuStore.load(app)
        // 档位/开关只在这两个字段真的变了时才动缓存：update 会被输入框逐字调用，
        // 每次敲键盘都扫一遍缓存索引没必要
        if (next.cacheGb != prev.cacheGb || next.cacheEnabled != prev.cacheEnabled) {
            FeiniuAudioCache.applyCap(app)
        }
    }

    fun refreshCacheUsed() {
        viewModelScope.launch {
            _cacheUsed.value = runCatching { FeiniuAudioCache.diskBytes(app) }.getOrDefault(0L)
        }
    }

    /** 清空飞牛音频缓存。阻塞 IO，放后台；正在放的那首不会被打断。 */
    fun clearCache() {
        if (_busy.value) return
        _busy.value = true
        _status.value = "正在清空音频缓存…"
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { FeiniuAudioCache.clear(app) }
                _status.value = "已清空飞牛音频缓存"
                refreshCacheUsed()
            } catch (e: Throwable) {
                _status.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    fun refreshCount() {
        viewModelScope.launch {
            _songCount.value = runCatching { library.songCount() }.getOrDefault(-1)
        }
    }

    fun login() {
        if (_busy.value) return
        val cfg = _config.value
        if (!cfg.hasServer) {
            _status.value = "请先填写服务器地址或 FN ID"
            return
        }
        _busy.value = true
        _status.value = "正在连接…"
        viewModelScope.launch {
            try {
                val who = library.login(cfg.server, cfg.user, cfg.pass, cfg.accessCode) { step -> _status.value = step }
                val fresh = FeiniuStore.load(app)
                _config.value = fresh
                val via = if (fresh.relay) "中继" else fresh.serverAddress
                _status.value = "登录成功：$who · $via\n接下来点「同步曲库」把歌拉进来"
            } catch (e: Throwable) {
                Timber.tag("Feiniu").w(e, "登录失败")
                _status.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * 完整自检：把「输入 → 云端解析 → 每条链路 → 真登一次」跑一遍。
     *
     * 车机上没法接 logcat，这段文字就是全部现场 —— 结果用可长按复制的方式
     * 显示在页面底部，用户可以直接把它发出来。
     */
    fun diagnose() {
        if (_busy.value) return
        val cfg = _config.value
        if (!cfg.hasServer) {
            _status.value = "请先填写服务器地址或 FN ID"
            return
        }
        _busy.value = true
        _status.value = "自检中…"
        viewModelScope.launch {
            try {
                val report = library.diagnose(cfg.server, cfg.user, cfg.pass, cfg.accessCode) { step -> _status.value = step }
                Timber.tag("Feiniu").i("自检报告\n$report")
                _status.value = report
            } catch (e: Throwable) {
                Timber.tag("Feiniu").w(e, "自检失败")
                _status.value = "自检失败：${e.message ?: e.toString()}"
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * 响度自检：数清有多少首真有参考响度，再抽查几首说明「为什么读不到」。
     *
     * 用户报「飞牛的歌响度归一化不起作用」时，这一段能直接区分三种情况：
     * 文件取不回来、文件里没有 ReplayGain 标签、标签有值但 DSP 没接管。
     */
    fun diagnoseLoudness() {
        if (_busy.value) return
        _busy.value = true
        _status.value = "响度自检中…"
        viewModelScope.launch {
            try {
                val report = library.diagnoseLoudness() + "\n\n" + engineLoudnessReport()
                Timber.tag("Feiniu").i("响度自检\n$report")
                _status.value = report
            } catch (e: Throwable) {
                Timber.tag("Feiniu").w(e, "响度自检失败")
                _status.value = "响度自检失败：${e.message ?: e.toString()}"
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * 响度链路的运行时现场：开关在不在、当前曲目的值到没到、引擎实际用了多少增益。
     *
     * 曲库自检回答「文件里有没有值」，这一段回答「值有没有被用上」。飞牛的歌
     * 全都有标签却听不出变化时，答案只可能夹在这两者之间。
     */
    private fun engineLoudnessReport(): String {
        val s =
            runCatching { player.dspLoudnessSnapshot() }.getOrNull()
                ?: return "播放引擎：读不到状态"
        return buildString {
            append("播放引擎\n")
            append("DSP：").append(if (s.available) "原生库已加载" else "原生库未加载（全部旁路）")
            append(" · ").append(if (s.configured) "已接管当前输出" else "尚未配置（当前没在出声）").append('\n')
            append("响度归一化：").append(if (s.enabled) "开" else "关（去音效面板打开）")
            append(" · 目标 ").append(oneDecimal(s.targetLufs)).append(" LUFS\n")
            if (s.trackLufs != 0f) {
                append("当前曲目参考响度：").append(oneDecimal(s.trackLufs)).append(" LUFS\n")
            } else {
                append("当前曲目参考响度：没下发（这首歌没值，或还没开始播）\n")
            }
            val applied = s.appliedGainDb
            if (applied == null) {
                append("引擎实际增益：没在跑（开关关着 / 未配置 / 没有参考值）\n")
            } else {
                val protection = s.peakProtectionDb ?: 0f
                val net = s.netGainDb ?: applied
                append("引擎增益：想加 ").append(signedOneDecimal(applied)).append(" dB")
                append(" · 峰值保护 ").append(signedOneDecimal(protection)).append(" dB")
                append(" → 实际 ").append(signedOneDecimal(net)).append(" dB\n")
                val want = s.targetLufs - s.trackLufs
                val off = kotlin.math.abs(want - applied)
                when {
                    // 目标减参考值就是引擎该加的量；对不上说明下发链路有 bug，不是限幅的锅。
                    s.trackLufs != 0f && off >= 0.3f ->
                        append("注意：按目标算应为 ")
                            .append(signedOneDecimal(want))
                            .append(" dB，引擎却用了 ")
                            .append(signedOneDecimal(applied))
                            .append(" dB —— 下发链路有问题，不是限幅\n")
                    protection <= -0.5f ->
                        append("注意：需要 ")
                            .append(signedOneDecimal(want))
                            .append(" dB，峰值保护削掉 ")
                            .append(signedOneDecimal(protection))
                            .append(" dB —— 母带已顶到满刻度，零前瞻限幅推不动正增益\n")
                    kotlin.math.abs(net) < 1.0f ->
                        append("本曲实际只被调整 ")
                            .append(signedOneDecimal(net))
                            .append(" dB：1 dB 以内人耳基本听不出，这就是「感觉没起作用」的直接原因")
                            .append("（不是没生效）\n")
                    else ->
                        append("本曲实际被调整 ").append(signedOneDecimal(net)).append(" dB，链路正常\n")
                }
            }
            append("对照：自检时请让一首飞牛歌曲正在播放，上面的值才是它")
        }
    }

    private fun oneDecimal(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)

    private fun signedOneDecimal(v: Float): String = (if (v > 0f) "+" else "") + String.format(java.util.Locale.US, "%.1f", v)

    fun sync() {
        if (_busy.value) return
        val cfg = _config.value
        if (!cfg.enabled || !cfg.hasServer) {
            _status.value = "请先填写地址并登录"
            return
        }
        if (!cfg.loggedIn) {
            _status.value = "还没登录 —— 先点「登录」"
            return
        }
        _busy.value = true
        _status.value = "正在同步…"
        viewModelScope.launch {
            try {
                val r = library.sync { step -> _status.value = step }
                // 响度那一项一直显示：0 首本身就是结论（这批歌没有 ReplayGain），
                // 不该等用户去翻日志才发现"归一化没参考值"
                _status.value =
                    buildList {
                        add("已收录 ${r.tracks} 首")
                        if (r.playlists > 0) add("${r.playlists} 个歌单")
                        if (r.favorites > 0) add("${r.favorites} 首收藏")
                        if (r.removed > 0) add("移除 ${r.removed} 首")
                        add("响度 ${r.gains} 首")
                    }.joinToString("、")
                refreshCount()
            } catch (e: Throwable) {
                Timber.tag("Feiniu").w(e, "同步失败")
                _status.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    fun clearLocal() {
        if (_busy.value) return
        _busy.value = true
        _status.value = "正在清除本地曲库…"
        viewModelScope.launch {
            try {
                library.clearLocal()
                // 曲库行没了，缓存分片就是孤儿：一并回收，别让它们白占上限
                withContext(Dispatchers.IO) { FeiniuAudioCache.clear(app) }
                _status.value = "已清除本地飞牛曲库与音频缓存（登录状态保留）"
                refreshCount()
                refreshCacheUsed()
            } catch (e: Throwable) {
                _status.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    fun logout() {
        if (_busy.value) return
        _busy.value = true
        _status.value = "正在退出…"
        viewModelScope.launch {
            try {
                library.logout()
                withContext(Dispatchers.IO) { FeiniuAudioCache.clear(app) }
                _config.value = FeiniuStore.load(app)
                _status.value = "已退出登录，本地曲库与音频缓存已清除"
                refreshCount()
                refreshCacheUsed()
            } catch (e: Throwable) {
                _status.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }
}

/** 宽屏双栏下渲染在右侧内容区的飞牛音乐设置页。 */
@Composable
fun FeiniuScreen(
    viewModel: FeiniuViewModel =
        org.koin.compose.viewmodel
            .koinActivityViewModel(),
) {
    val backStack = LocalBackStack.current
    val config by viewModel.config.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val songCount by viewModel.songCount.collectAsStateWithLifecycle()
    val cacheUsed by viewModel.cacheUsed.collectAsStateWithLifecycle()

    // 进页面和换档位后刷新一次实际占用（读完缓存目录，放 IO 线程）
    LaunchedEffect(config.cacheEnabled, config.cacheGb) { viewModel.refreshCacheUsed() }

    var showPass by remember { mutableStateOf(false) }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp)
                    .verticalScroll(rememberScrollState()),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = statusBarTop + 24.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.feiniu_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.feiniu_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { backStack.removeLastOrNull() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.back),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            OutlinedTextField(
                value = config.server,
                onValueChange = { v -> viewModel.update { c -> c.copy(server = v) } },
                label = { Text(stringResource(R.string.feiniu_server)) },
                supportingText = {
                    // FN ID 登录后链路另存，输入框里保持用户填的 ID 不变；
                    // 实际生效的链路在这里回显，免得用户以为填的没被用上
                    val resolved = config.resolvedServer.trim()
                    if (resolved.isEmpty()) {
                        Text(stringResource(R.string.feiniu_server_hint))
                    } else {
                        Text(
                            stringResource(
                                R.string.feiniu_current_link,
                                if (config.relay) "$resolved（中继）" else resolved,
                            ),
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = config.user,
                onValueChange = { v -> viewModel.update { c -> c.copy(user = v) } },
                label = { Text(stringResource(R.string.feiniu_user)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = config.pass,
                onValueChange = { v -> viewModel.update { c -> c.copy(pass = v) } },
                label = { Text(stringResource(R.string.feiniu_pass)) },
                singleLine = true,
                visualTransformation =
                    if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showPass = !showPass }) {
                        Icon(
                            imageVector = if (showPass) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = null,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = config.accessCode,
                onValueChange = { v -> viewModel.update { c -> c.copy(accessCode = v) } },
                label = { Text(stringResource(R.string.feiniu_access_code)) },
                supportingText = { Text(stringResource(R.string.feiniu_access_code_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SwitchRow(
                title = stringResource(R.string.feiniu_tls),
                summary = stringResource(R.string.feiniu_tls_hint),
                checked = config.allowBadTls,
                onCheckedChange = { viewModel.update { c -> c.copy(allowBadTls = it) } },
            )

            // ── 音频缓存 ──
            SwitchRow(
                title = stringResource(R.string.feiniu_cache),
                summary = stringResource(R.string.feiniu_cache_hint),
                checked = config.cacheEnabled,
                onCheckedChange = { v -> viewModel.update { c -> c.copy(cacheEnabled = v) } },
            )
            CacheTierRow(
                label = stringResource(R.string.remote_cache_cap),
                tiers = FeiniuStore.CACHE_TIERS,
                selectedGb = config.cacheGb,
                onSelect = { gb -> viewModel.update { c -> c.copy(cacheGb = gb) } },
                modifier = Modifier.alpha(if (config.cacheEnabled) 1f else 0.4f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    onClick = viewModel::clearCache,
                    enabled = config.cacheEnabled && !busy,
                ) {
                    Text(stringResource(R.string.feiniu_clear_cache))
                }
                if (cacheUsed > 0) {
                    Text(
                        text = stringResource(R.string.feiniu_cache_used, formatCacheSize(cacheUsed)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(onClick = viewModel::login, enabled = config.hasServer && !busy) {
                    Text(stringResource(R.string.feiniu_login))
                }
                Button(
                    onClick = viewModel::sync,
                    enabled = config.hasServer && config.loggedIn && !busy,
                ) {
                    Text(stringResource(R.string.feiniu_sync))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = viewModel::diagnose, enabled = config.hasServer && !busy) {
                    Text(stringResource(R.string.feiniu_diagnose))
                }
                // 响度自检统计的是 Song 表里的 lufs 列，曲库为空时没有可看的东西
                OutlinedButton(
                    onClick = viewModel::diagnoseLoudness,
                    enabled = !busy && config.loggedIn && songCount > 0,
                ) {
                    Text(stringResource(R.string.feiniu_diagnose_loudness))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = viewModel::clearLocal, enabled = !busy && songCount != 0) {
                    Text(stringResource(R.string.feiniu_clear))
                }
                OutlinedButton(onClick = viewModel::logout, enabled = !busy && config.loggedIn) {
                    Text(stringResource(R.string.feiniu_logout))
                }
            }

            if (songCount >= 0) {
                Text(
                    text = stringResource(R.string.feiniu_song_count, songCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            status?.let {
                // 可选：出错时这段文字要能长按复制（带着服务器返回的片段去别处求助）
                SelectionContainer {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (busy) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                    )
                }
            }

            Text(
                text = stringResource(R.string.feiniu_footnote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
            )
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    summary: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 缓存占用的可读大小。只在设置页展示，固定用点号小数，不跟系统语言变。 */
private fun formatCacheSize(bytes: Long): String =
    when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(java.util.Locale.US, "%.1f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 ->
            String.format(java.util.Locale.US, "%.0f MB", bytes / 1024.0 / 1024)
        else -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
    }
