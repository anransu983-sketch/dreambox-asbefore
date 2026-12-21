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

package com.suanran.dreambox.data.collector

import com.suanran.dreambox.core.contract.TrafficCollectorContract
import com.suanran.dreambox.core.model.ConnectionInfo
import com.suanran.dreambox.core.model.traffic.AppTrafficDeltaRecord
import com.suanran.dreambox.core.model.traffic.HostTrafficDeltaRecord
import com.suanran.dreambox.core.model.traffic.Traffic
import com.suanran.dreambox.core.model.traffic.TrafficData
import com.suanran.dreambox.core.model.traffic.TrafficStatisticsBuckets
import com.suanran.dreambox.data.repository.AppIdentityResolver
import com.suanran.dreambox.data.store.TrafficStatisticsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.util.Calendar
import java.util.concurrent.atomic.AtomicLong

/**
 * 流量归因采集器。
 *
 * 归因来源仍只有连接关闭事件（事件源不提供未关闭连接的增量快照），但做三点缓解：
 * 1. 按关闭事件发生的时刻（而非冲刷时刻）分天/小时桶，冲刷延迟不再跨零点错记；
 * 2. 冲刷间隔缩短到 2 秒且关闭事件本身可触发冲刷，进程被杀时未落盘窗口随之缩小；
 * 3. 会话边界（停代理/换 profile/计数器重置/停止采集）做对账：核心总增量减去已归因
 *    增量的差额记入未归因桶，避免长连接/丢失关闭事件的流量在总量上永久消失。
 *    差额同时记为抵扣额度，之后到达的（可能是缓冲中的旧）关闭事件先抵扣再入账，
 *    防止同一份流量既记未归因又记到应用头上。抵扣只存内存：进程死亡时关闭事件
 *    通道一并消失，不存在需要抵扣的旧事件，额度随进程消失才是正确的。
 *
 * 残留：未关闭连接的流量在关闭或会话结束前仍不入账（无事件源可用）；对账差额
 * 无法还原到具体应用/域名，只能进未归因桶，域名维度总量仍会小于应用维度。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppTrafficStatisticsCollector(
    private val isRunningFlow: Flow<Boolean>,
    private val currentProfileId: () -> String?,
    private val trafficStatisticsStore: TrafficStatisticsStore,
    private val appIdentityResolver: AppIdentityResolver,
    private val trafficTotalFlow: StateFlow<Traffic>,
    private val connectionCloseFlow: ReceiveChannel<ConnectionInfo>,
    private val queryActiveProfileId: suspend () -> String?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2)),
) : TrafficCollectorContract {
    @Volatile private var collectionJob: Job? = null
    @Volatile private var monitoringJob: Job? = null
    private val mutex = Mutex()
    // 每次启停递增；旧代次的消费者/总量回调即使在取消生效前被唤醒，
    // 也会在持锁后因代次不符直接返回，不会把旧会话事件塞回新会话。
    private val generation = AtomicLong(0L)
    // 快路径在锁外读这几个值，必须 volatile；pendingBuckets 本体只在锁内访问，
    // 锁外只看 hasPendingBuckets 标记，避免对 LinkedHashMap 的数据竞争。
    @Volatile private var lastTotalUpload = NO_BASELINE
    @Volatile private var lastTotalDownload = NO_BASELINE
    @Volatile private var lastPersistTimestamp = 0L
    @Volatile private var hasPendingBuckets = false
    private var lastProfileId: String? = null
    // 以下状态只在 mutex 内访问。
    private val pendingBuckets = linkedMapOf<String, PendingTrafficBucket>()
    private val pendingHosts = linkedMapOf<String, PendingHostBucket>()
    private var coreDeltaUpload = 0L
    private var coreDeltaDownload = 0L
    private var attributedUpload = 0L
    private var attributedDownload = 0L
    private var creditUpload = 0L
    private var creditDownload = 0L
    @Volatile private var seenClearEpoch = trafficStatisticsStore.clearEpoch

    init {
        startCollection()
    }

    private fun startCollection() {
        collectionJob?.cancel()
        collectionJob = scope.launch {
            var running: Boolean? = null
            isRunningFlow.collect { isRunning ->
                if (isRunning == running) return@collect
                running = isRunning
                val gen = generation.incrementAndGet()
                // 先等旧消费者真正退出再启动新消费者/排空，杜绝两个
                // connectionCloseFlow 消费者并存抢事件、旧协程在排空后
                // 又把事件塞回 pending 桶的竞态。collect 顺序处理，
                // StateFlow 只保留最新状态，等待期间的中间态可安全合并。
                monitoringJob?.cancelAndJoin()
                monitoringJob = null
                if (isRunning) {
                    monitoringJob = startTrafficMonitoring(gen)
                } else {
                    resetBaselines()
                }
            }
        }
    }

    private fun startTrafficMonitoring(gen: Long): Job {
        return scope.launch {
            mutex.withLock {
                if (gen != generation.get()) return@withLock
                if (trafficStatisticsStore.clearEpoch != seenClearEpoch) {
                    dropPendingLocked()
                    seenClearEpoch = trafficStatisticsStore.clearEpoch
                }
                lastTotalUpload = trafficStatisticsStore.getLastTrafficUpload()
                lastTotalDownload = trafficStatisticsStore.getLastTrafficDownload()
                lastProfileId = trafficStatisticsStore.getLastProfileId()
            }
            launch {
                for (closed in connectionCloseFlow) {
                    handleConnectionClose(closed, gen)
                }
            }
            // 用 collect 而非 collectLatest：track 中途被取消会丢掉已排空
            // 未落盘的桶；StateFlow 本身会合并中间值，顺序处理无积压风险。
            trafficTotalFlow.collect { traffic ->
                runCatching { trackTrafficTotals(TrafficData.from(traffic), gen) }.onFailure { error ->
                    if (error is CancellationException) throw error
                    Timber.tag(TAG).e(error, "App traffic collection failed")
                }
            }
        }
    }

    /** Lightweight total tracker — no snapshot dependency. Close events handle attribution. */
    private suspend fun trackTrafficTotals(totalTraffic: TrafficData, gen: Long) {
        val timestamp = System.currentTimeMillis()
        val epochChanged = trafficStatisticsStore.clearEpoch != seenClearEpoch
        // 快速路径1：如果总数未变、没有待处理的桶，且尚未到刷写基线的时间，则跳过所有操作。
        // 这避免了在空闲或低流量活动时每秒都获取互斥锁。读的都是 volatile 标记。
        if (!epochChanged && lastTotalUpload >= 0L && lastTotalDownload >= 0L &&
            totalTraffic.upload == lastTotalUpload && totalTraffic.download == lastTotalDownload &&
            !hasPendingBuckets && timestamp - lastPersistTimestamp < PERSIST_INTERVAL_MS) return
        val currentProfileId = currentProfileId() ?: runCatching { queryActiveProfileId() }.getOrNull()
        var drained: DrainedData? = null
        var baselineToPersist: Triple<Long, Long, String?>? = null
        mutex.withLock {
            if (gen != generation.get()) return
            if (trafficStatisticsStore.clearEpoch != seenClearEpoch) {
                // 清空统计后首次总量回调：丢弃清空前的待刷桶与对账状态，
                // 以当前核心总量为新基线，清空前流量不会被写回。
                dropPendingLocked()
                seenClearEpoch = trafficStatisticsStore.clearEpoch
                baselineToPersist = updateBaselineLocked(totalTraffic, currentProfileId)
                return@withLock
            }
            val isFirstCall = lastTotalUpload < 0L || lastTotalDownload < 0L
            val profileChanged = !isFirstCall && currentProfileId != lastProfileId
            val trafficReset = !isFirstCall && !profileChanged && (totalTraffic.upload < lastTotalUpload || totalTraffic.download < lastTotalDownload)
            val flushDue = hasPendingBuckets && timestamp - lastPersistTimestamp >= PERSIST_INTERVAL_MS
            // 快速路径2：若仅有总量微小变动且无待刷新的存储桶，则限流更新。
            if (!isFirstCall && !profileChanged && !trafficReset && !flushDue &&
                timestamp - lastPersistTimestamp < TOTAL_TRACKER_THROTTLE_MS) return
            if (isFirstCall || profileChanged || trafficReset) {
                // 会话边界对账 + 排空待刷桶（按事件时刻入账，不受边界影响）。
                // profileChanged/trafficReset 时当前总量与旧基线不可比，
                // 不把差值计入 coreDelta，只结算此前已累计的部分。
                drained = drainLocked(timestamp, settle = true)
                baselineToPersist = updateBaselineLocked(totalTraffic, currentProfileId)
                return@withLock
            }
            coreDeltaUpload += (totalTraffic.upload - lastTotalUpload).coerceAtLeast(0L)
            coreDeltaDownload += (totalTraffic.download - lastTotalDownload).coerceAtLeast(0L)
            if (flushDue) {
                drained = drainLocked(timestamp, settle = false)
            }
            baselineToPersist = updateBaselineLocked(totalTraffic, currentProfileId)
        }
        // 先落盘归因批次再推进持久化基线：进程在两者之间被杀时只是少计，
        // 不会出现基线已推进、归因未落盘而对账差额重复计入未归因桶。
        drained?.let { persistDrained(it) }
        baselineToPersist?.let { (upload, download, profileId) ->
            trafficStatisticsStore.setLastTraffic(
                upload = upload,
                download = download,
                profileId = profileId,
                forcePersist = true,
            )
        }
    }

    private fun updateBaselineLocked(
        totalTraffic: TrafficData,
        profileId: String?,
    ): Triple<Long, Long, String?> {
        lastTotalUpload = totalTraffic.upload
        lastTotalDownload = totalTraffic.download
        lastProfileId = profileId
        return Triple(totalTraffic.upload, totalTraffic.download, profileId)
    }

    private suspend fun handleConnectionClose(closed: ConnectionInfo, gen: Long) {
        val timestamp = System.currentTimeMillis()
        var drained: DrainedData? = null
        mutex.withLock {
            if (gen != generation.get()) return
            if (trafficStatisticsStore.clearEpoch != seenClearEpoch) {
                // 清空后、基线重同步前到达的关闭事件绝大部分是清空前
                // 连接的流量，直接丢弃；下一次总量回调完成重同步。
                // 流量持续时总量必然变化，重同步不会无限期推迟。
                dropPendingLocked()
                return
            }
            var uploadDelta = closed.uploadDelta.coerceAtLeast(0L)
            var downloadDelta = closed.downloadDelta.coerceAtLeast(0L)
            if (uploadDelta <= 0L && downloadDelta <= 0L) return
            // 先抵扣此前对账已记入未归因桶的额度，防止重复计数。
            val offsetUpload = minOf(uploadDelta, creditUpload)
            val offsetDownload = minOf(downloadDelta, creditDownload)
            creditUpload -= offsetUpload
            creditDownload -= offsetDownload
            uploadDelta -= offsetUpload
            downloadDelta -= offsetDownload
            if (uploadDelta <= 0L && downloadDelta <= 0L) return
            attributedUpload += uploadDelta
            attributedDownload += downloadDelta
            val (dayKey, slotIndex) = dayAndSlot(timestamp)
            resolveHost(closed.metadata)?.let { host ->
                val key = "$host|$dayKey|$slotIndex"
                val existing = pendingHosts[key]
                if (existing == null) {
                    pendingHosts[key] = PendingHostBucket(host, dayKey, slotIndex, timestamp, uploadDelta, downloadDelta)
                } else {
                    existing.uploadDelta += uploadDelta
                    existing.downloadDelta += downloadDelta
                }
            }
            val hint = AppIdentityHint.from(closed.metadata)
            val routeKey = resolveRouteKey(closed)
            val bucketKey = "${buildTrafficBucketKey(hint, routeKey)}|$dayKey|$slotIndex"
            val existing = pendingBuckets[bucketKey]
            if (existing == null) {
                pendingBuckets[bucketKey] =
                    PendingTrafficBucket(
                        identityHint = hint,
                        routeKey = routeKey,
                        routeLabel = resolveRouteLabel(closed, routeKey),
                        dayKey = dayKey,
                        slotIndex = slotIndex,
                        eventTimestamp = timestamp,
                        uploadDelta = uploadDelta,
                        downloadDelta = downloadDelta,
                    )
            } else {
                pendingBuckets[bucketKey] =
                    existing.copy(
                        uploadDelta = existing.uploadDelta + uploadDelta,
                        downloadDelta = existing.downloadDelta + downloadDelta,
                    )
            }
            hasPendingBuckets = true
            // 关闭事件本身也可触发冲刷：总量流停滞时待刷桶不无限期滞留内存。
            if (timestamp - lastPersistTimestamp >= PERSIST_INTERVAL_MS) {
                drained = drainLocked(timestamp, settle = false)
            }
        }
        drained?.let { persistDrained(it) }
    }

    private suspend fun resetBaselines() {
        var drained: DrainedData? = null
        mutex.withLock {
            if (trafficStatisticsStore.clearEpoch != seenClearEpoch) {
                dropPendingLocked()
                seenClearEpoch = trafficStatisticsStore.clearEpoch
            } else {
                drained = drainLocked(System.currentTimeMillis(), settle = true)
            }
            lastTotalUpload = NO_BASELINE
            lastTotalDownload = NO_BASELINE
            lastProfileId = null
        }
        drained?.let { persistDrained(it) }
        // 等已排队的 Room 批次真正落盘再返回，停代理后统计即为最终值。
        trafficStatisticsStore.flushAndAwait()
    }

    /** 锁内排空 app+host 两桶（同一临界区，不会出现两维度记到不同天）。 */
    private fun drainLocked(timestamp: Long, settle: Boolean): DrainedData {
        val buckets = pendingBuckets.values.toList()
        val hosts = pendingHosts.values.toList()
        pendingBuckets.clear()
        pendingHosts.clear()
        hasPendingBuckets = false
        lastPersistTimestamp = timestamp
        val settled = if (settle) settleLocked() else null
        return DrainedData(
            buckets, hosts, settled?.first, timestamp, seenClearEpoch,
            creditUpload = settled?.second ?: 0L,
            creditDownload = settled?.third ?: 0L,
        )
    }

    /**
     * 对账结算：核心增量超出已归因的部分记未归因并转为抵扣额度；
     * 已归因超出核心增量的部分（基线建立前已产生的连接流量等）结转，
     * 抵减下一段核心增量，避免后续差额被高估。
     */
    private fun settleLocked(): Triple<AppTrafficDeltaRecord, Long, Long>? {
        val remainderUpload = coreDeltaUpload - attributedUpload
        val remainderDownload = coreDeltaDownload - attributedDownload
        coreDeltaUpload = 0L
        coreDeltaDownload = 0L
        attributedUpload = (-remainderUpload).coerceAtLeast(0L)
        attributedDownload = (-remainderDownload).coerceAtLeast(0L)
        val recordUpload = remainderUpload.coerceAtLeast(0L)
        val recordDownload = remainderDownload.coerceAtLeast(0L)
        if (recordUpload <= 0L && recordDownload <= 0L) return null
        creditUpload += recordUpload
        creditDownload += recordDownload
        Timber.tag(TAG).d(
            "Traffic reconciliation: unattributed upload=%d download=%d",
            recordUpload, recordDownload,
        )
        // 抵扣额度立即记账，紧随其后的关闭事件即可抵扣；若未归因批次
        // 被随后的清空作废，persistDrained 会把这份额度扣回。
        return Triple(
            TrafficStatisticsBuckets.buildUnattributedRecord(recordUpload, recordDownload),
            recordUpload,
            recordDownload,
        )
    }

    private fun dropPendingLocked() {
        pendingBuckets.clear()
        pendingHosts.clear()
        hasPendingBuckets = false
        coreDeltaUpload = 0L
        coreDeltaDownload = 0L
        attributedUpload = 0L
        attributedDownload = 0L
        creditUpload = 0L
        creditDownload = 0L
    }

    private suspend fun persistDrained(drained: DrainedData) {
        if (persistDrainedSync(drained)) return
        // 批次被清空作废：扣回结算时记的抵扣额度。若 seenClearEpoch 已
        // 更新，说明 dropPendingLocked 已整体清零额度，无需再扣。
        if (drained.creditUpload > 0L || drained.creditDownload > 0L) {
            mutex.withLock {
                if (seenClearEpoch == drained.clearEpoch) {
                    creditUpload = (creditUpload - drained.creditUpload).coerceAtLeast(0L)
                    creditDownload = (creditDownload - drained.creditDownload).coerceAtLeast(0L)
                }
            }
        }
    }

    /** 返回 false 表示批次因清空代次变化被整批作废。 */
    private fun persistDrainedSync(drained: DrainedData): Boolean {
        if (drained.buckets.isEmpty() && drained.hosts.isEmpty() && drained.unattributed == null) return true
        // 排空后、落盘前发生清空：整批作废（Store 侧还会按 epoch 再拦一道）。
        if (trafficStatisticsStore.clearEpoch != drained.clearEpoch) return false
        // 按事件时刻所在的天/小时分组，Store 据代表时间戳算 dayKey/slot。
        val appGroups = drained.buckets.groupBy { it.dayKey to it.slotIndex }
        for ((_, buckets) in appGroups) {
            val batch = buckets.mapNotNull { bucket ->
                if (bucket.uploadDelta <= 0L && bucket.downloadDelta <= 0L) {
                    null
                } else {
                    val identity = appIdentityResolver.resolve(
                        explicitPackageName = bucket.identityHint.packageName,
                        processName = bucket.identityHint.processName,
                        uid = bucket.identityHint.uid,
                    )
                    AppTrafficDeltaRecord(
                        appKey = identity.appKey,
                        packageName = identity.packageName,
                        appName = identity.appName,
                        uploadDelta = bucket.uploadDelta,
                        downloadDelta = bucket.downloadDelta,
                        routeKey = bucket.routeKey,
                        routeLabel = bucket.routeLabel,
                    )
                }
            }
            if (batch.isNotEmpty()) {
                trafficStatisticsStore.recordAppTrafficBatch(
                    timestamp = buckets.first().eventTimestamp,
                    records = batch,
                    expectedClearEpoch = drained.clearEpoch,
                )
            }
        }
        val hostGroups = drained.hosts.groupBy { it.dayKey to it.slotIndex }
        for ((_, hosts) in hostGroups) {
            val records = hosts
                .filter { it.uploadDelta > 0L || it.downloadDelta > 0L }
                .map { HostTrafficDeltaRecord(hostKey = it.host, uploadDelta = it.uploadDelta, downloadDelta = it.downloadDelta) }
            if (records.isNotEmpty()) {
                trafficStatisticsStore.recordHostTrafficBatch(
                    timestamp = hosts.first().eventTimestamp,
                    records = records,
                    expectedClearEpoch = drained.clearEpoch,
                )
            }
        }
        drained.unattributed?.let { record ->
            trafficStatisticsStore.recordAppTrafficBatch(
                timestamp = drained.timestamp,
                records = listOf(record),
                expectedClearEpoch = drained.clearEpoch,
            )
        }
        return true
    }

    /**
     * 目标域名：优先嗅探主机名，其次连接主机，再次目标 IP。
     * 端口剥离须区分 IPv6：`[2001:db8::1]:443` 取括号内，裸 IPv6
     * （多个冒号）整体保留，只有单冒号的 `host:port` 才剥端口，
     * 否则 IPv6 目标会被截成首段、大量目标串成一个假域名。
     */
    private fun resolveHost(metadata: JsonObject): String? {
        val raw = metadata["sniffHost"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: metadata["host"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: metadata["destinationIP"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return null
        val host = stripPort(raw).lowercase().trimEnd('.')
        return host.takeIf {
            it.isNotBlank() && it.length <= 253 &&
                it.none { c -> c.isWhitespace() || c == '/' || c == '[' || c == ']' }
        }
    }

    private fun stripPort(raw: String): String {
        if (raw.startsWith("[")) {
            val close = raw.indexOf(']')
            if (close > 1) return raw.substring(1, close)
            return raw
        }
        val firstColon = raw.indexOf(':')
        if (firstColon < 0) return raw
        if (raw.indexOf(':', firstColon + 1) >= 0) return raw // 裸 IPv6，无端口
        val port = raw.substring(firstColon + 1)
        return if (port.isNotEmpty() && port.all { it.isDigit() }) raw.substring(0, firstColon) else raw
    }

    /** 每次新建 Calendar，进程存活期间改系统时区也能立即按新时区归桶。 */
    private fun dayAndSlot(timestamp: Long): Pair<Long, Int> {
        val calendar = Calendar.getInstance().apply { timeInMillis = timestamp }
        val slot = calendar.get(Calendar.HOUR_OF_DAY)
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis to slot
    }

    private fun buildTrafficBucketKey(identityHint: AppIdentityHint, routeKey: String?): String {
        val baseKey = when {
            identityHint.packageName.isNotBlank() -> "pkg:${identityHint.packageName}"
            identityHint.uid != null && identityHint.uid > 0 -> "uid:${identityHint.uid}"
            identityHint.processName.isNotBlank() -> "process:${identityHint.processName}"
            else -> TrafficStatisticsBuckets.UNKNOWN_APP_KEY
        }
        return if (routeKey.isNullOrBlank()) baseKey else "$baseKey::$routeKey"
    }

    private fun resolveRouteKey(connection: ConnectionInfo): String =
        connection.chains.lastOrNull()?.takeIf(String::isNotBlank)
            ?: connection.providerChains.lastOrNull()?.takeIf(String::isNotBlank)
            ?: connection.rulePayload.takeIf(String::isNotBlank)
            ?: connection.rule.takeIf(String::isNotBlank)
            ?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_KEY

    private fun resolveRouteLabel(connection: ConnectionInfo, routeKey: String?): String =
        connection.chains.lastOrNull()?.takeIf(String::isNotBlank)
            ?: connection.providerChains.lastOrNull()?.takeIf(String::isNotBlank)
            ?: routeKey
            ?: TrafficStatisticsBuckets.UNATTRIBUTED_ROUTE_NAME

    override fun stop() {
        // 先递增代次并取消生产者，之后即使有回调被唤醒也不会再入账。
        generation.incrementAndGet()
        monitoringJob?.cancel()
        monitoringJob = null
        collectionJob?.cancel()
        collectionJob = null
        // 非阻塞排空：若 mutex 正被并发冲刷持有，残余增量在关停时可接受丢失
        // （对账差额也随之放弃，不会产生重复计数）。
        val drained = if (mutex.tryLock()) {
            try {
                if (trafficStatisticsStore.clearEpoch != seenClearEpoch) {
                    dropPendingLocked()
                    null
                } else {
                    drainLocked(System.currentTimeMillis(), settle = true)
                }
            } finally {
                mutex.unlock()
            }
        } else {
            null
        }
        drained?.let { persistDrainedSync(it) }
        trafficStatisticsStore.flushNow()
        scope.cancel()
    }

    override fun close() = stop()

    private data class AppIdentityHint(
        val packageName: String,
        val processName: String,
        val uid: Int?,
    ) {
        companion object {
            fun from(metadata: JsonObject): AppIdentityHint {
                return AppIdentityHint(
                    packageName = metadata["packageName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    processName = metadata["process"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    uid = metadata["uid"]?.jsonPrimitive?.intOrNull,
                )
            }
        }
    }

    private data class PendingTrafficBucket(
        val identityHint: AppIdentityHint,
        val routeKey: String,
        val routeLabel: String,
        val dayKey: Long,
        val slotIndex: Int,
        val eventTimestamp: Long,
        val uploadDelta: Long,
        val downloadDelta: Long,
    )

    private class PendingHostBucket(
        val host: String,
        val dayKey: Long,
        val slotIndex: Int,
        val eventTimestamp: Long,
        var uploadDelta: Long,
        var downloadDelta: Long,
    )

    private data class DrainedData(
        val buckets: List<PendingTrafficBucket>,
        val hosts: List<PendingHostBucket>,
        val unattributed: AppTrafficDeltaRecord?,
        val timestamp: Long,
        val clearEpoch: Long,
        val creditUpload: Long = 0L,
        val creditDownload: Long = 0L,
    )

    companion object {
        private const val TAG = "AppTrafficStatsCollector"
        private const val NO_BASELINE = -1L
        private const val PERSIST_INTERVAL_MS = 2_000L
        private const val TOTAL_TRACKER_THROTTLE_MS = 5_000L
    }
}
