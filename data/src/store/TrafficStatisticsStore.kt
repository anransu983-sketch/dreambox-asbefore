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

package com.suanran.dreambox.data.store

import com.suanran.dreambox.data.store.room.HostTrafficDelta
import com.suanran.dreambox.core.model.traffic.HostTrafficUsage
import com.suanran.dreambox.core.model.traffic.HostTrafficDeltaRecord
import com.suanran.dreambox.core.contract.TrafficStatisticsRepository
import com.suanran.dreambox.core.model.traffic.AppRouteTrafficUsage
import com.suanran.dreambox.core.model.traffic.AppTrafficDeltaRecord
import com.suanran.dreambox.core.model.traffic.AppTrafficUsage
import com.suanran.dreambox.core.model.traffic.DailyAppBreakdown
import com.suanran.dreambox.core.model.traffic.DailyTraffic
import com.suanran.dreambox.core.model.traffic.NodeTrafficUsage
import com.suanran.dreambox.core.model.traffic.StatisticsTimeRange
import com.suanran.dreambox.core.model.traffic.TimeSlotTraffic
import com.suanran.dreambox.core.model.traffic.TrafficStatisticsBuckets
import com.suanran.dreambox.data.store.room.AppTrafficDelta
import com.suanran.dreambox.data.store.room.RouteTrafficDelta
import com.suanran.dreambox.data.store.room.TrafficStatisticsDao
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Calendar

/**
 * 面向流量统计持久化的门面接口。
 *
 * 每日每应用/每路由聚合数据存储于 Room（参见 [TrafficStatisticsDao]），每条记录为行级累积而非全量历史 JSON 重写。
 * 唯一保留在 MMKV 中的状态是采集器的恢复基准点（最后的总上传/下载量 + 配置 ID），该数据保持同步更新。
 */
class TrafficStatisticsStore(
    private val mmkv: MMKV,
    private val dao: TrafficStatisticsDao,
) : TrafficStatisticsRepository {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val lock = Any()
    private var lastTrafficDirty = false
    private var lastTrafficUpload = NO_PERSISTED_TRAFFIC
    private var lastTrafficDownload = NO_PERSISTED_TRAFFIC
    private var lastProfileId: String? = null
    private var pendingFlushJob: Job? = null

    /**
     * 清空代次：每次 [clearAll]/schema 升级清表时递增。采集器据此丢弃
     * 清空前在内存中待刷的桶；已排队但携带旧代次的批次在执行时被丢弃，
     * 避免“清空后旧流量又长回来”。批次在清空前已入队执行的则由排在其后
     * 的清表操作（同一单线程队列，FIFO）一并抹掉。
     */
    @Volatile
    var clearEpoch: Long = 0L
        private set

    init { upgradeSchemaIfNeeded(); loadData() }

    fun recordAppTrafficBatch(
        timestamp: Long,
        records: List<AppTrafficDeltaRecord>,
        expectedClearEpoch: Long = clearEpoch,
    ) {
        if (records.isEmpty()) return
        val dayKey = getDayKey(timestamp)
        storeScope.launch {
            if (expectedClearEpoch != clearEpoch) return@launch
            runCatching {
                val merged = LinkedHashMap<String, AppTrafficDeltaRecord>()
                for (record in records) {
                    // 单边负增量在此钳制为 0，不能直达 SQL 扣减历史总量。
                    val uploadDelta = record.uploadDelta.coerceAtLeast(0L)
                    val downloadDelta = record.downloadDelta.coerceAtLeast(0L)
                    if (uploadDelta <= 0L && downloadDelta <= 0L) continue
                    val normalizedRouteKey =
                        record.routeKey?.takeIf(String::isNotBlank)
                            ?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_KEY
                    val mergeKey = "${record.appKey}::$normalizedRouteKey"
                    val existing = merged[mergeKey]
                    if (existing == null) {
                        merged[mergeKey] =
                            record.copy(
                                uploadDelta = uploadDelta,
                                downloadDelta = downloadDelta,
                                routeKey = normalizedRouteKey,
                                routeLabel =
                                    record.routeLabel?.takeIf(String::isNotBlank)
                                        ?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_NAME,
                            )
                    } else {
                        merged[mergeKey] =
                            existing.copy(
                                uploadDelta = existing.uploadDelta + uploadDelta,
                                downloadDelta = existing.downloadDelta + downloadDelta,
                                packageName = existing.packageName ?: record.packageName,
                                appName =
                                    if (existing.appName.isNotBlank()) existing.appName
                                    else record.appName,
                                routeLabel =
                                    existing.routeLabel?.takeIf(String::isNotBlank)
                                        ?: record.routeLabel,
                            )
                    }
                }
                val appDeltas = mutableListOf<AppTrafficDelta>()
                val routeDeltas = mutableListOf<RouteTrafficDelta>()
                val slotIndex = getSlotIndex(timestamp)
                for (record in merged.values) {
                    if (record.uploadDelta <= 0L && record.downloadDelta <= 0L) continue
                    appDeltas.add(AppTrafficDelta(dateMillis = dayKey, appKey = record.appKey, slotIndex = slotIndex, packageName = record.packageName, appName = record.appName, uploadDelta = record.uploadDelta, downloadDelta = record.downloadDelta, lastActiveAt = timestamp))
                    routeDeltas.add(RouteTrafficDelta(dateMillis = dayKey, appKey = record.appKey, routeKey = record.routeKey?.takeIf(String::isNotBlank)?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_KEY, slotIndex = slotIndex, routeLabel = record.routeLabel?.takeIf(String::isNotBlank)?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_NAME, uploadDelta = record.uploadDelta, downloadDelta = record.downloadDelta, lastActiveAt = timestamp))
                }
                if (expectedClearEpoch != clearEpoch) return@runCatching
                dao.recordBatch(appDeltas = appDeltas, routeDeltas = routeDeltas)
                cleanupOldRecordsIfNeeded(timestamp)
            }.onFailure { Timber.e(it, "Failed to persist traffic to Room") }
        }
    }

    /** 域名维度落盘：与 recordAppTrafficBatch 同一冲刷点调用，独立批次互不影响。 */
    fun recordHostTrafficBatch(
        timestamp: Long,
        records: List<HostTrafficDeltaRecord>,
        expectedClearEpoch: Long = clearEpoch,
    ) {
        if (records.isEmpty()) return
        val dayKey = getDayKey(timestamp)
        val slotIndex = getSlotIndex(timestamp)
        storeScope.launch {
            if (expectedClearEpoch != clearEpoch) return@launch
            runCatching {
                val merged = LinkedHashMap<String, HostTrafficDeltaRecord>()
                for (record in records) {
                    val uploadDelta = record.uploadDelta.coerceAtLeast(0L)
                    val downloadDelta = record.downloadDelta.coerceAtLeast(0L)
                    if (uploadDelta <= 0L && downloadDelta <= 0L) continue
                    val host = record.hostKey.trim().lowercase().trimEnd('.')
                    if (host.isBlank() || host.length > 253) continue
                    val existing = merged[host]
                    merged[host] =
                        if (existing == null) {
                            record.copy(hostKey = host, uploadDelta = uploadDelta, downloadDelta = downloadDelta)
                        } else {
                            existing.copy(
                                uploadDelta = existing.uploadDelta + uploadDelta,
                                downloadDelta = existing.downloadDelta + downloadDelta,
                            )
                        }
                }
                if (merged.isEmpty()) return@runCatching
                // 单日域名种类封顶（按天而非按批）：当天已入表域名继续累计；
                // 新域名只在未达上限时按本批流量大小择优准入；未准入的长尾
                // 汇总进 OTHER_HOST_KEY，总量不丢、行数有界。存量数据若单日
                // 已超上限，既有域名照常累计、新域名一律进汇总，不再膨胀。
                // storeScope 单线程串行执行批次，查已入表集合与写入无竞态。
                val existingHosts = dao.getHostKeysForDay(dayKey).toHashSet()
                var admittedNew = 0
                var otherUpload = 0L
                var otherDownload = 0L
                val deltas = mutableListOf<HostTrafficDelta>()
                val sorted = merged.values.sortedByDescending { it.uploadDelta + it.downloadDelta }
                for (record in sorted) {
                    val isExisting = record.hostKey in existingHosts
                    if (record.hostKey == OTHER_HOST_KEY ||
                        isExisting ||
                        existingHosts.size + admittedNew < MAX_HOSTS_PER_DAY
                    ) {
                        if (!isExisting && record.hostKey != OTHER_HOST_KEY) admittedNew++
                        deltas.add(
                            HostTrafficDelta(
                                dateMillis = dayKey,
                                hostKey = record.hostKey,
                                slotIndex = slotIndex,
                                uploadDelta = record.uploadDelta,
                                downloadDelta = record.downloadDelta,
                                lastActiveAt = timestamp,
                            ),
                        )
                    } else {
                        otherUpload += record.uploadDelta
                        otherDownload += record.downloadDelta
                    }
                }
                if (otherUpload > 0L || otherDownload > 0L) {
                    deltas.add(
                        HostTrafficDelta(
                            dateMillis = dayKey,
                            hostKey = OTHER_HOST_KEY,
                            slotIndex = slotIndex,
                            uploadDelta = otherUpload,
                            downloadDelta = otherDownload,
                            lastActiveAt = timestamp,
                        ),
                    )
                }
                if (expectedClearEpoch != clearEpoch) return@runCatching
                dao.recordHostBatch(deltas)
            }.onFailure { Timber.e(it, "Failed to persist host traffic to Room") }
        }
    }

    override fun getHostUsagesFlow(range: StatisticsTimeRange): Flow<List<HostTrafficUsage>> = dao.getHostUsagesFlow(rangeCutoff(range))

    override fun getAppUsagesFlow(range: StatisticsTimeRange): Flow<List<AppTrafficUsage>> = dao.getAppUsagesFlow(rangeCutoff(range))

    override fun getTimeSlotTrafficFlow(range: StatisticsTimeRange): Flow<List<TimeSlotTraffic>> = dao.getTimeSlotTrafficFlow(rangeCutoff(range))

    override fun getDailyTrafficFlow(range: StatisticsTimeRange): Flow<List<DailyTraffic>> = dao.getDailyTrafficFlow(rangeCutoff(range))

    override fun getDailyAppBreakdownFlow(range: StatisticsTimeRange): Flow<List<DailyAppBreakdown>> = dao.getDailyAppBreakdownFlow(rangeCutoff(range))

    override fun getRouteUsagesFlow(range: StatisticsTimeRange): Flow<List<NodeTrafficUsage>> = dao.getRouteUsagesFlow(rangeCutoff(range))

    override suspend fun getAppUsagesSorted(range: StatisticsTimeRange): List<AppTrafficUsage> = dao.getAppUsagesSorted(rangeCutoff(range))

    suspend fun getAppRouteUsages(
        appKey: String,
        range: StatisticsTimeRange,
    ): List<AppRouteTrafficUsage> {
        if (appKey.isBlank()) return emptyList()
        return dao.getAppRouteUsages(appKey, rangeCutoff(range))
    }

    override fun clearAll() {
        // 先递增代次：采集器待刷桶与已排队旧批次随即作废（见 clearEpoch）。
        clearEpoch++
        synchronized(lock) {
            pendingFlushJob?.cancel()
            pendingFlushJob = null
            lastTrafficDirty = false
            lastTrafficUpload = NO_PERSISTED_TRAFFIC
            lastTrafficDownload = NO_PERSISTED_TRAFFIC
            lastProfileId = null
        }
        removeBaselineKeys()
        storeScope.launch { runCatching { dao.clearAll() }.onFailure { Timber.e(it, "Failed to clear Room traffic data") } }
    }

    fun flushNow() { flushPendingData() }

    /**
     * 刷基线并等待此前排队的 Room 批次全部落盘（单线程队列 FIFO，
     * 屏障任务完成即代表此前批次已执行完）。
     */
    suspend fun flushAndAwait() {
        flushPendingData()
        val barrier = CompletableDeferred<Unit>()
        storeScope.launch { barrier.complete(Unit) }
        barrier.await()
    }

    fun getLastTrafficUpload(): Long = synchronized(lock) { lastTrafficUpload }

    fun getLastTrafficDownload(): Long = synchronized(lock) { lastTrafficDownload }

    fun getLastProfileId(): String? = synchronized(lock) { lastProfileId }

    fun setLastTraffic(
        upload: Long,
        download: Long,
        profileId: String?,
        forcePersist: Boolean = false,
    ) {
        var changed = false
        synchronized(lock) {
            if (lastTrafficUpload != upload) { lastTrafficUpload = upload; changed = true }
            if (lastTrafficDownload != download) { lastTrafficDownload = download; changed = true }
            if (lastProfileId != profileId) { lastProfileId = profileId; changed = true }
            if (changed) { lastTrafficDirty = true }
        }
        if (!changed) return
        if (forcePersist) {
            cancelPendingFlush()
            flushNow()
        } else {
            scheduleFlush()
        }
    }

    private fun loadData() {
        // 基线三元组优先读单键组合值（一次 encode 原子落盘，不会出现
        // upload/download/profileId 错配）；无组合键时回退旧三键并迁移。
        val combined = mmkv.decodeString(KEY_LAST_TRAFFIC_COMBINED)
        val parsed = combined?.let { parseCombinedBaseline(it) }
        if (parsed != null) {
            lastTrafficUpload = parsed.first
            lastTrafficDownload = parsed.second
            lastProfileId = parsed.third
            return
        }
        lastTrafficUpload = mmkv.decodeLong(KEY_LAST_TRAFFIC_UPLOAD, NO_PERSISTED_TRAFFIC)
        lastTrafficDownload = mmkv.decodeLong(KEY_LAST_TRAFFIC_DOWNLOAD, NO_PERSISTED_TRAFFIC)
        lastProfileId = mmkv.decodeString(KEY_LAST_PROFILE_ID)
        if (lastTrafficUpload != NO_PERSISTED_TRAFFIC || lastTrafficDownload != NO_PERSISTED_TRAFFIC) {
            synchronized(lock) { lastTrafficDirty = true }
            flushPendingData()
        }
    }

    private fun parseCombinedBaseline(raw: String): Triple<Long, Long, String?>? {
        val parts = raw.split('|', limit = 3)
        if (parts.size < 2) return null
        val upload = parts[0].toLongOrNull() ?: return null
        val download = parts[1].toLongOrNull() ?: return null
        return Triple(upload, download, parts.getOrNull(2)?.takeIf { it.isNotBlank() })
    }

    // 每次新建 Calendar：不用 ThreadLocal 缓存，进程存活期间改系统时区
    // 后 dayKey/slot 立即按新时区算；调用频率为每批次一次，成本可忽略。
    private fun getDayKey(timestamp: Long): Long {
        val calendar = Calendar.getInstance().apply { timeInMillis = timestamp }
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    /** 返回值0–23，每个值代表一个1小时的时间段：0=[0:00–1:00), 1=[1:00–2:00), …, 23=[23:00–24:00)。 */
    private fun getSlotIndex(timestamp: Long): Int {
        val calendar = Calendar.getInstance().apply { timeInMillis = timestamp }
        return calendar.get(Calendar.HOUR_OF_DAY)
    }

    /** 日历算术而非固定 24h：跨 DST 时 cutoff 仍落在本地零点。 */
    private fun rangeCutoff(range: StatisticsTimeRange): Long {
        val calendar = Calendar.getInstance().apply { timeInMillis = getDayKey(System.currentTimeMillis()) }
        calendar.add(Calendar.DAY_OF_YEAR, -(range.days - 1))
        return calendar.timeInMillis
    }

    /**
     * 对超过 [MAX_APP_DAYS_TO_KEEP] 天的行执行数据保留删除，但每个日历日最多执行一次。
     * 上次清理日期键保存在 MMKV 中，因此在进程重启后仍能保持有效状态。
     * 保留口径：含今天共 [MAX_APP_DAYS_TO_KEEP] 个日历日，按本地零点对齐。
     */
    private suspend fun cleanupOldRecordsIfNeeded(timestamp: Long) {
        val currentDayKey = getDayKey(timestamp)
        val lastCleanupDay = mmkv.decodeLong(KEY_LAST_RETENTION_CLEANUP_DAY, 0L)
        if (currentDayKey <= lastCleanupDay) return
        val calendar = Calendar.getInstance().apply { timeInMillis = currentDayKey }
        calendar.add(Calendar.DAY_OF_YEAR, -(MAX_APP_DAYS_TO_KEEP - 1))
        val retentionCutoffMillis = calendar.timeInMillis
        runCatching {
            dao.deleteOlderThan(retentionCutoffMillis)
            mmkv.encode(KEY_LAST_RETENTION_CLEANUP_DAY, currentDayKey)
        }.onFailure { Timber.e(it, "Failed to run retention cleanup") }
    }

    private fun flushPendingData() {
        val trafficSnapshot: Triple<Long, Long, String?>?
        synchronized(lock) {
            pendingFlushJob = null
            trafficSnapshot = if (lastTrafficDirty) { Triple(lastTrafficUpload, lastTrafficDownload, lastProfileId) } else { null }
            lastTrafficDirty = false
        }
        trafficSnapshot?.let { (upload, download, profileId) ->
            val ok = runCatching {
                // 先写单键组合值（权威、原子），再镜像旧三键兼容降级版本读取。
                val combinedOk = mmkv.encode(
                    KEY_LAST_TRAFFIC_COMBINED,
                    "$upload|$download|${profileId.orEmpty()}",
                )
                mmkv.encode(KEY_LAST_TRAFFIC_UPLOAD, upload)
                mmkv.encode(KEY_LAST_TRAFFIC_DOWNLOAD, download)
                if (profileId.isNullOrBlank()) { mmkv.removeValueForKey(KEY_LAST_PROFILE_ID) } else { mmkv.encode(KEY_LAST_PROFILE_ID, profileId) }
                combinedOk
            }.getOrElse { e ->
                Timber.e(e, "Failed to flush last traffic snapshot")
                false
            }
            if (!ok) {
                // 落盘失败：恢复 dirty 并重新调度重试，不等下一次 setLastTraffic。
                synchronized(lock) { lastTrafficDirty = true }
                scheduleFlush()
            }
        }
    }

    private fun scheduleFlush() {
        synchronized(lock) {
            if (pendingFlushJob?.isActive == true) return
            pendingFlushJob = storeScope.launch {
                delay(BASELINE_FLUSH_INTERVAL_MS)
                flushPendingData()
            }
        }
    }

    private fun cancelPendingFlush() {
        synchronized(lock) {
            pendingFlushJob?.cancel()
            pendingFlushJob = null
        }
    }

    private fun removeBaselineKeys() {
        mmkv.removeValueForKey(KEY_LAST_TRAFFIC_COMBINED)
        mmkv.removeValueForKey(KEY_LAST_TRAFFIC_UPLOAD)
        mmkv.removeValueForKey(KEY_LAST_TRAFFIC_DOWNLOAD)
        mmkv.removeValueForKey(KEY_LAST_PROFILE_ID)
    }

    private fun upgradeSchemaIfNeeded() {
        val currentVersion = mmkv.decodeInt(KEY_STATS_SCHEMA_VERSION, 0)
        if (currentVersion >= CURRENT_STATS_SCHEMA_VERSION) { return }
        clearEpoch++
        synchronized(lock) { lastTrafficDirty = false; lastTrafficUpload = NO_PERSISTED_TRAFFIC; lastTrafficDownload = NO_PERSISTED_TRAFFIC; lastProfileId = null }
        removeBaselineKeys()
        mmkv.removeValueForKey(LEGACY_KEY_DAILY_SUMMARIES)
        mmkv.removeValueForKey(LEGACY_KEY_PROFILE_USAGES)
        mmkv.removeValueForKey(LEGACY_KEY_LAST_TRAFFIC_UPLOAD)
        mmkv.removeValueForKey(LEGACY_KEY_LAST_TRAFFIC_DOWNLOAD)
        mmkv.removeValueForKey(LEGACY_KEY_LAST_PROFILE_ID)
        // 版本标记必须在清表真正完成后才写：清表前被杀则下次启动重试，
        // 不会出现“标记已升级、旧数据永久残留”。
        storeScope.launch {
            runCatching {
                dao.clearAll()
                mmkv.encode(KEY_STATS_SCHEMA_VERSION, CURRENT_STATS_SCHEMA_VERSION)
            }.onFailure { Timber.e(it, "Failed to clear Room traffic data on schema upgrade") }
        }
    }

    fun close() {
        flushPendingData()
        // 屏障任务排在已入队批次之后，全部落盘后才取消 scope，不丢批次。
        storeScope.launch { }.invokeOnCompletion { storeScope.cancel() }
    }

    companion object {
        private const val KEY_LAST_TRAFFIC_COMBINED = "last_traffic_combined_v3"
        private const val KEY_LAST_TRAFFIC_UPLOAD = "last_traffic_upload_v2"
        private const val KEY_LAST_TRAFFIC_DOWNLOAD = "last_traffic_download_v2"
        private const val KEY_LAST_PROFILE_ID = "last_profile_id_v2"
        private const val KEY_STATS_SCHEMA_VERSION = "traffic_stats_schema_version"
        private const val KEY_LAST_RETENTION_CLEANUP_DAY = "last_retention_cleanup_day"
        private const val LEGACY_KEY_DAILY_SUMMARIES = "daily_summaries"
        private const val LEGACY_KEY_PROFILE_USAGES = "profile_usages"
        private const val LEGACY_KEY_LAST_TRAFFIC_UPLOAD = "last_traffic_upload"
        private const val LEGACY_KEY_LAST_TRAFFIC_DOWNLOAD = "last_traffic_download"
        private const val LEGACY_KEY_LAST_PROFILE_ID = "last_profile_id"
        private const val CURRENT_STATS_SCHEMA_VERSION = 4
        private const val BASELINE_FLUSH_INTERVAL_MS = 10_000L
        private const val MAX_APP_DAYS_TO_KEEP = 90
        private const val MAX_HOSTS_PER_DAY = 200
        private const val OTHER_HOST_KEY = "其他域名（长尾汇总）"
        private const val NO_PERSISTED_TRAFFIC = -1L
    }
}
