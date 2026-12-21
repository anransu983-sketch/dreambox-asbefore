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

package com.suanran.dreambox.data.backup

import android.app.Application
import com.suanran.dreambox.core.BuildConfigHolder.versionName
import com.suanran.dreambox.core.contract.AppSettingsReader
import com.suanran.dreambox.core.contract.BackupDataSource
import com.suanran.dreambox.core.contract.BackupRestoreConfirmationRequiredException
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.core.contract.BroadcastNotifier
import com.suanran.dreambox.core.contract.BulkStoreReset
import com.suanran.dreambox.core.contract.FeatureStoreReader
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.contract.Preference
import com.suanran.dreambox.core.contract.ProfileStoreReader
import com.suanran.dreambox.core.contract.ProxyDisplaySettingsReader
import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.core.contract.RuntimeLifecycleCommand
import com.suanran.dreambox.core.contract.ServiceStateReader
import com.suanran.dreambox.core.contract.SubStoreBackupSupport
import com.suanran.dreambox.core.contract.SubStoreSettings
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.backup.AppSettingsBackup
import com.suanran.dreambox.core.model.backup.SectStateBackup
import com.suanran.dreambox.core.model.backup.BackupManifest
import com.suanran.dreambox.core.model.backup.BackupPayload
import com.suanran.dreambox.core.model.backup.FeatureSettingsBackup
import com.suanran.dreambox.core.model.backup.ImportedBackup
import com.suanran.dreambox.core.model.backup.NetworkSettingsBackup
import com.suanran.dreambox.core.model.backup.ProfilesBackup
import com.suanran.dreambox.core.model.backup.ProxyDisplaySettingsBackup
import com.suanran.dreambox.core.model.backup.RemoteControllerBackup
import com.suanran.dreambox.core.model.backup.ServiceBackup
import com.suanran.dreambox.core.model.backup.WebDavBackup
import com.suanran.dreambox.core.model.profile.LinkOpenMode
import com.suanran.dreambox.core.util.backup.BackupArchiveManager
import com.suanran.dreambox.core.util.path.moeWallpaperFile
import com.suanran.dreambox.data.repository.OverrideBindingRepository
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BackupRepository(
    private val application: Application,
    private val appSettings: AppSettingsReader,
    private val networkSettings: NetworkSettingsReader,
    private val featureSettings: FeatureStoreReader,
    private val subStoreSettings: SubStoreSettings,
    private val proxyDisplaySettings: ProxyDisplaySettingsReader,
    private val remoteController: RemoteControllerStoreReader,
    private val runtimeCommand: RuntimeLifecycleCommand,
    private val broadcastNotifier: BroadcastNotifier,
    private val bulkStoreReset: BulkStoreReset,
    private val serviceState: ServiceStateReader,
    private val profileStore: ProfileStoreReader,
    private val subStoreBackupSupport: SubStoreBackupSupport,
    private val overrideBindingRepository: OverrideBindingRepository,
    private val archiveManager: BackupArchiveManager = BackupArchiveManager(),
) : BackupDataSource {
    // B-08：导出/恢复/检查互斥，避免备份与恢复并发互相踩 staging 与目录。
    // 与订阅更新的 runtime processLock 不在同一把锁（runtime 不在本组可改区），
    // 快照一致性靠 writeCurrentBackup 的签名重试收窄窗口，见该函数注释。
    private val backupMutex = Mutex()

    /**
     * 旧明文导出（兼容现有 UI/WebDAV 入口）。含全部密钥，manifest.plaintext=true。
     * 新入口应改用 [exportEncryptedBackup] 并提示用户妥善保管口令（丢失不可恢复）。
     */
    override suspend fun exportBackup(output: OutputStream) =
        withContext(Dispatchers.IO) {
            backupMutex.withLock { writeCurrentBackup(output, plaintext = true) }
        }

    /** B-03：口令加密导出（PBKDF2-HMAC-SHA256 + AES-256-GCM，格式见 BackupSecurity.kt）。 */
    override suspend fun exportEncryptedBackup(output: OutputStream, password: CharArray) =
        withContext(Dispatchers.IO) {
            BackupArchiveSecurity.requireStrongEnoughPassword(password)
            backupMutex.withLock {
                val tempZip = application.cacheDir.resolve("backup-export-plain.zip")
                try {
                    tempZip.outputStream().use { writeCurrentBackup(it, plaintext = false) }
                    BackupArchiveSecurity.encryptArchive(tempZip, output, password)
                } finally {
                    tempZip.delete()
                }
            }
        }

    /**
     * B-04：只检查不恢复。消费 [input]；UI 展示清单后需重新打开输入流调用恢复重载。
     * 加密包需传 [password]，否则抛 [BackupPasswordRequiredException]。
     */
    override suspend fun inspectBackup(
        input: InputStream,
        password: CharArray?,
    ): BackupRestoreInspection = withContext(Dispatchers.IO) {
        backupMutex.withLock {
            val extractDir = freshCacheDir("backup-inspect")
            val tempZip = application.cacheDir.resolve("backup-inspect.zip")
            try {
                val encrypted = BackupArchiveSecurity.preparePlainZip(input, password, tempZip)
                val extracted = BackupArchiveSecurity.extractLimited(tempZip, extractDir)
                BackupArchiveSecurity.inspect(extracted, encrypted, application.packageName)
            } finally {
                tempZip.delete()
                extractDir.deleteRecursively()
            }
        }
    }

    /**
     * 旧签名恢复：不带口令、不带确认。加密包抛 [BackupPasswordRequiredException]；
     * 含敏感项或为旧明文包时抛 [BackupRestoreConfirmationRequiredException]（内含清单），
     * UI 确认后改走下方重载。无敏感项的加密包可直接恢复。
     */
    override suspend fun restoreBackup(input: InputStream) =
        restoreBackup(input, password = null, confirmSensitiveItems = false, acknowledgePlaintextBackup = false)

    override suspend fun restoreBackup(
        input: InputStream,
        password: CharArray?,
        confirmSensitiveItems: Boolean,
        acknowledgePlaintextBackup: Boolean,
    ) = withContext(Dispatchers.IO) {
        backupMutex.withLock {
            val extractDir = freshCacheDir("backup-restore")
            val tempZip = application.cacheDir.resolve("backup-restore.zip")
            val rollbackFile = application.cacheDir.resolve("backup-restore-rollback.zip")
            var rollbackDir: File? = null
            try {
                // 解密（含 GCM 校验）→ 限额解压 → 校验/敏感清单，全部在停运行时之前完成。
                val encrypted = BackupArchiveSecurity.preparePlainZip(input, password, tempZip)
                val extracted = BackupArchiveSecurity.extractLimited(tempZip, extractDir)
                val inspection =
                    BackupArchiveSecurity.inspect(extracted, encrypted, application.packageName)
                val confirmed = confirmSensitiveItems &&
                    (encrypted || acknowledgePlaintextBackup)
                if (inspection.requiresConfirmation && !confirmed) {
                    throw BackupRestoreConfirmationRequiredException(inspection)
                }

                rollbackFile.outputStream().use { writeCurrentBackup(it, plaintext = true) }
                try {
                    stopRuntimeBeforeRestore()
                    applyBackup(extracted)
                    // C-05：overrides/ 已被恢复内容替换，失效 metadata/绑定/configsFlow
                    // 缓存并从磁盘重载，否则恢复前缓存会在下一次改动时写回覆盖恢复结果。
                    // 放在 notifyRestored 之前，使运行时 reconcile 读到恢复后的绑定。
                    overrideBindingRepository.reloadFromDiskAfterExternalChange()
                    notifyRestored()
                } catch (error: Exception) {
                    var rollbackError: Exception? = null
                    try {
                        val stagingDir = freshCacheDir("backup-rollback")
                        rollbackDir = stagingDir
                        val rollbackExtracted =
                            BackupArchiveSecurity.extractLimited(rollbackFile, stagingDir)
                        applyBackup(rollbackExtracted)
                    } catch (failure: Exception) {
                        rollbackError = failure
                    } finally {
                        // C-05：回滚同样替换了 overrides/，缓存须与回滚后磁盘一致。
                        runCatching {
                            overrideBindingRepository.reloadFromDiskAfterExternalChange()
                        }
                        // B-06：无论恢复成功、回滚成功还是回滚也失败，都要把运行时
                        // 状态 reconcile 回来，不能让代理被停掉后无人拉起。
                        runCatching { notifyRestored() }
                    }
                    if (rollbackError != null) error.addSuppressed(rollbackError)
                    throw error
                }
            } finally {
                rollbackFile.delete()
                tempZip.delete()
                extractDir.deleteRecursively()
                rollbackDir?.deleteRecursively()
            }
        }
    }

    override fun defaultBackupFileName(now: Long): String {
        val timestamp = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withLocale(Locale.US))
        return "FlyCat-backup-$timestamp.zip"
    }

    /**
     * B-08：先把文件目录复制到 staging 快照、再 collectPayload，并以配置元数据
     * 签名（uuid/updatedAt/流量/到期）前后对比检测快照期间的订阅更新，
     * 变了就重拍（最多 3 次）。彻底消除竞态需与 runtime ProfileProcessor 共用
     * 一把锁（runtime 不在本组可改区，报告已注明）；此处把撕裂窗口收窄到
     * “签名未变的复制”且 payload 与文件同属一次快照尝试。
     */
    private fun writeCurrentBackup(output: OutputStream, plaintext: Boolean) {
        val stagingRoot = freshCacheDir("backup-export-staging")
        try {
            var payload: BackupPayload? = null
            var stagedFiles: BackupArchiveManager.BackupFiles? = null
            for (attempt in 0 until 3) {
                val signatureBefore = profileSignature()
                val files = stageCurrentFiles(stagingRoot)
                val collected = collectPayload()
                val signatureAfter = profileSignature()
                payload = collected
                stagedFiles = files
                if (signatureBefore == signatureAfter || attempt == 2) break
                stagingRoot.deleteRecursively()
                stagingRoot.mkdirs()
            }
            archiveManager.writeArchive(
                output = output,
                manifest =
                    BackupManifest(
                        appId = application.packageName,
                        appVersion = com.suanran.dreambox.core.BuildConfigHolder.versionName,
                        createdAt = System.currentTimeMillis(),
                        plaintext = plaintext,
                        includes =
                            listOf(
                                "settings",
                                "network_settings",
                                "feature_settings",
                                "proxy_display",
                                "remote_controller",
                                "profiles",
                                "active_profile",
                                "overrides",
                                "substore_data",
                                "moe_wallpaper",
                                "packs",
                                "sshtty_data",
                                "webdav_data",
                                "sect_state",
                            ),
                    ),
                payload = payload ?: collectPayload(),
                files = stagedFiles ?: currentFiles(),
            )
        } finally {
            stagingRoot.deleteRecursively()
        }
    }

    private fun profileSignature(): String =
        profileStore.loadImported().joinToString("|") {
            "${it.uuid}:${it.updatedAt}:${it.upload}:${it.download}:${it.expire}"
        } + "#" + (serviceState.activeProfile?.toString() ?: "")

    private fun stageCurrentFiles(stagingRoot: File): BackupArchiveManager.BackupFiles {
        val source = currentFiles()
        fun stageDir(from: File, name: String): File {
            val target = stagingRoot.resolve(name)
            if (from.isDirectory) {
                from.copyRecursively(target, overwrite = true)
            } else {
                target.mkdirs()
            }
            return target
        }
        val wallpaper = stagingRoot.resolve("wallpaper.dat")
        if (source.moeWallpaperFile.isFile) {
            source.moeWallpaperFile.copyTo(wallpaper, overwrite = true)
        }
        return BackupArchiveManager.BackupFiles(
            importedDir = stageDir(source.importedDir, "imported"),
            overridesDir = stageDir(source.overridesDir, "overrides"),
            subStoreDataDir = stageDir(source.subStoreDataDir, "substore-data"),
            moeWallpaperFile = wallpaper,
            packsDir = stageDir(source.packsDir, "packs"),
            sshttyDataDir = stageDir(source.sshttyDataDir, "sshtty-data"),
            webdavDataDir = stageDir(source.webdavDataDir, "webdav-data"),
        )
    }

    private fun collectPayload(): BackupPayload =
        BackupPayload(
            appSettings =
                AppSettingsBackup(
                    themeMode = appSettings.themeMode.value,
                    appLanguage = appSettings.appLanguage.value,
                    colorTheme = appSettings.colorTheme.value,
                    themeAccentColorArgb = appSettings.themeAccentColorArgb.value,
                    invertOnPrimaryColors = appSettings.invertOnPrimaryColors.value,
                    homePreviewGuideShown = appSettings.homePreviewGuideShown.value,
                    automaticRestart = appSettings.automaticRestart.value,
                    autoUpdateCurrentProfileOnStart = appSettings.autoUpdateCurrentProfileOnStart.value,
                    hideAppIcon = appSettings.hideAppIcon.value,
                    excludeFromRecents = appSettings.excludeFromRecents.value,
                    showTrafficNotification = appSettings.showTrafficNotification.value,
                    bottomBarAutoHide = appSettings.bottomBarAutoHide.value,
                    topBarBlurEnabled = appSettings.topBarBlurEnabled.value,
                    classicHomeEnabled = appSettings.classicHomeEnabled.value,
                    homeHitokotoEnabled = appSettings.homeHitokotoEnabled.value,
                    moeWallpaperUri = appSettings.moeWallpaperUri.value,
                    moeWallpaperVideoMuted = appSettings.moeWallpaperVideoMuted.value,
                    moeWallpaperSourceUri = appSettings.moeWallpaperSourceUri.value,
                    moeWallpaperZoom = appSettings.moeWallpaperZoom.value,
                    moeWallpaperBiasX = appSettings.moeWallpaperBiasX.value,
                    moeWallpaperBiasY = appSettings.moeWallpaperBiasY.value,
                    moeHomeQuote = appSettings.moeHomeQuote.value,
                    moeHomeQuoteAuthor = appSettings.moeHomeQuoteAuthor.value,
                    moeSidebarExpanded = appSettings.moeSidebarExpanded.value,
                    pageScale = appSettings.pageScale.value,
                    logLevel = appSettings.logLevel.value,
                    autoCheckAppUpdate = appSettings.autoCheckAppUpdate.value,
                    updateSourceKey = appSettings.updateSourceKey.value,
                    customUserAgent = appSettings.customUserAgent.value,
                ),
            networkSettings =
                NetworkSettingsBackup(
                    runMode = networkSettings.runMode.value,
                    bypassPrivateNetwork = networkSettings.bypassPrivateNetwork.value,
                    dnsHijack = networkSettings.dnsHijack.value,
                    allowBypass = networkSettings.allowBypass.value,
                    enableIPv6 = networkSettings.enableIPv6.value,
                    systemProxy = networkSettings.systemProxy.value,
                    tunStack = networkSettings.tunStack.value,
                    tunRouteExcludeAddress = networkSettings.tunRouteExcludeAddress.value,
                    tunIfName = networkSettings.tunIfName.value,
                    tunMtu = networkSettings.tunMtu.value,
                    tunAutoRoute = networkSettings.tunAutoRoute.value,
                    tunStrictRoute = networkSettings.tunStrictRoute.value,
                    tunAutoRedirect = networkSettings.tunAutoRedirect.value,
                    tunIncludeAndroidUser = networkSettings.tunIncludeAndroidUser.value,
                    tunDnsMode = networkSettings.tunDnsMode.value,
                    tunFakeIpRange = networkSettings.tunFakeIpRange.value,
                    tunFakeIpRange6 = networkSettings.tunFakeIpRange6.value,
                    accessControlMode = networkSettings.accessControlMode.value,
                    accessControlPackages = networkSettings.accessControlPackages.value,
                    accessControlSelectedFirst = networkSettings.accessControlSelectedFirst.value,
                    accessControlShowSystemApps = networkSettings.accessControlShowSystemApps.value,
                ),
            featureSettings =
                FeatureSettingsBackup(
                    allowLanAccess = subStoreSettings.allowLanAccess.value,
                    backendPort = subStoreSettings.backendPort.value,
                    frontendPort = subStoreSettings.frontendPort.value,
                    selectedPanelType = subStoreSettings.selectedPanelType.value,
                    panelOpenMode = subStoreSettings.panelOpenMode.value,
                    showWebControlInProxy = featureSettings.showWebControlInProxy.value,
                    exitUiWhenBackground = featureSettings.exitUiWhenBackground.value,
                    isFirstOpen = featureSettings.isFirstOpen,
                ),
            proxyDisplaySettings =
                ProxyDisplaySettingsBackup(
                    sortMode = proxyDisplaySettings.sortMode.value,
                    displayMode = proxyDisplaySettings.displayMode.value,
                    proxyMode = proxyDisplaySettings.proxyMode.value,
                    sheetHeightFraction = proxyDisplaySettings.sheetHeightFraction.value,
                ),
            remoteController =
                RemoteControllerBackup(
                    controllerEnabled = remoteController.controllerEnabled.value,
                    backends = remoteController.backends.value,
                    activeBackendId = remoteController.activeBackendId.value,
                ),
            webDav =
                WebDavBackup(
                    url = appSettings.webDav.webDavUrl.value,
                    account = appSettings.webDav.webDavAccount.value,
                    password = appSettings.webDav.webDavPassword.value,
                    directory = appSettings.webDav.webDavDir.value,
                ),
            profiles =
                ProfilesBackup(
                    imported = profileStore.loadImported().map(ImportedBackup::from),
                    profileOrder = profileStore.loadProfileOrder().map(UUID::toString),
                ),
            service = ServiceBackup(activeProfile = serviceState.activeProfile?.toString()),
            sectState =
                SectStateBackup(
                    sectPathId = appSettings.sectPathId.value,
                    sectJoinedAt = appSettings.sectJoinedAt.value,
                    sectExpBonus = appSettings.sectExpBonus.value,
                    sectLastCultivateDay = appSettings.sectLastCultivateDay.value,
                    sectLastSalaryDay = appSettings.sectLastSalaryDay.value,
                    sectPostChoice = appSettings.sectPostChoice.value,
                    sectPostMigrated = appSettings.sectPostMigrated.value,
                    sectRewardLog = appSettings.sectRewardLog.value,
                    sectSeriesClaimed = appSettings.sectSeriesClaimed.value,
                    sectSeriesBonus = appSettings.sectSeriesBonus.value,
                    sectPtBalance = appSettings.sectPtBalance.value,
                    sectPtEarned = appSettings.sectPtEarned.value,
                    sectPtLife = appSettings.sectPtLife.value,
                    sectPtPool = appSettings.sectPtPool.value,
                    sectAlloc = appSettings.sectAlloc.value,
                    sectGranted = appSettings.sectGranted.value,
                    sectRankIdx = appSettings.sectRankIdx.value,
                    sectPtMigrated = appSettings.sectPtMigrated.value,
                    sectAllocPending = appSettings.sectAllocPending.value,
                    sectOpeningStones = appSettings.sectOpeningStones.value,
                    sectLifeLog = appSettings.sectLifeLog.value,
                    sectEchoClaimed = appSettings.sectEchoClaimed.value,
                    sectWorldId = appSettings.sectWorldId.value,
                    sectSystemId = appSettings.sectSystemId.value,
                    sectGuiyi = appSettings.sectGuiyi.value,
                ),
        )

    private suspend fun applyBackup(extracted: BackupArchiveManager.ExtractedBackup) {
        val wallpaperFile = extracted.moeWallpaperFile.takeIf(File::isFile)
        val appBackup =
            if (wallpaperFile != null) {
                extracted.payload.appSettings.copy(
                    moeWallpaperUri = "file://${application.moeWallpaperFile().absolutePath}"
                )
            } else {
                extracted.payload.appSettings
            }

        // Step 1: Replace filesystem directories FIRST.
        // If the process dies mid-operation, MMKV still has valid old data as fallback.
        // B-07：manifest.includes 是权威清单——列入的目录以备份快照为准
        // （备份中缺失/为空即清空现目录，不与旧数据混杂）；未列入的目录
        // （旧版备份没有该组成部分）保持现数据不动，壁纸同理不再无条件删除。
        // includes 为空的极旧备份按“包内实际存在的目录”判定。
        val includes = extracted.manifest.includes
        fun included(name: String, dir: File): Boolean =
            if (includes.isEmpty()) dir.exists() else name in includes
        fun applyDir(name: String, source: File, target: File) {
            if (!included(name, source)) return
            if (source.exists()) {
                replaceBackupDirectory(source, target)
            } else {
                target.deleteRecursively()
                target.mkdirs()
            }
        }
        applyDir("profiles", extracted.importedDir, application.importedDir)
        applyDir("overrides", extracted.overridesDir, application.filesDir.resolve("overrides"))
        applyDir("substore_data", extracted.subStoreDataDir, subStoreBackupSupport.dataDir)
        applyDir("packs", extracted.packsDir, application.filesDir.resolve("packs"))
        applyDir("sshtty_data", extracted.sshttyDataDir, application.filesDir.resolve("sshtty-data"))
        applyDir("webdav_data", extracted.webdavDataDir, application.filesDir.resolve("webdav-data"))
        val wallpaperIncluded =
            if (includes.isEmpty()) wallpaperFile != null else "moe_wallpaper" in includes
        if (wallpaperIncluded) {
            if (wallpaperFile != null) {
                application.moeWallpaperFile().also { target ->
                    target.parentFile?.mkdirs()
                    wallpaperFile.copyTo(target, overwrite = true)
                }
            } else {
                application.moeWallpaperFile().delete()
            }
        }

        // Step 2: Update MMKV stores AFTER files are safely in place.
        // Only clear bulk-write stores. Settings stores use Preference.set() which
        // checks in-memory flow equality — clearing MMKV first would cause set() to
        // skip writes when the backup value matches the stale in-memory value.
        clearBulkStores()
        applyAppSettings(appBackup)
        applyNetworkSettings(extracted.payload.networkSettings)
        applyFeatureSettings(extracted.payload.featureSettings)
        applyProxyDisplaySettings(extracted.payload.proxyDisplaySettings)
        applyRemoteController(extracted.payload.remoteController)
        applyWebDav(extracted.payload.webDav)
        applyProfiles(extracted.payload.profiles)
        // 旧备份（1.157 及以前导出）不含 sect_state：清单里没有就不动现存进度，防把进度抹回默认值
        if ("sect_state" in extracted.manifest.includes) {
            applySectState(extracted.payload.sectState)
        }
        serviceState.activeProfile = extracted.payload.service.activeProfile?.let(UUID::fromString)
    }

    private suspend fun stopRuntimeBeforeRestore() {
        runCatching { runtimeCommand.stopProxy() }
        runCatching { subStoreBackupSupport.stopService(application) }
    }

    private suspend fun notifyRestored() {
        broadcastNotifier.notifyProfileChanged()
        broadcastNotifier.notifyOverrideChanged()
        runCatching { runtimeCommand.reconcileRuntimeState() }
    }

    private fun clearBulkStores() {
        listOf(
                "profiles",
                "service",
                "override_bindings",
            )
            .forEach { id -> bulkStoreReset.clearStore(id) }
        refreshPreferenceCachesAfterRawClear()
    }

    private fun refreshPreferenceCachesAfterRawClear() {
        refreshAfterRawStoreClear(
            appSettings.themeMode,
            appSettings.appLanguage,
            appSettings.colorTheme,
            appSettings.themeAccentColorArgb,
            appSettings.invertOnPrimaryColors,
            appSettings.homePreviewGuideShown,
            appSettings.automaticRestart,
            appSettings.autoUpdateCurrentProfileOnStart,
            appSettings.hideAppIcon,
            appSettings.excludeFromRecents,
            appSettings.showTrafficNotification,
            appSettings.bottomBarAutoHide,
            appSettings.topBarBlurEnabled,
            appSettings.classicHomeEnabled,
            appSettings.homeHitokotoEnabled,
            appSettings.moeWallpaperUri,
            appSettings.moeWallpaperVideoMuted,
            appSettings.moeWallpaperSourceUri,
            appSettings.moeWallpaperZoom,
            appSettings.moeWallpaperBiasX,
            appSettings.moeWallpaperBiasY,
            appSettings.moeHomeQuote,
            appSettings.moeHomeQuoteAuthor,
            appSettings.moeSidebarExpanded,
            appSettings.pageScale,
            appSettings.customUserAgent,
        )
        refreshAfterRawStoreClear(
            networkSettings.runMode,
            networkSettings.bypassPrivateNetwork,
            networkSettings.dnsHijack,
            networkSettings.allowBypass,
            networkSettings.enableIPv6,
            networkSettings.systemProxy,
            networkSettings.tunStack,
            networkSettings.tunRouteExcludeAddress,
            networkSettings.tunIfName,
            networkSettings.tunMtu,
            networkSettings.tunAutoRoute,
            networkSettings.tunStrictRoute,
            networkSettings.tunAutoRedirect,
            networkSettings.tunIncludeAndroidUser,
            networkSettings.tunRouteExcludeAddress,
            networkSettings.tunDnsMode,
            networkSettings.tunFakeIpRange,
            networkSettings.tunFakeIpRange6,
            networkSettings.accessControlMode,
            networkSettings.accessControlPackages,
            networkSettings.accessControlSelectedFirst,
            networkSettings.accessControlShowSystemApps,
        )
        refreshAfterRawStoreClear(
            subStoreSettings.allowLanAccess,
            subStoreSettings.backendPort,
            subStoreSettings.frontendPort,
            subStoreSettings.selectedPanelType,
            subStoreSettings.panelOpenMode,
            featureSettings.showWebControlInProxy,
            featureSettings.exitUiWhenBackground,
        )
        refreshAfterRawStoreClear(
            proxyDisplaySettings.sortMode,
            proxyDisplaySettings.displayMode,
            proxyDisplaySettings.proxyMode,
            proxyDisplaySettings.sheetHeightFraction,
        )
        refreshAfterRawStoreClear(
            remoteController.controllerEnabled,
            remoteController.backends,
            remoteController.activeBackendId,
        )
    }

    private fun applyAppSettings(value: AppSettingsBackup) {
        appSettings.themeMode.set(value.themeMode)
        appSettings.appLanguage.set(value.appLanguage)
        appSettings.colorTheme.set(value.colorTheme)
        appSettings.themeAccentColorArgb.set(value.themeAccentColorArgb)
        appSettings.invertOnPrimaryColors.set(value.invertOnPrimaryColors)
        appSettings.homePreviewGuideShown.set(value.homePreviewGuideShown)
        appSettings.automaticRestart.set(value.automaticRestart)
        appSettings.autoUpdateCurrentProfileOnStart.set(value.autoUpdateCurrentProfileOnStart)
        appSettings.hideAppIcon.set(value.hideAppIcon)
        appSettings.excludeFromRecents.set(value.excludeFromRecents)
        appSettings.showTrafficNotification.set(value.showTrafficNotification)
        appSettings.bottomBarAutoHide.set(value.bottomBarAutoHide)
        appSettings.topBarBlurEnabled.set(value.topBarBlurEnabled)
        appSettings.classicHomeEnabled.set(value.classicHomeEnabled)
        appSettings.homeHitokotoEnabled.set(value.homeHitokotoEnabled)
        appSettings.moeWallpaperUri.set(value.moeWallpaperUri)
        appSettings.moeWallpaperVideoMuted.set(value.moeWallpaperVideoMuted)
        appSettings.moeWallpaperSourceUri.set(value.moeWallpaperSourceUri)
        appSettings.moeWallpaperZoom.set(value.moeWallpaperZoom)
        appSettings.moeWallpaperBiasX.set(value.moeWallpaperBiasX)
        appSettings.moeWallpaperBiasY.set(value.moeWallpaperBiasY)
        appSettings.moeHomeQuote.set(value.moeHomeQuote)
        appSettings.moeHomeQuoteAuthor.set(value.moeHomeQuoteAuthor)
        appSettings.moeSidebarExpanded.set(value.moeSidebarExpanded)
        appSettings.pageScale.set(value.pageScale)
        appSettings.logLevel.set(value.logLevel)
        appSettings.autoCheckAppUpdate.set(value.autoCheckAppUpdate)
        appSettings.updateSourceKey.set(value.updateSourceKey)
        appSettings.customUserAgent.set(value.customUserAgent)
    }

    private fun applyNetworkSettings(value: NetworkSettingsBackup) {
        networkSettings.runMode.set(value.runMode)
        networkSettings.bypassPrivateNetwork.set(value.bypassPrivateNetwork)
        networkSettings.dnsHijack.set(value.dnsHijack)
        networkSettings.allowBypass.set(value.allowBypass)
        networkSettings.enableIPv6.set(value.enableIPv6)
        networkSettings.systemProxy.set(value.systemProxy)
        networkSettings.tunStack.set(value.tunStack)
        networkSettings.tunRouteExcludeAddress.set(value.tunRouteExcludeAddress)
        networkSettings.tunIfName.set(value.tunIfName)
        networkSettings.tunMtu.set(value.tunMtu)
        networkSettings.tunAutoRoute.set(value.tunAutoRoute)
        networkSettings.tunStrictRoute.set(value.tunStrictRoute)
        networkSettings.tunAutoRedirect.set(value.tunAutoRedirect)
        networkSettings.tunIncludeAndroidUser.set(value.tunIncludeAndroidUser)
        networkSettings.tunRouteExcludeAddress.set(value.tunRouteExcludeAddress)
        networkSettings.tunDnsMode.set(value.tunDnsMode)
        networkSettings.tunFakeIpRange.set(value.tunFakeIpRange)
        networkSettings.tunFakeIpRange6.set(value.tunFakeIpRange6)
        networkSettings.accessControlMode.set(value.accessControlMode)
        networkSettings.accessControlPackages.set(value.accessControlPackages)
        networkSettings.accessControlSelectedFirst.set(value.accessControlSelectedFirst)
        networkSettings.accessControlShowSystemApps.set(value.accessControlShowSystemApps)
    }

    private fun applyFeatureSettings(value: FeatureSettingsBackup) {
        subStoreSettings.allowLanAccess.set(value.allowLanAccess)
        subStoreSettings.backendPort.set(value.backendPort)
        subStoreSettings.frontendPort.set(value.frontendPort)
        subStoreSettings.selectedPanelType.set(value.selectedPanelType)
        subStoreSettings.panelOpenMode.set(value.panelOpenMode)
        featureSettings.showWebControlInProxy.set(value.showWebControlInProxy)
        featureSettings.exitUiWhenBackground.set(value.exitUiWhenBackground)
    }

    private fun applyProxyDisplaySettings(value: ProxyDisplaySettingsBackup) {
        proxyDisplaySettings.sortMode.set(value.sortMode)
        proxyDisplaySettings.displayMode.set(value.displayMode.normalized())
        proxyDisplaySettings.proxyMode.set(value.proxyMode)
        proxyDisplaySettings.sheetHeightFraction.set(value.sheetHeightFraction)
    }

    private suspend fun applyRemoteController(value: RemoteControllerBackup) {
        remoteController.backends.set(value.backends)
        remoteController.activeBackendId.set(value.activeBackendId)
        remoteController.controllerEnabled.set(value.controllerEnabled)
        runtimeCommand.applyRemoteControllerState()
    }

    private fun applyWebDav(value: WebDavBackup) {
        appSettings.webDav.webDavUrl.set(value.url)
        appSettings.webDav.webDavAccount.set(value.account)
        appSettings.webDav.webDavPassword.set(value.password)
        appSettings.webDav.webDavDir.set(value.directory)
    }

    private fun applyProfiles(value: ProfilesBackup) {
        profileStore.saveImported(value.imported.map(ImportedBackup::toImported))
        profileStore.saveProfileOrder(value.profileOrder.map(UUID::fromString))
    }

    private fun applySectState(value: SectStateBackup) {
        appSettings.sectPathId.set(value.sectPathId)
        appSettings.sectJoinedAt.set(value.sectJoinedAt)
        appSettings.sectExpBonus.set(value.sectExpBonus)
        appSettings.sectLastCultivateDay.set(value.sectLastCultivateDay)
        appSettings.sectLastSalaryDay.set(value.sectLastSalaryDay)
        appSettings.sectPostChoice.set(value.sectPostChoice)
        appSettings.sectPostMigrated.set(value.sectPostMigrated)
        appSettings.sectRewardLog.set(value.sectRewardLog)
        appSettings.sectSeriesClaimed.set(value.sectSeriesClaimed)
        appSettings.sectSeriesBonus.set(value.sectSeriesBonus)
        appSettings.sectPtBalance.set(value.sectPtBalance)
        appSettings.sectPtEarned.set(value.sectPtEarned)
        appSettings.sectPtLife.set(value.sectPtLife)
        appSettings.sectPtPool.set(value.sectPtPool)
        appSettings.sectAlloc.set(value.sectAlloc)
        appSettings.sectGranted.set(value.sectGranted)
        appSettings.sectRankIdx.set(value.sectRankIdx)
        appSettings.sectPtMigrated.set(value.sectPtMigrated)
        appSettings.sectAllocPending.set(value.sectAllocPending)
        appSettings.sectOpeningStones.set(value.sectOpeningStones)
        appSettings.sectLifeLog.set(value.sectLifeLog)
        appSettings.sectEchoClaimed.set(value.sectEchoClaimed)
        appSettings.sectWorldId.set(value.sectWorldId)
        appSettings.sectSystemId.set(value.sectSystemId)
        appSettings.sectGuiyi.set(value.sectGuiyi)
    }

    private fun currentFiles(): BackupArchiveManager.BackupFiles =
        BackupArchiveManager.BackupFiles(
            importedDir = application.importedDir,
            overridesDir = application.filesDir.resolve("overrides"),
            subStoreDataDir = subStoreBackupSupport.dataDir,
            moeWallpaperFile = application.moeWallpaperFile(),
            packsDir = application.filesDir.resolve("packs"),
            sshttyDataDir = application.filesDir.resolve("sshtty-data"),
            webdavDataDir = application.filesDir.resolve("webdav-data"),
        )

    private fun freshCacheDir(name: String): File =
        application.cacheDir.resolve(name).apply {
            deleteRecursively()
            mkdirs()
        }
}

internal fun replaceBackupDirectory(source: File, target: File) {
    if (!source.exists()) return
    // 原子交换：将目标重命名为 .bak，将源重命名为目标，然后进行清理。如果进程在操作过程中终止，启动恢复会还原 .bak 文件。
    val backup = File(target.parentFile, target.name + ".bak")
    backup.deleteRecursively()
    if (target.exists()) {
        if (!target.renameTo(backup)) {
            backup.deleteRecursively()
            target.copyRecursively(backup, overwrite = true)
            target.deleteRecursively()
        }
    }
    if (!source.renameTo(target)) {
        target.deleteRecursively()
        source.copyRecursively(target, overwrite = true)
        source.deleteRecursively()
    }
    backup.deleteRecursively()
}

internal fun refreshAfterRawStoreClear(vararg preferences: Preference<*>) {
    preferences.forEach { it.refresh() }
}
