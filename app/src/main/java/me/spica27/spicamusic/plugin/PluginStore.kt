package me.spica27.spicamusic.plugin

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.spica27.spicamusic.plugin.model.InstalledPlugin
import me.spica27.spicamusic.plugin.model.PluginImportResult
import me.spica27.spicamusic.plugin.model.PluginManifest
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * 插件的落盘位置与状态。
 *
 * 目录结构：
 * ```
 * filesDir/lyrics_plugins/
 * ├── state.json                 # 启用状态与用户配置
 * └── <plugin.id>/
 *     ├── manifest.json
 *     └── source.js
 * ```
 *
 * 导入只接受 ZIP 包（与 Lyrico 的分发格式一致）：包内可以含一个或多个
 * `<id>/manifest.json`，也兼容 manifest 直接放在压缩包根目录的情况。
 */
class PluginStore(
    context: Context,
) {
    private val root = File(context.filesDir, DIRECTORY_NAME)
    private val stateFile = File(root, STATE_FILE_NAME)
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    // ── 读取 ────────────────────────────────────────────────────────────

    fun installed(): List<InstalledPlugin> {
        val state = readState()
        val plugins =
            root
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory }
                .mapNotNull { dir -> readManifest(dir)?.let { manifest -> manifest to dir } }
                .map { (manifest, _) ->
                    InstalledPlugin(
                        manifest = manifest,
                        enabled = manifest.id !in state.disabled,
                        config = state.config[manifest.id].orEmpty(),
                    )
                }.sortedBy { it.manifest.name.lowercase() }
        return plugins
    }

    fun installedEnabled(): List<InstalledPlugin> = installed().filter { it.enabled }

    fun find(id: String): InstalledPlugin? = installed().firstOrNull { it.manifest.id == id }

    /** 入口脚本源码；缺失或超限返回 null */
    fun readEntryScript(plugin: InstalledPlugin): String? {
        val dir = File(root, plugin.manifest.directoryName)
        val entry = resolveInside(dir, plugin.manifest.entry) ?: return null
        if (!entry.isFile) return null
        if (entry.length() > MAX_SCRIPT_BYTES) {
            Timber.tag(TAG).w("入口脚本过大: ${entry.length()} bytes")
            return null
        }
        return runCatching { entry.readText() }.getOrNull()
    }

    /** 辅助脚本目录：目录名 → 该目录下所有 .js 文件内容，按文件名排序 */
    fun readIncludes(plugin: InstalledPlugin): List<Pair<String, String>> {
        val dir = File(root, plugin.manifest.directoryName)
        return plugin.manifest.includeDirs.flatMap { includeDir ->
            val target = resolveInside(dir, includeDir) ?: return@flatMap emptyList()
            if (!target.isDirectory) return@flatMap emptyList()
            target
                .listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension == "js" && it.length() <= MAX_SCRIPT_BYTES }
                .sortedBy { it.name }
                .mapNotNull { file ->
                    runCatching { file.name to file.readText() }.getOrNull()
                }
        }
    }

    fun iconFile(plugin: InstalledPlugin): File? {
        val path = plugin.manifest.icon ?: return null
        return resolveInside(File(root, plugin.manifest.directoryName), path)?.takeIf { it.isFile }
    }

    // ── 写入 ────────────────────────────────────────────────────────────

    fun setEnabled(
        pluginId: String,
        enabled: Boolean,
    ) {
        val state = readState()
        val disabled = state.disabled.toMutableSet()
        if (enabled) disabled.remove(pluginId) else disabled.add(pluginId)
        writeState(state.copy(disabled = disabled))
    }

    fun saveConfig(
        pluginId: String,
        config: Map<String, String>,
    ) {
        val state = readState()
        writeState(state.copy(config = state.config + (pluginId to config)))
    }

    fun configOf(pluginId: String): Map<String, String> = readState().config[pluginId].orEmpty()

    fun remove(pluginId: String) {
        val dir = File(root, pluginId)
        if (dir.isDirectory) dir.deleteRecursively()
        val state = readState()
        writeState(
            state.copy(
                disabled = state.disabled - pluginId,
                config = state.config - pluginId,
            ),
        )
    }

    /**
     * 导入 ZIP。包内可以含多个插件；同 ID 视为覆盖安装（保留原有配置与启用状态）。
     */
    suspend fun importZip(
        uri: Uri,
        openStream: (Uri) -> java.io.InputStream?,
    ): PluginImportResult =
        withContext(Dispatchers.IO) {
            val staging = File(cacheDir(), "plugin_import_${System.currentTimeMillis()}.zip")
            try {
                val input = openStream(uri) ?: return@withContext PluginImportResult.Failure("无法读取文件")
                input.use { source ->
                    staging.outputStream().use { sink -> source.copyTo(sink, DEFAULT_COPY_BUFFER) }
                }
                importZipFile(staging)
            } catch (e: IOException) {
                Timber.tag(TAG).w(e, "导入插件失败")
                PluginImportResult.Failure(e.message ?: "读取压缩包失败")
            } finally {
                staging.delete()
            }
        }

    private fun importZipFile(zip: File): PluginImportResult {
        val imported = mutableListOf<PluginManifest>()
        ZipFile(zip).use { archive ->
            val entries = archive.entries().toList().filter { !it.isDirectory }
            if (entries.isEmpty()) return PluginImportResult.Failure("压缩包是空的")
            if (entries.sumOf { it.size.coerceAtLeast(0) } > MAX_ARCHIVE_BYTES) {
                return PluginImportResult.Failure("压缩包过大")
            }

            // manifest 可能在包根目录，也可能在 <id>/ 下，逐个处理
            val manifests = entries.filter { it.name.substringAfterLast('/') == MANIFEST_NAME }
            if (manifests.isEmpty()) return PluginImportResult.Failure("压缩包里没有 manifest.json")

            for (manifestEntry in manifests) {
                val prefix = manifestEntry.name.substringBeforeLast('/', "")
                val manifest =
                    runCatching {
                        val text = archive.getInputStream(manifestEntry).bufferedReader().use { it.readText() }
                        json.decodeFromString<PluginManifest>(text)
                    }.getOrElse { error ->
                        Timber.tag(TAG).w(error, "解析 manifest 失败: ${manifestEntry.name}")
                        return PluginImportResult.Failure("manifest.json 格式不正确")
                    }

                validate(manifest)?.let { return PluginImportResult.Failure(it) }

                val target = File(root, manifest.directoryName)
                if (target.exists()) target.deleteRecursively()
                target.mkdirs()

                for (entry in entries) {
                    if (entry.isDirectory) continue
                    if (!entry.name.startsWith(if (prefix.isEmpty()) "" else "$prefix/")) continue
                    val relative = entry.name.removePrefix(if (prefix.isEmpty()) "" else "$prefix/")
                    if (relative.isEmpty()) continue
                    val destination = resolveInside(target, relative) ?: continue
                    destination.parentFile?.mkdirs()
                    archive.getInputStream(entry).use { source ->
                        destination.outputStream().use { sink -> source.copyTo(sink) }
                    }
                }
                imported += manifest
            }
        }
        if (imported.isEmpty()) return PluginImportResult.Failure("没有可安装的插件")
        return PluginImportResult.Success(imported)
    }

    /** 返回错误文案；通过则返回 null */
    private fun validate(manifest: PluginManifest): String? {
        if (!manifest.id.matches(ID_PATTERN)) return "插件 ID 不合法：${manifest.id}"
        if (manifest.name.isBlank()) return "插件名称为空"
        if (manifest.versionCode < 1) return "插件版本号不合法"
        if (manifest.apiVersion >
            PluginManifest.PLUGIN_API_VERSION
        ) {
            return "插件协议版本 ${manifest.apiVersion} 高于本应用支持的 ${PluginManifest.PLUGIN_API_VERSION}"
        }
        if (manifest.minHostApiVersion > PluginManifest.HOST_API_VERSION) {
            return "插件需要更高的宿主版本（${manifest.minHostApiVersion}）"
        }
        if (resolveName(manifest.entry) == null) return "入口脚本路径不合法"
        return null
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    private fun readManifest(dir: File): PluginManifest? {
        val file = File(dir, MANIFEST_NAME)
        if (!file.isFile || file.length() > MAX_MANIFEST_BYTES) return null
        return runCatching {
            json.decodeFromString<PluginManifest>(file.readText())
        }.onFailure { Timber.tag(TAG).w(it, "读取 ${dir.name} 的 manifest 失败") }.getOrNull()
    }

    private fun readState(): StoreState {
        if (!stateFile.isFile) return StoreState()
        return runCatching {
            json.decodeFromString<StoreState>(stateFile.readText())
        }.onFailure { Timber.tag(TAG).w(it, "读取插件状态失败") }.getOrDefault(StoreState())
    }

    private fun writeState(state: StoreState) {
        runCatching {
            root.mkdirs()
            stateFile.writeText(json.encodeToString(StoreState.serializer(), state))
        }.onFailure { Timber.tag(TAG).w(it, "写入插件状态失败") }
    }

    private fun cacheDir(): File = File(root.parentFile ?: root, "plugin_staging").apply { mkdirs() }

    /** 解析相对路径并确保没有越出插件目录 */
    private fun resolveInside(
        base: File,
        relative: String,
    ): File? {
        val cleaned = resolveName(relative) ?: return null
        val resolved = File(base, cleaned)
        return runCatching {
            val basePath = base.canonicalPath
            val targetPath = resolved.canonicalPath
            if (targetPath == basePath || targetPath.startsWith("$basePath${File.separator}")) resolved else null
        }.getOrNull()
    }

    private fun resolveName(relative: String): String? {
        if (relative.isBlank()) return null
        if (relative.startsWith("/") || relative.startsWith("\\")) return null
        if (relative.contains("..")) return null
        if (relative.contains("://")) return null
        return relative.replace('\\', '/')
    }

    @Serializable
    private data class StoreState(
        val disabled: Set<String> = emptySet(),
        val config: Map<String, Map<String, String>> = emptyMap(),
    )

    private companion object {
        const val TAG = "PluginStore"

        const val DIRECTORY_NAME = "lyrics_plugins"

        const val STATE_FILE_NAME = "state.json"

        const val MANIFEST_NAME = "manifest.json"

        const val MAX_MANIFEST_BYTES = 256L * 1024

        const val MAX_SCRIPT_BYTES = 4L * 1024 * 1024

        const val MAX_ARCHIVE_BYTES = 32L * 1024 * 1024

        const val DEFAULT_COPY_BUFFER = 64 * 1024

        /** 反向域名格式 */
        val ID_PATTERN = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_-]+)+$")
    }
}
