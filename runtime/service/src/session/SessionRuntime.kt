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
import com.suanran.dreambox.runtime.service.session.spec.CompiledTunPackages
import com.suanran.dreambox.runtime.service.session.spec.RuntimeLogChunk
import com.suanran.dreambox.runtime.service.session.spec.RuntimeOperationResult
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeQueryCache
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeQuerySnapshot
import com.suanran.dreambox.runtime.service.session.telemetry.SessionRuntimeTelemetry
import com.suanran.dreambox.runtime.service.session.transport.RuntimeTransport
import java.util.TimeZone
import java.util.UUID
import kotlin.math.min
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private var currentSpec: RuntimeSpec? = null
    @Volatile private var currentSnapshot: RuntimeSnapshot = RuntimeSnapshot(targetMode = host.mode.toRuntimeTargetMode())
    private var networkObserver: ServiceNetworkObserver? = null
    private var timeZoneReceiver: BroadcastReceiver? = null
    private var environmentGuardJob: Job? = null
    private var modeGuardJob: Job? = null

    /** Last ASN seen per resolved IP, so the guard only hits the ASN lookup when an IP changes. */
    private val environmentAsnCache = mutableMapOf<String, String>()
    /** 本轮触发已强停过的包名，避免每轮监视重复强停。 */
    private val isolationForceStopped = mutableSetOf<String>()
    /** 已冻结/压待机的包名，恢复时解冻。 */
    private val isolationFrozen = mutableSetOf<String>()
    private val queryCache = SessionRuntimeQueryCache()
    private val telemetry =
        SessionRuntimeTelemetry(host = host, scope = scope) { ready ->
            publishSnapshot(currentSnapshot.copy(logReady = ready))
        }
    val telemetryTrafficNow: StateFlow<Long> = telemetry.trafficNow
    val telemetryTrafficTotal: StateFlow<Long> = telemetry.trafficTotal

    suspend fun start(spec: RuntimeSpec): RuntimeOperationResult =
        lock.withLock {
            clearInterruptRequest()
            try {
                    stopInternal(reason = null, notifyHost = false)
                    startupLog(spec, "session: start begin")
                    startInternal(spec)
                    ToolboxEvents.record(host.context, "start_stop", "启动代理", spec.profileName)
                    RuntimeOperationResult(success = true)
                }
                catch (error: RuntimeInterruptedException) {
                    startupLog(spec, "session: start interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "start interrupted")
                        RuntimeOperationResult(success = true)
                }
                catch (e: CancellationException) {
                    startupLog(spec, "session: start cancelled")
                    rollback(spec, e.message ?: "start cancelled")
                    throw e
                }
                catch (error: Exception) {
                    if (false) {
                        RuntimeOperationResult(success = true)
                    } else {
                        rollback(spec, error.message ?: "start runtime failed")
                        RuntimeOperationResult(
                            success = false,
                            error = error.message ?: "start runtime failed",
                        )
                    }
                }
        }

    suspend fun reload(spec: RuntimeSpec): RuntimeOperationResult =
        lock.withLock {
            clearInterruptRequest()
            try {
                    startupLog(spec, "session: reload begin")
                    reloadInternal(spec)
                    RuntimeOperationResult(success = true)
                }
                catch (error: RuntimeInterruptedException) {
                    startupLog(spec, "session: reload interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "reload interrupted")
                    RuntimeOperationResult(success = true)
                }
                catch (e: CancellationException) {
                    // 被更新的 reload 请求取代，不是失败：不 rollback 拆线，
                    // 交给马上要跑的那个新 reload 决定最终状态。
                    startupLog(spec, "session: reload cancelled (superseded)")
                    throw e
                }
                catch (error: Exception) {
                    if (false) {
                        RuntimeOperationResult(success = true)
                    } else {
                        startupLog(spec, "failed=${error.message ?: "reload runtime failed"}")
                        RuntimeOperationResult(
                            success = false,
                            error = error.message ?: "reload runtime failed",
                        )
                    }
                }
        }

    suspend fun restart(spec: RuntimeSpec): RuntimeOperationResult =
        lock.withLock {
            clearInterruptRequest()
            try {
                    stopInternal(reason = null, notifyHost = false)
                    startupLog(spec, "session: restart begin")
                    startInternal(spec)
                    RuntimeOperationResult(success = true)
                }
                catch (error: RuntimeInterruptedException) {
                    startupLog(spec, "session: restart interrupted reason=${error.message}")
                    rollback(spec, error.message ?: "restart interrupted")
                        RuntimeOperationResult(success = true)
                }
                catch (e: CancellationException) {
                    startupLog(spec, "session: restart cancelled (superseded)")
                    throw e
                }
                catch (error: Exception) {
                    if (false) {
                        RuntimeOperationResult(success = true)
                    } else {
                        rollback(spec, error.message ?: "restart runtime failed")
                        RuntimeOperationResult(
                            success = false,
                            error = error.message ?: "restart runtime failed",
                        )
                    }
                }
        }

    suspend fun stop(reason: String? = null): RuntimeOperationResult {
        requestStop(reason)
        return lock.withLock {
            runCatching {
                    stopInternal(reason = reason, notifyHost = true)
                    ToolboxEvents.record(host.context, "start_stop", "停止代理", reason ?: "")
                    RuntimeOperationResult(success = true)
                }
                .getOrElse { error ->
                    RuntimeOperationResult(
                        success = false,
                        error = error.message ?: "stop runtime failed",
                    )
                }
        }
    }

    fun requestStop(reason: String? = null) {
        interruptReason = reason ?: "runtime stop requested"
    }

    suspend fun destroy() {
        requestStop("runtime destroyed")
        lock.withLock {
            runCatching { stopInternal(reason = "runtime destroyed", notifyHost = false) }
        }
        scope.cancel()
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
                publishSnapshot(currentSnapshot.copy(trafficReady = true))
            }
        } else {
            0L
        }

    fun queryTrafficTotal(): Long =
        if (currentSnapshot.phase == RuntimePhase.Running) {
            Clash.queryTrafficTotal().also {
                queryCache.updateTrafficTotal(it)
                publishSnapshot(currentSnapshot.copy(trafficReady = true))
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
        publishSnapshot(currentSnapshot.copy(groupsReady = groups.isNotEmpty()))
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
        val profileUuid = currentSnapshot.profileUuid?.let(UUID::fromString)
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
        val profileUuid = currentSnapshot.profileUuid?.let(UUID::fromString)
        return Clash.patchForceSelector(group, name).also { patched ->
            var supportsPinnedSelection = false
            if (currentSnapshot.phase == RuntimePhase.Running || currentSnapshot.phase == RuntimePhase.Starting) {
                val refreshedGroup = refreshRuntimeProxyGroup(group)
                supportsPinnedSelection = refreshedGroup?.let {
                    it.type == Proxy.Type.URLTest || it.type == Proxy.Type.Fallback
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
        Timber.d(
            "SessionRuntime healthCheck: group=%s phase=%s owner=%s",
            group,
            currentSnapshot.phase,
            currentSnapshot.owner,
        )
        return runCatching {
                Clash.healthCheck(group).await()
                refreshRuntimeProxyGroup(group)
                null
            }
            .getOrElse { it.message ?: "health check failed" }
    }

    suspend fun healthCheckProxy(group: String, proxyName: String): String {
        Timber.d(
            "SessionRuntime healthCheckProxy: group=%s proxy=%s phase=%s owner=%s",
            group,
            proxyName,
            currentSnapshot.phase,
            currentSnapshot.owner,
        )
        return runCatching {
                Clash.healthCheckProxy(proxyName).await().also { refreshRuntimeProxyGroup(group) }
            }
            .getOrElse {
                """{"delay":-1,"error":${rootTunEncode(it.message ?: "health check proxy failed")}}"""
            }
    }

    suspend fun updateProvider(type: String, name: String): String? {
        val providerType =
            runCatching { Provider.Type.valueOf(type) }
                .getOrElse {
                    return "invalid provider type: $type"
                }
        return runCatching {
                Clash.updateProvider(providerType, name).await()
                refreshRuntimeSnapshot()
                null
            }
            .getOrElse { it.message ?: "update provider failed" }
    }

    fun setLogObserver(observer: ((LogMessage) -> Unit)?) {
        telemetry.setLogObserver(observer)
    }

    fun queryRecentLogsJson(sinceSeq: Long): RuntimeLogChunk =
        telemetry.queryRecentLogsJson(sinceSeq)

    private suspend fun startInternal(spec: RuntimeSpec) {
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
        ensureNotInterrupted(spec)

        claimCoreAndTeardownPrevious()
        compileAndLoad(spec)
        ensureNotInterrupted(spec)
        startObservers()
        notifyCurrentTimeZone()
        ensureNotInterrupted(spec)

        transport.prepare(spec)
        transport.start(spec)
        awaitProxyGroupsReady(spec)
        ensureNotInterrupted(spec)
        restoreSelections(spec)
        startLogStream()
        startupLog(spec, "snapshot refresh: begin")
        refreshRuntimeSnapshot()
        startupLog(spec, "snapshot refresh: done")

        updateSnapshot {
            currentSnapshot.copy(
                phase = RuntimePhase.Running,
                profileReady = true,
                groupsReady = queryCache.snapshot().proxyGroups.isNotEmpty(),
                trafficReady = true,
                configReady = true,
                transportReady = true,
                logReady = telemetry.isLogStreaming(),
                startedAt = startedAt,
                effectiveFingerprint = spec.effectiveFingerprint,
            )
        }
        host.onProfileLoaded(spec.profileUuid)
        host.onStarted(spec)
        startupLog(spec, "started")
    }

    private suspend fun reloadInternal(spec: RuntimeSpec) {
        if (currentSpec == null) {
            // 没有可重载的会话（例如取消/回滚后），直接当启动处理，
            // 不干抛 "runtime not started" 把连接卡死在未连接。
            startupLog(spec, "session: reload with no session, starting instead")
            startInternal(spec)
            return
        }
        updateSnapshot {
            currentSnapshot.copy(
                phase = RuntimePhase.Starting,
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                effectiveFingerprint = spec.effectiveFingerprint,
                groupsReady = false,
                trafficReady = false,
            )
        }

        compileAndLoad(spec)
        awaitProxyGroupsReady(spec)
        ensureNotInterrupted(spec)
        restoreSelections(spec)
        currentSpec = spec
        startupLog(spec, "snapshot refresh: begin")
        refreshRuntimeSnapshot()
        startupLog(spec, "snapshot refresh: done")
        updateSnapshot {
            currentSnapshot.copy(
                phase = RuntimePhase.Running,
                profileReady = true,
                groupsReady = queryCache.snapshot().proxyGroups.isNotEmpty(),
                trafficReady = true,
                configReady = true,
                transportReady = true,
                logReady = telemetry.isLogStreaming(),
                effectiveFingerprint = spec.effectiveFingerprint,
                lastError = null,
            )
        }
        host.onProfileLoaded(spec.profileUuid)
        startupLog(spec, "reload done")
    }

    private fun stopInternal(reason: String?, notifyHost: Boolean) {
        if (currentSnapshot.phase == RuntimePhase.Idle && currentSpec == null) {
            clearInterruptRequest()
            return
        }

        updateSnapshot {
            currentSnapshot.copy(
                phase =
                    if (currentSnapshot.phase == RuntimePhase.Idle) {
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
        runCatching { transport.stop() }
        teardownTransportAndCore()
        currentSpec = null
        queryCache.clear()
        publishSnapshot(
            RuntimeSnapshot(
                owner = RuntimeOwner.None,
                phase = if (reason.isNullOrBlank()) RuntimePhase.Idle else RuntimePhase.Failed,
                targetMode = host.mode.toRuntimeTargetMode(),
                lastError = reason,
            )
        )
        if (notifyHost) {
            host.onStopped(reason)
        }
        clearInterruptRequest()
    }

    private fun rollback(spec: RuntimeSpec, reason: String) {
        stopLogStream()
        stopObservers()
        runCatching { transport.stop() }
        teardownTransportAndCore()
        currentSpec = null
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

    private suspend fun compileAndLoad(spec: RuntimeSpec) {
        ensureNotInterrupted(spec)
        compiledConfigPipeline.compileAndLoad(spec) { message ->
            startupLog(spec, message)
            ensureNotInterrupted(spec)
        }
        ensureNotInterrupted(spec)
    }

    private suspend fun awaitProxyGroupsReady(spec: RuntimeSpec) {
        ensureNotInterrupted(spec)
        val expectedGroups = readExpectedGroupNames(spec)
        startupLog(
            spec,
            "runtime verify: expectedGroups=${expectedGroups.size}" +
                expectedGroups
                    .takeIf { it.isNotEmpty() }
                    ?.let { " sample=${it.take(5)}" }
                    .orEmpty(),
        )
        if (expectedGroups.isEmpty()) {
            return
        }

        repeat(PROXY_GROUP_READY_RETRY_COUNT) { attempt ->
            ensureNotInterrupted(spec)
            val names = runCatching { Clash.queryGroupNames(false) }.getOrDefault(emptyList())
            if (names.isNotEmpty()) {
                startupLog(
                    spec,
                    "runtime verify: actualGroups=${names.size} sample=${names.take(5)}",
                )
                return
            }
            if (attempt < PROXY_GROUP_READY_RETRY_COUNT - 1) {
                startupLog(spec, "runtime verify: actualGroups=0 retry=${attempt + 1}")
                delay(PROXY_GROUP_READY_RETRY_DELAY_MS)
            }
        }

        ensureNotInterrupted(spec)
        error(
            "runtime loaded but exposed 0 proxy groups; expected=${expectedGroups.size} " +
                "sample=${expectedGroups.take(min(5, expectedGroups.size))}"
        )
    }

    private suspend fun readExpectedGroupNames(spec: RuntimeSpec): List<String> =
        runCatching {
                proxyGroupResolver.expectedGroupNames(spec, false)
            }
            .getOrElse { error ->
                startupLog(spec, "runtime verify: expected group inspect failed=${error.message}")
                emptyList()
            }

    private suspend fun restoreSelections(spec: RuntimeSpec) {
        val profileUuid = UUID.fromString(spec.profileUuid)
        val restoreSelections = SelectionDao.queryRestorableSelections(profileUuid)
        val restorePins = SelectionDao.getAllPins(profileUuid)
        // 1.204：没有存量记忆也不能直接返回——默认直连兜底也要跑，否则新配置永远停在 Auto。
        // 恢复之前先等订阅节点拉完：切配置后 provider 是异步拉取的，组名先出来、节点后到；
        // 不等就恢复，会把手动记忆误判成“节点已删”直接删掉。
        awaitProxyNodesReady(spec)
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
    }

    /**
     * 等各选择器组的直连节点数稳定（两次连续采样不变）或超时。
     * 1.207：节点数一直是 0 不能算“稳定”——订阅是远程拉取的，手机流量下
     * 600ms 内拉不回任何节点是常事；旧逻辑会在 0 节点上判定稳定、restore
     * 在空快照上跑完跳过，之后 provider 拉完、mihomo 按自己的 store-selected
     * 缓存（香港那条就是 CF）恢复，DAO 里的手动记忆再也不会被应用——
     * 点多少次直连 v6、切回来都还是 CF。0 必须视为未就绪，一直等到有节点
     * 且稳定，或超时（订阅拉失败时节点数一直是 0，等满即走，restore 里有
     * “快照未加载不删记忆”的保护，不丢数据）。
     */
    private suspend fun awaitProxyNodesReady(spec: RuntimeSpec) {
        var lastCount = -1
        var stableRounds = 0
        repeat(PROXY_NODES_READY_MAX_POLLS) { attempt ->
            ensureNotInterrupted(spec)
            val count = runCatching { resolveRuntimeProxyGroups(excludeNotSelectable = false) }
                .getOrDefault(emptyList())
                .sumOf { group ->
                    group.proxies.count { proxy ->
                        !proxy.isGroup &&
                            proxy.type != Proxy.Type.Direct &&
                            proxy.type != Proxy.Type.Reject &&
                            proxy.type != Proxy.Type.RejectDrop
                    }
                }
            if (attempt > 0 && count > 0 && count == lastCount) {
                stableRounds++
                if (stableRounds >= 2) return
            } else {
                stableRounds = 0
            }
            lastCount = count
            if (attempt < PROXY_NODES_READY_MAX_POLLS - 1) {
                delay(PROXY_NODES_READY_DELAY_MS)
            }
        }
    }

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
        if (environmentGuardJob == null) {
            environmentGuardJob =
                scope.launch {
                    // 先同步一轮强隔离状态：守护留下的防火墙规则要尽快按当前绑定状态恢复或保留。
                    runCatching {
                            syncIsolationPrivileges(
                                AppBindingStore.load(host.context.appContextOrSelf.filesDir),
                            )
                        }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            Timber.w(error, "isolation privilege sync failed")
                        }
                    delay(ENVIRONMENT_GUARD_INITIAL_DELAY_MS)
                    while (isActive) {
                        runCatching { checkEnvironmentGuards() }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                                Timber.w(error, "environment guard check failed")
                            }
                        delay(ENVIRONMENT_GUARD_INTERVAL_MS)
                    }
                }
        }
        if (modeGuardJob == null) {
            modeGuardJob =
                scope.launch {
                    while (isActive) {
                        delay(MODE_GUARD_INTERVAL_MS)
                        runCatching { restoreRuleModeIfNeeded() }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                                Timber.w(error, "mode guard check failed")
                            }
                    }
                }
        }
    }

    /** 隔离只在规则模式下成立：模式被切走后尽快切回，不等 60 秒的环境监视周期。 */
    private fun restoreRuleModeIfNeeded() {
        if (currentSnapshot.phase != RuntimePhase.Running) return
        val filesDir = host.context.appContextOrSelf.filesDir
        if (AppBindingStore.load(filesDir).none { it.enabled }) return
        val liveMode = runCatching { Clash.queryTunnelState().mode }.getOrNull()
        if (liveMode != null && liveMode != TunnelState.Mode.Rule) {
            runCatching { Clash.patchTunnelMode(TunnelState.Mode.Rule) }
            currentSpec?.let { startupLog(it, "mode guard restored rule mode") }
        }
    }

    private fun stopObservers() {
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
     * App isolation environment guard: for every enabled binding with a captured baseline,
     * re-resolve the bound node's endpoint host and compare IP/ASN against the baseline. Any
     * drift trips the guard — the binding is persisted as tripped, its live connections are
     * closed at once, and the config reloads with the binding compiled to REJECT — so the bound
     * app stops the moment its environment changes instead of continuing on a new IP/operator.
     * Probe failures (offline, DNS hiccup) keep the previous state and never trip the guard.
     */
    private suspend fun checkEnvironmentGuards() {
        val spec = currentSpec ?: return
        if (currentSnapshot.phase != RuntimePhase.Running) return
        val filesDir = host.context.appContextOrSelf.filesDir
        val allBindings = AppBindingStore.load(filesDir)
        val enabled = allBindings.filter { it.enabled }
        if (enabled.isEmpty()) {
            syncIsolationPrivileges(allBindings)
            return
        }
        // 隔离只在规则模式下成立：模式被切到全局/直连时立即切回规则模式。
        val liveMode = runCatching { Clash.queryTunnelState().mode }.getOrNull()
        if (liveMode != null && liveMode != TunnelState.Mode.Rule) {
            runCatching { Clash.patchTunnelMode(TunnelState.Mode.Rule) }
            startupLog(spec, "environment guard restored rule mode")
        }
        val trippedPackages = mutableSetOf<String>()
        val updatedByPackage = mutableMapOf<String, com.suanran.dreambox.core.util.AppBinding>()
        var baselineAdopted = false
        for ((index, binding) in enabled.withIndex()) {
            if (binding.guardTripped) continue
            var current = binding
            // 真实出口探针：经绑定节点的探针入站请求 IP 回显，比对落地 IP/ASN。
            val exitIp =
                withContext(Dispatchers.IO) {
                    EnvironmentProbe.probeExitIpViaSocks(
                        AppBindingOverride.probePort(index),
                        AppBindingOverride.probeCredentials(filesDir).first,
                        AppBindingOverride.probeCredentials(filesDir).second,
                    )
                }
            if (exitIp != null) {
                if (current.baselineExitIp.isBlank()) {
                    val exitAsn =
                        withContext(Dispatchers.IO) { EnvironmentProbe.lookupAsn(exitIp) }
                    current = current.copy(baselineExitIp = exitIp, baselineExitAsn = exitAsn)
                    updatedByPackage[current.packageName] = current
                    baselineAdopted = true
                    startupLog(
                        spec,
                        "environment guard adopted exit baseline: ${current.packageName} $exitIp/$exitAsn",
                    )
                } else {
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
            if (current.baselineIp.isBlank()) continue
            val hostName = current.baselineEndpoint.substringBefore('|')
            if (hostName.isBlank()) continue
            val ip =
                withContext(Dispatchers.IO) { EnvironmentProbe.resolveHostIp(hostName) }
                    ?: continue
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
            }
        }
        val effectiveBindings = allBindings.map { updatedByPackage[it.packageName] ?: it }
        if (updatedByPackage.isNotEmpty()) {
            AppBindingStore.save(filesDir, effectiveBindings)
        }
        syncIsolationPrivileges(effectiveBindings)
        if (trippedPackages.isEmpty()) return
        AppBindingOverride.materialize(filesDir, File(spec.profileDir), ServiceStore().allowIpv6)
        ToolboxEvents.record(
            host.context,
            "isolation",
            "隔离熔断",
            trippedPackages.joinToString("、"),
        )
        // 工具箱云通知：隔离熔断。
        scope.launch {
            CloudNotifyStore.push(
                host.context,
                CloudNotifyStore.Kind.ISOLATION,
                "隔离熔断",
                trippedPackages.joinToString("、"),
            )
        }
        closeBoundConnections(trippedPackages)
        reload(spec)
        closeBoundConnections(trippedPackages)
    }

    /**
     * 强隔离同步：启用绑定常驻内核规则（root 下只放行 TUN 出口，进程被杀与 TUN 切换都不
     * 出现直连空窗）；root 不可用时退回触发式系统防火墙（已触发绑定全断）。解绑/停用后
     * 撤掉对应 UID 的常驻规则；开了触发强停则对新触发的绑定强停一次。
     */
    private suspend fun syncIsolationPrivileges(bindings: List<AppBinding>) {
        if (currentSnapshot.phase != RuntimePhase.Running) return
        val context = host.context.appContextOrSelf
        val desired = bindings.filter { it.enabled && it.guardTripped }
        val desiredPackages = desired.map { it.packageName }.toSet()
        val byPackage = bindings.associateBy { it.packageName }
        val enabledBindings = bindings.filter { it.enabled }
        val residentUids = mutableSetOf<Int>()
        for (binding in enabledBindings) {
            val uids = AppBindingUids.resolveUids(context, binding)
            residentUids += uids
            var rootResidentOk = uids.isNotEmpty()
            for (uid in uids) {
                if (!IsolationPrivilegedActions.setUidTunOnly(uid, enabled = true)) {
                    rootResidentOk = false
                }
                // 清掉旧版触发式全断规则，常驻规则已覆盖其作用且不抢守护的快速失败。
                IsolationPrivilegedActions.clearUidNetworkingBlocks(context, uid)
            }
            if (!rootResidentOk && binding.guardTripped) {
                for (uid in uids) {
                    IsolationPrivilegedActions.setUidNetworkingBlocked(context, uid, blocked = true)
                }
            }
        }
        val previousResidentUids = AppBindingStore.loadResidentUids(context.filesDir)
        for (uid in previousResidentUids) {
            if (uid in residentUids) continue
            IsolationPrivilegedActions.setUidTunOnly(uid, enabled = false)
            IsolationPrivilegedActions.clearUidNetworkingBlocks(context, uid)
        }
        AppBindingStore.saveResidentUids(context.filesDir, residentUids.toList())
        if (AppBindingStore.loadForceStopOnTrip(context.filesDir)) {
            for (binding in desired) {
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

    /** Closes live connections belonging to tripped bindings so the stop is immediate. */
    private fun closeBoundConnections(packages: Set<String>) {
        val connections =
            runCatching { Clash.queryConnections().connections }.getOrDefault(emptyList())
        val trippedGroups =
            AppBindingStore.load(host.context.appContextOrSelf.filesDir)
                .filter { it.enabled }
                .mapIndexedNotNull { index, binding ->
                    if (binding.packageName in packages) "__appbind_$index" else null
                }
                .toSet()
        for (connection in connections) {
            val viaBindingGroup = connection.chains.any { it in trippedGroups }
            val process =
                connection.metadata["process"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val packageName =
                connection.metadata["packageName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (viaBindingGroup || process in packages || packageName in packages) {
                runCatching { Clash.closeConnection(connection.id) }
            }
        }
    }

    private fun notifyCurrentTimeZone() {
        val timeZone = TimeZone.getDefault()
        Clash.notifyTimeZoneChanged(timeZone.id, timeZone.rawOffset / 1000)
    }

    private fun claimCoreAndTeardownPrevious() {
        coreOwner = this
        teardownCore()
    }

    private fun teardownTransportAndCore() {
        runCatching { transport.stop() }
        teardownCore()
    }

    private fun teardownCore() {
        // The Go core is process-wide but SessionRuntime instances are per-service. During a
        // service handover the replacement session claims ownership first; a late teardown
        // from the outgoing session (async destroy) must not kill the live core underneath it.
        val owner = coreOwner
        if (owner !== this && owner != null) return
        coreOwner = null
        // The compiled tun package lists mirror the loaded config; drop them with the core so a
        // stale profile's lists never drive per-app routing in the next session.
        CompiledTunPackages.clear()
        // 清除过时的流量数据，以便下一次会话的通知从零开始，而不是继承上一次会话的最后数值。
        TrafficPushHub.reset()
        runCatching { Clash.stopTun() }
        runCatching { Clash.stopRootTun() }
        runCatching { Clash.stopHttp() }
        runCatching { Clash.reset() }
    }

    private suspend fun refreshRuntimeSnapshot() {
        if (
            currentSnapshot.phase != RuntimePhase.Running &&
                currentSnapshot.phase != RuntimePhase.Starting
        ) {
            queryCache.clear()
            return
        }

        val providers = runCatching { Clash.queryProviders() }.getOrDefault(emptyList())
        val proxyGroups =
            runCatching { resolveRuntimeProxyGroups(excludeNotSelectable = false) }
                .getOrDefault(emptyList())
        val trafficNow = runCatching { Clash.queryTrafficNow() }.getOrDefault(0L)
        val trafficTotal = runCatching { Clash.queryTrafficTotal() }.getOrDefault(0L)
        queryCache.replace(
            providers = providers,
            proxyGroups = proxyGroups,
            trafficNow = trafficNow,
            trafficTotal = trafficTotal,
        )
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
            currentSnapshot = next.copy(running = next.phase.running)
            host.onSnapshotChanged(currentSnapshot)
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

    private fun ensureNotInterrupted(spec: RuntimeSpec) {
        val reason = interruptReason ?: return
        startupLog(spec, "session: interrupted reason=$reason")
        throw RuntimeInterruptedException(reason)
    }

    private fun clearInterruptRequest() {
        interruptReason = null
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
        // 1.207：0 节点不算就绪后，慢订阅要等更久——30 轮 × 300ms ≈ 9 秒上限。
        private const val PROXY_NODES_READY_MAX_POLLS = 30
        private const val PROXY_NODES_READY_DELAY_MS = 300L
        private const val ENVIRONMENT_GUARD_INITIAL_DELAY_MS = 20_000L
        private const val ENVIRONMENT_GUARD_INTERVAL_MS = 60_000L
        private const val MODE_GUARD_INTERVAL_MS = 5_000L

        /** The session instance currently owning the process-wide Go core. */
        @Volatile private var coreOwner: SessionRuntime? = null
    }

    private class RuntimeInterruptedException(message: String) : CancellationException(message)
}
