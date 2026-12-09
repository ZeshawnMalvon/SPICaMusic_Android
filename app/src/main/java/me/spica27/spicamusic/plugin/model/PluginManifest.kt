package me.spica27.spicamusic.plugin.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * 插件包里的 `manifest.json`。
 *
 * 字段与 Lyrico 的插件协议保持一致，便于直接安装现成的插件包。
 * 宿主 API 版本固定为 [HOST_API_VERSION]，插件声明更高的 `minHostApiVersion` 时拒绝加载。
 */
@Immutable
@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val apiVersion: Int,
    val minHostApiVersion: Int = 1,
    val author: String = "",
    val description: String = "",
    val entry: String = "source.js",
    val includeDirs: List<String> = emptyList(),
    val icon: String? = null,
    val capabilities: List<String> = emptyList(),
    val configFields: List<PluginConfigField> = emptyList(),
) {
    val supportsLyrics: Boolean
        get() = capabilities.isEmpty() || capabilities.contains(CAPABILITY_LYRICS)

    val supportsCovers: Boolean
        get() = capabilities.contains(CAPABILITY_COVERS)

    /** 安装目录名，同时作为配置与缓存的隔离键 */
    val directoryName: String
        get() = id

    companion object {
        const val CAPABILITY_SONGS = "searchSongs"
        const val CAPABILITY_LYRICS = "getLyrics"
        const val CAPABILITY_COVERS = "searchCovers"

        /** 本实现遵循的插件协议版本 */
        const val PLUGIN_API_VERSION = 5

        /** 本实现提供的宿主 API 版本 */
        const val HOST_API_VERSION = 4
    }
}

@Immutable
@Serializable
data class PluginConfigField(
    val key: String,
    val title: String,
    val summary: String? = null,
    val group: String = "",
    val type: String,
    val required: Boolean = false,
    val defaultValue: String = "",
    val options: List<PluginConfigOption> = emptyList(),
) {
    val isInfoOnly: Boolean
        get() = type == "markdown"
}

@Immutable
@Serializable
data class PluginConfigOption(
    val value: String,
    val label: String,
    val summary: String = "",
)

/** 一个已安装的插件：清单 + 启用状态 + 当前配置 */
@Immutable
data class InstalledPlugin(
    val manifest: PluginManifest,
    val enabled: Boolean,
    val config: Map<String, String>,
)

/** 导入结果，用于在管理页给出明确反馈 */
sealed interface PluginImportResult {
    data class Success(
        val imported: List<PluginManifest>,
    ) : PluginImportResult

    data class Failure(
        val reason: String,
    ) : PluginImportResult
}
