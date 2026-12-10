package me.spica27.spicamusic.ui.webdav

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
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
import me.spica27.spicamusic.service.webdav.WebDavAudioCache
import me.spica27.spicamusic.storage.impl.webdav.WebDavClient
import me.spica27.spicamusic.storage.impl.webdav.WebDavCovers
import me.spica27.spicamusic.storage.impl.webdav.WebDavHttp
import me.spica27.spicamusic.storage.impl.webdav.WebDavLibrary
import me.spica27.spicamusic.storage.impl.webdav.WebDavStore
import me.spica27.spicamusic.ui.component.CacheTierRow
import me.spica27.spicamusic.ui.component.DialogContainer
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import timber.log.Timber

class WebDavViewModel(
    private val app: Application,
    private val library: WebDavLibrary,
    private val player: me.spica27.spicamusic.player.api.IMusicPlayer,
) : ViewModel() {
    private val _config = MutableStateFlow(WebDavStore.load(app))
    val config: StateFlow<WebDavStore.Config> = _config

    /** 扫描状态：null = 空闲；Pair(已完成数, 提示文本)；文本非空 = 终态（成功或失败）。 */
    private val _scanStatus = MutableStateFlow<Pair<Int, String?>?>(null)
    val scanStatus: StateFlow<Pair<Int, String?>?> = _scanStatus

    /** 连接自检结果；null = 未测过 / 正在测。 */
    private val _testResult = MutableStateFlow<String?>(null)
    val testResult: StateFlow<String?> = _testResult

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** 封面预热进度 (已完成, 总数)；null = 没在预热。 */
    private val _prewarmProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val prewarmProgress: StateFlow<Pair<Int, Int>?> = _prewarmProgress

    /** 响度标签读取进度 (已完成, 总数)；null = 没在读。 */
    private val _gainProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val gainProgress: StateFlow<Pair<Int, Int>?> = _gainProgress

    init {
        // 打开这一页时顺手对账：开关显示「已关闭」、曲库里却还有它的歌，说明上一次
        // 清理没跑完（关页面 / 进程被杀 / 抛异常）。开关已经关着，用户再点开关也
        // 不会触发第二次清理（setEnabled 看到状态没变直接返回），所以这里补一次，
        // 不指望用户重启应用。没有残留时只是一次计数查询，很便宜。
        reconcileDisabled(announce = false)
    }

    /**
     * 「关着但还有歌」的自愈：清掉残留的 WebDAV 曲库行与它们的缓存分片。
     *
     * @param announce 清到东西时是否把结果写到页面状态行（用户主动点开关时为 true）
     */
    private fun reconcileDisabled(announce: Boolean) {
        viewModelScope.launch {
            if (WebDavStore.load(app).enabled) return@launch
            val count = withContext(Dispatchers.IO) { library.remoteSongCount() }
            if (count == 0) return@launch
            _busy.value = true
            try {
                val urls = withContext(Dispatchers.IO) { library.purgeIfDisabled() }
                if (urls.isNotEmpty() && announce) {
                    val freed = withContext(Dispatchers.IO) { WebDavAudioCache.removeKeys(app, urls) }
                    _testResult.value = app.getString(R.string.webdav_disabled_removed, urls.size, freed)
                }
                Timber.tag("WebDav").i("关闭状态对账：曲库里原有 %d 首 WebDAV 歌，清掉 %d 首", count, urls.size)
            } catch (e: Throwable) {
                Timber.tag("WebDav").w(e, "关闭状态下的曲库对账失败")
            } finally {
                _busy.value = false
            }
        }
    }

    fun update(transform: (WebDavStore.Config) -> WebDavStore.Config) {
        val prev = _config.value
        val next = transform(prev)
        WebDavStore.save(app, next)
        _config.value = WebDavStore.load(app)
        // 档位/开关只在这两个字段真的变了时才动缓存：update 会被输入框逐字调用，
        // 每次敲键盘都扫一遍缓存索引没必要
        if (next.cacheGb != prev.cacheGb || next.cacheEnabled != prev.cacheEnabled) {
            WebDavAudioCache.applyCap(app)
        }
    }

    /**
     * 启用 / 关闭 WebDAV。
     *
     * 关闭不能只改一个布尔值：曲库行、封面映射、音频缓存都是上一次扫描的产物，
     * 留着的话列表照旧显示这些歌，点下去照样凭配置里的账号密码发请求——
     * 用户看到的就是「开关关了还在放」。所以关闭 = 清掉这份远端曲库。
     *
     * 状态已经是「关闭」时不直接返回：上次清理可能没跑完，用户再点一次开关，
     * 期望的就是它把残局收掉。
     */
    fun setEnabled(enabled: Boolean) {
        if (_config.value.enabled == enabled) {
            if (!enabled) reconcileDisabled(announce = true)
            return
        }
        update { it.copy(enabled = enabled) }
        if (enabled) return
        viewModelScope.launch {
            _busy.value = true
            try {
                // purge 里有删目录、重建艺人/专辑关系这类阻塞活，别在主线程上跑
                val urls = withContext(Dispatchers.IO) { library.purge() }
                val freed =
                    withContext(Dispatchers.IO) {
                        WebDavAudioCache.removeKeys(app, urls)
                    }
                _testResult.value =
                    when {
                        urls.isEmpty() -> app.getString(R.string.webdav_disabled_empty)
                        freed > 0 -> app.getString(R.string.webdav_disabled_removed, urls.size, freed)
                        else -> app.getString(R.string.webdav_disabled_removed_no_cache, urls.size)
                    }
            } catch (e: Throwable) {
                Timber.tag("WebDav").w(e, "关闭 WebDAV 后清理失败")
                _testResult.value =
                    app.getString(
                        R.string.webdav_disabled_failed,
                        e.message ?: e.toString(),
                    )
            } finally {
                _busy.value = false
            }
        }
    }

    fun scan() {
        if (_busy.value) return
        _busy.value = true
        _scanStatus.value = 0 to null
        viewModelScope.launch {
            try {
                val (added, dirs) = library.scan { n -> _scanStatus.value = n to null }
                _scanStatus.value = added to "已收录 $added 首远端歌曲（遍历 $dirs 个目录）"
            } catch (e: Throwable) {
                Timber.tag("WebDav").w(e, "扫描失败")
                _scanStatus.value = 0 to (e.message ?: e.toString())
            } finally {
                _busy.value = false
            }
            // 扫描成功后后台预热封面：不预热的话首次滚列表是「一张张慢慢冒出来」。
            // 放在 finally 之后，不占用 busy（用户可以继续操作，预热自己跑完）。
            if (_scanStatus.value?.second?.startsWith("已收录") == true) {
                _prewarmProgress.value = 0 to 0
                try {
                    library.prewarmCovers { done, total -> _prewarmProgress.value = done to total }
                } catch (e: Throwable) {
                    Timber.tag("WebDav").d(e, "封面预热中断")
                } finally {
                    _prewarmProgress.value = null
                }
                // 再补参考响度：远端文件没有本地标签可读，只能按 Range 取开头一段。
                // 每首几十 KB，同样放后台跑完，不挡用户操作。
                _gainProgress.value = 0 to 0
                try {
                    library.sniffLoudness { done, total -> _gainProgress.value = done to total }
                } catch (e: Throwable) {
                    Timber.tag("WebDav").d(e, "响度标签读取中断")
                } finally {
                    _gainProgress.value = null
                }
            }
        }
    }

    fun test() {
        if (_busy.value) return
        val cfg = _config.value
        if (!cfg.hasServer) {
            _testResult.value = "请先填写服务器地址"
            return
        }
        _busy.value = true
        _testResult.value = null
        viewModelScope.launch {
            try {
                _testResult.value = WebDavClient.test(cfg) + " · 认证：" + WebDavHttp.authMode(cfg)
            } catch (e: Throwable) {
                _testResult.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    /** 封面诊断：对曲库第一首远端歌跑完整封面链路，结论给人话。 */
    fun diagnoseCover() {
        if (_busy.value) return
        _busy.value = true
        _testResult.value = null
        viewModelScope.launch {
            try {
                _testResult.value = library.diagnoseCover()
            } catch (e: Throwable) {
                _testResult.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    /** 歌词诊断：优先诊断正在播放的那首（用户报的问题就是手上这首），没有才退回曲库第一首。 */
    fun diagnoseLyrics() {
        if (_busy.value) return
        _busy.value = true
        _testResult.value = null
        val currentId =
            player.currentMediaItem.value
                ?.mediaId
                ?.toLongOrNull()
        viewModelScope.launch {
            try {
                _testResult.value = library.diagnoseLyrics(currentId)
            } catch (e: Throwable) {
                _testResult.value = e.message ?: e.toString()
            } finally {
                _busy.value = false
            }
        }
    }

    /** 清空缓存。阻塞 IO，放后台。 */
    fun clearCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                WebDavAudioCache.clear(app)
                WebDavCovers.clearBytes(app)
                me.spica27.spicamusic.storage.impl.webdav.WebDavLyrics
                    .clear(app)
            }
        }
    }
}

@Composable
fun WebDavDialogContent(
    embedded: Boolean = false,
    viewModel: WebDavViewModel =
        org.koin.compose.viewmodel
            .koinActivityViewModel(),
) {
    val backStack = LocalBackStack.current
    val config by viewModel.config.collectAsStateWithLifecycle()
    val scanStatus by viewModel.scanStatus.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val prewarmProgress by viewModel.prewarmProgress.collectAsStateWithLifecycle()
    val gainProgress by viewModel.gainProgress.collectAsStateWithLifecycle()

    var showPass by remember { mutableStateOf(false) }

    val statusBarTop =
        if (embedded) {
            WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        } else {
            0.dp
        }

    // 同一个内容树两用：对话框里包在 DialogContainer（卡片 + 玻璃）里，
    // 双栏模式作为右侧内容页直接铺满，不再画卡片。
    val body: @Composable () -> Unit = {
        Column(
            modifier =
                if (embedded) {
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp)
                        .verticalScroll(rememberScrollState())
                } else {
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .verticalScroll(rememberScrollState())
                },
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
                        text = stringResource(R.string.webdav_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.webdav_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { backStack.removeLastOrNull() }) {
                    Icon(
                        imageVector =
                            if (embedded) Icons.AutoMirrored.Filled.ArrowBack else Icons.Default.Close,
                        contentDescription =
                            stringResource(if (embedded) R.string.back else R.string.close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ── 启用 ──
            // 关闭是破坏性动作（曲库里的远端歌会被移除，重开要重扫），先确认一次：
            // 这个开关就在设置页首行，误触的概率不低。
            var confirmDisable by remember { mutableStateOf(false) }
            SwitchRow(
                title = stringResource(R.string.webdav_enabled),
                summary = if (config.enabled) stringResource(R.string.webdav_disable_hint) else null,
                checked = config.enabled,
                onCheckedChange = { on ->
                    if (!on && config.enabled && config.hasServer) {
                        confirmDisable = true
                    } else {
                        viewModel.setEnabled(on)
                    }
                },
            )
            if (confirmDisable) {
                AlertDialog(
                    onDismissRequest = { confirmDisable = false },
                    title = { Text(stringResource(R.string.webdav_disable_title)) },
                    text = { Text(stringResource(R.string.webdav_disable_message)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmDisable = false
                                viewModel.setEnabled(false)
                            },
                        ) { Text(stringResource(R.string.webdav_disable_confirm)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDisable = false }) {
                            Text(stringResource(R.string.cancel))
                        }
                    },
                )
            }

            // ── 服务器 ──
            OutlinedTextField(
                value = config.baseUrl,
                onValueChange = { v -> viewModel.update { c -> c.copy(baseUrl = v) } },
                label = { Text(stringResource(R.string.webdav_url)) },
                supportingText = { Text(stringResource(R.string.webdav_url_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = config.user,
                onValueChange = { v -> viewModel.update { c -> c.copy(user = v) } },
                label = { Text(stringResource(R.string.webdav_user)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = config.pass,
                onValueChange = { v -> viewModel.update { c -> c.copy(pass = v) } },
                label = { Text(stringResource(R.string.webdav_pass)) },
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
                value = config.path,
                onValueChange = { v -> viewModel.update { c -> c.copy(path = v) } },
                label = { Text(stringResource(R.string.webdav_path)) },
                supportingText = { Text(stringResource(R.string.webdav_path_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            // ── TLS ──
            SwitchRow(
                title = stringResource(R.string.webdav_tls),
                summary = stringResource(R.string.webdav_tls_hint),
                checked = config.allowBadTls,
                onCheckedChange = { viewModel.update { c -> c.copy(allowBadTls = it) } },
            )

            // ── 缓存 ──
            SwitchRow(
                title = stringResource(R.string.webdav_cache),
                summary = stringResource(R.string.webdav_cache_hint),
                checked = config.cacheEnabled,
                onCheckedChange = { viewModel.update { c -> c.copy(cacheEnabled = it) } },
            )
            CacheTierRow(
                label = stringResource(R.string.remote_cache_cap),
                tiers = WebDavStore.CACHE_TIERS,
                selectedGb = config.cacheGb,
                onSelect = { gb -> viewModel.update { c -> c.copy(cacheGb = gb) } },
                modifier = Modifier.alpha(if (config.cacheEnabled) 1f else 0.4f),
            )
            TextButton(onClick = viewModel::clearCache, enabled = config.cacheEnabled) {
                Text(stringResource(R.string.webdav_clear_cache))
            }

            // ── 操作 ──
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(onClick = viewModel::scan, enabled = config.enabled && config.hasServer && !busy) {
                    Text(stringResource(R.string.webdav_scan))
                }
                OutlinedButton(onClick = viewModel::test, enabled = config.hasServer && !busy) {
                    Text(stringResource(R.string.webdav_test))
                }
                OutlinedButton(onClick = viewModel::diagnoseCover, enabled = config.hasServer && !busy) {
                    Text(stringResource(R.string.webdav_cover_diag))
                }
                OutlinedButton(onClick = viewModel::diagnoseLyrics, enabled = config.hasServer && !busy) {
                    Text(stringResource(R.string.webdav_lyric_diag))
                }
            }

            scanStatus?.let { (progress, final) ->
                Text(
                    text =
                        if (final != null) {
                            final
                        } else if (progress > 0) {
                            stringResource(R.string.webdav_scanning, progress)
                        } else {
                            stringResource(R.string.webdav_scan_running)
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color =
                        if (final == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            testResult?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            prewarmProgress?.let { (done, total) ->
                if (total > 0) {
                    Text(
                        text = "正在预取封面 $done / $total",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }
            gainProgress?.let { (done, total) ->
                if (total > 0) {
                    Text(
                        text = "正在读取响度标签 $done / $total",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }

            Text(
                text = stringResource(R.string.webdav_footnote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }

    if (embedded) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
        ) {
            body()
        }
    } else {
        DialogContainer { body() }
    }
}

/** 宽屏双栏下渲染在右侧内容区的 WebDAV 音乐库设置。 */
@Composable
fun WebDavScreen() {
    WebDavDialogContent(embedded = true)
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
