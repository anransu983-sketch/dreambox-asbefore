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

package com.suanran.dreambox.runtime.client.root

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry
import com.suanran.dreambox.runtime.api.root.RootTunBindingContract
import com.suanran.dreambox.runtime.api.root.RootTunLogChunk
import com.suanran.dreambox.runtime.api.root.RootTunOperationResult
import com.suanran.dreambox.runtime.api.root.RootTunStartRequest
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.api.root.rootTunDecode
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.service.root.IRootTunService
import com.suanran.dreambox.service.root.IRootTunStateObserver
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

object RootTunController {
    // B-40: resolve contracts lazily on each access instead of requireNotNull
    // in object init. Touching this object before registration used to throw
    // ExceptionInInitializerError and poison the class for the whole process;
    // now it fails explicitly per call and recovers once registration lands.
    private val binding: RootTunBindingContract
        get() {
            val resolved = RuntimeServiceContractRegistry.rootTunBinding
                ?: throw IllegalStateException(
                    "RootTunBindingContract not registered in RuntimeServiceContractRegistry"
                )
            ensureObserverHooks(resolved)
            return resolved
        }

    private val rootTunForegroundService
        get() = RuntimeServiceContractRegistry.rootTunForegroundService
            ?: throw IllegalStateException(
                "RootTunForegroundServiceContract not registered in RuntimeServiceContractRegistry"
            )

    /** Mode of the most recent start request, so reload keeps Ebpf (B-40). */
    @Volatile private var lastStartMode: RunMode = RunMode.Tun

    /**
     * Receives root-pushed status over the AIDL channel and freshens the in-process
     * [RootTunStatusFlow], replacing the old shared-MMKV polling.
     */
    private val stateObserver =
        object : IRootTunStateObserver.Stub() {
            override fun onStatusChanged(statusJson: String) {
                runCatching {
                    RootTunStatusFlow.update(rootTunDecode<RootTunStatus>(statusJson))
                }
            }
        }

    // The binding instance can be replaced when contracts re-register; track
    // which instance already carries our observer hooks and re-arm on change.
    private val observerHooksLock = Any()
    private var observerHooksBinding: RootTunBindingContract? = null

    private fun ensureObserverHooks(resolved: RootTunBindingContract) {
        synchronized(observerHooksLock) {
            if (observerHooksBinding === resolved) return
            resolved.afterBind { service ->
                runCatching { (service as IRootTunService).registerStateObserver(stateObserver) }
            }
            resolved.beforeUnbind { service ->
                runCatching { (service as IRootTunService).unregisterStateObserver(stateObserver) }
            }
            observerHooksBinding = resolved
        }
    }

    private suspend fun <T> remoteCall(
        context: Context,
        onBinderFailure: (() -> T)? = null,
        block: (IRootTunService) -> T,
    ): T = binding.remoteCall(context, onBinderFailure) { binder ->
        @Suppress("UNCHECKED_CAST")
        block(binder as IRootTunService)
    }

    /**
     * Query-if-running (D-20): read-only queries must not bind, because
     * binding launches the root process — a poll after stop would resurrect
     * it as an idle orphan. No live process yields [fallback] (not-running /
     * empty) instead. Start/stop/reload/patch keep [remoteCall].
     */
    private suspend fun <T> queryCall(
        context: Context,
        fallback: () -> T,
        block: (IRootTunService) -> T,
    ): T = binding.queryCall(context, fallback) { binder ->
        @Suppress("UNCHECKED_CAST")
        block(binder as IRootTunService)
    }

    private suspend fun bind(context: Context): IRootTunService =
        binding.bind(context) as IRootTunService

    private suspend fun disconnect() = binding.disconnect()

    private fun cachedBinder(context: Context): IRootTunService? =
        binding.cachedBinder(context) as? IRootTunService

    private fun createIntent(context: Context): Intent = binding.createIntent(context)

    /**
     * Root TUN 不经 VpnService 建立，不会像 VpnService 模式那样在主 TUN 建立时
     * 自动替换隔离守护的 VPN 接口；启动成功后显式停守护，否则守护 VPN 网络会
     * 一直挂着被应用查到。常驻链不随守护退出撤销（有启用绑定时），停守护不开直连空窗。
     * 守护服务在 service 模块，用组件名停止避免模块依赖。
     */
    private fun stopIsolationGuard(context: Context) {
        runCatching {
            context.stopService(
                Intent().setComponent(
                    android.content.ComponentName(
                        context.packageName,
                        "com.suanran.dreambox.runtime.service.android.IsolationGuardService",
                    ),
                ),
            )
        }
    }

    /** Forwards the main-process startup trace into the root process's single log file. */
    private suspend fun flushStartupTrace(context: Context, lines: List<String>) {
        if (lines.isEmpty()) return
        val appContext = context.appContextOrSelf
        // NonCancellable: this runs from finally blocks, including on
        // cancellation, and must not replace the original exception.
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { (binding.cachedBinder(appContext) as? IRootTunService)?.appendStartupLog(lines.joinToString("\n")) }
        }
    }

    suspend fun start(context: Context, mode: RunMode = RunMode.Tun): RootTunOperationResult {
        val appContext = context.appContextOrSelf
        val mode =
            if (
                mode == RunMode.Ebpf &&
                    !com.suanran.dreambox.core.kernel.KernelManager.isEbpfKernelActive(appContext)
            ) {
                RunMode.Tun
            } else {
                mode
            }
        val trace = mutableListOf<String>()
        val startAt = System.currentTimeMillis()

        // B-40: remember the effective mode before launching so a later
        // reload (or a cancelled start that still succeeded root-side)
        // retains Ebpf instead of silently downgrading to Tun.
        lastStartMode = mode
        val request = RootTunStartRequest(source = "controller.start", mode = mode)
        trace += "ROOT_TUN controller: prepare=${System.currentTimeMillis() - startAt}ms"
        val foregroundStartAt = System.currentTimeMillis()
        val current = RootTunStatusFlow.current(appContext)
        RootTunStatusFlow.update(
            current.copy(
                state = RuntimePhase.Starting,
                running = true,
                runtimeReady = false,
                controllerReady = true,
                startedAt = startAt,
                lastError = null,
            )
        )
        try {
            rootTunForegroundService.start(appContext)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            // B-40: foreground-service start rejected (or contract missing)
            // must not leave the optimistic Starting state behind.
            val message = error.message ?: "RootTun foreground service start failed"
            trace +=
                "ROOT_TUN controller: fgService failed=${System.currentTimeMillis() - foregroundStartAt}ms error=$message"
            RootTunStatusFlow.markIdle(message)
            flushStartupTrace(appContext, trace)
            return RootTunOperationResult(success = false, error = message)
        }
        trace += "ROOT_TUN controller: fgService=${System.currentTimeMillis() - foregroundStartAt}ms"
        return start(appContext, request, trace, startAt)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun start(
        context: Context,
        request: RootTunStartRequest,
        trace: MutableList<String>,
        startedAt: Long,
    ): RootTunOperationResult {
        val appContext = context.appContextOrSelf
        val remoteStartAt = System.currentTimeMillis()
        try {
            val result =
                runCatching {
                        remoteCall(context) { service ->
                            val resultJson = service.startRootTun(rootTunEncode(request))
                            rootTunDecode<RootTunOperationResult>(resultJson)
                        }
                    }
                    .getOrElse { error ->
                        trace +=
                            "ROOT_TUN controller: total=${System.currentTimeMillis() - startedAt}ms failed=${error.message}"
                        // B-39: cancellation is not failure. The blocking binder
                        // call cannot cancel a start already executing root-side,
                        // so rolling back here races a possibly-successful start
                        // and tears the session down. Leave the Starting state
                        // for bootstrap/reconcile to resolve against live status.
                        if (error is CancellationException) throw error
                        rollbackFailedStart(
                            context = appContext,
                            error = error.message ?: "RootTun start failed",
                        )
                        return RootTunOperationResult(
                            success = false,
                            error = error.message ?: "RootTun start failed",
                        )
                    }
            trace += "ROOT_TUN controller: remoteStart=${System.currentTimeMillis() - remoteStartAt}ms"
            if (!result.success) {
                rollbackFailedStart(
                    context = appContext,
                    error = result.error ?: "RootTun start failed",
                )
                trace += "ROOT_TUN controller: total=${System.currentTimeMillis() - startedAt}ms"
                return result
            }

            return try {
                runCatching { RootTunStatusFlow.update(queryStatus(context)) }
                stopIsolationGuard(appContext)
                trace += "ROOT_TUN controller: total=${System.currentTimeMillis() - startedAt}ms"
                result
            } catch (error: Throwable) {
                // B-39: the root-side start already succeeded; cancellation
                // here must not roll it back.
                if (error is CancellationException) throw error
                // fault barrier: post-start status sync spans binder/root process; any failure
                // must roll the session back instead of leaving a half-started RootTun.
                val rollbackResult =
                    withContext(Dispatchers.IO) {
                        runCatching {
                                val resultJson = bind(context).stopRootTun()
                                rootTunDecode<RootTunOperationResult>(resultJson)
                            }
                            .getOrNull()
                    }
                runCatching { rootTunForegroundService.stop(appContext) }
                runCatching { RootService.stop(createIntent(appContext)) }
                runCatching { disconnect() }

                val message = buildString {
                    append(error.message ?: "failed to start RootTun foreground service")
                    rollbackResult
                        ?.error
                        ?.takeIf { it.isNotBlank() }
                        ?.let { append(" | rollback: ").append(it) }
                }
                trace +=
                    "ROOT_TUN controller: total=${System.currentTimeMillis() - startedAt}ms failed=$message"
                RootTunStatusFlow.markIdle(message)
                RootTunOperationResult(success = false, error = message)
            }
        } finally {
            flushStartupTrace(appContext, trace)
        }
    }

    suspend fun reload(context: Context, mode: RunMode? = null): RootTunOperationResult {
        if (!isRuntimeActive(context)) {
            return RootTunOperationResult(success = true)
        }

        val appContext = context.appContextOrSelf
        val trace = mutableListOf<String>()
        val currentStatus = RootTunStatusFlow.current(appContext)
        // B-40: default to the mode the session was started with so an Ebpf
        // session is not downgraded to Tun by a configuration reload.
        val effectiveMode = mode ?: lastStartMode
        val request = RootTunStartRequest(source = "controller.reload", mode = effectiveMode)
        trace +=
            "ROOT_TUN controller: reload request currentTransport=${currentStatus.transportFingerprint}"

        try {
            val result =
                runCatching {
                        remoteCall(appContext) { service ->
                            trace += "ROOT_TUN controller: reload branch=service"
                            val resultJson =
                                service.reloadActiveProfile(rootTunEncode(request))
                            rootTunDecode<RootTunOperationResult>(resultJson)
                        }
                    }
                    .getOrElse { error ->
                        // B-39: never convert cancellation into a failure
                        // result; the scheduler would retry a reload the
                        // caller already abandoned and tear the session down.
                        if (error is CancellationException) throw error
                        return RootTunOperationResult(
                            success = false,
                            error = error.message ?: "RootTun reload failed",
                        )
                    }
            if (result.success) {
                runCatching { RootTunStatusFlow.update(queryStatus(appContext)) }
            }
            return result
        } finally {
            flushStartupTrace(appContext, trace)
        }
    }

    suspend fun stop(context: Context): RootTunOperationResult {
        val appContext = context.appContextOrSelf
        if (!isRuntimeActive(appContext)) {
            // B-38: an idle-looking status flow may just be stale while the
            // root process still owns the TUN. Verify against the live root
            // status before reporting success; if the state cannot be seen,
            // fail explicitly instead of pretending the session stopped.
            val liveStatus = try {
                queryStatus(appContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return RootTunOperationResult(
                    success = false,
                    error = "RootTun stop unverified: live status unavailable " +
                        "(${error.message ?: error.javaClass.simpleName})",
                )
            }
            if (!liveStatus.state.isActiveOrStopping && !liveStatus.runtimeReady) {
                runCatching { disconnect() }
                return RootTunOperationResult(success = true)
            }
            // Live status says a session is still up: fall through and stop it.
        }

        val result = try {
            remoteCall(
                context = appContext,
                // B-38: a binder failure means the stop did not verifiably
                // happen; report failure, not success.
                onBinderFailure = {
                    RootTunOperationResult(
                        success = false,
                        error = "RootTun stop failed: binder connection lost",
                    )
                },
            ) { service ->
                val resultJson = service.stopRootTun()
                rootTunDecode<RootTunOperationResult>(resultJson)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            RootTunOperationResult(
                success = false,
                error = error.message ?: "RootTun stop failed",
            )
        }
        // B-38: only drop the control channel after a verified stop; on
        // failure keep it so the stop can be retried.
        if (result.success) {
            runCatching { disconnect() }
        }
        return result
    }

    suspend fun requestStop(context: Context) {
        if (!isRuntimeActive(context)) return
        var delivered = false
        try {
            // queryCall, not remoteCall: a stale-active status with the
            // process already dead must not relaunch root just to stop it.
            queryCall(
                context = context,
                fallback = {
                    timber.log.Timber.w(
                        "RootTun requestStop not delivered: no live root process"
                    )
                },
            ) { service ->
                service.requestStop()
                delivered = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            timber.log.Timber.w(error, "RootTun requestStop failed")
        }
        if (delivered) {
            runCatching { disconnect() }
        }
    }

    suspend fun queryStatus(context: Context): RootTunStatus =
        queryCall(context, fallback = { RootTunStatus() }) { service ->
            val statusJson = service.queryStatus()
            rootTunDecode<RootTunStatus>(statusJson)
        }

    suspend fun queryTunnelState(context: Context): TunnelState =
        queryCall(context, fallback = { TunnelState(TunnelState.Mode.Rule) }) { service ->
            rootTunDecode<TunnelState>(service.queryTunnelStateJson())
        }

    suspend fun queryTrafficNow(context: Context): Long =
        queryCall(context, fallback = { 0L }) { service -> service.queryTrafficNow() }

    suspend fun queryTrafficTotal(context: Context): Long =
        queryCall(context, fallback = { 0L }) { service -> service.queryTrafficTotal() }

    suspend fun queryConnections(context: Context): ConnectionSnapshot =
        queryCall(context, fallback = { ConnectionSnapshot() }) { service ->
            rootTunDecode<ConnectionSnapshot>(service.queryConnectionsJson())
        }

    suspend fun queryConnectionsOverview(context: Context): ConnectionOverviewSnapshot =
        queryCall(context, fallback = { ConnectionOverviewSnapshot() }) { service ->
            rootTunDecode<ConnectionOverviewSnapshot>(service.queryConnectionsOverviewJson())
        }

    suspend fun queryProxyGroupNames(
        context: Context,
        excludeNotSelectable: Boolean,
    ): List<String> =
        queryCall(context, fallback = { emptyList() }) { service ->
            rootTunDecode<List<String>>(service.queryProxyGroupNamesJson(excludeNotSelectable))
        }

    suspend fun queryAllProxyGroups(
        context: Context,
        excludeNotSelectable: Boolean,
    ): List<ProxyGroup> =
        queryCall(context, fallback = { emptyList() }) { service ->
            rootTunDecode<List<ProxyGroup>>(service.queryAllProxyGroupsJson(excludeNotSelectable))
        }

    suspend fun queryProxyGroup(context: Context, name: String, sort: ProxySort): ProxyGroup =
        queryCall(
            context,
            fallback = {
                ProxyGroup(name = name, type = Proxy.Type.Unknown, proxies = emptyList(), now = "")
            },
        ) { service ->
            val raw =
                service.queryProxyGroupJson(name, sort.name)
                    ?: error("proxy group not found: $name")
            rootTunDecode<ProxyGroup>(raw)
        }

    suspend fun queryProviders(context: Context): List<Provider> =
        queryCall(context, fallback = { emptyList() }) { service ->
            rootTunDecode<List<Provider>>(service.queryProvidersJson())
        }

    suspend fun patchSelector(context: Context, group: String, name: String): Boolean =
        remoteCall(context) { service -> service.patchSelector(group, name) }

    suspend fun patchForceSelector(context: Context, group: String, name: String): Boolean =
        remoteCall(context) { service -> service.patchForceSelector(group, name) }

    suspend fun closeConnection(context: Context, id: String): Boolean =
        queryCall(context, fallback = { false }) { service -> service.closeConnection(id) }

    suspend fun closeAllConnections(context: Context) {
        queryCall(context, fallback = { Unit }) { service -> service.closeAllConnections() }
    }

    suspend fun healthCheck(context: Context, group: String) {
        val error = remoteCall(context) { service -> service.healthCheck(group) }
        if (!error.isNullOrBlank()) {
            error(error)
        }
    }

    suspend fun healthCheckProxy(context: Context, group: String, proxyName: String): String =
        remoteCall(context) { service -> service.healthCheckProxy(group, proxyName) }

    suspend fun updateProvider(context: Context, type: Provider.Type, name: String) {
        val error = remoteCall(context) { service -> service.updateProvider(type.name, name) }
        if (!error.isNullOrBlank()) {
            error(error)
        }
    }

    suspend fun queryRecentLogs(context: Context, sinceSeq: Long): RootTunLogChunk =
        // Keep the caller's cursor: no process means no new lines, not a reset.
        queryCall(context, fallback = { RootTunLogChunk(nextSeq = sinceSeq) }) { service ->
            val raw = service.queryRecentLogsJson(sinceSeq)
            rootTunDecode<RootTunLogChunk>(raw)
        }

    private fun isRuntimeActive(context: Context): Boolean {
        // Binding contract may be unregistered (B-40); treat as no binder
        // instead of throwing out of a status probe.
        runCatching { cachedBinder(context) }.getOrNull()?.let {
            return true
        }
        val status = RootTunStatusFlow.current(context)
        return status.state.isActiveOrStopping || status.runtimeReady
    }

    private suspend fun rollbackFailedStart(
        context: Context,
        error: String,
    ) {
        RootTunStatusFlow.markIdle(error)
        runCatching { rootTunForegroundService.stop(context) }
        runCatching { RootService.stop(createIntent(context)) }
        runCatching { disconnect() }
    }
}
