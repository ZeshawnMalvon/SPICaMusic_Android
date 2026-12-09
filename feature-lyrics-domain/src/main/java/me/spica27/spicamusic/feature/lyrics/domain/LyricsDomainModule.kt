package me.spica27.spicamusic.feature.lyrics.domain

import org.koin.dsl.module

val lyricsDomainModule =
    module {
        single {
            LyricsUseCases(
                apiClient = get(),
                lyricRepository = get(),
                lyricSourceReader = get(),
                // 插件源由 app 层注册；没有插件时取不到，走空实现
                extraSource = getOrNull<ExtraLyricsSource>(),
            )
        }
    }
