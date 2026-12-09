package me.spica27.spicamusic.plugin

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.plugin.js.QuickJsRuntime
import me.spica27.spicamusic.plugin.model.InstalledPlugin
import me.spica27.spicamusic.plugin.model.PluginImportResult
import timber.log.Timber

@Immutable
data class PluginManagerState(
    val loading: Boolean = true,
    val plugins: List<InstalledPlugin> = emptyList(),
    val importing: Boolean = false,
    val message: String? = null,
    /** 展开配置面板的插件 ID */
    val expandedPluginId: String? = null,
    val engineAvailable: Boolean = QuickJsRuntime.isLoaded,
)

class PluginManagerViewModel(
    private val app: Application,
    private val store: PluginStore,
) : ViewModel() {
    private val _state = MutableStateFlow(PluginManagerState())
    val state: StateFlow<PluginManagerState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val plugins = withContext(Dispatchers.IO) { store.installed() }
            _state.update { it.copy(loading = false, plugins = plugins) }
        }
    }

    fun importZip(uri: Uri) {
        if (_state.value.importing) return
        viewModelScope.launch {
            _state.update { it.copy(importing = true, message = null) }
            val result =
                store.importZip(uri) { target ->
                    runCatching { app.contentResolver.openInputStream(target) }.getOrNull()
                }
            val message =
                when (result) {
                    is PluginImportResult.Success ->
                        "已导入 ${result.imported.size} 个插件：" + result.imported.joinToString("、") { it.name }
                    is PluginImportResult.Failure -> result.reason
                }
            val plugins = withContext(Dispatchers.IO) { store.installed() }
            _state.update { it.copy(importing = false, plugins = plugins, message = message) }
            Timber.tag(TAG).d("导入插件: $message")
        }
    }

    fun setEnabled(
        pluginId: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.setEnabled(pluginId, enabled) }
            refresh()
        }
    }

    fun remove(pluginId: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.remove(pluginId) }
            refresh()
        }
    }

    fun toggleExpanded(pluginId: String) {
        _state.update { current ->
            current.copy(expandedPluginId = if (current.expandedPluginId == pluginId) null else pluginId)
        }
    }

    fun saveConfig(
        pluginId: String,
        config: Map<String, String>,
    ) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.saveConfig(pluginId, config) }
            _state.update { it.copy(message = "配置已保存", expandedPluginId = null) }
            refresh()
        }
    }

    fun onMessageShown() = _state.update { it.copy(message = null) }

    private companion object {
        const val TAG = "PluginManager"
    }
}
