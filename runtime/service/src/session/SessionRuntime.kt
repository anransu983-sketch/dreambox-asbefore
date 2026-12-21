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

package com.suanran.dreambox.runtime.service.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.AppBinding
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.core.util.EnvironmentProbe
import com.suanran.dreambox.core.util.TempRuleStore
import com.suanran.dreambox.core.util.TrafficPushHub
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.core.util.CloudNotifyStore
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.ServiceNetworkObserver
import com.suanran.dreambox.runtime.service.ServicePowerController
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.records.SelectionDao
import com.suanran.dreambox.runtime.service.records.SelectionRestoreExecutor
import com.suanran.dreambox.runtime.service.session.spec.CompiledConfigPipeline
import com.suanran.dreambox.runtime.service.session.spec.OverrideFileLock
import com.suanran.dreambox.runtime.service.session.spec.CompiledTunPackages
import com.suanran.dreambox.runtime.service.session.spec.RuntimeLogChunk
import com.suanran.dreambox.runtime.service.session.spec.RuntimeOperationResult
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeQueryCache
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeQuerySnapshot
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeTelemetry
import com.suanran.dreambox.runtime.service.session.transport.RuntimeTransport
import java.util.Collections
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

// Established runtime session seam (owner-token lifecycle + snapshot + core control); splitting
// is tracked separately.
@Suppress("LargeClass")
class SessionRuntime(
    private val host: RuntimeHost,
    private val transport: RuntimeTransport,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val screenOn: StateFlow<Boolean> = MutableStateFlow(true),
    private val powerController: ServicePowerController? = null,
) {
    private val compiledConfigPipeline = CompiledConfigPipeline(host.context.appContextOrSelf)
    private val proxyGroupResolver = RuntimeProxyGroupResolver(compiledConfigPipeline)
    private val lock = Mutex()
    private val snapshotLock = Any()

    @Volatile private var interruptReason: String? = null

    /**
     * A-19 生命周期请求序号：start/reload/restart/stop/destroy 在排队等锁之前先登记
     * 序号，顺序以登记为准而不是以拿到锁的调度顺序为准。interrupt 只打断序号比它
     * 小的在途操作；序号更新的 start 不被更早的 stop 意图误杀，更早排队的 stop
     * 也不再杀掉后来登记的 start（见 stop() 的过期检查）。
     */
    private val lifecycleGate = Any()
    private var lifecycleSeqCounter = 0L
    private var lifecycleTokenCounter = 0L
    private var latestUserLifecycleSeq = 0L
    private var latestStartSeq = 0L
    private var latestStopSeq = 0L
    private var interruptSeq = 0L
    private val pendingLifecycleTokens = mutableSetOf<Long>()

    /** A-20：destroy 后拒绝一切新的 start/reload/restart，不再静默半残运行。 */
    @Volatile private var destroyed = false

    /** A-21：本实例是否已 claim 进程级内核（claim 前不因他人 owner 误判被取代）。 */
    @Volatile private var claimedCore = false

    @Volatile private var currentSpec: RuntimeSpec? = null

    /** A-16：transport 实际启动时所用的参数指纹，reload 时比对决定是否必须重启 transport。 */
    @Volatile private var lastTransportFingerprint: String? = null

    @Volatile private var currentSnapshot: RuntimeSnapshot = RuntimeSnapshot(targetMode = host.mode.toRuntimeTargetMode())
    private var networkObserver: ServiceNetworkObserver? = null
    private var timeZoneReceiver: BroadcastReceiver? = null
    @Volatile private var environmentGuardJob: Job? = null
    @Volatile private var modeGuardJob: Job? = null

    /**
     * A-13 临时规则到期调度：单 job + 代际，start/reload 成功后按最近到期
     * 时刻重排（规则增删经 UI 重载后自然重排），stop/rollback 时取消。
     * [lastTempRuleExpiryReloadAtMs] 给「已过期但 reload 失败」留退避，
     * 避免失败恢复路径立刻重排成立即重试的热循环。
     */
    @Volatile private var tempRuleExpiryJob: Job? = null
    @Volatile private var tempRuleExpiryGeneration = 0L
    @Volatile private var lastTempRuleExpiryReloadAtMs = 0L

    /** 正在执行到期 reload 的 job：重排/取消不得取消它自身（见 schedule 注释）。 */
    @Volatile private var tempRuleExpiryExecutingJob: Job? = null

    /**
     * A-09 守护代际：stopObservers 只 cancel 不 join（在 lock 内 join 会与正等 lock
     * 的守护 reload 死锁），改用代际令牌——旧守护在每个副作用检查点核对代际，
     * 代际已失效就立即退出，绝不对新会话关连接/写绑定/同步防火墙。
     */
    @Volatile private var observerGeneration = 0L

    /** A-08 内核存活心跳连续失败计数（mode guard 协程单线程读写）。 */
    private var coreHeartbeatFailures = 0

    /** Last ASN seen per resolved IP, so the guard only hits the ASN lookup when an IP changes. */
    private val environmentAsnCache = ConcurrentHashMap<String, String>()
    /** 本轮触发已强停过的包名，避免每轮监视重复强停。 */
    private val isolationForceStopped: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())
    /** 已冻结/压待机的包名，恢复时解冻。 */
    private val isolationFrozen: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())
    /** A-40 出口基线待采纳样本：同一出口连续两轮一致才固化为基线。 */
    private val pendingExitBaselines = ConcurrentHashMap<String, String>()
    /** A-40 探针连续失败轮数（出口+端点双失败才计），达阈值 fail-closed 熔断。 */
    private val probeFailureRounds = ConcurrentHashMap<String, Int>()
    /** A-41 熔断 reload 失败待重试的包名，下一轮守护重试 materialize+reload。 */
    private val pendingTripReloadPackages: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val queryCache = SessionRuntimeQueryCache()
    private val telemetry =
        SessionRuntimeTelemetry(host = host, scope = scope) { ready ->
            // A-07：锁内基于最新快照变换，迟到回调不得复活旧 phase；
            // 已停止时迟到的 ready=true 也不得把 logReady 打回真。
            updateSnapshot { snapshot ->
                val nextReady =
                    ready &&
                        (snapshot.phase == RuntimePhase.Running ||
                            snapshot.phase == RuntimePhase.Starting)
                if (snapshot.logReady == nextReady) snapshot else snapshot.copy(logReady = nextReady)
            }
        }
    val telemetryTrafficNow: StateFlow<Long> = telemetry.trafficNow
    val telemetryTrafficTotal: StateFlow<Long> = telemetry.trafficTotal

    private enum class LifecycleKind { Start, Reload, Stop, Destroy, GuardReload }

    /**
     * 登记一次生命周期请求，返回 (token, seq)。GuardReload 不是用户意图：
     * 不推进用户序号、不得顶掉用户后发的 stop（A-19），但仍算 pending 后继（A-02）。
     * 只有 Start 能让更早排队的 stop 过期；系统广播触发的 Reload 不能。
     */
    private fun registerLifecycle(kind: LifecycleKind): Pair<Long, Long> =
        synchronized(lifecycleGate) {
            val token = ++lifecycleTokenCounter
            val seq =
                if (kind == LifecycleKind.GuardReload) {
                    latestUserLifecycleSeq
                } else {
                    (++lifecycleSeqCounter).also { latestUserLifecycleSeq = it }
                }
            when (kind) {
                LifecycleKind.Start -> latestStartSeq = seq
                LifecycleKind.Stop, LifecycleKind.Destroy -> latestStopSeq = seq
                LifecycleKind.Reload, LifecycleKind.GuardReload -> Unit
            }
            pendingLifecycleTokens += token
            token to seq
        }

    private fun unregisterLifecycle(token: Long) {
        synchronized(lifecycleGate) { pendingLifecycleTokens -= token }
    }

    /** 是否有登记在 [token] 之后、仍在排队/执行的生命周期请求可接管最终状态。 */
    private fun hasNewerPendingLifecycle(token: Long): Boolean =
        synchronized(lifecycleGate) { pendingLifecycleTokens.any { it > token } }

    suspend fun start(spec: RuntimeSpec): RuntimeOperationResult {
        if (destroyed) return RuntimeOperationResult(success = false, error = "runtime destroyed")
        val (token, seq) = registerLifecycle(LifecycleKind.Start)
        try {
            return lock.withLock {
                if (destroyed) {
                    return@withLock RuntimeOperationResult(
                        success = false,
                        error = "runtime destroyed",
                    )
                }
                clearInterruptRequestIfStale(seq)
                try {
                    stopInternal(reason = null, notifyHost = false, opSeq = seq)
                    startupLog(spec, "session: start begin")
                    startInternal(spec, seq)
                    ToolboxEvents.record(host.context, "start_stop", "启动代理", spec.profileName)
                    RuntimeOperationResult(success = true)
                } catch (error: RuntimeInterruptedException) {
                    startupLog(spec, "session: start interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "start interrupted")
                    // A-18：已回滚到 Failed，不得再报 success=true 误导调用方。
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "start interrupted",
                    )
                } catch (e: CancellationException) {
                    startupLog(spec, "session: start cancelled")
                    withContext(NonCancellable) {
                        rollback(spec, e.message ?: "start cancelled")
                    }
                    throw e
                } catch (error: Exception) {
                    rollback(spec, error.message ?: "start runtime failed")
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "start runtime failed",
                    )
                }
            }
        } finally {
            unregisterLifecycle(token)
        }
    }

    suspend fun reload(spec: RuntimeSpec): RuntimeOperationResult =
        reloadEntry(spec, LifecycleKind.Reload)

    /** 守护熔断专用 reload：不冒充用户意图顶掉 stop，但失败/取消语义与公开 reload 一致。 */
    private suspend fun reloadFromGuard(spec: RuntimeSpec): RuntimeOperationResult =
        reloadEntry(spec, LifecycleKind.GuardReload)

    private suspend fun reloadEntry(
        spec: RuntimeSpec,
        kind: LifecycleKind,
    ): RuntimeOperationResult {
        if (destroyed) return RuntimeOperationResult(success = false, error = "runtime destroyed")
        val (token, seq) = registerLifecycle(kind)
        var enteredLock = false
        try {
            return lock.withLock {
                enteredLock = true
                if (destroyed) {
                    return@withLock RuntimeOperationResult(
                        success = false,
                        error = "runtime destroyed",
                    )
                }
                // 用户已 stop 且其后没有 start 时，迟到的 reload（系统广播/守护）
                // 不得把已停会话复活；rollback 后 Failed 的 reload 恢复不受影响。
                val stoppedByUser =
                    synchronized(lifecycleGate) { latestStopSeq > latestStartSeq }
                if (
                    currentSpec == null &&
                        currentSnapshot.phase == RuntimePhase.Idle &&
                        stoppedByUser
                ) {
                    return@withLock RuntimeOperationResult(
                        success = false,
                        error = "runtime stopped",
                    )
                }
                clearInterruptRequestIfStale(seq)
                val previousSpec = currentSpec
                try {
                    startupLog(spec, "session: reload begin")
                    reloadInternal(spec, seq)
                    RuntimeOperationResult(success = true)
                } catch (error: RuntimeInterruptedException) {
                    // interrupt 即用户要停：整会话回滚拆线，但结果如实报失败（A-18）。
                    startupLog(spec, "session: reload interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "reload interrupted")
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "reload interrupted",
                    )
                } catch (e: CancellationException) {
                    // A-02：取消不等于必有新 reload 接管（服务销毁/VPN 回收/binder
                    // 超时都会无接管取消）。有后继 pending 请求才交棒；否则在
                    // NonCancellable 里恢复旧会话或回滚，phase 不得悬空 Starting。
                    if (hasNewerPendingLifecycle(token)) {
                        startupLog(spec, "session: reload cancelled (superseded)")
                    } else {
                        startupLog(spec, "session: reload cancelled (no successor, restoring)")
                        withContext(NonCancellable) {
                            restorePreviousOrRollback(
                                previousSpec,
                                spec,
                                e.message ?: "reload cancelled",
                                seq,
                            )
                        }
                    }
                    throw e
                } catch (error: Exception) {
                    // A-01：普通失败恢复旧 spec（内核可能已加载新配置，必须重编旧
                    // 配置对齐），恢复也失败才回滚到 Failed；phase 不再卡 Starting。
                    startupLog(spec, "failed=${error.message ?: "reload runtime failed"}")
                    val restored =
                        restorePreviousOrRollback(
                            previousSpec,
                            spec,
                            error.message ?: "reload runtime failed",
                            seq,
                        )
                    RuntimeOperationResult(
                        success = false,
                        error =
                            (error.message ?: "reload runtime failed") +
                                if (restored) " (previous session restored)" else "",
                    )
                }
            }
        } catch (e: CancellationException) {
            // 排队等锁期间被取消：本请求没跑，但前一个 reload 可能正指望它接管
            // 而把 phase 留在 Starting。无更新后继时主动恢复，避免悬空（A-02）。
            if (
                !enteredLock &&
                    currentSnapshot.phase == RuntimePhase.Starting &&
                    !hasNewerPendingLifecycle(token) &&
                    !destroyed
            ) {
                withContext(NonCancellable) {
                    runCatching {
                        lock.withLock {
                            if (currentSnapshot.phase == RuntimePhase.Starting) {
                                val stuckSpec = currentSpec
                                if (stuckSpec != null) {
                                    restorePreviousOrRollback(
                                        stuckSpec,
                                        stuckSpec,
                                        "reload cancelled while queued",
                                        seq,
                                    )
                                }
                            }
                        }
                    }.onFailure { error ->
                        Timber.w(error, "reload queued-cancel recovery failed")
                    }
                }
            }
            throw e
        } finally {
            unregisterLifecycle(token)
        }
    }

    /**
     * reload 失败/无接管取消后的收尾：优先把旧 spec 重新编译加载回 Running
     * （状态机与内核重新一致），旧 spec 不存在或恢复失败则整会话回滚 Failed。
     * 调用方必须已持有 [lock]；本函数不重复取锁。
     */
    private suspend fun restorePreviousOrRollback(
        previousSpec: RuntimeSpec?,
        attemptedSpec: RuntimeSpec,
        reason: String,
        opSeq: Long,
    ): Boolean {
        if (previousSpec != null && !destroyed) {
            try {
                startupLog(attemptedSpec, "session: restoring previous session after: $reason")
                reloadInternal(previousSpec, opSeq)
                startupLog(attemptedSpec, "session: previous session restored")
                return true
            } catch (restoreError: Exception) {
                startupLog(
                    attemptedSpec,
                    "session: restore previous failed=${restoreError.message}",
                )
            }
        }
        rollback(attemptedSpec, reason)
        return false
    }

    suspend fun restart(spec: RuntimeSpec): RuntimeOperationResult {
        if (destroyed) return RuntimeOperationResult(success = false, error = "runtime destroyed")
        val (token, seq) = registerLifecycle(LifecycleKind.Start)
        try {
            return lock.withLock {
                if (destroyed) {
                    return@withLock RuntimeOperationResult(
                        success = false,
                        error = "runtime destroyed",
                    )
                }
                clearInterruptRequestIfStale(seq)
                try {
                    stopInternal(reason = null, notifyHost = false, opSeq = seq)
                    startupLog(spec, "session: restart begin")
                    startInternal(spec, seq)
                    RuntimeOperationResult(success = true)
                } catch (error: RuntimeInterruptedException) {
                    startupLog(spec, "session: restart interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "restart interrupted")
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "restart interrupted",
                    )
                } catch (e: CancellationException) {
                    // A-02：restart 已拆旧会话、可能已起一半 transport，取消必须
                    // teardown 到确定状态；后继 reload 见 currentSpec=null 会走
                    // startInternal，后继 start/stop 同样能接管。
                    startupLog(spec, "session: restart cancelled (rolling back)")
                    withContext(NonCancellable) {
                        rollback(spec, e.message ?: "restart cancelled")
                    }
                    throw e
                } catch (error: Exception) {
                    rollback(spec, error.message ?: "restart runtime failed")
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "restart runtime failed",
                    )
                }
            }
        } finally {
            unregisterLifecycle(token)
        }
    }

    suspend fun stop(reason: String? = null): RuntimeOperationResult {
        val (token, seq) = registerLifecycle(LifecycleKind.Stop)
        try {
            requestStop(reason, seq)
            return lock.withLock {
                // A-19：排队期间用户又登记了更新的 start/restart，本 stop 已
                // 过期，不得再把新会话停掉。系统 reload 不使 stop 过期。
                if (synchronized(lifecycleGate) { latestStartSeq } > seq) {
                    Timber.i("SessionRuntime: stale stop superseded by newer lifecycle request")
                    return@withLock RuntimeOperationResult(success = true)
                }
                try {
                    stopInternal(reason = reason, notifyHost = true, opSeq = seq)
                    ToolboxEvents.record(host.context, "start_stop", "停止代理", reason ?: "")
                    RuntimeOperationResult(success = true)
                } catch (e: CancellationException) {
                    // A-22：取消语义不得被吞成 success=false。
                    throw e
                } catch (error: Exception) {
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "stop runtime failed",
                    )
                }
            }
        } finally {
            unregisterLifecycle(token)
        }
    }

    fun requestStop(reason: String? = null) {
        val seq =
            synchronized(lifecycleGate) {
                (++lifecycleSeqCounter).also {
                    latestUserLifecycleSeq = it
                    latestStopSeq = it
                }
            }
        requestStop(reason, seq)
    }

    private fun requestStop(reason: String?, seq: Long) {
        synchronized(lifecycleGate) {
            interruptReason = reason ?: "runtime stop requested"
            interruptSeq = seq
        }
    }

    suspend fun destroy() {
        // A-20：先置 destroyed，排在 destroy 之后/之前的 start 拿到锁时都会被拒；
        // scope.cancel 放 finally，等锁被外层超时取消时守护协程也不会泄漏。
        destroyed = true
        val (token, seq) = registerLifecycle(LifecycleKind.Destroy)
        try {
            requestStop("runtime destroyed", seq)
            lock.withLock {
                runCatching { stopInternal(reason = "runtime destroyed", notifyHost = false, opSeq = seq) }
            }
        } finally {
            unregisterLifecycle(token)
            scope.cancel()
        }
    }

    fun snapshot(): RuntimeSnapshot = currentSnapshot

    fun queryTunnelState(): TunnelState =
        if (currentSnapshot.phase == RuntimePhase.Running) {
            Clash.queryTunnelState()
        } else {
            TunnelState(TunnelState.Mode.Rule)
        }

    fun queryTrafficNow(): Long =
        if (currentSnapshot.phase == RuntimePhase.Running) {
            Clash.queryTrafficNow().also {
                queryCache.updateTrafficNow(it)
                markTrafficReadyIfRunning()
            }
        } else {
            0L
        }

    fun queryTrafficTotal(): Long =
        if (currentSnapshot.phase == RuntimePhase.Running) {
            Clash.queryTrafficTotal().also {
                queryCache.updateTrafficTotal(it)
                markTrafficReadyIfRunning()
            }
        } else {
            0L
        }

    fun queryConnections(): ConnectionSnapshot {
        if (currentSnapshot.phase != RuntimePhase.Running) return ConnectionSnapshot()
        return Clash.queryConnections()
    }

    fun queryConnectionsOverview(): ConnectionOverviewSnapshot {
        if (currentSnapshot.phase != RuntimePhase.Running) return ConnectionOverviewSnapshot()
        return Clash.queryConnectionsOverview()
    }

    suspend fun queryAllProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> {
        if (currentSnapshot.phase != RuntimePhase.Running) return emptyList()
        val groups =
            runCatching { resolveRuntimeProxyGroups(excludeNotSelectable) }
                .getOrElse {
                    if (excludeNotSelectable) {
                        val selectable = Clash.queryGroupNames(true).toSet()
                        ensureRuntimeSnapshot().proxyGroups.filter { selectable.contains(it.name) }
                    } else {
                        ensureRuntimeSnapshot().proxyGroups
                    }
                }
        queryCache.replaceProxyGroups(groups)
        // A-07：锁内变换最新快照，查询期间已停止则不得复活 Running 旧 copy。
        updateSnapshot { snapshot ->
            if (snapshot.phase == RuntimePhase.Running) {
                snapshot.copy(groupsReady = groups.isNotEmpty())
            } else {
                snapshot
            }
        }
        return groups
    }

    suspend fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        if (currentSnapshot.phase != RuntimePhase.Running) return emptyList()
        return runCatching { resolveRuntimeProxyGroupNames(excludeNotSelectable) }
            .getOrElse { queryAllProxyGroups(excludeNotSelectable).map { it.name } }
    }

    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        if (currentSnapshot.phase != RuntimePhase.Running) {
            error("runtime not running")
        }
        val group = Clash.queryGroup(name, proxySort)
        if (proxySort == ProxySort.Default && group.name.isNotBlank()) {
            queryCache.upsertProxyGroup(name, group)
        }
        return group
    }

    fun queryProviders(): List<Provider> {
        if (currentSnapshot.phase != RuntimePhase.Running) return emptyList()
        return runCatching { Clash.queryProviders() }.getOrDefault(emptyList())
    }

    fun patchSelector(group: String, name: String): Boolean {
        // A-23：phase 门控 + UUID 安全解析，损坏 profileUuid 不得抛给调用方。
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            return false
        }
        val profileUuid =
            currentSnapshot.profileUuid?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return Clash.patchSelector(group, name).also { patched ->
            // 1.206：点选成功就是用户的选择，直接记下来；点选没点上也不删记忆——
            // 失败不等于用户改主意了。刷新查不到组同样不删。记忆只由用户下一次点选覆盖。
            if (!patched) {
                return@also
            }

            if (
                currentSnapshot.phase == RuntimePhase.Running ||
                    currentSnapshot.phase == RuntimePhase.Starting
            ) {
                profileUuid?.let { SelectionDao.upsertManualSelection(it, group, name) }
            }
        }
    }

    fun patchForceSelector(group: String, name: String): Boolean {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            return false
        }
        val profileUuid =
            currentSnapshot.profileUuid?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return Clash.patchForceSelector(group, name).also { patched ->
            var supportsPinnedSelection = false
            if (currentSnapshot.phase == RuntimePhase.Running || currentSnapshot.phase == RuntimePhase.Starting) {
                val refreshedGroup = refreshRuntimeProxyGroup(group)
                supportsPinnedSelection = refreshedGroup?.let {
                    Proxy.Type.canonicalGroupType(it.type) in
                        setOf(Proxy.Type.URLTest, Proxy.Type.Fallback)
                } == true
            }
            SelectionDao.persistForcePinnedSelection(
                profileUUID = profileUuid,
                proxyGroup = group,
                requestedNode = name,
                patched = patched,
                supportsPinnedSelection = supportsPinnedSelection,
            )
        }
    }

    fun closeConnection(id: String): Boolean {
        if (currentSnapshot.phase != RuntimePhase.Running) return false
        return Clash.closeConnection(id)
    }

    fun closeAllConnections() {
        if (currentSnapshot.phase != RuntimePhase.Running) return
        Clash.closeAllConnections()
    }

    suspend fun healthCheck(group: String): String? {
        // A-23：phase 门控 + 超时，内核挂死时协程不得永久挂起；取消如实上抛。
        if (currentSnapshot.phase != RuntimePhase.Running) return "runtime not running"
        Timber.d(
            "SessionRuntime healthCheck: group=%s phase=%s owner=%s",
            group,
            currentSnapshot.phase,
            currentSnapshot.owner,
        )
        return try {
            withTimeout(HEALTH_CHECK_TIMEOUT_MS) { Clash.healthCheck(group).await() }
            refreshRuntimeProxyGroup(group)
            null
        } catch (e: TimeoutCancellationException) {
            "health check timed out"
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            error.message ?: "health check failed"
        }
    }

    suspend fun healthCheckProxy(group: String, proxyName: String): String {
        if (currentSnapshot.phase != RuntimePhase.Running) {
            return """{"delay":-1,"error":${rootTunEncode("runtime not running")}}"""
        }
        Timber.d(
            "SessionRuntime healthCheckProxy: group=%s proxy=%s phase=%s owner=%s",
            group,
            proxyName,
            currentSnapshot.phase,
            currentSnapshot.owner,
        )
        return try {
            withTimeout(HEALTH_CHECK_PROXY_TIMEOUT_MS) {
                Clash.healthCheckProxy(proxyName).await()
            }.also { refreshRuntimeProxyGroup(group) }
        } catch (e: TimeoutCancellationException) {
            """{"delay":-1,"error":${rootTunEncode("health check proxy timed out")}}"""
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            """{"delay":-1,"error":${rootTunEncode(error.message ?: "health check proxy failed")}}"""
        }
    }

    suspend fun updateProvider(type: String, name: String): String? {
        if (currentSnapshot.phase != RuntimePhase.Running) return "runtime not running"
        val providerType =
            runCatching { Provider.Type.valueOf(type) }
                .getOrElse {
                    return "invalid provider type: $type"
                }
        return try {
            withTimeout(UPDATE_PROVIDER_TIMEOUT_MS) {
                Clash.updateProvider(providerType, name).await()
            }
            refreshRuntimeSnapshot()
            null
        } catch (e: TimeoutCancellationException) {
            "update provider timed out"
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            error.message ?: "update provider failed"
        }
    }

    fun setLogObserver(observer: ((LogMessage) -> Unit)?) {
        telemetry.setLogObserver(observer)
    }

    fun queryRecentLogsJson(sinceSeq: Long): RuntimeLogChunk =
        telemetry.queryRecentLogsJson(sinceSeq)

    private suspend fun startInternal(spec: RuntimeSpec, opSeq: Long) {
        val startedAt = System.currentTimeMillis()
        currentSpec = spec
        publishSnapshot(
            RuntimeSnapshot(
                owner = spec.owner,
                phase = RuntimePhase.Starting,
                targetMode = host.mode.toRuntimeTargetMode(),
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                profileReady = true,
                startedAt = startedAt,
                effectiveFingerprint = spec.effectiveFingerprint,
            )
        )
        host.onStarting(spec)
        ensureNotInterrupted(spec, opSeq)

        claimCoreAndTeardownPrevious()
        compileAndLoad(spec, opSeq)
        ensureNotInterrupted(spec, opSeq)
        startObservers()
        notifyCurrentTimeZone()
        ensureNotInterrupted(spec, opSeq)

        transport.prepare(spec)
        transport.start(spec)
        lastTransportFingerprint = transportParamsFingerprint(spec)
        awaitProxyGroupsReady(spec, opSeq)
        ensureNotInterrupted(spec, opSeq)
        restoreSelections(spec, opSeq)
        startLogStream()
        startupLog(spec, "snapshot refresh: begin")
        val coreQueryable = refreshRuntimeSnapshot()
        startupLog(spec, "snapshot refresh: done coreQueryable=$coreQueryable")

        updateSnapshot { snapshot ->
            snapshot.copy(
                phase = RuntimePhase.Running,
                profileReady = true,
                groupsReady = queryCache.snapshot().proxyGroups.isNotEmpty(),
                // A-08：ready 标志以实际查询结果为准，不再硬编码 true。
                trafficReady = coreQueryable,
                configReady = coreQueryable,
                transportReady = true,
                logReady = telemetry.isLogStreaming(),
                startedAt = startedAt,
                effectiveFingerprint = spec.effectiveFingerprint,
                lastError = null,
            )
        }
        coreHeartbeatFailures = 0
        host.onProfileLoaded(spec.profileUuid)
        host.onStarted(spec)
        startupLog(spec, "started")
        // A-13：临时规则到期自动撤规则的调度随每次成功 start/reload 重排。
        scheduleTempRuleExpiry()
        // A-11：Running 后再同步一轮强隔离，覆盖 Starting 期间绑定变化的窗口；
        // 代际令牌保证 stop 后这轮同步不会对已停会话下发规则。
        val generation = observerGeneration
        scope.launch {
            runCatching {
                syncIsolationPrivileges(
                    AppBindingStore.load(host.context.appContextOrSelf.filesDir),
                    generation,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "isolation privilege sync after start failed")
            }
        }
    }

    private suspend fun reloadInternal(spec: RuntimeSpec, opSeq: Long) {
        val previousSpec = currentSpec
        if (previousSpec == null) {
            // 没有可重载的会话（例如取消/回滚后），直接当启动处理，
            // 不干抛 "runtime not started" 把连接卡死在未连接。
            startupLog(spec, "session: reload with no session, starting instead")
            startInternal(spec, opSeq)
            return
        }
        // A-16：TUN 层参数（IPv6 捕获/allowBypass/系统代理/per-app 路由/路由排除/
        // root TUN 配置等）只在 transport.start 时定型。指纹变化时 reload 无法
        // 生效，必须走 stop+start 重建 transport，而不是假装已应用新设置。
        val nextTransportFingerprint = transportParamsFingerprint(spec)
        if (
            lastTransportFingerprint != null &&
                nextTransportFingerprint != lastTransportFingerprint
        ) {
            startupLog(
                spec,
                "session: transport params changed, restarting transport instead of reload",
            )
            stopInternal(reason = null, notifyHost = false, opSeq = opSeq)
            startInternal(spec, opSeq)
            return
        }
        updateSnapshot { snapshot ->
            snapshot.copy(
                phase = RuntimePhase.Starting,
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                effectiveFingerprint = spec.effectiveFingerprint,
                groupsReady = false,
                trafficReady = false,
            )
        }

        compileAndLoad(spec, opSeq)
        awaitProxyGroupsReady(spec, opSeq)
        ensureNotInterrupted(spec, opSeq)
        restoreSelections(spec, opSeq)
        currentSpec = spec
        startupLog(spec, "snapshot refresh: begin")
        val coreQueryable = refreshRuntimeSnapshot()
        startupLog(spec, "snapshot refresh: done coreQueryable=$coreQueryable")
        updateSnapshot { snapshot ->
            snapshot.copy(
                phase = RuntimePhase.Running,
                profileReady = true,
                groupsReady = queryCache.snapshot().proxyGroups.isNotEmpty(),
                trafficReady = coreQueryable,
                configReady = coreQueryable,
                transportReady = true,
                logReady = telemetry.isLogStreaming(),
                effectiveFingerprint = spec.effectiveFingerprint,
                lastError = null,
            )
        }
        coreHeartbeatFailures = 0
        host.onProfileLoaded(spec.profileUuid)
        startupLog(spec, "reload done")
        // A-13：同 start——规则变更/删除经重载后在此按新到期表重排，
        // 到期 reload 本身也靠这里排下一条的到期时刻。
        scheduleTempRuleExpiry()
    }

    /**
     * A-16 transport 参数指纹：spec 自带指纹（root/eBPF）+ runMode + rootTunConfig，
     * 本地 VPN spec 无自带指纹时补读 ServiceStore 中 VpnTunTransport.start 实际
     * 消费的设置与当前启用绑定包集合。读设置失败时退化为 spec 字段，不阻断 reload。
     */
    private fun transportParamsFingerprint(spec: RuntimeSpec): String {
        val base =
            listOf(
                spec.transportFingerprint,
                spec.runMode.name,
                spec.rootTunConfig?.toString().orEmpty(),
            ).joinToString("|")
        if (spec.runMode != com.suanran.dreambox.core.model.tunnel.RunMode.VpnService) {
            return base
        }
        val local =
            runCatching {
                    val store = ServiceStore()
                    val boundPackages =
                        AppBindingStore.load(host.context.appContextOrSelf.filesDir)
                            .filter { it.enabled }
                            .map { it.packageName }
                            .sorted()
                    listOf(
                        store.allowIpv6.toString(),
                        store.allowBypass.toString(),
                        store.systemProxy.toString(),
                        store.dnsHijacking.toString(),
                        store.tunStackMode,
                        store.bypassPrivateNetwork.toString(),
                        store.tunRouteExcludeAddress.map { it.trim() }.sorted().joinToString(","),
                        store.accessControlMode.name,
                        store.accessControlPackages.sorted().joinToString(","),
                        boundPackages.joinToString(","),
                    ).joinToString("|")
                }
                .getOrElse { error ->
                    Timber.w(error, "transport fingerprint: service store read failed")
                    ""
                }
        return "$base|$local"
    }

    private fun stopInternal(reason: String?, notifyHost: Boolean, opSeq: Long) {
        if (currentSnapshot.phase == RuntimePhase.Idle && currentSpec == null) {
            cancelTempRuleExpiry()
            // A-22：Idle 早退也要清 lastError 并通知 host，避免状态不一致。
            updateSnapshot { snapshot ->
                if (snapshot.lastError == null) snapshot else snapshot.copy(lastError = null)
            }
            if (notifyHost) host.onStopped(reason)
            clearInterruptRequestIfStale(opSeq)
            return
        }

        updateSnapshot { snapshot ->
            snapshot.copy(
                phase =
                    if (snapshot.phase == RuntimePhase.Idle) {
                        RuntimePhase.Idle
                    } else {
                        RuntimePhase.Stopping
                    },
                transportReady = false,
                groupsReady = false,
                trafficReady = false,
                configReady = false,
                logReady = false,
                lastError = reason,
            )
        }
        stopLogStream()
        stopConnectionTracking()
        stopObservers()
        // A-11：停机时撤掉已解绑/停用绑定的常驻规则（仍启用绑定的常驻规则
        // 按设计保留 fail-closed）；停机期间的新解绑由 IsolationGuardService
        // 的常驻同步处理，SessionRuntime 停机后无代码运行。
        if (reason != null) scheduleStaleResidentCleanup()
        // A-22：transport.stop 只经 teardownTransportAndCore 调一次，不再双调。
        teardownTransportAndCore()
        currentSpec = null
        lastTransportFingerprint = null
        queryCache.clear()
        publishSnapshot(
            RuntimeSnapshot(
                owner = RuntimeOwner.None,
                // A-19：主动停止（含 VPN 回收/销毁）落 Idle，Failed 只留给 rollback。
                phase = RuntimePhase.Idle,
                targetMode = host.mode.toRuntimeTargetMode(),
                lastError = reason,
            )
        )
        if (notifyHost) {
            host.onStopped(reason)
        }
        clearInterruptRequestIfStale(opSeq)
    }

    private fun scheduleStaleResidentCleanup() {
        val generation = observerGeneration
        scope.launch {
            runCatching {
                val context = host.context.appContextOrSelf
                if (AppBindingStore.hasCorruptPayload(context.filesDir)) return@launch
                val bindings = AppBindingStore.load(context.filesDir)
                val enabled = bindings.filter { it.enabled }
                val desiredUids = mutableSetOf<Int>()
                for (binding in enabled) {
                    val uids = AppBindingUids.resolveUids(context, binding)
                    // A-52：解析不出 UID 时不撤任何规则，避免误判解绑。
                    if (uids.isEmpty()) return@launch
                    desiredUids += uids
                }
                val previous = AppBindingStore.loadResidentUids(context.filesDir)
                val retained = previous.toMutableSet()
                for (uid in previous) {
                    if (uid in desiredUids) continue
                    if (observerGeneration != generation) return@launch
                    val removed =
                        IsolationPrivilegedActions.setUidTunOnly(uid, enabled = false)
                    val cleared =
                        IsolationPrivilegedActions.clearUidNetworkingBlocks(context, uid)
                    if (removed && cleared) {
                        retained -= uid
                    } else {
                        Timber.w(
                            "stale resident cleanup failed uid=%d removed=%s cleared=%s",
                            uid,
                            removed,
                            cleared,
                        )
                    }
                }
                if (observerGeneration == generation) {
                    AppBindingStore.saveResidentUids(context.filesDir, retained.toList())
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "stale resident cleanup failed")
            }
        }
    }

    private fun rollback(spec: RuntimeSpec, reason: String) {
        stopLogStream()
        stopObservers()
        teardownTransportAndCore()
        currentSpec = null
        lastTransportFingerprint = null
        queryCache.clear()
        publishSnapshot(
            RuntimeSnapshot(
                owner = spec.owner,
                phase = RuntimePhase.Failed,
                targetMode = host.mode.toRuntimeTargetMode(),
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                profileReady = false,
                lastError = reason,
                effectiveFingerprint = spec.effectiveFingerprint,
            )
        )
        startupLog(spec, "failed=$reason")
        host.reportFailure(reason)
    }

    private suspend fun compileAndLoad(spec: RuntimeSpec, opSeq: Long) {
        ensureNotInterrupted(spec, opSeq)
        // 绑定文件损坏时 load() 返回空表，按空绑定编译等于隔离 fail-open。
        // fail-closed 口径与 AppBindingOverride.materialize 对齐：损坏时它生成
        // 全 REJECT 脚本，这里必须让该脚本真正加载进内核并大声报错——若在此
        // 抛错拒绝编译，TUN 起不来，绑定应用反而直连（fail-open）。
        // host.reportFailure 会停服务，同样不能用；错误经启动日志+Timber 暴露，
        // 用户修复/丢弃损坏文件后下次建 spec 自动恢复正常绑定脚本。
        val filesDir = host.context.appContextOrSelf.filesDir
        if (AppBindingStore.hasCorruptPayload(filesDir)) {
            val message =
                "app bindings file is corrupt; compiling fail-closed REJECT override " +
                    "instead of empty bindings (isolation must not fail open)"
            Timber.e(message)
            startupLog(spec, "ERROR $message")
        }
        compiledConfigPipeline.compileAndLoad(spec) { message ->
            startupLog(spec, message)
            ensureNotInterrupted(spec, opSeq)
        }
        ensureNotInterrupted(spec, opSeq)
    }

    private suspend fun awaitProxyGroupsReady(spec: RuntimeSpec, opSeq: Long) {
        ensureNotInterrupted(spec, opSeq)
        // A-06：期望组 inspect 失败不得 fail-open 跳过校验，直接报错走
        // reload 恢复/启动回滚路径。
        val expectedGroups =
            try {
                proxyGroupResolver.expectedGroupNames(spec, false)
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                startupLog(
                    spec,
                    "runtime verify: expected group inspect failed=${error.message}",
                )
                error("runtime verify failed: cannot inspect expected proxy groups: ${error.message}")
            }
        // A-47：启动日志只记数量不记组名（组名含地区/服务商信息，不落盘）。
        startupLog(spec, "runtime verify: expectedGroups=${expectedGroups.size}")
        // 内部隐藏组（__appbind_/__chain_ 等）不要求出现在实际组名查询里。
        val expectedSet =
            expectedGroups
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("__") }
                .toSet()
        var lastActual: List<String> = emptyList()
        repeat(PROXY_GROUP_READY_RETRY_COUNT) { attempt ->
            ensureNotInterrupted(spec, opSeq)
            val names = runCatching { Clash.queryGroupNames(false) }.getOrDefault(emptyList())
            lastActual = names
            val actualSet = names.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            // 期望非空时必须全部到齐（任意 1 组不算就绪）；期望为空时至少要
            // 有实际组暴露，证明内核真的加载了配置。
            val ready =
                if (expectedSet.isEmpty()) actualSet.isNotEmpty()
                else actualSet.containsAll(expectedSet)
            if (ready) {
                startupLog(
                    spec,
                    "runtime verify: actualGroups=${names.size}",
                )
                return
            }
            if (attempt < PROXY_GROUP_READY_RETRY_COUNT - 1) {
                val missing = expectedSet - actualSet
                startupLog(
                    spec,
                    "runtime verify: actualGroups=${names.size} missing=${missing.size} " +
                        "retry=${attempt + 1}",
                )
                delay(PROXY_GROUP_READY_RETRY_DELAY_MS)
            }
        }

        ensureNotInterrupted(spec, opSeq)
        val missing = expectedSet - lastActual.map { it.trim() }.toSet()
        error(
            "runtime loaded but proxy groups not ready; expected=${expectedSet.size} " +
                "actual=${lastActual.size} missing=${missing.size}"
        )
    }

    private suspend fun restoreSelections(spec: RuntimeSpec, opSeq: Long) {
        // A-23：profileUuid 格式异常不抛穿启动流程，跳过记忆恢复并告警。
        val profileUuid =
            runCatching { UUID.fromString(spec.profileUuid) }.getOrElse { error ->
                startupLog(
                    spec,
                    "selection restore skipped: invalid profileUuid=${spec.profileUuid} ${error.message}",
                )
                return
            }
        val restoreSelections = SelectionDao.queryRestorableSelections(profileUuid)
        val restorePins = SelectionDao.getAllPins(profileUuid)
        // 1.204：没有存量记忆也不能直接返回——默认直连兜底也要跑，否则新配置永远停在 Auto。
        // 恢复之前先等订阅节点拉完：切配置后 provider 是异步拉取的，组名先出来、节点后到；
        // 不等就恢复，会把手动记忆误判成“节点已删”直接删掉。
        val nodesReady = awaitProxyNodesReady(spec, opSeq)
        val runtimeGroups =
            runCatching { resolveRuntimeProxyGroups(excludeNotSelectable = false) }
                .getOrDefault(emptyList())
        SelectionRestoreExecutor.restore(
            profileUuid = profileUuid,
            selections = restoreSelections,
            pins = restorePins,
            runtimeGroups = runtimeGroups,
            tag = spec.owner.name,
        )
        if (!nodesReady) {
            // A-24：节点未就绪就超时，provider 迟到后补恢复一次起，最多数轮；
            // spec 已被新会话取代或已停止则放弃，绝不在错误配置上恢复。
            startupLog(spec, "selection restore: nodes not ready, scheduling deferred restore")
            scope.launch {
                repeat(DEFERRED_RESTORE_MAX_ATTEMPTS) { attempt ->
                    delay(DEFERRED_RESTORE_DELAY_MS)
                    if (destroyed || currentSpec?.profileUuid != spec.profileUuid) return@launch
                    if (currentSnapshot.phase != RuntimePhase.Running) return@launch
                    val groups =
                        runCatching {
                                resolveRuntimeProxyGroups(excludeNotSelectable = false)
                            }
                            .getOrDefault(emptyList())
                    val nodeCount = countDirectNodes(groups)
                    if (nodeCount > 0) {
                        startupLog(
                            spec,
                            "selection restore: deferred restore attempt=${attempt + 1} nodes=$nodeCount",
                        )
                        SelectionRestoreExecutor.restore(
                            profileUuid = profileUuid,
                            selections = SelectionDao.queryRestorableSelections(profileUuid),
                            pins = SelectionDao.getAllPins(profileUuid),
                            runtimeGroups = groups,
                            tag = spec.owner.name,
                        )
                        return@launch
                    }
                }
                startupLog(spec, "selection restore: deferred restore gave up, nodes still empty")
            }
        }
    }

    private fun countDirectNodes(groups: List<ProxyGroup>): Int =
        groups.sumOf { group ->
            group.proxies.count { proxy ->
                !proxy.isGroup &&
                    proxy.type != Proxy.Type.Direct &&
                    proxy.type != Proxy.Type.Reject &&
                    proxy.type != Proxy.Type.RejectDrop
            }
        }

    /**
     * 等各选择器组的直连节点数稳定（两次连续采样不变）或超时，返回是否就绪。
     * 1.207：节点数一直是 0 不能算“稳定”——订阅是远程拉取的，手机流量下
     * 600ms 内拉不回任何节点是常事；旧逻辑会在 0 节点上判定稳定、restore
     * 在空快照上跑完跳过，之后 provider 拉完、mihomo 按自己的 store-selected
     * 缓存恢复，DAO 里的手动记忆再也不会被应用。0 必须视为未就绪，一直等到
     * 有节点且稳定，或超时（超时由调用方安排补恢复，见 A-24）。
     *
     * A-26：轮询直接走 queryGroupNames + queryGroupsBatch 一次批量查，不再经
     * resolver 双查组名/全量解析，降低启动期 JNI 压力。
     */
    private suspend fun awaitProxyNodesReady(spec: RuntimeSpec, opSeq: Long): Boolean {
        var lastCount = -1
        var stableRounds = 0
        repeat(PROXY_NODES_READY_MAX_POLLS) { attempt ->
            ensureNotInterrupted(spec, opSeq)
            val count =
                runCatching {
                        val names = Clash.queryGroupNames(false)
                        if (names.isEmpty()) {
                            0
                        } else {
                            countDirectNodes(Clash.queryGroupsBatch(names, ProxySort.Default))
                        }
                    }
                    .getOrDefault(0)
            if (attempt > 0 && count > 0 && count == lastCount) {
                stableRounds++
                if (stableRounds >= 2) return true
            } else {
                stableRounds = 0
            }
            lastCount = count
            if (attempt < PROXY_NODES_READY_MAX_POLLS - 1) {
                delay(PROXY_NODES_READY_DELAY_MS)
            }
        }
        startupLog(
            spec,
            "selection restore: proxy nodes not ready after " +
                "${PROXY_NODES_READY_MAX_POLLS} polls lastCount=$lastCount",
        )
        return false
    }

    private fun isObserverGenerationCurrent(generation: Long): Boolean =
        generation == observerGeneration && !destroyed

    private fun startObservers() {
        val appContext = host.context.appContextOrSelf
        if (networkObserver == null) {
            networkObserver =
                ServiceNetworkObserver(appContext) {
                        transport.onNetworkChanged()
                    }
                    .also { it.start() }
        }
        if (timeZoneReceiver == null) {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) {
                            runCatching { notifyCurrentTimeZone() }
                        }
                    }
                }
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            timeZoneReceiver = receiver
        }
        if (environmentGuardJob?.isActive != true) {
            // A-09：新一轮守护换代际，旧守护（cancel 后可能仍在不可取消段）
            // 在检查点发现代际失效立即退出，不与新守护并发操作共享状态。
            val generation = ++observerGeneration
            // 代际已换，旧 mode guard 会自行退出；先取消置空以便下方同代际重拉，
            // 否则心跳/mode guard 会静默停摆到下次 start。
            runCatching { modeGuardJob?.cancel() }
            modeGuardJob = null
            environmentGuardJob =
                scope.launch {
                    // A-11：先同步一轮强隔离状态（Starting 阶段也执行，见
                    // syncIsolationPrivileges 的 phase 门控），守护留下的防火墙
                    // 规则尽快按当前绑定状态恢复或保留，不等 20 秒探针延迟。
                    runCatching {
                            syncIsolationPrivileges(
                                AppBindingStore.load(host.context.appContextOrSelf.filesDir),
                                generation,
                            )
                        }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            Timber.w(error, "isolation privilege sync failed")
                        }
                    delay(ENVIRONMENT_GUARD_INITIAL_DELAY_MS)
                    while (isActive && isObserverGenerationCurrent(generation)) {
                        runCatching { checkEnvironmentGuards(generation) }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                                Timber.w(error, "environment guard check failed")
                            }
                        delay(ENVIRONMENT_GUARD_INTERVAL_MS)
                    }
                }
        }
        if (modeGuardJob?.isActive != true) {
            val generation = observerGeneration
            modeGuardJob =
                scope.launch {
                    while (isActive && isObserverGenerationCurrent(generation)) {
                        delay(MODE_GUARD_INTERVAL_MS)
                        runCatching { modeGuardTick(generation) }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                                Timber.w(error, "mode guard check failed")
                            }
                    }
                }
        }
    }

    /**
     * 5 秒守护 tick：内核存活心跳（A-08）+ 规则模式守护。
     * 心跳用轻量 Clash 查询（tunnel state + 组名），连续失败达阈值才判死，
     * 避免瞬时抖动误杀；判死后 phase 落 Failed 并通知 host，不再假 Running。
     * 不 teardown transport/内核：TUN 与常驻隔离规则保留 fail-closed，
     * 由 host/用户决定 stop 或重新 start/reload 恢复。
     */
    private fun modeGuardTick(generation: Long) {
        if (!isObserverGenerationCurrent(generation)) return
        if (currentSnapshot.phase != RuntimePhase.Running) {
            coreHeartbeatFailures = 0
            return
        }
        val liveMode =
            runCatching {
                    val mode = Clash.queryTunnelState().mode
                    val groupNames = Clash.queryGroupNames(false)
                    check(groupNames.isNotEmpty()) { "core exposed 0 proxy groups" }
                    mode
                }
                .getOrElse { error ->
                    coreHeartbeatFailures++
                    Timber.w(
                        error,
                        "core heartbeat failed %d/%d",
                        coreHeartbeatFailures,
                        CORE_HEARTBEAT_FAILURE_THRESHOLD,
                    )
                    if (coreHeartbeatFailures >= CORE_HEARTBEAT_FAILURE_THRESHOLD) {
                        coreHeartbeatFailures = 0
                        val reason =
                            "core heartbeat failed: ${error.message ?: "core not responding"}"
                        currentSpec?.let { startupLog(it, "core declared dead: $reason") }
                        updateSnapshot { snapshot ->
                            if (snapshot.phase == RuntimePhase.Running) {
                                snapshot.copy(
                                    phase = RuntimePhase.Failed,
                                    groupsReady = false,
                                    trafficReady = false,
                                    configReady = false,
                                    transportReady = false,
                                    lastError = reason,
                                )
                            } else {
                                snapshot
                            }
                        }
                        host.reportFailure(reason)
                    }
                    return
                }
        coreHeartbeatFailures = 0
        // 隔离只在规则模式下成立：模式被切走后尽快切回，不等 60 秒环境监视周期。
        val filesDir = host.context.appContextOrSelf.filesDir
        if (AppBindingStore.load(filesDir).none { it.enabled }) return
        if (liveMode != TunnelState.Mode.Rule) {
            runCatching { Clash.patchTunnelMode(TunnelState.Mode.Rule) }
            currentSpec?.let { startupLog(it, "mode guard restored rule mode") }
        }
    }

    private fun stopObservers() {
        // A-09：先失效代际再 cancel。不能在这里 join：stopInternal 持有 lock，
        // 守护可能正等 lock 做熔断 reload，join 会死锁。旧守护靠代际检查点退出。
        observerGeneration++
        // A-13：停机/回滚后到期调度一并取消，迟到触发不得复活已停会话
        // （job 内另有 phase/stop 意图检查兜底）。
        cancelTempRuleExpiry()
        runCatching { environmentGuardJob?.cancel() }
        environmentGuardJob = null
        runCatching { modeGuardJob?.cancel() }
        modeGuardJob = null
        runCatching { networkObserver?.stop() }
        networkObserver = null
        timeZoneReceiver?.let { receiver ->
            runCatching { host.context.appContextOrSelf.unregisterReceiver(receiver) }
        }
        timeZoneReceiver = null
    }

    /**
     * A-13：临时规则到期自动 reload 调度。已加载进内核的临时规则不会因
     * 到期自行撤销，此前只能等下一次手动/广播 reload；现在 start/reload
     * 成功后按最近到期时刻排一个单 job，到期走守护同款 reloadFromGuard
     * （非用户意图、不顶掉后发 stop）重编译撤规则。覆盖本地 VPN 与
     * root TUN/eBPF（共用本 session）。规则增删经 UI 的
     * requestRestartIfRunning 重载后在此重排；删除未触发重载时，脚本里
     * 嵌的原到期时刻仍会触发一次撤规则 reload。
     *
     * 防重复：每次调用先换代际并取消旧 job。到期 reload 成功后
     * reloadInternal 会再次调用本函数排下一条——此时旧 job 正是执行
     * reload 的当前 job，取消它会在 reload 尾部注入 CancellationException
     * 走 A-02 恢复路径，故执行中的 job 只换代际不取消（它靠代际检查
     * 自行收尾）。stop/rollback 经 stopObservers 取消，同理。
     */
    private fun scheduleTempRuleExpiry() {
        val generation = ++tempRuleExpiryGeneration
        if (tempRuleExpiryJob !== tempRuleExpiryExecutingJob) {
            runCatching { tempRuleExpiryJob?.cancel() }
        }
        tempRuleExpiryJob = null
        if (destroyed) return
        tempRuleExpiryJob = scope.launch {
            val targetMs = earliestTempRuleExpiryMs() ?: return@launch
            val nowMs = System.currentTimeMillis()
            var delayMs = targetMs - nowMs + TEMP_RULE_EXPIRY_BUFFER_MS
            if (delayMs <= 0L) {
                // 已过期仍在运行配置里（如编译期间到期）：立即撤，但上次
                // 到期 reload 刚失败过时退避，避免恢复路径重排成热循环。
                val sinceLastAttemptMs = nowMs - lastTempRuleExpiryReloadAtMs
                delayMs = if (lastTempRuleExpiryReloadAtMs > 0L &&
                    sinceLastAttemptMs < TEMP_RULE_EXPIRY_RETRY_BACKOFF_MS
                ) {
                    TEMP_RULE_EXPIRY_RETRY_BACKOFF_MS - sinceLastAttemptMs
                } else {
                    0L
                }
            }
            if (delayMs > 0L) delay(delayMs)
            if (!isTempRuleExpiryGenerationCurrent(generation)) return@launch
            runTempRuleExpiryReload(generation)
        }
    }

    private fun cancelTempRuleExpiry() {
        tempRuleExpiryGeneration++
        if (tempRuleExpiryJob !== tempRuleExpiryExecutingJob) {
            runCatching { tempRuleExpiryJob?.cancel() }
        }
        tempRuleExpiryJob = null
    }

    private fun isTempRuleExpiryGenerationCurrent(generation: Long): Boolean =
        generation == tempRuleExpiryGeneration && !destroyed

    /**
     * 最近的临时规则到期时刻：取存储中未过期规则与当前 spec 已编译脚本
     * 内嵌到期时刻的较小者。后者覆盖「规则已删/已过期但运行配置里还
     * 在」的残留；无规则且脚本无残留时返回 null 不排 job。
     */
    private fun earliestTempRuleExpiryMs(): Long? {
        val filesDir = host.context.appContextOrSelf.filesDir
        val storeEarliest = runCatching {
            TempRuleStore.load(filesDir).minOfOrNull { it.expiresAtMillis }
        }.getOrNull()
        val scriptEarliest = currentSpec
            ?.overrideSpecs
            ?.firstOrNull { File(it.path).name == TempRuleOverride.FILE_NAME }
            ?.let { tempSpec ->
                runCatching {
                    TEMP_RULE_EXPIRY_REGEX.findAll(File(tempSpec.path).readText())
                        .mapNotNull { it.groupValues[1].toLongOrNull() }
                        .minOrNull()
                }.getOrNull()
            }
        return listOfNotNull(storeEarliest, scriptEarliest).minOrNull()
    }

    private suspend fun runTempRuleExpiryReload(generation: Long) {
        tempRuleExpiryExecutingJob = currentCoroutineContext()[Job]
        try {
            runTempRuleExpiryReloadInternal(generation)
        } finally {
            tempRuleExpiryExecutingJob = null
        }
    }

    private suspend fun runTempRuleExpiryReloadInternal(generation: Long) {
        // 到期瞬间可能正有用户 reload/start 在途：等它落定再撤，避免与
        // 在途编译竞写覆写文件；落到 Idle/Failed 则无运行配置可撤。
        var waitedMs = 0L
        while (isTempRuleExpiryGenerationCurrent(generation)) {
            when (currentSnapshot.phase) {
                RuntimePhase.Running -> break
                RuntimePhase.Starting, RuntimePhase.Stopping -> {
                    if (waitedMs >= TEMP_RULE_EXPIRY_SETTLE_TIMEOUT_MS) return
                    delay(TEMP_RULE_EXPIRY_SETTLE_POLL_MS)
                    waitedMs += TEMP_RULE_EXPIRY_SETTLE_POLL_MS
                }
                else -> return
            }
        }
        if (!isTempRuleExpiryGenerationCurrent(generation)) return
        // 用户已 stop 且其后没有 start：到期 reload 不得复活会话。
        val stoppedByUser = synchronized(lifecycleGate) { latestStopSeq > latestStartSeq }
        if (stoppedByUser) return
        val spec = currentSpec ?: return
        val filesDir = host.context.appContextOrSelf.filesDir
        val remaining = runCatching { TempRuleStore.load(filesDir) }.getOrDefault(emptyList())
        val expirySpec = if (remaining.isEmpty()) {
            // 全部到期/已删：spec 去掉临时规则覆写。脚本文件先不删——
            // reload 失败恢复旧 spec 时它仍引用该文件（JS 编译期还会按
            // expiresAtMillis 过滤一层）；成功后再清残留文件。
            spec.copy(
                overrideSpecs = spec.overrideSpecs.filterNot {
                    File(it.path).name == TempRuleOverride.FILE_NAME
                },
            )
        } else {
            // 还有未到期规则：按当前存储重新 materialize（与 specFactory
            // 同锁，防与并发建 spec/编译竞写），原位替换或追加覆写项。
            // 追加也安全：脚本靠扫描隔离块定位插入点，隔离规则恒在前。
            val tempSpec = runCatching {
                OverrideFileLock.withMaterializeLock {
                    TempRuleOverride.materialize(filesDir, File(spec.profileDir))
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "temp rule expiry: materialize failed")
                return
            } ?: return
            val replaced = spec.overrideSpecs.map {
                if (File(it.path).name == TempRuleOverride.FILE_NAME) tempSpec else it
            }
            spec.copy(
                overrideSpecs = if (replaced == spec.overrideSpecs &&
                    spec.overrideSpecs.none { File(it.path).name == TempRuleOverride.FILE_NAME }
                ) {
                    spec.overrideSpecs + tempSpec
                } else {
                    replaced
                },
            )
        }
        lastTempRuleExpiryReloadAtMs = System.currentTimeMillis()
        startupLog(spec, "session: temp rule expiry reload begin")
        val result = reloadFromGuard(expirySpec)
        startupLog(
            spec,
            "session: temp rule expiry reload done success=${result.success}" +
                (result.error?.let { " error=$it" } ?: ""),
        )
        if (result.success && remaining.isEmpty()) {
            runCatching { File(spec.profileDir, TempRuleOverride.FILE_NAME).delete() }
        }
        // 成功/恢复旧会话时 reloadInternal 已重排下一条到期调度；
        // 回滚 Failed 时 stopObservers 已取消。这里不再重复排。
    }

    /**
     * App isolation environment guard: for every enabled binding with a captured baseline,
     * re-resolve the bound node's endpoint host and compare IP/ASN against the baseline. Any
     * drift trips the guard — the binding is persisted as tripped, its live connections are
     * closed at once, and the config reloads with the binding compiled to REJECT — so the bound
     * app stops the moment its environment changes instead of continuing on a new IP/operator.
     *
     * A-40：出口基线须连续两轮探到同一 IP 才固化（防瞬时错出口被采纳）；探针
     * 连续多轮双失败（出口+端点）fail-closed 熔断，不再无限期保持原状。
     * A-10：回写前重读最新绑定表，只合并守护自有字段，用户探针期间的编辑不丢。
     */
    private suspend fun checkEnvironmentGuards(generation: Long) {
        val spec = currentSpec ?: return
        if (currentSnapshot.phase != RuntimePhase.Running) return
        if (!isObserverGenerationCurrent(generation)) return
        val filesDir = host.context.appContextOrSelf.filesDir
        if (AppBindingStore.hasCorruptPayload(filesDir)) {
            // 绑定文件损坏：空表不可信，不回写、不撤规则，保持现有防火墙状态。
            startupLog(spec, "environment guard skipped: app bindings file corrupt")
            return
        }
        val allBindings = AppBindingStore.load(filesDir)
        val enabled = allBindings.filter { it.enabled }
        if (enabled.isEmpty()) {
            syncIsolationPrivileges(allBindings, generation)
            return
        }
        // 隔离只在规则模式下成立：模式被切到全局/直连时立即切回规则模式。
        val liveMode = runCatching { Clash.queryTunnelState().mode }.getOrNull()
        if (liveMode != null && liveMode != TunnelState.Mode.Rule) {
            runCatching { Clash.patchTunnelMode(TunnelState.Mode.Rule) }
            startupLog(spec, "environment guard restored rule mode")
        }
        val trippedPackages = mutableSetOf<String>()
        val updatedByPackage = mutableMapOf<String, AppBinding>()
        // A-38：探针凭据整轮只读一次。旧实现每绑定调两次 probeCredentials，
        // 凭据文件写失败时两次生成不同随机值，SOCKS 认证恒失败、守护永不熔断。
        val probeCredentials = AppBindingOverride.probeCredentials(filesDir)
        val enabledPackagesAtStart = enabled.map { it.packageName }
        for ((index, binding) in enabled.withIndex()) {
            if (!isObserverGenerationCurrent(generation)) return
            if (currentSpec !== spec || currentSnapshot.phase != RuntimePhase.Running) return
            // A-38：探针端口按启用列表下标映射，绑定表已变则本轮下标失效，放弃本轮。
            val latestEnabledPackages =
                AppBindingStore.load(filesDir).filter { it.enabled }.map { it.packageName }
            if (latestEnabledPackages != enabledPackagesAtStart) {
                startupLog(spec, "environment guard round aborted: bindings changed mid-round")
                return
            }
            if (binding.guardTripped) continue
            var current = binding
            var exitProbeOk = false
            var endpointProbeOk = false
            var endpointChecked = false
            // 真实出口探针：经绑定节点的探针入站请求 IP 回显，比对落地 IP/ASN。
            val exitIp =
                withContext(Dispatchers.IO) {
                    EnvironmentProbe.probeExitIpViaSocks(
                        AppBindingOverride.probePort(index),
                        probeCredentials.first,
                        probeCredentials.second,
                    )
                }
            if (exitIp != null) {
                exitProbeOk = true
                probeFailureRounds.remove(current.packageName)
                if (current.baselineExitIp.isBlank()) {
                    // A-40：首次探到的出口不直接固化，连续两轮一致才采纳，
                    // 避免节点切换/瞬时错出口被写成基准后永不熔断。
                    val pending = pendingExitBaselines[current.packageName]
                    if (pending == exitIp) {
                        val exitAsn =
                            withContext(Dispatchers.IO) { EnvironmentProbe.lookupAsn(exitIp) }
                        current = current.copy(baselineExitIp = exitIp, baselineExitAsn = exitAsn)
                        updatedByPackage[current.packageName] = current
                        pendingExitBaselines.remove(current.packageName)
                        startupLog(
                            spec,
                            "environment guard adopted exit baseline: ${current.packageName} $exitIp/$exitAsn",
                        )
                    } else {
                        pendingExitBaselines[current.packageName] = exitIp
                        startupLog(
                            spec,
                            "environment guard exit baseline pending confirm: " +
                                "${current.packageName} $exitIp",
                        )
                    }
                } else {
                    pendingExitBaselines.remove(current.packageName)
                    val exitAsn =
                        environmentAsnCache[exitIp]
                            ?: withContext(Dispatchers.IO) {
                                    EnvironmentProbe.lookupAsn(exitIp)
                                }
                                .also { if (it.isNotBlank()) environmentAsnCache[exitIp] = it }
                    val exitChanged = exitIp != current.baselineExitIp
                    val exitAsnChanged =
                        exitAsn.isNotBlank() &&
                            current.baselineExitAsn.isNotBlank() &&
                            exitAsn != current.baselineExitAsn
                    if (exitChanged || exitAsnChanged) {
                        trippedPackages += current.packageName
                        updatedByPackage[current.packageName] =
                            current.copy(
                                guardTripped = true,
                                observedIp = exitIp,
                                observedAsn = exitAsn,
                            )
                        startupLog(
                            spec,
                            "environment guard tripped (exit): ${current.packageName} " +
                                "${current.baselineExitIp}/${current.baselineExitAsn} -> $exitIp/$exitAsn",
                        )
                        continue
                    }
                }
            }
            // 入口端点探针（次级信号）：端点解析 IP/ASN 漂移同样触发。
            if (current.baselineIp.isNotBlank()) {
                val hostName = current.baselineEndpoint.substringBefore('|')
                if (hostName.isNotBlank()) {
                    endpointChecked = true
                    val ip =
                        withContext(Dispatchers.IO) { EnvironmentProbe.resolveHostIp(hostName) }
                    if (ip != null) {
                        endpointProbeOk = true
                        val asn =
                            environmentAsnCache[ip]
                                ?: withContext(Dispatchers.IO) { EnvironmentProbe.lookupAsn(ip) }
                                    .also { if (it.isNotBlank()) environmentAsnCache[ip] = it }
                        val ipChanged = ip != current.baselineIp
                        val asnChanged =
                            asn.isNotBlank() && current.baselineAsn.isNotBlank() && asn != current.baselineAsn
                        if (ipChanged || asnChanged) {
                            trippedPackages += current.packageName
                            updatedByPackage[current.packageName] =
                                current.copy(guardTripped = true, observedIp = ip, observedAsn = asn)
                            startupLog(
                                spec,
                                "environment guard tripped: ${current.packageName} " +
                                    "${current.baselineIp}/${current.baselineAsn} -> $ip/$asn",
                            )
                            continue
                        }
                    }
                }
            }
            // A-40：出口探针失败且端点也无成功证据时累计失败轮数；连续达阈值
            // 说明绑定节点/探针长期不可达，fail-closed 熔断而非无限放行。
            // 端点探针成功且未漂移时有环境未变证据，不累计。
            if (!exitProbeOk && !endpointProbeOk) {
                val failures = (probeFailureRounds[current.packageName] ?: 0) + 1
                probeFailureRounds[current.packageName] = failures
                startupLog(
                    spec,
                    "environment guard probe failed: ${current.packageName} " +
                        "round=$failures/$PROBE_FAILURE_TRIP_THRESHOLD endpointChecked=$endpointChecked",
                )
                if (failures >= PROBE_FAILURE_TRIP_THRESHOLD) {
                    probeFailureRounds.remove(current.packageName)
                    trippedPackages += current.packageName
                    updatedByPackage[current.packageName] =
                        current.copy(guardTripped = true, observedIp = "", observedAsn = "")
                    startupLog(
                        spec,
                        "environment guard tripped (probe failures): ${current.packageName}",
                    )
                }
            } else if (exitProbeOk) {
                probeFailureRounds.remove(current.packageName)
            }
        }
        if (!isObserverGenerationCurrent(generation)) return
        if (currentSpec !== spec || currentSnapshot.phase != RuntimePhase.Running) return
        // A-10：探针耗时期间用户可能已解绑/改节点/停用。回写前重读最新表，
        // 只把守护自有字段（熔断/观测/出口基线）合并到仍启用且节点未变的绑定上，
        // 整表旧快照回写会把用户编辑覆盖丢失。
        val latestBindings = AppBindingStore.load(filesDir)
        val effectiveBindings =
            latestBindings.map { latest ->
                val update = updatedByPackage[latest.packageName] ?: return@map latest
                if (!latest.enabled || latest.nodeName != update.nodeName) {
                    startupLog(
                        spec,
                        "environment guard update dropped, binding changed: ${latest.packageName}",
                    )
                    latest
                } else {
                    latest.copy(
                        guardTripped = latest.guardTripped || update.guardTripped,
                        observedIp = update.observedIp.ifBlank { latest.observedIp },
                        observedAsn = update.observedAsn.ifBlank { latest.observedAsn },
                        baselineExitIp =
                            latest.baselineExitIp.ifBlank { update.baselineExitIp },
                        baselineExitAsn =
                            latest.baselineExitAsn.ifBlank { update.baselineExitAsn },
                    )
                }
            }
        // 只保留合并后确实已熔断的包（用户中途解绑/改节点的不再熔断处理）。
        val effectiveTripped =
            trippedPackages.filter { pkg ->
                effectiveBindings.any { it.packageName == pkg && it.enabled && it.guardTripped }
            }.toSet()
        if (updatedByPackage.isNotEmpty()) {
            if (!AppBindingStore.save(filesDir, effectiveBindings)) {
                startupLog(
                    spec,
                    "environment guard: failed to persist binding updates " +
                        "(corrupt payload or IO error), tripped=$effectiveTripped",
                )
            }
        }
        syncIsolationPrivileges(effectiveBindings, generation)
        // A-41：本轮新熔断 + 上轮 reload 失败待重试的熔断一并处理；已熔断绑定
        // 在探针循环里被跳过，没有待重试集时 reload 失败将永不重试。
        val reloadTargets =
            (effectiveTripped + pendingTripReloadPackages).filter { pkg ->
                effectiveBindings.any { it.packageName == pkg && it.enabled && it.guardTripped }
            }.toSet()
        if (reloadTargets.isEmpty()) return
        if (!isObserverGenerationCurrent(generation)) return
        AppBindingOverride.materialize(filesDir, File(spec.profileDir), ServiceStore().allowIpv6)
        if (effectiveTripped.isNotEmpty()) {
            ToolboxEvents.record(
                host.context,
                "isolation",
                "隔离熔断",
                effectiveTripped.joinToString("、"),
            )
            // 工具箱云通知：隔离熔断。
            scope.launch {
                CloudNotifyStore.push(
                    host.context,
                    CloudNotifyStore.Kind.ISOLATION,
                    "隔离熔断",
                    effectiveTripped.joinToString("、"),
                )
            }
        }
        closeBoundConnections(reloadTargets)
        // NonCancellable：transport 参数变化时 reload 内部 stopInternal 会
        // cancel 本守护 job 自身，不 shield 会把 reload 中途打断。
        val reloadResult = withContext(NonCancellable) { reloadFromGuard(spec) }
        closeBoundConnections(reloadTargets)
        if (reloadResult.success) {
            pendingTripReloadPackages.removeAll(reloadTargets)
        } else {
            // A-41：reload 结果必须查。REJECT 未生效时全断兜底 + 下轮重试，
            // 不得假装熔断已落地。
            pendingTripReloadPackages.addAll(reloadTargets)
            startupLog(
                spec,
                "environment guard: trip reload failed=${reloadResult.error}, " +
                    "applying networking block fallback for $reloadTargets",
            )
            val context = host.context.appContextOrSelf
            for (binding in effectiveBindings.filter { it.packageName in reloadTargets }) {
                for (uid in AppBindingUids.resolveUids(context, binding)) {
                    if (
                        !IsolationPrivilegedActions.setUidNetworkingBlocked(
                            context,
                            uid,
                            blocked = true,
                        )
                    ) {
                        startupLog(
                            spec,
                            "environment guard: networking block fallback failed " +
                                "pkg=${binding.packageName} uid=$uid",
                        )
                    }
                }
            }
        }
    }

    /**
     * 强隔离同步：启用绑定常驻内核规则（root 下只放行 TUN 出口，进程被杀与 TUN 切换都不
     * 出现直连空窗）；root 不可用时退回触发式系统防火墙（已触发绑定全断）。解绑/停用后
     * 撤掉对应 UID 的常驻规则；开了触发强停则对新触发的绑定强停一次。
     *
     * A-11：Starting 阶段也执行（守护首轮同步不再是空操作），Running 后还会再同步一轮。
     * A-12：常驻规则下发成功才清全断规则；失败时保留既有全断兜底、已熔断则下发
     * 全断并检查结果，所有特权动作结果都记录，不再无条件清规则后忽略失败。
     * A-52：绑定包临时不可解析（更新/重装窗口）时不撤任何常驻规则，避免把
     * 解析失败误判为解绑而拆掉隔离防火墙。
     */
    private suspend fun syncIsolationPrivileges(bindings: List<AppBinding>, generation: Long) {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            return
        }
        if (!isObserverGenerationCurrent(generation)) return
        val context = host.context.appContextOrSelf
        if (AppBindingStore.hasCorruptPayload(context.filesDir)) {
            Timber.w("syncIsolationPrivileges skipped: app bindings file corrupt")
            return
        }
        val desired = bindings.filter { it.enabled && it.guardTripped }
        val desiredPackages = desired.map { it.packageName }.toSet()
        val byPackage = bindings.associateBy { it.packageName }
        val enabledBindings = bindings.filter { it.enabled }
        val residentUids = mutableSetOf<Int>()
        var hasUnresolvableBinding = false
        for (binding in enabledBindings) {
            if (!isObserverGenerationCurrent(generation)) return
            val uids =
                AppBindingUids.resolveUids(context, binding).filter { uid ->
                    // A-52：异常 userId 拼出的 UID 不下发防火墙。
                    uid > 0 && uid / 100000 in 0..1000
                }
            if (uids.isEmpty()) {
                hasUnresolvableBinding = true
                Timber.w(
                    "syncIsolationPrivileges: cannot resolve uids for %s, keeping resident rules",
                    binding.packageName,
                )
                continue
            }
            for (uid in uids) {
                if (!isObserverGenerationCurrent(generation)) return
                val residentOk = IsolationPrivilegedActions.setUidTunOnly(uid, enabled = true)
                if (residentOk) {
                    residentUids += uid
                    // 常驻规则已覆盖旧触发式全断，清掉避免连 TUN 路径一起断；
                    // 清失败要可见（旧全断残留会让绑定应用断网）。
                    if (!IsolationPrivilegedActions.clearUidNetworkingBlocks(context, uid)) {
                        Timber.w(
                            "syncIsolationPrivileges: clear networking blocks failed pkg=%s uid=%d",
                            binding.packageName,
                            uid,
                        )
                    }
                } else if (binding.guardTripped) {
                    // 熔断 + 常驻失败：全断兜底，结果必须查。
                    if (
                        !IsolationPrivilegedActions.setUidNetworkingBlocked(
                            context,
                            uid,
                            blocked = true,
                        )
                    ) {
                        Timber.e(
                            "syncIsolationPrivileges: tripped binding block fallback failed " +
                                "pkg=%s uid=%d",
                            binding.packageName,
                            uid,
                        )
                    }
                } else {
                    // A-12：非熔断但常驻失败时不清既有全断规则（保留兜底），
                    // 只剩配置层规则的 fail-open 窗口明确告警。
                    Timber.w(
                        "syncIsolationPrivileges: resident rule failed pkg=%s uid=%d, " +
                            "keeping existing networking blocks as fallback",
                        binding.packageName,
                        uid,
                    )
                }
            }
        }
        val previousResidentUids = AppBindingStore.loadResidentUids(context.filesDir)
        val retainedResidentUids = residentUids.toMutableSet()
        if (hasUnresolvableBinding) {
            // A-52：有绑定解析不出 UID 时无法区分「已解绑」与「临时不可解析」，
            // 本轮不撤任何旧常驻规则，全部保留待下轮复核。
            retainedResidentUids += previousResidentUids
        } else {
            for (uid in previousResidentUids) {
                if (uid in residentUids) continue
                if (!isObserverGenerationCurrent(generation)) return
                val removed = IsolationPrivilegedActions.setUidTunOnly(uid, enabled = false)
                val cleared = IsolationPrivilegedActions.clearUidNetworkingBlocks(context, uid)
                if (!removed || !cleared) {
                    // 撤除失败保留记录，下轮同步重试，而不是丢弃后规则永久残留。
                    retainedResidentUids += uid
                    Timber.w(
                        "syncIsolationPrivileges: stale resident removal failed uid=%d " +
                            "removed=%s cleared=%s",
                        uid,
                        removed,
                        cleared,
                    )
                }
            }
        }
        if (!AppBindingStore.saveResidentUids(context.filesDir, retainedResidentUids.toList())) {
            Timber.w("syncIsolationPrivileges: save resident uids failed")
        }
        if (AppBindingStore.loadForceStopOnTrip(context.filesDir)) {
            for (binding in desired) {
                if (!isObserverGenerationCurrent(generation)) return
                if (binding.packageName in isolationForceStopped) continue
                var stopped = false
                for (userId in AppBindingUids.userIdsOf(binding)) {
                    if (IsolationPrivilegedActions.forceStopPackage(context, binding.packageName, userId)) {
                        stopped = true
                    }
                }
                if (stopped) isolationForceStopped.add(binding.packageName)
            }
        }
        isolationForceStopped.retainAll(desiredPackages)
        // 冻结/待机：触发时冻结进程并压待机，恢复时解冻。
        if (AppBindingStore.loadFreezeOnTrip(context.filesDir)) {
            for (binding in desired) {
                if (!isObserverGenerationCurrent(generation)) return
                if (binding.packageName in isolationFrozen) continue
                val frozen =
                    withContext(Dispatchers.IO) {
                        com.suanran.dreambox.runtime.service.root.RootFreeze.setFrozen(
                            binding.packageName,
                            frozen = true,
                        )
                    }
                var standby = false
                for (userId in AppBindingUids.userIdsOf(binding)) {
                    if (IsolationPrivilegedActions.setStandbyRestricted(
                            context,
                            binding.packageName,
                            userId,
                            restricted = true,
                        )
                    ) {
                        standby = true
                    }
                }
                if (frozen || standby) isolationFrozen.add(binding.packageName)
            }
        }
        for (packageName in isolationFrozen - desiredPackages) {
            if (!isObserverGenerationCurrent(generation)) return
            withContext(Dispatchers.IO) {
                com.suanran.dreambox.runtime.service.root.RootFreeze.setFrozen(
                    packageName,
                    frozen = false,
                )
            }
            val binding = byPackage[packageName]
            val userIds =
                if (binding != null) {
                    AppBindingUids.userIdsOf(binding)
                } else {
                    listOf(AppBindingUids.currentUserId())
                }
            for (userId in userIds) {
                IsolationPrivilegedActions.setStandbyRestricted(context, packageName, userId, restricted = false)
            }
            isolationFrozen.remove(packageName)
        }
    }

    /**
     * Closes live connections belonging to tripped bindings so the stop is immediate.
     * A-41：除 chains 隔离组与 process/packageName 外，再按 metadata uid 与
     * 子进程名（pkg:process）匹配，减少元数据缺失时的漏关。
     */
    private fun closeBoundConnections(packages: Set<String>) {
        val context = host.context.appContextOrSelf
        val connections =
            runCatching { Clash.queryConnections().connections }.getOrDefault(emptyList())
        val bindings = AppBindingStore.load(context.filesDir).filter { it.enabled }
        val trippedGroups =
            bindings
                .mapIndexedNotNull { index, binding ->
                    if (binding.packageName in packages) "__appbind_$index" else null
                }
                .toSet()
        val trippedUids =
            bindings
                .filter { it.packageName in packages }
                .flatMap { AppBindingUids.resolveUids(context, it) }
                .toSet()
        var closed = 0
        for (connection in connections) {
            val viaBindingGroup = connection.chains.any { it in trippedGroups }
            val process =
                connection.metadata["process"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val packageName =
                connection.metadata["packageName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val uid =
                connection.metadata["uid"]?.jsonPrimitive?.contentOrNull?.trim()?.toIntOrNull()
            val processMatches =
                process in packages || packages.any { process.startsWith("$it:") }
            if (
                viaBindingGroup ||
                    processMatches ||
                    packageName in packages ||
                    (uid != null && uid in trippedUids)
            ) {
                if (runCatching { Clash.closeConnection(connection.id) }.getOrDefault(false)) {
                    closed++
                }
            }
        }
        Timber.i(
            "closeBoundConnections: packages=%s closed=%d total=%d",
            packages,
            closed,
            connections.size,
        )
    }

    private fun notifyCurrentTimeZone() {
        val timeZone = TimeZone.getDefault()
        Clash.notifyTimeZoneChanged(timeZone.id, timeZone.rawOffset / 1000)
    }

    private fun claimCoreAndTeardownPrevious() {
        // A-21：claim + teardown 在同一临界区完成，且 teardown 后 owner 保持
        // 本实例（旧实现 claim 后 teardown 把 owner 置 null，旧会话迟到
        // teardown 见 owner=null 照样杀新内核）。被取代的旧会话同步落 Failed，
        // 不再假 Running。
        val previous: SessionRuntime?
        synchronized(coreOwnerLock) {
            previous = coreOwner
            coreOwner = this
            claimedCore = true
            teardownCoreLocked(keepOwner = true)
        }
        if (previous != null && previous !== this) {
            previous.onCoreClaimedByOther()
        }
    }

    /** 本会话的进程级内核已被新会话 claim：状态落 Failed 并停守护，不假 Running。 */
    private fun onCoreClaimedByOther() {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            return
        }
        stopObservers()
        currentSpec = null
        lastTransportFingerprint = null
        updateSnapshot { snapshot ->
            snapshot.copy(
                phase = RuntimePhase.Failed,
                groupsReady = false,
                trafficReady = false,
                configReady = false,
                transportReady = false,
                logReady = false,
                lastError = "core claimed by a newer session",
            )
        }
        host.reportFailure("core claimed by a newer session")
    }

    private fun teardownTransportAndCore() {
        runCatching { transport.stop() }
        teardownCore()
    }

    private fun teardownCore() {
        // The Go core is process-wide but SessionRuntime instances are per-service. During a
        // service handover the replacement session claims ownership first; a late teardown
        // from the outgoing session (async destroy) must not kill the live core underneath it.
        // A-21：检查与 teardown 全程持 coreOwnerLock，消除读-比较-置空竞态窗口。
        synchronized(coreOwnerLock) {
            val owner = coreOwner
            if (owner !== this && owner != null) return
            coreOwner = null
            claimedCore = false
            teardownCoreLocked(keepOwner = false)
        }
    }

    /** 调用方必须持有 [coreOwnerLock]。 */
    private fun teardownCoreLocked(keepOwner: Boolean) {
        if (!keepOwner) claimedCore = false
        // The compiled tun package lists mirror the loaded config; drop them with the core so a
        // stale profile's lists never drive per-app routing in the next session.
        CompiledTunPackages.clear()
        // A-03：拆线时失效在途/排队的原生 load，迟到完成不得在 teardown 后
        // 把内核复活（desired 清空后纠正路径走 reset 而非重载旧 spec）。
        CompiledConfigPipeline.invalidatePendingLoads()
        // 清除过时的流量数据，以便下一次会话的通知从零开始，而不是继承上一次会话的最后数值。
        TrafficPushHub.reset()
        runCatching { Clash.stopTun() }
        runCatching { Clash.stopRootTun() }
        runCatching { Clash.stopHttp() }
        runCatching { Clash.reset() }
    }

    /**
     * 刷新查询缓存，返回内核是否可查询（组名查询成功且非空）。
     * A-08：start/reload 的 ready 标志以此为准，不再全吞异常后硬编码 true。
     */
    private suspend fun refreshRuntimeSnapshot(): Boolean {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            queryCache.clear()
            return false
        }

        val providers = runCatching { Clash.queryProviders() }.getOrDefault(emptyList())
        val proxyGroups =
            runCatching { resolveRuntimeProxyGroups(excludeNotSelectable = false) }
                .getOrDefault(emptyList())
        val trafficNow = runCatching { Clash.queryTrafficNow() }.getOrDefault(0L)
        val trafficTotal = runCatching { Clash.queryTrafficTotal() }.getOrDefault(0L)
        val coreQueryable =
            runCatching { Clash.queryGroupNames(false).isNotEmpty() }.getOrDefault(false)
        queryCache.replace(
            providers = providers,
            proxyGroups = proxyGroups,
            trafficNow = trafficNow,
            trafficTotal = trafficTotal,
        )
        return coreQueryable
    }

    private fun refreshRuntimeProxyGroup(
        name: String,
        proxySort: ProxySort = ProxySort.Default,
    ): ProxyGroup? {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            return null
        }

        val group = runCatching { Clash.queryGroup(name, proxySort) }.getOrNull() ?: return null
        queryCache.upsertProxyGroup(name, group)
        return group
    }

    private suspend fun resolveRuntimeProxyGroupNames(excludeNotSelectable: Boolean): List<String> =
        proxyGroupResolver.resolvedGroupNames(currentSpec, excludeNotSelectable)

    private suspend fun resolveRuntimeProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> =
        proxyGroupResolver.resolvedGroups(currentSpec, excludeNotSelectable, enrichLive = true)

    private suspend fun ensureRuntimeSnapshot(): SessionRuntimeQuerySnapshot {
        val snapshot = queryCache.snapshot()
        if (snapshot.proxyGroups.isNotEmpty()) {
            return snapshot
        }
        refreshRuntimeSnapshot()
        return queryCache.snapshot()
    }

    private fun startLogStream() {
        telemetry.startLogStream(Clash::subscribeLogcat, Clash::unsubscribeLogcat)
    }

    private fun stopLogStream() {
        telemetry.stopLogStream()
    }

    private fun stopConnectionTracking() {
        telemetry.stopTelemetry()
    }

    private fun publishSnapshot(snapshot: RuntimeSnapshot) {
        synchronized(snapshotLock) {
            currentSnapshot = snapshot.copy(running = snapshot.phase.running)
            host.onSnapshotChanged(currentSnapshot)
        }
    }

    private inline fun updateSnapshot(transform: (RuntimeSnapshot) -> RuntimeSnapshot) {
        synchronized(snapshotLock) {
            val next = transform(currentSnapshot)
            val published = next.copy(running = next.phase.running)
            // A-07：无变化不重复通知，避免迟到回调反复刷 host 状态。
            if (published == currentSnapshot) return
            currentSnapshot = published
            host.onSnapshotChanged(currentSnapshot)
        }
    }

    /** A-07：流量查询成功只在仍 Running 时置 trafficReady，锁内变换最新快照。 */
    private fun markTrafficReadyIfRunning() {
        updateSnapshot { snapshot ->
            if (snapshot.phase == RuntimePhase.Running && !snapshot.trafficReady) {
                snapshot.copy(trafficReady = true)
            } else {
                snapshot
            }
        }
    }

    private fun startupLog(spec: RuntimeSpec, message: String) {
        val scope =
            when (spec.owner) {
                RuntimeOwner.LocalTun -> RuntimeStartupLogStore.Scope.LOCAL_TUN
                RuntimeOwner.RootTun -> RuntimeStartupLogStore.Scope.ROOT_TUN
                RuntimeOwner.RemoteController,
                RuntimeOwner.None -> return
            }
        RuntimeStartupLogStore(host.context.appContextOrSelf, scope)
            .append("${scope.tag} session: $message")
    }

    private fun ensureNotInterrupted(spec: RuntimeSpec, opSeq: Long) {
        // A-21：已 claim 的内核被新会话接管，本操作立即中断，不再继续加载。
        if (claimedCore && coreOwner !== this) {
            startupLog(spec, "session: interrupted, core claimed by newer session")
            throw RuntimeInterruptedException("core claimed by a newer session")
        }
        // A-19：只响应序号比本操作新的 interrupt（登记在本操作之后的 stop 意图）；
        // 更早的 stop 意图已被本操作（用户后发动作）取代。
        val (reason, seq) =
            synchronized(lifecycleGate) { interruptReason to interruptSeq }
        if (reason == null || seq <= opSeq) return
        startupLog(spec, "session: interrupted reason=$reason")
        throw RuntimeInterruptedException(reason)
    }

    private fun clearInterruptRequestIfStale(opSeq: Long) {
        synchronized(lifecycleGate) {
            if (interruptSeq <= opSeq) {
                interruptReason = null
            }
        }
    }

    private fun com.suanran.dreambox.core.model.tunnel.RunMode.toRuntimeTargetMode(): RuntimeTargetMode {
        return when (this) {
            com.suanran.dreambox.core.model.tunnel.RunMode.VpnService -> RuntimeTargetMode.Tun
            com.suanran.dreambox.core.model.tunnel.RunMode.Tun -> RuntimeTargetMode.RootTun
            com.suanran.dreambox.core.model.tunnel.RunMode.Ebpf -> RuntimeTargetMode.RootTun // eBPF shares root daemon path
        }
    }

    private companion object {
        // 冷启动（装包后根进程/内核冷加载）2 秒窗口不够，组还没暴露就误判失败；放宽到约 12 秒。
        private const val PROXY_GROUP_READY_RETRY_COUNT = 40
        private const val PROXY_GROUP_READY_RETRY_DELAY_MS = 300L
        // 节点就绪轮询：30 轮 × 400ms ≈ 12 秒上限，超时后补恢复（A-24/A-26）。
        private const val PROXY_NODES_READY_MAX_POLLS = 30
        private const val PROXY_NODES_READY_DELAY_MS = 400L
        private const val DEFERRED_RESTORE_MAX_ATTEMPTS = 4
        private const val DEFERRED_RESTORE_DELAY_MS = 15_000L
        // A-13：临时规则到期调度。buffer 保证触发时 load() 已把到期规则
        // 过滤掉；settle 等在途 start/reload 落定；backoff 防失败热循环。
        private const val TEMP_RULE_EXPIRY_BUFFER_MS = 250L
        private const val TEMP_RULE_EXPIRY_SETTLE_TIMEOUT_MS = 5 * 60_000L
        private const val TEMP_RULE_EXPIRY_SETTLE_POLL_MS = 2_000L
        private const val TEMP_RULE_EXPIRY_RETRY_BACKOFF_MS = 5 * 60_000L
        private val TEMP_RULE_EXPIRY_REGEX = Regex("\"expiresAtMillis\":(\\d+)")
        private const val ENVIRONMENT_GUARD_INITIAL_DELAY_MS = 20_000L
        private const val ENVIRONMENT_GUARD_INTERVAL_MS = 60_000L
        private const val MODE_GUARD_INTERVAL_MS = 5_000L
        // A-08：5 秒一跳，连续 3 跳失败（约 15 秒）才判内核死亡。
        private const val CORE_HEARTBEAT_FAILURE_THRESHOLD = 3
        // A-40：60 秒一轮，连续 5 轮探针双失败（约 5 分钟）fail-closed 熔断。
        private const val PROBE_FAILURE_TRIP_THRESHOLD = 5
        private const val HEALTH_CHECK_TIMEOUT_MS = 60_000L
        private const val HEALTH_CHECK_PROXY_TIMEOUT_MS = 30_000L
        private const val UPDATE_PROVIDER_TIMEOUT_MS = 60_000L

        /** The session instance currently owning the process-wide Go core. */
        @Volatile private var coreOwner: SessionRuntime? = null

        /** A-21：coreOwner 检查-认领-teardown 的互斥锁。 */
        private val coreOwnerLock = Any()
    }

    private class RuntimeInterruptedException(message: String) : CancellationException(message)
}
