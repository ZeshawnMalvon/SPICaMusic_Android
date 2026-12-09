package me.spica27.spicamusic.ui.plugin

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.spica27.spicamusic.R
import me.spica27.spicamusic.plugin.PluginManagerViewModel
import me.spica27.spicamusic.plugin.model.InstalledPlugin
import me.spica27.spicamusic.plugin.model.PluginConfigField
import me.spica27.spicamusic.plugin.model.PluginManifest
import me.spica27.spicamusic.ui.navigation.LocalBackStack
import org.koin.compose.viewmodel.koinViewModel

/**
 * 歌词插件管理：导入 ZIP、启停、配置、卸载。
 *
 * 插件跑在应用内的 QuickJS 里，能力声明与 Lyrico 的插件协议一致，
 * 因此现成的插件包可以直接安装。
 */
@Composable
fun PluginManagerScreen() {
    val backStack = LocalBackStack.current
    val viewModel: PluginManagerViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val pickPackage =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) viewModel.importZip(uri)
        }

    LaunchedEffect(state.message) {
        state.message?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            viewModel.onMessageShown()
        }
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { backStack.removeLastOrNull() }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stringResource(R.string.plugin_manager_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (state.importing) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(12.dp))
            } else {
                TextButton(onClick = { pickPackage.launch("*/*") }) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.plugin_import))
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.engineAvailable) {
                InfoCard(
                    text = stringResource(R.string.plugin_engine_unavailable),
                    container = MaterialTheme.colorScheme.errorContainer,
                    content = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            InfoCard(
                text = stringResource(R.string.plugin_manager_hint),
                container = MaterialTheme.colorScheme.surfaceContainerHigh,
                content = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.loading) {
                Box(modifier = Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (state.plugins.isEmpty()) {
                EmptyPlugins()
            } else {
                state.plugins.forEach { plugin ->
                    PluginCard(
                        plugin = plugin,
                        expanded = state.expandedPluginId == plugin.manifest.id,
                        onToggleEnabled = { enabled -> viewModel.setEnabled(plugin.manifest.id, enabled) },
                        onToggleExpanded = { viewModel.toggleExpanded(plugin.manifest.id) },
                        onRemove = { viewModel.remove(plugin.manifest.id) },
                        onSaveConfig = { config -> viewModel.saveConfig(plugin.manifest.id, config) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun EmptyPlugins() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Extension,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(44.dp),
        )
        Text(
            text = stringResource(R.string.plugin_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.plugin_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PluginCard(
    plugin: InstalledPlugin,
    expanded: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleExpanded: () -> Unit,
    onRemove: () -> Unit,
    onSaveConfig: (Map<String, String>) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f).clickable(onClick = onToggleExpanded)) {
                    Text(
                        text = plugin.manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text =
                            buildString {
                                append("v").append(plugin.manifest.versionName)
                                plugin.manifest.author
                                    .takeIf { it.isNotBlank() }
                                    ?.let { append(" · ").append(it) }
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = plugin.enabled, onCheckedChange = onToggleEnabled)
            }
            val capabilities = capabilityLabels(plugin.manifest)
            if (capabilities.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = capabilities.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            plugin.manifest.description.takeIf { it.isNotBlank() }?.let { description ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (plugin.manifest.configFields.isNotEmpty()) {
                    TextButton(onClick = onToggleExpanded) {
                        Text(
                            if (expanded) {
                                stringResource(R.string.plugin_config_collapse)
                            } else {
                                stringResource(R.string.plugin_config_expand)
                            },
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.plugin_remove))
                }
            }
            if (expanded && plugin.manifest.configFields.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                PluginConfigEditor(
                    fields = plugin.manifest.configFields,
                    initial = plugin.config,
                    onSave = onSaveConfig,
                )
            }
        }
    }
}

@Composable
private fun PluginConfigEditor(
    fields: List<PluginConfigField>,
    initial: Map<String, String>,
    onSave: (Map<String, String>) -> Unit,
) {
    // 用 SnapshotStateMap：输入时直接触发重组，不需要额外的 tick 变量
    val values =
        remember(fields, initial) {
            mutableStateMapOf<String, String>().apply {
                fields.forEach { field -> put(field.key, initial[field.key] ?: field.defaultValue) }
            }
        }

    Column(
        modifier = Modifier.padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        fields.forEach { field ->
            when (field.type) {
                "markdown" ->
                    Text(
                        text = field.defaultValue,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                "switch" ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(field.title, style = MaterialTheme.typography.bodyLarge)
                            field.summary?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Switch(
                            checked = values[field.key] == "true",
                            onCheckedChange = {
                                values[field.key] = it.toString()
                            },
                        )
                    }
                "dropdown" ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(field.title, style = MaterialTheme.typography.bodyLarge)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            field.options.forEach { option ->
                                FilterChip(
                                    selected = values[field.key] == option.value,
                                    onClick = {
                                        values[field.key] = option.value
                                    },
                                    label = { Text(option.label) },
                                )
                            }
                        }
                    }
                else ->
                    OutlinedTextField(
                        value = values[field.key].orEmpty(),
                        onValueChange = {
                            values[field.key] = it
                        },
                        label = { Text(field.title) },
                        supportingText = field.summary?.let { { Text(it) } },
                        singleLine = field.type != "textarea",
                        visualTransformation =
                            if (field.type == "password") PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType =
                                    if (field.type == "number") {
                                        androidx.compose.ui.text.input.KeyboardType.Number
                                    } else {
                                        androidx.compose.ui.text.input.KeyboardType.Text
                                    },
                            ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    )
            }
        }
        TextButton(onClick = { onSave(values) }) {
            Text(stringResource(R.string.save))
        }
    }
}

@Composable
private fun InfoCard(
    text: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = container,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = content,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun capabilityLabels(manifest: PluginManifest): List<String> {
    val labels = mutableListOf<String>()
    if (manifest.capabilities.isEmpty() || manifest.capabilities.contains(PluginManifest.CAPABILITY_SONGS)) {
        labels += stringResource(R.string.plugin_capability_songs)
    }
    if (manifest.supportsLyrics) labels += stringResource(R.string.plugin_capability_lyrics)
    if (manifest.supportsCovers) labels += stringResource(R.string.plugin_capability_covers)
    return labels
}
