/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.suanran.dreambox.BuildConfig
import com.suanran.dreambox.common.util.AppLanguageManager
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.FirstRunInitializer
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.bridge.Bridge
import com.suanran.dreambox.core.contract.AppLogSettings
import com.suanran.dreambox.core.contract.AppShutdownHandler
import com.suanran.dreambox.core.contract.CustomRoutingInitializer
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.contract.RuntimeLogWriter
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.core.util.coroutine.StartupTaskCoordinator
import com.suanran.dreambox.core.util.coroutine.safeRun
import com.suanran.dreambox.core.util.coroutine.safeRunSilent
import com.suanran.dreambox.core.util.path.APPLICATION_SCOPE_NAME
import com.suanran.dreambox.core.util.path.SubStorePaths
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import com.suanran.dreambox.data.collector.AppTrafficStatisticsCollector
import com.suanran.dreambox.data.logging.AppLogBridge
import com.suanran.dreambox.data.logging.AppLogBuffer
import com.suanran.dreambox.data.logging.AppPersistentLog
import com.suanran.dreambox.data.logging.AppLogTree
import com.suanran.dreambox.data.logging.CrashHandler
import com.suanran.dreambox.data.store.AppSettingsStore
import com.suanran.dreambox.data.store.FeatureStore
import com.suanran.dreambox.di.ServiceBootstrapReaderImpl
import com.suanran.dreambox.di.appModule
import com.suanran.dreambox.feature.about.GitHubUpdateManager
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.AppScreenState
import com.suanran.dreambox.runtime.client.ProxyFacade
import com.suanran.dreambox.runtime.client.util.ProxyAutoStartUtils
import com.suanran.dreambox.runtime.service.android.RuntimeRecoveryWorker
import com.suanran.dreambox.runtime.service.android.WifiAutomationService
import com.suanran.dreambox.runtime.service.profile.ProfileProcessor
import com.tencent.mmkv.MMKV
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.qualifier.named
import org.tukaani.xz.XZInputStream
import timber.log.Timber

class App : Application() {
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        lateinit var instance: App
            private set
        private const val GEO_EXTRACT_MAX_FAILURES = 3
    }

    override fun onCreate() {
        super.onCreate()

        instance = this
        // 持久化日志先行：后续所有初始化错误都能落盘（filesDir/logs/app-diagnostic.log）。
        AppPersistentLog.init(this)
        // 加固：签名自校验，被换签/二次打包直接拒绝启动（DEBUG 包不查）
        if (!BuildConfig.DEBUG && !com.suanran.dreambox.security.IntegrityGuard.verify(this)) {
            throw IllegalStateException("签名校验失败：请安装官方版本")
        }
        if (BuildConfig.DEBUG && Timber.forest().isEmpty()) {
            Timber.plant(Timber.DebugTree())
        }
        AppScreenState.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = AppForegroundState.onActivityResumed()
            override fun onActivityPaused(activity: Activity) = AppForegroundState.onActivityPaused()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 阶段1：核心基础架构（logging, crash handler, native globals）
        val koin = try {
            initCoreInfrastructure()
        } catch (e: Exception) {
            Timber.e(e, "Fatal error during core infrastructure init")
            CrashHandler.init(this)
            return
        }
        // 阶段2：应用用户设置
        // 1.222：根进程（uid 0）只跑核心基础设施，后续预热/自动启动/更新检查
        // 全部跳过。根进程里跑 ProxyFacade 预热与自动启动会反过来触发 RootTun
        // 绑定，与正在进行的绑定互相干扰；根服务自身会初始化所需组件。
        if (android.os.Process.myUid() == 0) {
            return
        }
        // 1.251 工具箱临时规则：应用重启自动清掉。只在主进程清——根进程（uid 0）
        // 会在 RootTun 启动时另起 App.onCreate，在那里清会把正在用的规则清掉。
        safeRun("App", "Clear temp rules on app restart") {
            com.suanran.dreambox.core.util.TempRuleStore.clear(filesDir)
        }
        startupScope.launch {
            safeRun("App", "Apply user settings") { applyUserSettings(koin) }
        }
        // 阶段2a：在后台线程上预加载原生桥接库
        startupScope.launch {
            withContext(Dispatchers.IO) {
                safeRun("App", "Bridge preload") { Bridge.preload() }
                // 模块 MITM 引擎：覆写里的路由规则重启后还在，引擎必须跟着回来，
                // 否则 MITM 域名会打到没人监听的 127.0.0.1:18099。
                safeRun("App", "Module MITM sync") {
                    com.suanran.dreambox.feature.settings.presentation.module.MitmManager
                        .syncFromDisk(this@App)
                }
            }
        }
        // "按需 mihomo 日志→AppLogBuffer 订阅。
        // 仅在日志预览可见或运行时日志记录激活时启用。"
        val applicationScope = koin.get<CoroutineScope>(named(APPLICATION_SCOPE_NAME))
        applicationScope.launch {
            var streamJob: Job? = null
            AppLogBridge.mihomoSubscriptionDemand.collect { needed ->
                if (!needed) {
                    streamJob?.cancelAndJoin()
                    streamJob = null
                    Clash.unsubscribeLogcat()
                    return@collect
                }
                if (streamJob?.isActive == true) {
                    return@collect
                }
                streamJob =
                    launch(Dispatchers.IO) {
                        safeRunSilent("App", "Mihomo on-demand log subscription") {
                            val channel = Clash.subscribeLogcat()
                            try {
                                for (msg in channel) {
                                    val priority =
                                        when (msg.level) {
                                            LogMessage.Level.Error -> android.util.Log.ERROR
                                            LogMessage.Level.Warning -> android.util.Log.WARN
                                            LogMessage.Level.Info -> android.util.Log.INFO
                                            LogMessage.Level.Debug -> android.util.Log.DEBUG
                                            LogMessage.Level.Silent -> android.util.Log.VERBOSE
                                            LogMessage.Level.Unknown -> android.util.Log.DEBUG
                                        }
                                    AppLogBridge.mihomoLogSink?.invoke(priority, "mihomo", msg.message)
                                }
                            } finally {
                                channel.cancel()
                                Clash.unsubscribeLogcat()
                            }
                        }
                    }
            }
        }
        // 阶段2b：从不完整的文件操作（原子重命名残留物）中恢复
        startupScope.launch {
            withContext(Dispatchers.IO) {
                safeRun("App", "Startup recovery") { recoverIncompleteOperations() }
            }
        }
        // 阶段3：启动更新检查协程
        safeRun("App", "Schedule update check") { startUpdateCheck(koin, applicationScope) }
        safeRun("App", "Schedule runtime recovery") { observeRuntimeRecoveryScheduling(koin, applicationScope) }
        // 阶段4：延迟运行时任务（geo assets, traffic collector, auto-start）
        safeRun("App", "Schedule deferred startup tasks") { scheduleDeferredStartupTasks(koin) }
        // 阶段5：独立生命周期观察者（始终安全可启动）
        applicationScope.launch { observeAndBroadcastForegroundState() }
    }
    /**
     * 第 1 阶段：初始化日志记录、崩溃处理器、全局上下文、MMKV 和 Koin 依赖注入。
     * 成功时返回 Koin 实例；严重失败时抛出异常。
     */
    private fun initCoreInfrastructure(): Koin {
        if (Timber.forest().isEmpty()) Timber.plant(AppLogTree())
        CrashHandler.init(this)
        AppLogBridge.runtimeLogWriter = null
        AppLogBridge.mihomoLogSink = { priority, tag, message ->
            AppLogBuffer.forceAdd(priority, tag, message)
        }
        Global.init(this)
        com.suanran.dreambox.core.BuildConfigHolder.init(
            versionName = BuildConfig.VERSION_NAME,
            applicationId = BuildConfig.APPLICATION_ID,
            uiBuildId = BuildConfig.UI_BUILD_ID,
            kernelGitVersion = BuildConfig.KERNEL_GIT_VERSION,
        )
        Components.register(
            mainActivityClassName = MainActivity::class.java.name,
            proxySheetActivityClassName = ProxySheetActivity::class.java.name,
        )
        MMKV.disableProcessModeChecker()
        MMKV.initialize(this)
        Timber.d("Core infrastructure initialized")
        val koin = startKoin {
            androidContext(this@App)
            modules(appModule)
        }.koin
        AppLogBridge.runtimeLogWriter = koin.get<RuntimeLogWriter>()::writeLog
        ServiceBootstrapHolder.initialize(
            ServiceBootstrapReaderImpl(
                appSettingsStore = koin.get(),
                featureStore = koin.get(),
                networkSettingsStore = koin.get(),
                mmkvProvider = koin.get(),
            )
        )
        return koin
    }
    /**
     * 阶段 2：应用已保存的用户偏好设置（语言、日志级别、预测性返回、功能版本）。
     */
    private fun applyUserSettings(koin: Koin) {
        val appSettingsStorage: AppSettingsStore = koin.get()
        val appLogSettings: AppLogSettings = koin.get()
        appLogSettings.minLogLevel = appSettingsStorage.logLevel.value
        AppLanguageManager.apply(appSettingsStorage.appLanguage.value)
        val featureStore: FeatureStore = koin.get()
        featureStore.syncAppVersion(BuildConfig.VERSION_CODE)
    }
    /**
     * 阶段三：观察自动检查更新偏好，并相应地启动/停止。
     */
    private fun startUpdateCheck(koin: Koin, applicationScope: CoroutineScope) {
        val appSettingsStorage: AppSettingsStore = koin.get()
        val updateManager: GitHubUpdateManager = koin.get()
        applicationScope.launch {
            appSettingsStorage.autoCheckAppUpdate.state.collect { enabled ->
                if (enabled) {
                    updateManager.startAutoCheck(this)
                } else {
                    updateManager.stopAutoCheck()
                }
            }
        }
    }
    /** 仅在"自动重启"开启时调度周期性运行时恢复检查，关闭即取消，避免无谓的后台唤醒。*/
    private fun observeRuntimeRecoveryScheduling(koin: Koin, applicationScope: CoroutineScope) {
        val appSettingsStorage: AppSettingsStore = koin.get()
        applicationScope.launch {
            appSettingsStorage.automaticRestart.state.collect { enabled ->
                if (enabled) {
                    RuntimeRecoveryWorker.schedule(this@App)
                } else {
                    RuntimeRecoveryWorker.cancel(this@App)
                }
            }
        }
    }
    /**
     * 阶段 4：在后台范围调度延迟任务（地理资产、预热、自动启动）。
     */
    private fun scheduleDeferredStartupTasks(koin: Koin) {
        val featureStore: FeatureStore = koin.get()
        StartupTaskCoordinator.startWarmup(startupScope) {
            withContext(Dispatchers.IO) {
                safeRun("App", "Prepare geo assets") { ensureGeoAssetsPrepared() }
            }
            safeRun("App", "Bootstrap custom routing defaults") { koin.get<CustomRoutingInitializer>().ensureDefaultContent() }
            safeRun("App", "Init traffic collector") { koin.get<AppTrafficStatisticsCollector>() }
            safeRun("App", "Proxy preview warm-up") { koin.get<ProxyFacade>().awaitProxyGroupWarmUp() }
            safeRun("App", "Schedule profile auto-update") { ProfileProcessor.AutoUpdate.scheduleAll(this@App) }
            if (featureStore.isFirstTimeOpen()) {
                withContext(Dispatchers.IO) {
                    safeRun("App", "First-open asset initialization") {
                        koin.getAll<FirstRunInitializer>().forEach { it.initialize() }
                        featureStore.markFirstOpenHandled()
                    }
                }
            }
        }
        val networkSettingsStorage = koin.get<NetworkSettingsReader>()
        // Use applicationScope so auto-start survives startupScope cancellation (e.g. onTrimMemory).
        val applicationScope = koin.get<CoroutineScope>(named(APPLICATION_SCOPE_NAME))
        applicationScope.launch {
            StartupTaskCoordinator.awaitWarmup()
            // Restore Wi-Fi automation service if the user previously enabled it.
            safeRun("App", "Restore Wi-Fi automation") {
                if (
                    networkSettingsStorage.wifiAutomationEnabled.value ||
                        networkSettingsStorage.simAutomationEnabled.value
                ) {
                    WifiAutomationService.start(this@App)
                }
            }
            if (!AutoStartSessionGate.tryBeginAutoActions()) return@launch
            var handled = false
            try {
                ProxyAutoStartUtils.checkAndAutoStart(
                    context = this@App,
                    featureStore = featureStore,
                    proxyFacade = koin.get(),
                    profilesRepository = koin.get(),
                    appSettingsStorage = koin.get(),
                    networkSettingsStorage = koin.get(),
                    serviceCache = koin.get(qualifier = named("service_cache")),
                )
                handled = true
            } finally {
                AutoStartSessionGate.finishAutoActions(markHandled = handled)
            }
        }
    }
    /**
     *  从不完整的原子文件操作中恢复。如果进程在 rename(old→bak) 与 rename(new→target) 之间被终止，则 .bak 目录会被孤立，且目标文件丢失。
     *  此机制在启动时会恢复 .bak→target。
     *
     *  涵盖范围：
     *  - 配置文件更新：imported/{uuid}.bak→imported/{uuid}
     *  - 备份还原：imported.bak, overrides.bak, substore-data.bak,
     *    packs.bak, sshtty-data.bak, webdav-data.bak（C-20：与
     *    BackupRepository.replaceBackupDirectory 的六个交换目录对齐，
     *    后三者此前无启动恢复，孤儿 .bak 还会被下次恢复删掉）
     */
    private fun recoverIncompleteOperations() {
        // Recover per-profile directories (from ProfileProcessor.update)
        val importedDir = filesDir.resolve("imported")
        if (importedDir.isDirectory) {
            importedDir.listFiles()
                ?.filter { it.isDirectory && it.name.endsWith(".bak") }
                ?.forEach { bakDir ->
                    val targetName = bakDir.name.removeSuffix(".bak")
                    val target = importedDir.resolve(targetName)
                    if (!target.exists()) {
                        moveDirectoryFallback(bakDir, target)
                        Timber.i("Startup recovery: restored imported/$targetName")
                    } else {
                        bakDir.deleteRecursively()
                    }
                }
        }
        // Recover top-level directories (from BackupRepository.replaceBackupDirectory)
        val subStoreDataDir = SubStorePaths.dataDir
        val recoverableDirs = listOf(
            filesDir.resolve("imported") to filesDir.resolve("imported.bak"),
            filesDir.resolve("overrides") to filesDir.resolve("overrides.bak"),
            subStoreDataDir to File(subStoreDataDir.parentFile, subStoreDataDir.name + ".bak"),
            filesDir.resolve("packs") to filesDir.resolve("packs.bak"),
            filesDir.resolve("sshtty-data") to filesDir.resolve("sshtty-data.bak"),
            filesDir.resolve("webdav-data") to filesDir.resolve("webdav-data.bak"),
        )
        for ((target, bak) in recoverableDirs) {
            if (bak.isDirectory && !target.exists()) {
                moveDirectoryFallback(bak, target)
                Timber.i("Startup recovery: restored ${target.name}")
            } else if (bak.exists()) {
                bak.deleteRecursively()
            }
        }
    }

    //** 将 [source] 移动到 [target]，当 renameTo 静默失败时回退到复制操作。 */
    private fun moveDirectoryFallback(source: File, target: File) {
        if (source.renameTo(target)) return
        target.deleteRecursively()
        source.copyRecursively(target, overwrite = true)
        source.deleteRecursively()
    }

    private suspend fun observeAndBroadcastForegroundState() {
        AppForegroundState.foreground
            .collect { isForeground ->
                safeRunSilent("App", "Broadcast foreground state") {
                    val intent = android.content.Intent(
                        Intents.actionAppForeground(packageName)
                    ).apply {
                        setPackage(packageName)
                        putExtra(Intents.EXTRA_APP_FOREGROUND, isForeground)
                    }
                    sendBroadcast(intent)
                }
            }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguageManager.refreshSystemLanguage()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_COMPLETE) {
            // Process is about to be killed→cancel startupScope to release resources promptly.
            safeRunSilent("App", "Cancel startup scope on trim memory") { startupScope.cancel() }
        }
    }
    override fun onTerminate() {
        safeRunSilent("App", "Execute shutdown handlers") {
            val koin = GlobalContext.getOrNull()
            koin?.getAll<AppShutdownHandler>()?.forEach { handler ->
                safeRunSilent("App", "Execute shutdown handler") { handler.onShutdown() }
            }
        }
        safeRunSilent("App", "Cancel startup scope on terminate") { startupScope.cancel() }
        super.onTerminate()
    }
    private fun ensureGeoAssetsPrepared() {
        val homeDir = runtimeHomeDir.apply { mkdirs() }
        val mmkv = MMKV.mmkvWithID("geo_extract_state")
        val geoNames = listOf("geoip.metadb", "geosite.dat", "ASN.mmdb")
        geoNames.forEach { name ->
            val target = File(homeDir, name)
            if (target.exists() && target.length() > 0L) return@forEach
            val failureKey = "fail_count_$name"
            val failCount = mmkv.getInt(failureKey, 0)
            if (failCount >= GEO_EXTRACT_MAX_FAILURES) {
                Timber.w(
                    "Geo asset %s.xz skipped: failed %d times previously",
                    name, failCount,
                )
                return@forEach
            }
            val prepared = extractXzAsset("$name.xz", target)
            if (prepared) {
                mmkv.removeValueForKey(failureKey)
            } else {
                val newCount = failCount + 1
                mmkv.putInt(failureKey, newCount)
                Timber.w("Geo asset decompress failed: %s.xz (attempt %d/%d)", name, newCount, GEO_EXTRACT_MAX_FAILURES)
            }
        }
    }
    private fun extractXzAsset(assetName: String, target: File): Boolean {
        return runCatching {
            target.parentFile?.mkdirs()
            assets.open(assetName).use { input ->
                XZInputStream(input.buffered()).use { xz ->
                    target.outputStream().buffered().use { output ->
                        xz.copyTo(output)
                    }
                }
            }
            true
        }.getOrElse { error ->
            runCatching { if (target.exists()) target.delete() }
            Timber.w(error, "Geo asset extract failed: %s", assetName)
            false
        }
    }
    private fun copyAsset(name: String, target: File) {
        target.parentFile?.mkdirs()
        assets.open(name).use { it.copyTo(target.outputStream()) }
    }
}
