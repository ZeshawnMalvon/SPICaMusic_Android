package me.spica27.spicamusic.common.entity

/**
 * 主题模式。未设置（空值）时按 [legacyDark] 兼容旧版「深色模式」布尔开关：
 * 旧版开过深色则迁移为深色，否则跟随系统。
 */
enum class ThemeMode(val value: String) {
    System("system"),
    Light("light"),
    Dark("dark"),
    ;

    companion object {
        fun fromString(
            value: String,
            legacyDark: Boolean = false,
        ): ThemeMode =
            when {
                entries.any { it.value == value } ->
                    entries.first { it.value == value }

                legacyDark -> Dark
                else -> System
            }
    }
}
