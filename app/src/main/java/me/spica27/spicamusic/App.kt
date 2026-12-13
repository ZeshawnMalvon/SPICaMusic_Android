package me.spica27.spicamusic

import android.app.Application
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.spcia.lyric_core.di.extraInfoModule
import me.spica27.spicamusic.artwork.ArtworkLoader
import me.spica27.spicamusic.artwork.ArtworkTreeRoot
import me.spica27.spicamusic.audioeffects.AudioEffectsApplier
import me.spica27.spicamusic.crash.CrashHandler
import me.spica27.spicamusic.di.AppModule
import me.spica27.spicamusic.feature.library.domain.MusicScanUseCases
import me.spica27.spicamusic.feature.library.domain.PlayHistoryUseCases
import me.spica27.spicamusic.feature.library.domain.ScanFolderUseCases
import me.spica27.spicamusic.feature.library.domain.libraryDomainModule
import me.spica27.spicamusic.feature.lyrics.domain.lyricsDomainModule
import me.spica27.spicamusic.feature.player.domain.playerDomainModule
import me.spica27.spicamusic.feature.settings.domain.SettingsUseCases
import me.spica27.spicamusic.feature.settings.domain.settingsDomainModule
import me.spica27.spicamusic.player.api.IMusicPlayer
import me.spica27.spicamusic.player.impl.SpicaPlayer
import me.spica27.spicamusic.service.FloatingLyricsService
import me.spica27.spicamusic.service.PlaybackService
import me.spica27.spicamusic.service.webdav.WebDavAudioCache
import me.spica27.spicamusic.storage.impl.di.storageModule
import me.spica27.spicamusic.storage.impl.feiniu.FeiniuClient
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.GlobalContext.startKoin
import timber.log.Timber

/**
 * 应用程序类
 * 负责初始化 Koin 依赖注入、ImageLoader 和其他全局配置
 */
class App : Application() {
    private val musicScanService: MusicScanUseCases by inject()

    private val musicPlayer: IMusicPlayer by inject()

    private val playHistoryUseCases: PlayHistoryUseCases by inject()

    private val audioEffectsApplier: AudioEffectsApplier by inject()

    private val scanFolderUseCases: ScanFolderUseCases by inject()

    private val songDao: me.spica27.spicamusic.storage.impl.dao.SongDao by inject()

    private val webDavLibrary: me.spica27.spicamusic.storage.impl.webdav.WebDavLibrary by inject()

    private val settingsUseCases: SettingsUseCases by inject()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 前台的失效歌曲轮询；退到后台就取消 */
    private var verifyJob: Job? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        instance = this

        // 初始化日志。release 也 plant：车机排障靠 adb logcat 抓 MediaButton/WebDav，
        // 没有树日志全是空，之前方控查了三轮拿不到日志就是栽在这里
        Timber.plant(Timber.DebugTree())

        // 进程唯一的封面加载器，Compose / 通知 / MediaSession 共用
        ArtworkLoader.install(this)

        // 初始化 Koin 依赖注入
        startKoin {
            androidLogger()
            androidContext(this@App)
            modules(
                storageModule, // 数据模块 (feature-library-data)
                SpicaPlayer.createModule(PlaybackService::class.java), // 数据模块 (feature-player-data)
                libraryDomainModule,
                playerDomainModule,
                settingsDomainModule,
                lyricsDomainModule,
                AppModule.appModule, // 应用模块
                extraInfoModule,
            )
        }

        // 远端歌曲（WebDAV / 飞牛音乐）的专辑、歌手卡片只带代表曲 id，没有地址：
        // 给封面解析补一个按 id 回查音频地址的口子
        ArtworkLoader.remotePath = { id ->
            runCatching { songDao.getSongByMediaStoreId(id)?.path }.getOrNull()
        }

        // 额外扫描目录的 SAF 权限供封面解析读取同目录图片
        appScope.launch {
            scanFolderUseCases
                .getExtraFoldersFlow()
                .map { folders ->
                    folders
                        .filter { it.isAccessible }
                        .mapNotNull { folder ->
                            folder.pathPrefix?.let { ArtworkTreeRoot(folder.uriString.toUri(), it.trimEnd('/')) }
                        }
                }.distinctUntilChanged()
                .collect(ArtworkLoader::updateTreeRoots)
        }

        // Koin 启动后：加载并应用持久化音效设置
        audioEffectsApplier.start(appScope)

        // 播放历史保留窗裁剪：启动后台跑一次，把原始明细钉在保留窗内（只删明细、不动全时段汇总）
        appScope.launch {
            runCatching { playHistoryUseCases.pruneHistory() }
                .onFailure { Timber.w(it, "播放历史裁剪失败") }
        }

        // 曲库检查：数据库升级后的重建、标签提取版本升级、解释规则变化时后台处理；无权限或已是最新则直接返回
        appScope.launch {
            runCatching { musicScanService.ensureLibraryUpToDate() }
                .onFailure { Timber.w(it, "曲库检查失败") }
        }

        // 远端曲库对账：WebDAV 已经关掉、曲库里却还留着它的歌时清掉。
        // 「关闭」那条链路只有一次机会（关设置页 / 进程被杀 / 清理抛异常都会留下
        // 「开关是关的、歌还在、点了还能放」的状态，而开关已经关着，用户再点也
        // 触发不了第二次清理），所以每次启动兜一次底。
        appScope.launch {
            runCatching {
                val urls = webDavLibrary.purgeIfDisabled()
                if (urls.isNotEmpty()) {
                    val freed = WebDavAudioCache.removeKeys(this@App, urls)
                    Timber.tag("WebDav").i("启动对账：清掉 %d 首残留歌曲，回收 %d 个缓存分片", urls.size, freed)
                }
            }.onFailure { Timber.w(it, "远端曲库对账失败") }
        }

        // 失效歌曲检测：应用没运行的期间被删除的本地文件，启动后对账移除（列表自动刷新）
        appScope.launch {
            runCatching { musicScanService.verifyLocalFiles() }
                .onFailure { Timber.w(it, "失效歌曲检测失败") }
        }

        // 飞牛音乐会话续期：令牌过期在播放路径上没有重试机会，
        // 开机先静默续一次（没配置飞牛就是一次空返回）
        appScope.launch {
            runCatching { FeiniuClient.ensureSession(this@App) }
                .onFailure { Timber.w(it, "飞牛会话续期失败") }
        }

        // 桌面歌词：开关持久化为开且有权限时恢复悬浮窗（进程被杀 / 重启后）
        appScope.launch {
            runCatching {
                val enabled =
                    settingsUseCases.getBoolean(SettingsUseCases.Keys.FLOATING_LYRICS_ENABLED, false).first()
                if (enabled && FloatingLyricsService.canDraw(this@App)) {
                    FloatingLyricsService.start(this@App)
                }
            }.onFailure { Timber.w(it, "桌面歌词恢复失败") }
        }

        // 启动 MediaStore 变更监听
        setupMediaStoreObserver()
        // FFT 采样跟随应用前后台状态
        setupFftLifecycle()
        CrashHandler.init(this)
    }

    /**
     * FFT 频谱采样跟随应用前后台切换：
     * 前台开启采样供可视化使用，后台停止采样以降低功耗。
     * 处理器默认关闭，进程在后台被拉起（如媒体恢复）时不会采样。
     */
    private fun setupFftLifecycle() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    musicPlayer.fftProcessor.enable()
                    Timber.d("应用进入前台，FFT 采样已开启")
                }

                override fun onStop(owner: LifecycleOwner) {
                    musicPlayer.fftProcessor.disable()
                    Timber.d("应用进入后台，FFT 采样已停止")
                }
            },
        )
    }

    /**
     * 设置 MediaStore 变更监听
     * 绑定到应用生命周期，前台时监听，后台时停止（节省资源）
     */
    private fun setupMediaStoreObserver() {
        // 立即启动监听器
        musicScanService.startMediaStoreObserver()
        Timber.i("MediaStore 监听器已启动")

        // 监听应用前后台切换，优化资源使用
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    // 应用进入前台，启动监听
                    musicScanService.startMediaStoreObserver()
                    Timber.d("应用进入前台，MediaStore 监听器已启动")
                    startForegroundVerify()
                }

                override fun onStop(owner: LifecycleOwner) {
                    // 应用进入后台，停止监听
                    musicScanService.stopMediaStoreObserver()
                    Timber.d("应用进入后台，MediaStore 监听器已停止")
                    verifyJob?.cancel()
                    verifyJob = null
                }
            },
        )
    }

    /**
     * 前台的失效歌曲轮询。
     *
     * MediaStore 的 ContentObserver 只在「应用活着且在前台」时能收到通知，
     * 而且经 SMB / 数据线 / 清理工具删除的文件，MediaStore 本身可能都不知道 ——
     * 车机上应用常年不退出，用户删完歌回到列表还是原样，看起来像删除没生效。
     * 所以前台每半分钟对一次账：集合比对只是一次 MediaStore 查询，很便宜；
     * 逐个 stat 的磁盘对账在 verifyLocalFiles 内部自带 10 分钟限流。
     */
    private fun startForegroundVerify() {
        verifyJob?.cancel()
        verifyJob =
            appScope.launch {
                while (isActive) {
                    runCatching { musicScanService.verifyLocalFiles() }
                        .onFailure { Timber.w(it, "失效歌曲检测失败") }
                    delay(VERIFY_POLL_MS)
                }
            }
    }

    companion object {
        private lateinit var instance: App

        /** 前台失效歌曲轮询间隔：集合比对只是一次 MediaStore 查询，这个频率开销可忽略 */
        private const val VERIFY_POLL_MS = 30_000L

        fun getInstance(): App = instance
    }
}
