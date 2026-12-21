package com.suanran.dreambox.runtime.client.internal

import com.suanran.dreambox.core.bridge.Bridge
import com.suanran.dreambox.core.bridge.ConnectionCloseInterface
import com.suanran.dreambox.core.bridge.ConnectionJoinInterface
import com.suanran.dreambox.core.bridge.TrafficUpdatePackedInterface
import com.suanran.dreambox.core.model.ConnectionInfo
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.traffic.Traffic
import com.suanran.dreambox.core.model.traffic.encodeTrafficValue
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.PollingTimers
import com.suanran.dreambox.core.util.TrafficPushHub
import com.suanran.dreambox.core.util.throttleByScene
import com.suanran.dreambox.runtime.client.RuntimeBackendRouter
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import com.suanran.dreambox.runtime.client.root.RootTunController
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber

internal class TrafficStatsPoller(
    private val router: RuntimeBackendRouter,
    private val screenOn: StateFlow<Boolean>,
    private val onTrafficUpdated: () -> Unit,
    private val onPayloadRefreshDue: suspend () -> Unit,
    private val shouldRefreshPayload: () -> Boolean,
) {
    // 流量数据统一由 TrafficPushHub 管理，消除中间 StateFlow 副本
    val trafficNow: StateFlow<Traffic> = TrafficPushHub.trafficNow
    val trafficTotal: StateFlow<Traffic> = TrafficPushHub.trafficTotal
    private val _connectionSnapshot = MutableStateFlow(ConnectionSnapshot())
    val connectionSnapshot: StateFlow<ConnectionSnapshot> = _connectionSnapshot.asStateFlow()
    private val _tunnelMode = MutableStateFlow<TunnelState.Mode?>(null)
    val tunnelMode: StateFlow<TunnelState.Mode?> = _tunnelMode.asStateFlow()
    private val _connectionCloseEvents = MutableSharedFlow<ConnectionInfo>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val connectionCloseEvents: SharedFlow<ConnectionInfo> = _connectionCloseEvents.asSharedFlow()
    // B-43: SUSPEND (not DROP_OLDEST) so trySend actually fails when full
    // and the drop is counted/logged via logReliableQueueRejected instead
    // of silently discarding the oldest "reliable" event.
    private val _reliableConnectionCloseEvents = Channel<ConnectionInfo>(
        RELIABLE_EVENT_BUFFER_CAPACITY,
        BufferOverflow.SUSPEND,
    )
    val reliableConnectionCloseEvents: ReceiveChannel<ConnectionInfo> = _reliableConnectionCloseEvents
    private val _connectionJoinEvents = MutableSharedFlow<ConnectionInfo>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val connectionJoinEvents: SharedFlow<ConnectionInfo> = _connectionJoinEvents.asSharedFlow()
    private val _reliableConnectionJoinEvents = Channel<ConnectionInfo>(
        RELIABLE_EVENT_BUFFER_CAPACITY,
        BufferOverflow.SUSPEND,
    )
    val reliableConnectionJoinEvents: ReceiveChannel<ConnectionInfo> = _reliableConnectionJoinEvents
    private val droppedReliableEventCount = AtomicLong(0L)
    private val liveConnections = ConcurrentHashMap<String, ConnectionInfo>()
    // B-44: last-seen stamps bound liveConnections (capacity + TTL eviction
    // in pruneLiveConnectionsLocked); a lost close event no longer leaves a
    // permanent zombie entry.
    private val liveConnectionSeenAtMs = ConcurrentHashMap<String, Long>()
    private val recentlyClosedIds = ConcurrentHashMap<String, Long>()
    private val liveConnectionsLock = Any()
    private var lastLivePruneMs = 0L // guarded by liveConnectionsLock
    private val connectionsDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastSnapshotEmitMs = 0L

    // B-42: start/stop registration is atomic under [stateLock]. start()
    // registers the (lazy) polling job synchronously before returning, so
    // a stop() that follows always has something to cancel, and the job
    // body re-checks its generation under the same lock before subscribing
    // native callbacks — a stopped generation can never resurrect.
    private val stateLock = Any()
    @Volatile private var pollingJob: Job? = null
    @Volatile private var pollingScope: CoroutineScope? = null
    @Volatile private var startGeneration = 0L // mutated under stateLock
    private var trailingSnapshotJob: Job? = null // guarded by stateLock
    // B-44: serialises TrafficPushHub read-modify-write pairs in this
    // poller (push callback vs queryTrafficNow/Total vs reset).
    private val trafficLock = Any()
    @Volatile private var failureBackoffUntilMs: Long = 0L
    private val reliableQueueWarnLock = Any()
    private var lastReliableQueueWarnTimestampMs = 0L
    private var suppressedReliableQueueWarnCount = 0
    private val connectionCloseCallback = object : ConnectionCloseInterface {
        override fun received(jsonPayload: String) {
            // B-42: an in-flight callback after stop() must not write state.
            if (pollingJob?.isActive != true) return
            runCatching {
                val event = eventJson.decodeFromString<ConnectionClosePayload>(jsonPayload)
                val cached = synchronized(liveConnectionsLock) {
                    liveConnectionSeenAtMs.remove(event.id)
                    // Tombstone so a refresh query that started before this
                    // close cannot resurrect the connection (B-43).
                    recentlyClosedIds[event.id] = SystemClock.elapsedRealtime()
                    liveConnections.remove(event.id)
                }
                // 加入时的元数据保留在缓存命中路径上；close 不再携带完整元数据（高频率路径）。规则/链来自 close，因为匹配可能延迟完成。
                // close 自身的瘦身份（包名/进程/uid）合并回元数据：join 时身份可能尚未解析，缺哪项补哪项。
                val merged =
                    cached?.copy(
                        upload = event.upload,
                        download = event.download,
                        uploadDelta = event.uploadDelta,
                        downloadDelta = event.downloadDelta,
                        rule = event.rule,
                        rulePayload = event.rulePayload,
                        chains = event.chains,
                        providerChains = event.providerChains,
                        metadata = mergeIdentity(cached.metadata, event),
                    ) ?: ConnectionInfo(
                        id = event.id,
                        upload = event.upload,
                        download = event.download,
                        uploadDelta = event.uploadDelta,
                        downloadDelta = event.downloadDelta,
                        metadata = slimIdentityMetadata(event),
                        rule = event.rule,
                        rulePayload = event.rulePayload,
                        chains = event.chains,
                        providerChains = event.providerChains,
                    )
                if (_reliableConnectionCloseEvents.trySend(merged).isFailure) {
                    logReliableQueueRejected("close", merged.id)
                }
                _connectionCloseEvents.tryEmit(merged)
                emitConnectionSnapshotFromLive()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Failed to parse connection close event")
            }
        }
    }
    private val connectionJoinCallback = object : ConnectionJoinInterface {
        override fun received(jsonPayload: String) {
            if (pollingJob?.isActive != true) return
            runCatching {
                val event = eventJson.decodeFromString<ConnectionJoinPayload>(jsonPayload)
                val connection =
                    ConnectionInfo(
                        id = event.id,
                        metadata = event.metadata,
                        start = event.start,
                        chains = event.chains,
                        providerChains = event.providerChains,
                        rule = event.rule,
                        rulePayload = event.rulePayload,
                    )
                synchronized(liveConnectionsLock) {
                    liveConnections[event.id] = connection
                    liveConnectionSeenAtMs[event.id] = SystemClock.elapsedRealtime()
                    pruneLiveConnectionsLocked()
                }
                if (_reliableConnectionJoinEvents.trySend(connection).isFailure) {
                    logReliableQueueRejected("join", connection.id)
                }
                _connectionJoinEvents.tryEmit(connection)
                emitConnectionSnapshotFromLive()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Failed to parse connection join event")
            }
        }
    }
    private val trafficUpdatePackedCallback = object : TrafficUpdatePackedInterface {
        override fun received(uploadTotal: Long, downloadTotal: Long, uploadSpeed: Long, downloadSpeed: Long) {
            if (pollingJob?.isActive != true) return
            val packedTotal =
                (encodeTrafficValue(uploadTotal) shl 32) or
                    encodeTrafficValue(downloadTotal)
            val packedNow =
                (encodeTrafficValue(uploadSpeed) shl 32) or
                    encodeTrafficValue(downloadSpeed)
            // B-44: hub pair + snapshot totals move together under
            // trafficLock so queryTrafficNow/Total cannot interleave a
            // stale read of the other half. B-43: snapshot via CAS update
            // so a concurrent connection-list emit is not overwritten.
            synchronized(trafficLock) {
                // 统一写入 TrafficPushHub（唯一数据源）
                TrafficPushHub.update(trafficNowPacked = packedNow, trafficTotalPacked = packedTotal)
                _connectionSnapshot.update { current ->
                    if (current.uploadTotal == uploadTotal &&
                        current.downloadTotal == downloadTotal
                    ) {
                        current
                    } else {
                        current.copy(
                            uploadTotal = uploadTotal,
                            downloadTotal = downloadTotal,
                        )
                    }
                }
            }
            notifyTrafficUpdated()
        }
    }

    internal fun notifyTrafficUpdated() {
        onTrafficUpdated()
    }

    fun start(scope: CoroutineScope) {
        // B-42: register synchronously under stateLock. The previous
        // scope.launch { mutex.withLock { ... } } meant a stop() issued
        // before the launch ran had nothing to cancel, after which start
        // subscribed native callbacks and polled a stopped proxy.
        synchronized(stateLock) {
            val existing = pollingJob
            if (existing != null && !existing.isCompleted) return
            val generation = ++startGeneration
            pollingScope = scope
            // LAZY so the job is registered in pollingJob before its body
            // can run; the body re-validates the generation under stateLock
            // before subscribing, closing the stop-before-subscribe race.
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val stillCurrent = synchronized(stateLock) {
                    if (generation != startGeneration || pollingJob !== coroutineContext[Job]) {
                        false
                    } else {
                        try {
                            subscribeConnectionClose()
                            subscribeConnectionJoin()
                            subscribeTrafficUpdate()
                        } catch (error: Exception) {
                            // Bridge not ready / partial subscribe: undo any
                            // partial subscription and keep the polling
                            // fallback alive instead of dying silently.
                            Timber.tag(TAG).w(
                                error,
                                "Native traffic subscription failed; polling fallback only",
                            )
                            if (Bridge.isReady) {
                                runCatching { Bridge.nativeUnsubscribeConnectionClose() }
                                runCatching { Bridge.nativeUnsubscribeConnectionJoin() }
                                runCatching { Bridge.nativeUnsubscribeTrafficUpdate() }
                            }
                        }
                        true
                    }
                }
                if (!stillCurrent) return@launch
                pollingLoop(generation)
            }
            pollingJob = job
            job.start()
        }
    }

    private suspend fun pollingLoop(generation: Long) {
        var consecutiveFailures = 0
        var lastPayloadQueryMs = 0L
        var pushActiveCount = 0
        suspend fun refreshPayloadIfDue(nowMs: Long) {
            if (shouldRefreshPayload() &&
                nowMs - lastPayloadQueryMs >=
                PollingTimerSpecs.TrafficPoller.PAYLOAD_REFRESH_INTERVAL_MS
            ) {
                lastPayloadQueryMs = nowMs
                try {
                    onPayloadRefreshDue()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // A payload refresh failure must not kill the poller.
                    Timber.tag(TAG).d(error, "Payload refresh skipped")
                }
            }
        }
        PollingTimers.ticks(PollingTimerSpecs.RuntimeTrafficPolling)
            .throttleByScene(
                screenOn = screenOn,
                appForeground = AppForegroundState.foreground,
                backgroundIntervalMs = PollingTimerSpecs.TrafficPoller.BACKGROUND_INTERVAL_MS,
                screenOffIntervalMs = PollingTimerSpecs.TrafficPoller.SCREEN_OFF_INTERVAL_MS,
            )
            .collect {
                if (generation != startGeneration) return@collect
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs < failureBackoffUntilMs) {
                    return@collect
                }
                if (!router.running) {
                    consecutiveFailures = 0
                    failureBackoffUntilMs = 0L
                    return@collect
                }
                // B-44: periodically evict TTL-expired zombie connections
                // even when no join/close events arrive to trigger pruning.
                val pruned = synchronized(liveConnectionsLock) {
                    pruneLiveConnectionsLocked(force = true)
                }
                if (pruned > 0) {
                    emitConnectionSnapshotFromLive(force = true)
                }
                if (TrafficPushHub.isActive(PUSH_ACTIVE_THRESHOLD_MS)) {
                    consecutiveFailures = 0
                    failureBackoffUntilMs = 0L
                    pushActiveCount++
                    refreshPayloadIfDue(nowMs)
                    // Push 连续活跃时动态降频，减少空唤醒
                    if (pushActiveCount >= PUSH_ACTIVE_BACKOFF_THRESHOLD) {
                        delay(PUSH_ACTIVE_BACKOFF_MS)
                    }
                    return@collect
                }
                pushActiveCount = 0
                try {
                    // 流量总计+全局网速：仅推送不活跃时轮询（ROOT_TUN/REMOTE 回退）
                    queryTrafficNow(notify = false)
                    queryTrafficTotal(notify = false)
                    // 通知 UI 刷新：仅推送不活跃时（活跃时由 subscribeTrafficUpdate 直接通知）
                    notifyTrafficUpdated()
                    consecutiveFailures = 0
                    failureBackoffUntilMs = 0L
                } catch (error: CancellationException) {
                    // B-44: cancellation is not a polling failure; do not
                    // count it into backoff or swallow it.
                    throw error
                } catch (error: Exception) {
                    consecutiveFailures++
                    failureBackoffUntilMs =
                        nowMs +
                            (consecutiveFailures *
                                PollingTimerSpecs.TrafficPoller.FAILURE_BACKOFF_STEP_MS)
                                .coerceAtMost(
                                    PollingTimerSpecs.TrafficPoller.FAILURE_BACKOFF_MAX_MS
                                )
                    Timber.d(
                        error,
                        "Traffic polling skipped (consecutive failures: %d)",
                        consecutiveFailures,
                    )
                }
                refreshPayloadIfDue(nowMs)
            }
    }

    fun stop() {
        // B-42: invalidate the generation and unregister under the same
        // lock start() uses, so subscribe/unsubscribe cannot interleave
        // into a leaked subscription. Bridge 未就绪时没有订阅可退；清理路径
        // 不得因初始化失败抛错中断后续取消。(上一波 Bridge.requireReady
        // 门控保持不变。)
        synchronized(stateLock) {
            startGeneration++
            val job = pollingJob
            pollingJob = null
            pollingScope = null
            trailingSnapshotJob?.cancel()
            trailingSnapshotJob = null
            connectionsDirty.set(false)
            if (Bridge.isReady) {
                Bridge.nativeUnsubscribeConnectionClose()
                Bridge.nativeUnsubscribeConnectionJoin()
                Bridge.nativeUnsubscribeTrafficUpdate()
            }
            job?.cancel()
        }
    }

    fun reset() {
        synchronized(trafficLock) {
            TrafficPushHub.reset()
            _connectionSnapshot.value = ConnectionSnapshot()
        }
        _tunnelMode.value = null
        synchronized(liveConnectionsLock) {
            liveConnections.clear()
            liveConnectionSeenAtMs.clear()
            recentlyClosedIds.clear()
        }
        synchronized(stateLock) {
            trailingSnapshotJob?.cancel()
            trailingSnapshotJob = null
            connectionsDirty.set(false)
        }
        drainReliableConnectionEvents()
    }

    suspend fun queryTrafficNow(notify: Boolean = true): Long {
        if (!router.running) {
            // B-44: read of the other half + update are atomic vs push.
            synchronized(trafficLock) {
                TrafficPushHub.update(0L, TrafficPushHub.trafficTotal.value)
            }
            return 0L
        }
        val traffic = router.dispatch(
            onRoot = { ctx -> RootTunController.queryTrafficNow(ctx) },
            onLocal = { ServiceClient.clash().queryTrafficNow() },
        )
        synchronized(trafficLock) {
            TrafficPushHub.update(traffic, TrafficPushHub.trafficTotal.value)
        }
        if (notify) {
            notifyTrafficUpdated()
        }
        return traffic
    }
    suspend fun queryTrafficTotal(notify: Boolean = true): Long {
        if (!router.running) {
            synchronized(trafficLock) {
                TrafficPushHub.update(TrafficPushHub.trafficNow.value, 0L)
            }
            return 0L
        }
        val traffic = router.dispatch(
            onRoot = { ctx -> RootTunController.queryTrafficTotal(ctx) },
            onLocal = { ServiceClient.clash().queryTrafficTotal() },
        )
        synchronized(trafficLock) {
            TrafficPushHub.update(TrafficPushHub.trafficNow.value, traffic)
        }
        if (notify) {
            notifyTrafficUpdated()
        }
        return traffic
    }
    suspend fun queryConnections(): ConnectionSnapshot {
        if (!router.running) return ConnectionSnapshot()
        return router.dispatch(
            onRoot = { ctx -> RootTunController.queryConnections(ctx) },
            onLocal = { ServiceClient.clash().queryConnections() },
        )
    }

    suspend fun queryConnectionsOverview(): ConnectionOverviewSnapshot {
        if (!router.running) return ConnectionOverviewSnapshot()
        return router.dispatch(
            onRoot = { ctx -> RootTunController.queryConnectionsOverview(ctx) },
            onLocal = { ServiceClient.clash().queryConnectionsOverview() },
        )
    }

    suspend fun closeConnection(id: String): Boolean {
        if (!router.running) return false
        return router.dispatch(
            onRoot = { ctx -> RootTunController.closeConnection(ctx, id) },
            onLocal = { ServiceClient.clash().closeConnection(id) },
        )
    }
    suspend fun closeAllConnections() {
        if (!router.running) return
        router.dispatch<Unit>(
            onRoot = { ctx -> RootTunController.closeAllConnections(ctx) },
            onLocal = { ServiceClient.clash().closeAllConnections() },
        )
    }
    suspend fun queryTunnelState(): TunnelState {
        return router.dispatch(
            onRoot = { ctx -> RootTunController.queryTunnelState(ctx) },
            onLocal = { ServiceClient.clash().queryTunnelState() },
        )
    }
    suspend fun refreshTunnelMode() {
        _tunnelMode.value = try {
            queryTunnelState().mode
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).d(error, "refreshTunnelMode skipped")
            null
        }
    }

    /**
     * 从后端查询连接并更新本地快照。
     * 在前台恢复时调用，用于从过时的 JNI 推送状态中恢复。
     */
    suspend fun refreshConnectionSnapshot() {
        if (!router.running) return
        try {
            val queryStartedAtMs = SystemClock.elapsedRealtime()
            val snapshot = queryConnections()
            // B-43: merge instead of blindly replacing. Joins that arrived
            // while the query was in flight are kept, closes in that window
            // (tombstones) are not resurrected from the query result, and
            // totals never roll back below a fresher push value. Snapshot
            // assignment is CAS so it cannot clobber a concurrent emit.
            val mergedConnections = synchronized(liveConnectionsLock) {
                val recentJoins = liveConnections.filter { (id, _) ->
                    (liveConnectionSeenAtMs[id] ?: 0L) >= queryStartedAtMs &&
                        !recentlyClosedIds.containsKey(id)
                }
                liveConnections.clear()
                liveConnectionSeenAtMs.clear()
                val nowMs = SystemClock.elapsedRealtime()
                snapshot.connections.forEach { connection ->
                    val closedAt = recentlyClosedIds[connection.id]
                    if (closedAt == null || closedAt < queryStartedAtMs) {
                        liveConnections[connection.id] = connection
                        liveConnectionSeenAtMs[connection.id] = nowMs
                    }
                }
                recentJoins.forEach { (id, connection) ->
                    liveConnections[id] = connection
                    liveConnectionSeenAtMs[id] = nowMs
                }
                pruneLiveConnectionsLocked(force = true)
                liveConnections.values.toList()
            }
            _connectionSnapshot.update { current ->
                snapshot.copy(
                    connections = mergedConnections,
                    uploadTotal = maxOf(snapshot.uploadTotal, current.uploadTotal),
                    downloadTotal = maxOf(snapshot.downloadTotal, current.downloadTotal),
                )
            }
            lastSnapshotEmitMs = SystemClock.elapsedRealtime()
            connectionsDirty.set(false)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "refreshConnectionSnapshot skipped")
        }
    }

    /**
     * B-43: throttled snapshot emit with a trailing flush. Events inside
     * the throttle window set the dirty flag AND schedule a one-shot
     * trailing emit for when the window expires, so a burst that then goes
     * quiet no longer leaves the connection list stale indefinitely.
     * Snapshot writes are CAS updates preserving totals/memory.
     */
    private fun emitConnectionSnapshotFromLive(force: Boolean = false) {
        connectionsDirty.set(true)
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastSnapshotEmitMs
        if (force || elapsed >= SNAPSHOT_EMIT_MIN_INTERVAL_MS) {
            lastSnapshotEmitMs = now
            connectionsDirty.set(false)
            val connections = synchronized(liveConnectionsLock) {
                liveConnections.values.toList()
            }
            _connectionSnapshot.update { current ->
                ConnectionSnapshot(
                    downloadTotal = current.downloadTotal,
                    uploadTotal = current.uploadTotal,
                    connections = connections,
                    memory = current.memory,
                )
            }
            return
        }
        scheduleTrailingSnapshotEmit(SNAPSHOT_EMIT_MIN_INTERVAL_MS - elapsed)
    }

    private fun scheduleTrailingSnapshotEmit(delayMs: Long) {
        synchronized(stateLock) {
            if (trailingSnapshotJob?.isActive == true) return
            val scope = pollingScope ?: return
            val generation = startGeneration
            trailingSnapshotJob = scope.launch {
                delay(delayMs.coerceAtLeast(1L))
                synchronized(stateLock) {
                    if (trailingSnapshotJob === coroutineContext[Job]) {
                        trailingSnapshotJob = null
                    }
                }
                if (generation == startGeneration && connectionsDirty.get()) {
                    emitConnectionSnapshotFromLive(force = true)
                }
            }
        }
    }

    /**
     * B-44: bound liveConnections. Evicts entries not seen within
     * [LIVE_CONNECTION_TTL_MS] and, beyond [MAX_LIVE_CONNECTIONS], the
     * oldest-seen entries. Also prunes close tombstones. Caller must hold
     * [liveConnectionsLock]. Returns how many live entries were evicted.
     * Non-forced calls are throttled to once per [LIVE_PRUNE_INTERVAL_MS]
     * unless the capacity bound is exceeded.
     */
    private fun pruneLiveConnectionsLocked(force: Boolean = false): Int {
        val nowMs = SystemClock.elapsedRealtime()
        val overCapacity = liveConnections.size > MAX_LIVE_CONNECTIONS
        if (!force && !overCapacity && nowMs - lastLivePruneMs < LIVE_PRUNE_INTERVAL_MS) {
            return 0
        }
        lastLivePruneMs = nowMs
        var evicted = 0
        val iterator = liveConnections.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val seenAt = liveConnectionSeenAtMs[entry.key] ?: 0L
            if (nowMs - seenAt > LIVE_CONNECTION_TTL_MS) {
                iterator.remove()
                liveConnectionSeenAtMs.remove(entry.key)
                evicted++
            }
        }
        if (liveConnections.size > MAX_LIVE_CONNECTIONS) {
            val oldestFirst = liveConnections.keys.sortedBy {
                liveConnectionSeenAtMs[it] ?: 0L
            }
            val excess = liveConnections.size - MAX_LIVE_CONNECTIONS
            oldestFirst.take(excess).forEach { id ->
                liveConnections.remove(id)
                liveConnectionSeenAtMs.remove(id)
                evicted++
            }
        }
        recentlyClosedIds.entries.removeIf { nowMs - it.value > LIVE_CONNECTION_TTL_MS }
        if (evicted > 0) {
            Timber.tag(TAG).d(
                "Pruned %d stale live connections (remaining=%d)",
                evicted,
                liveConnections.size,
            )
        }
        return evicted
    }
    /** Close 瘦身份 → 归因 metadata（缓存未命中时用）。 */
    private fun slimIdentityMetadata(event: ConnectionClosePayload): JsonObject {
        val map = mutableMapOf<String, JsonElement>()
        if (event.packageName.isNotBlank()) map["packageName"] = JsonPrimitive(event.packageName)
        if (event.process.isNotBlank()) map["process"] = JsonPrimitive(event.process)
        if (event.uid != null) map["uid"] = JsonPrimitive(event.uid)
        return JsonObject(map)
    }

    /** 将 close 瘦身份合并进 join 元数据：close 侧有的键覆盖 join 侧，避免缓存命中关闭丢失归因身份。 */
    private fun mergeIdentity(metadata: JsonObject, event: ConnectionClosePayload): JsonObject {
        if (event.packageName.isBlank() && event.process.isBlank() && event.uid == null) return metadata
        val map = metadata.toMutableMap()
        if (event.packageName.isNotBlank()) map["packageName"] = JsonPrimitive(event.packageName)
        if (event.process.isNotBlank()) map["process"] = JsonPrimitive(event.process)
        if (event.uid != null) map["uid"] = JsonPrimitive(event.uid)
        return JsonObject(map)
    }

    private fun logReliableQueueRejected(eventType: String, id: String) {
        // B-43: every drop is counted; the log line carries the cumulative
        // total so silent loss is impossible to miss in diagnostics.
        val droppedTotal = droppedReliableEventCount.incrementAndGet()
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(reliableQueueWarnLock) {
            if (nowMs - lastReliableQueueWarnTimestampMs >= RELIABLE_QUEUE_WARN_INTERVAL_MS) {
                val suppressed = suppressedReliableQueueWarnCount
                suppressedReliableQueueWarnCount = 0
                lastReliableQueueWarnTimestampMs = nowMs
                Timber.tag(TAG).w(
                    "Reliable connection %s queue full; dropped event id=%s " +
                        "(droppedTotal=%d, suppressed %d similar warnings)",
                    eventType,
                    id,
                    droppedTotal,
                    suppressed,
                )
                return
            }
            suppressedReliableQueueWarnCount++
        }
    }
    private fun drainReliableConnectionEvents() {
        while (_reliableConnectionCloseEvents.tryReceive().isSuccess) {
            // drain stale reliable events when runtime state is reset
        }
        while (_reliableConnectionJoinEvents.tryReceive().isSuccess) {
            // drain stale reliable events when runtime state is reset
        }
    }
    private fun subscribeConnectionClose() {
        Bridge.requireReady().nativeSubscribeConnectionClose(connectionCloseCallback)
    }
    private fun subscribeConnectionJoin() {
        Bridge.requireReady().nativeSubscribeConnectionJoin(connectionJoinCallback)
    }
    private fun subscribeTrafficUpdate() {
        Bridge.requireReady().nativeSubscribeTrafficUpdatePacked(trafficUpdatePackedCallback)
    }

    @Serializable
    private data class ConnectionJoinPayload(
        val id: String = "",
        val start: String = "",
        val metadata: JsonObject = JsonObject(emptyMap()),
        val chains: List<String> = emptyList(),
        val providerChains: List<String> = emptyList(),
        val rule: String = "",
        val rulePayload: String = "",
    )

    @Serializable
    private data class ConnectionClosePayload(
        val id: String = "",
        val upload: Long = 0L,
        val download: Long = 0L,
        val uploadDelta: Long = 0L,
        val downloadDelta: Long = 0L,
        val rule: String = "",
        val rulePayload: String = "",
        val chains: List<String> = emptyList(),
        val providerChains: List<String> = emptyList(),
        val packageName: String = "",
        val process: String = "",
        val uid: Int? = null,
    )

    private companion object {
        private const val TAG = "TrafficStatsPoller"
        private val eventJson = Json { ignoreUnknownKeys = true }
        private const val RELIABLE_EVENT_BUFFER_CAPACITY = 4_096
        private const val RELIABLE_QUEUE_WARN_INTERVAL_MS = 15_000L
        private const val SNAPSHOT_EMIT_MIN_INTERVAL_MS = 500L
        // B-44: live-connection bounds. TTL is generous so genuinely
        // long-lived connections (SSH, tunnels) survive; capacity eviction
        // only triggers under extreme churn / lost close events.
        private const val MAX_LIVE_CONNECTIONS = 8_192
        private const val LIVE_CONNECTION_TTL_MS = 6L * 60L * 60L * 1000L
        private const val LIVE_PRUNE_INTERVAL_MS = 60_000L
        /** If a push event was received within this window, skip redundant polling (LOCAL_TUN mode). */
        private const val PUSH_ACTIVE_THRESHOLD_MS = 6_000L
        private const val PUSH_ACTIVE_BACKOFF_THRESHOLD = 3
        private const val PUSH_ACTIVE_BACKOFF_MS = 10_000L
    }
}
