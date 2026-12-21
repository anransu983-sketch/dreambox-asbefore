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

package com.suanran.dreambox.core.contract

import com.suanran.dreambox.core.model.AppIdentity
import com.suanran.dreambox.core.model.LogEntry
import com.suanran.dreambox.core.model.LogFileInfo
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.RemoteProtocol
import com.suanran.dreambox.core.model.UpdateProvidersResult
import com.suanran.dreambox.core.model.UpdateSource
import com.suanran.dreambox.core.model.profile.LinkOpenMode
import com.suanran.dreambox.core.model.traffic.AppTrafficUsage
import com.suanran.dreambox.core.model.traffic.DailyAppBreakdown
import com.suanran.dreambox.core.model.traffic.DailyTraffic
import com.suanran.dreambox.core.model.traffic.HostTrafficUsage
import com.suanran.dreambox.core.model.traffic.NodeTrafficUsage
import com.suanran.dreambox.core.model.traffic.StatisticsTimeRange
import com.suanran.dreambox.core.model.traffic.TimeSlotTraffic
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject

/** Read-only contract for app update settings. */
interface UpdateSettings {
    val updateSourceKey: Preference<String>
    val autoCheckAppUpdate: Preference<Boolean>
    fun getSelectedSource(): UpdateSource = UpdateSource.fromKey(updateSourceKey.value)
    fun setSelectedSource(source: UpdateSource) { updateSourceKey.set(source.key) }
}

/** Read-only contract for app identity resolution. */
interface AppIdentityReader {
    fun resolve(metadata: JsonObject): AppIdentity
    companion object { const val UNKNOWN_APP_NAME = "\u672a\u77e5\u5e94\u7528" }
}

/** Read/write contract for app log buffer settings. */
interface AppLogSettings {
    var minLogLevel: Int
}

/** Read/write contract for traffic statistics. */
interface TrafficStatisticsRepository {
    fun getAppUsagesFlow(range: StatisticsTimeRange): Flow<List<AppTrafficUsage>>
    fun getTimeSlotTrafficFlow(range: StatisticsTimeRange): Flow<List<TimeSlotTraffic>>
    fun getDailyTrafficFlow(range: StatisticsTimeRange): Flow<List<DailyTraffic>>
    fun getDailyAppBreakdownFlow(range: StatisticsTimeRange): Flow<List<DailyAppBreakdown>>
    /** 按节点（出口）聚合的流量，不分应用，按总字节数降序。 */
    fun getRouteUsagesFlow(range: StatisticsTimeRange): Flow<List<NodeTrafficUsage>>
    /** 按目标域名/IP 聚合的流量（来自已关闭连接的元数据），按总字节数降序。 */
    fun getHostUsagesFlow(range: StatisticsTimeRange): Flow<List<HostTrafficUsage>>
    suspend fun getAppUsagesSorted(range: StatisticsTimeRange): List<AppTrafficUsage>
    fun clearAll()
}

/** Lifecycle contract for the traffic statistics collector. */
interface TrafficCollectorContract : java.io.Closeable {
    fun stop()
}

/** Read/write contract for provider management. */
interface ProvidersRepository {
    suspend fun queryProviders(): Result<List<Provider>>
    suspend fun updateProvider(provider: Provider): Result<Unit>
    suspend fun updateAllProviders(providers: List<Provider>): Result<UpdateProvidersResult>
    suspend fun uploadProviderFile(context: Any, provider: Provider, uri: Any, maxBytes: Long = 5 * 1024 * 1024): Result<Unit>
}

/** Read/write contract for Sub-Store feature settings. */
interface SubStoreSettings {
    val allowLanAccess: Preference<Boolean>
    val backendPort: Preference<Int>
    val frontendPort: Preference<Int>
    val selectedPanelType: Preference<Int>
    val panelOpenMode: Preference<LinkOpenMode>
    val panelProtocol: Preference<RemoteProtocol>
    val exitUiWhenBackground: Preference<Boolean>
    val subStoreAutoCloseModeOrdinal: Preference<Int>
}

/** Read/write contract for log management. */
interface LogStoreReader {
    val isRecordingState: StateFlow<Boolean>
    val logDir: java.io.File
    fun isRecording(): Boolean
    fun isCurrentRecordingFile(fileName: String): Boolean
    fun startRecording()
    fun stopRecording()
    fun listLogFiles(): List<LogFileInfo>
    suspend fun readLogEntries(fileName: String, maxEntries: Int = 2000): List<LogEntry>
    suspend fun readLogEntriesSince(fileName: String, sinceByteOffset: Long, maxEntries: Int = 2000): Pair<List<LogEntry>, Long>
    suspend fun exportLogFile(fileName: String, targetUri: Any): Boolean
    suspend fun exportMergedLog(fileName: String): String?
    suspend fun exportRecentLogsToUri(targetUri: Any): Boolean
    fun setLogPreviewVisible(owner: String, visible: Boolean) {}
    suspend fun readTempLogEntries(maxEntries: Int = 2000): List<LogEntry>
    suspend fun writeLogEntries(targetUri: Any, entries: List<LogEntry>): Boolean
    suspend fun deleteLogFile(fileName: String): Boolean
    suspend fun deleteAllLogs()
}

/** Provides Sub-Store data paths and lifecycle control for backup/restore. */
interface SubStoreBackupSupport {
    val dataDir: File
    fun stopService(context: android.content.Context)
}

/** Provides navigation events from Sub-Store (e.g. open a URL). */
interface SubStoreNavigationHandler {
    val openUrlEvents: SharedFlow<String>
}

/**
 * 恢复前检查结果（只检查不恢复）。[sensitiveItems]/[warnings] 为可直接展示的
 * 清单文案，不含任何密钥原文。
 */
data class BackupRestoreInspection(
    /** true=口令加密包；false=旧明文 zip。 */
    val encrypted: Boolean,
    val appId: String,
    val appVersion: String,
    val createdAt: Long,
    /** 恢复会落地的敏感项清单（供 UI 逐项展示确认），不含任何密钥原文。 */
    val sensitiveItems: List<String>,
    /** 非阻断警告，如旧明文包、恢复后 WebDAV http 地址将被拒绝。 */
    val warnings: List<String>,
) {
    /** 有敏感项或明文包时，恢复前必须经用户确认。 */
    val requiresConfirmation: Boolean
        get() = sensitiveItems.isNotEmpty() || !encrypted
}

/** 加密包未提供口令。UI 应弹口令框后带口令重试。 */
class BackupPasswordRequiredException :
    IllegalStateException("该备份已加密，请输入备份口令后重试")

/** 口令错误或加密包被篡改/损坏（不区分以免给猜测口令提供 oracle）。 */
class BackupPasswordException :
    IllegalStateException("备份口令错误，或备份文件已损坏")

/**
 * 恢复含敏感项/明文警告且尚未确认。UI 应展示 [inspection] 清单，
 * 用户确认后以 confirmSensitiveItems/acknowledgePlaintextBackup=true 重开输入流重试。
 */
class BackupRestoreConfirmationRequiredException(
    val inspection: BackupRestoreInspection,
) : IllegalStateException(
    buildString {
        append("恢复前需要确认：")
        if (!inspection.encrypted) append("这是旧明文备份（无加密、无完整性校验）；")
        if (inspection.sensitiveItems.isNotEmpty()) {
            append("将恢复敏感项：")
            append(inspection.sensitiveItems.joinToString("、"))
        }
    }
)

/** Contract for backup export/restore operations. */
interface BackupDataSource {
    /** 旧明文导出（兼容存量入口）；新入口应走 [exportEncryptedBackup]。 */
    suspend fun exportBackup(output: OutputStream)

    /** 口令加密导出。口令至少 8 位，丢失不可恢复；调用方负责用后清零 [password]。 */
    suspend fun exportEncryptedBackup(output: OutputStream, password: CharArray)

    /**
     * 只检查不恢复，消费 [input]；UI 展示清单后需重新打开输入流调用恢复重载。
     * 加密包需传 [password]，否则抛 [BackupPasswordRequiredException]；
     * 口令错误抛 [BackupPasswordException]。
     */
    suspend fun inspectBackup(
        input: InputStream,
        password: CharArray? = null,
    ): BackupRestoreInspection

    /**
     * 旧签名恢复：不带口令、不带确认。加密包抛 [BackupPasswordRequiredException]；
     * 含敏感项或为旧明文包时抛 [BackupRestoreConfirmationRequiredException]。
     */
    suspend fun restoreBackup(input: InputStream)

    /** 带口令与确认标志的恢复；确认语义见 [BackupRestoreConfirmationRequiredException]。 */
    suspend fun restoreBackup(
        input: InputStream,
        password: CharArray?,
        confirmSensitiveItems: Boolean,
        acknowledgePlaintextBackup: Boolean,
    )

    fun defaultBackupFileName(now: Long = System.currentTimeMillis()): String
}

/**
 * Generic key-value cache contract for feature-level caching needs.
 * Implementations should live in the `:data` module (e.g. backed by MMKV).
 */
interface KeyValueCache {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}
