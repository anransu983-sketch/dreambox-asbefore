package com.suanran.dreambox.feature.settings.presentation.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import com.suanran.dreambox.core.contract.AppSettingsReader
import com.suanran.dreambox.core.contract.BackupDataSource
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.core.contract.SubStoreSettings
import com.suanran.dreambox.core.model.GeoXItem
import com.suanran.dreambox.core.util.AssetDownloader
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import com.suanran.dreambox.feature.settings.presentation.util.MetaWebDavBackup
import com.suanran.dreambox.feature.settings.presentation.util.MetaWebDavConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MetaFeatureViewModel(
    private val downloadClient: AssetDownloader,
    private val appSettingsStore: AppSettingsReader,
    private val backupDataSource: BackupDataSource,
    val panelSettings: SubStoreSettings,
) : ViewModel() {

    companion object {
        val PANEL_NAMES = listOf("Zashboard", "MetaCubeXD", "Yacd")
    }

    fun setPanelType(index: Int) {
        panelSettings.selectedPanelType.set(index.coerceIn(PANEL_NAMES.indices))
    }

    suspend fun downloadGeoXFiles(
        context: Context,
        items: List<GeoXItem>,
    ): Int {
        var successCount = 0
        withContext(Dispatchers.IO) {
            val runtimeHome = context.runtimeHomeDir
            runtimeHome.mkdirs()
            items.forEach { item ->
                val targetFile = File(runtimeHome, item.fileName)
                if (downloadClient.download(item.url, targetFile)) {
                    successCount++
                }
            }
        }
        return successCount
    }

    fun getWebDavConfig(): MetaWebDavConfig {
        val webDav = appSettingsStore.webDav
        return MetaWebDavConfig(
            url = webDav.webDavUrl.value,
            account = webDav.webDavAccount.value,
            password = webDav.webDavPassword.value,
            directory = webDav.webDavDir.value,
        )
    }

    fun updateWebDavConfig(config: MetaWebDavConfig) {
        val webDav = appSettingsStore.webDav
        webDav.webDavUrl.set(config.url.trim())
        webDav.webDavAccount.set(config.account.trim())
        webDav.webDavPassword.set(config.password)
        webDav.webDavDir.set(config.directory.trim())
    }

    suspend fun testWebDavConfig(config: MetaWebDavConfig): Result<Unit> {
        // B-02：http 等协议问题给明确文案，不再笼统报未配置。
        config.validationError()?.let {
            return Result.failure(IllegalStateException(it))
        }
        return MetaWebDavBackup.test(config)
    }

    /**
     * WebDAV 云端备份：一律口令加密后上传（B-03）。
     * [password] 由调用方持有并负责用后清零，至少 8 位由数据层校验。
     */
    suspend fun backupToWebDav(context: Context, password: CharArray): Result<String> {
        val config = getWebDavConfig()
        config.validationError()?.let {
            return Result.failure(IllegalStateException(it))
        }
        return MetaWebDavBackup.backup(context, config, backupDataSource, password)
    }

    /**
     * WebDAV 恢复前检查（B-04）：下载最新备份只 inspect 不恢复，
     * UI 展示敏感清单/明文警告并确认后，再调 [restoreLatestFromWebDav]。
     * 加密包未给口令/口令错误以 BackupPasswordRequiredException/
     * BackupPasswordException 形式在 Result.failure 中返回，供 UI 弹口令框重试。
     */
    suspend fun inspectLatestFromWebDav(
        context: Context,
        password: CharArray?,
    ): Result<Pair<String, BackupRestoreInspection>> {
        val config = getWebDavConfig()
        config.validationError()?.let {
            return Result.failure(IllegalStateException(it))
        }
        return MetaWebDavBackup.inspectLatest(context, config, backupDataSource, password)
    }

    suspend fun restoreLatestFromWebDav(
        context: Context,
        password: CharArray?,
        confirmSensitiveItems: Boolean,
        acknowledgePlaintextBackup: Boolean,
    ): Result<String> {
        val config = getWebDavConfig()
        config.validationError()?.let {
            return Result.failure(IllegalStateException(it))
        }
        return MetaWebDavBackup.restoreLatest(
            context = context,
            config = config,
            repository = backupDataSource,
            password = password,
            confirmSensitiveItems = confirmSensitiveItems,
            acknowledgePlaintextBackup = acknowledgePlaintextBackup,
        )
    }
}
