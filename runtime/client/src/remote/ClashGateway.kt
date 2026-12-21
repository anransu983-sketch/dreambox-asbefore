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

package com.suanran.dreambox.runtime.client.remote

import android.content.Context
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.ProviderList
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.PollingTimers
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.core.util.CloudNotifyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.throttleByScene
import com.suanran.dreambox.runtime.api.contract.AppScreenState
import com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry
import com.suanran.dreambox.runtime.api.remote.IClashManager
import com.suanran.dreambox.runtime.api.remote.ILogObserver
import com.suanran.dreambox.runtime.api.root.RootTunRuntimeRecoveryContract
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.api.root.rootTunDecode
import com.suanran.dreambox.runtime.api.session.LocalRuntimeSessionHelpers
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.api.session.SpecMode
import com.suanran.dreambox.runtime.client.manager.parseDelayMillis
import com.suanran.dreambox.runtime.client.root.RootTunController
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import timber.log.Timber
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Single gateway for the mihomo control surface. Dispatches between the remote External Controller,
 * the root runtime, and the in-process local core, with the local branch driving [Clash] (and the
 * proxy-group resolver) directly — there is no separate `ClashManager` delegation layer.
 */
class ClashGateway(
    context: Context,
    private val remote: IClashManager,
    private val isRemoteControllerActive: () -> Boolean,
    private val sessionHelpers: LocalRuntimeSessionHelpers =
        requireNotNull(RuntimeServiceContractRegistry.localRuntimeSessionHelpers) {
            "LocalRuntimeSessionHelpers not registered in RuntimeServiceContractRegistry"
        },
    private val rootTunRecovery: RootTunRuntimeRecoveryContract =
        requireNotNull(RuntimeServiceContractRegistry.rootTunRuntimeRecovery) {
            "RootTunRuntimeRecoveryContract not registered in RuntimeServiceContractRegistry"
        },
) : IClashManager {
    private val appContext = context.appContextOrSelf
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val networkSettings = MMKV.mmkvWithID("network_settings", MMKV.MULTI_PROCESS_MODE)

    /**
     * Log-observer state (B-31). Local (logcat), root (polling) and remote
     * (HTTP stream) subscriptions are mutually exclusive: every
     * [setLogObserver] call tears down all three before installing the new
     * one. [logGeneration] identifies the current subscription so a stale
     * job's finally block can only unsubscribe its own generation, never a
     * newer subscription installed after it.
     */
    private val logLock = Any()

    @Volatile
    private var logGeneration = 0L

    @Volatile
    private var closed = false
    private var rootLogJob: Job? = null
    private var localLogJob: Job? = null
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    private fun useRemote(): Boolean = isRemoteControllerActive()

    /**
     * Records a successful user selection in local memory (B-29). A persist
     * failure must never turn an already-applied selection into a reported
     * failure (which would make callers retry / misjudge the switch), so it
     * is logged and swallowed here; cancellation still propagates.
     *
     * Note: the current [LocalRuntimeSessionHelpers] implementation gates on
     * the local service running and (for force-pin) queries the local core,
     * so in pure remote mode this call may still no-op until the service
     * layer offers a persist path that does not depend on the local core.
     */
    private fun persistSelectionSafely(force: Boolean, group: String, name: String) {
        try {
            if (force) {
                sessionHelpers.persistForcePinnedSelection(group, name)
            } else {
                sessionHelpers.persistManualSelection(group, name)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(
                error,
                "Failed to persist %s selection %s -> %s",
                if (force) "force-pinned" else "manual",
                group,
                name,
            )
        }
    }

    override suspend fun queryTunnelState(): TunnelState =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.queryTunnelState() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryTunnelState(appContext) } },
            remoteCall = { remote.queryTunnelState() },
        )

    override suspend fun queryTrafficNow(): Long =
        dispatchSuspend(
            localCall = { if (!sessionHelpers.serviceRunning) 0L else withContext(Dispatchers.IO) { Clash.queryTrafficNow() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryTrafficNow(appContext) } },
            remoteCall = { remote.queryTrafficNow() },
        )

    override suspend fun queryTrafficTotal(): Long =
        dispatchSuspend(
            localCall = { if (!sessionHelpers.serviceRunning) 0L else withContext(Dispatchers.IO) { Clash.queryTrafficTotal() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryTrafficTotal(appContext) } },
            remoteCall = { remote.queryTrafficTotal() },
        )

    override suspend fun queryConnections(): ConnectionSnapshot =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.queryConnections() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryConnections(appContext) } },
            remoteCall = { remote.queryConnections() },
        )

    override suspend fun queryConnectionsOverview(): ConnectionOverviewSnapshot =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.queryConnectionsOverview() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryConnectionsOverview(appContext) } },
            remoteCall = { remote.queryConnectionsOverview() },
        )

    // B-28: the root AIDL (IRootTunService) has no queryRules / setRuleDisabled /
    // patchTunnelMode methods. The root branches below must NOT fall through to
    // the in-process Clash core: in RootTun mode that core has not loaded the
    // running configuration, so it would report empty/stale rules and fake
    // success for changes that never reached the root kernel. Fail explicitly
    // until the AIDL + root service grow these operations.
    override suspend fun queryRules(): List<RuntimeRule> =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.queryRules() } },
            rootCall = {
                Timber.w("queryRules is not supported on the RootTun backend (no AIDL method)")
                throw UnsupportedOperationException(
                    "queryRules is not supported on the RootTun backend"
                )
            },
            remoteCall = { remote.queryRules() },
        )

    override suspend fun setRuleDisabled(index: Int, disabled: Boolean): Boolean =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.setRuleDisabled(index, disabled) } },
            rootCall = {
                Timber.w("setRuleDisabled is not supported on the RootTun backend (no AIDL method)")
                false
            },
            remoteCall = { remote.setRuleDisabled(index, disabled) },
        )

    override suspend fun queryProfileProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        if (useRemote()) return remote.queryProfileProxyGroupNames(excludeNotSelectable)
        return localQueryProfileProxyGroups(excludeNotSelectable).map(ProxyGroup::name)
    }

    override suspend fun queryProfileProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> {
        if (useRemote()) return remote.queryProfileProxyGroups(excludeNotSelectable)
        return localQueryProfileProxyGroups(excludeNotSelectable)
    }

    override suspend fun queryActiveProfileTunRouteExcludeAddress(): List<String> {
        if (useRemote()) return remote.queryActiveProfileTunRouteExcludeAddress()
        val profileUuid = sessionHelpers.activeProfileUuid ?: return emptyList()
        return sessionHelpers.previewTunRouteExcludeAddress(profileUuid)
    }

    override suspend fun queryAllProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> =
        dispatchSuspend(
            localCall = {
                withContext(Dispatchers.Default) {
                    val spec = activeRuntimeSpec() ?: return@withContext emptyList()
                    sessionHelpers.resolvedGroups(spec, excludeNotSelectable)
                }
            },
            rootCall = {
                withContext(Dispatchers.IO) {
                    RootTunController.queryAllProxyGroups(appContext, excludeNotSelectable)
                }
            },
            remoteCall = { remote.queryAllProxyGroups(excludeNotSelectable) },
        )

    override suspend fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> =
        dispatchSuspend(
            localCall = {
                withContext(Dispatchers.Default) {
                    val spec = activeRuntimeSpec() ?: return@withContext emptyList()
                    sessionHelpers.resolvedGroupNames(spec, excludeNotSelectable)
                }
            },
            rootCall = {
                withContext(Dispatchers.IO) { RootTunController.queryProxyGroupNames(appContext, excludeNotSelectable) }
            },
            remoteCall = { remote.queryProxyGroupNames(excludeNotSelectable) },
        )

    override suspend fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.queryGroup(name, proxySort) } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.queryProxyGroup(appContext, name, proxySort) } },
            remoteCall = { remote.queryProxyGroup(name, proxySort) },
        )

    override suspend fun queryProviders(): ProviderList {
        if (useRemote()) return remote.queryProviders()
        val providers =
            queryWithRuntimeSuspend(
                localCall = { withContext(Dispatchers.IO) { ProviderList(Clash.queryProviders()).toList() } },
                rootCall = { withContext(Dispatchers.IO) { RootTunController.queryProviders(appContext) } },
            )
        return ProviderList(providers)
    }

    override suspend fun patchTunnelMode(mode: TunnelState.Mode): Boolean =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.patchTunnelMode(mode) } },
            rootCall = {
                // See B-28 note on queryRules: no AIDL method, never fake it locally.
                Timber.w("patchTunnelMode is not supported on the RootTun backend (no AIDL method)")
                false
            },
            remoteCall = { remote.patchTunnelMode(mode) },
        )

    override suspend fun patchSelector(group: String, name: String): Boolean =
        dispatchSuspend(
            localCall = {
                withContext(Dispatchers.IO) { Clash.patchSelector(group, name) }
                    .also { patched -> if (patched) persistSelectionSafely(force = false, group, name) }
            },
            // Root process records the selection itself (SessionRuntime); do not double-record here.
            rootCall = { withContext(Dispatchers.IO) { RootTunController.patchSelector(appContext, group, name) } },
            // B-29: a remote selection must also land in local memory, or it is
            // lost when the backend restarts / the user switches back to local.
            remoteCall = {
                remote.patchSelector(group, name)
                    .also { patched -> if (patched) persistSelectionSafely(force = false, group, name) }
            },
        ).also { patched ->
            // 用户点选才到这里；启动恢复走 Clash.patchSelector 直调，不经过网关，不会误记。
            if (patched) {
                ToolboxEvents.record(appContext, "node", "切节点", "$group → $name")
            } else {
                // 工具箱云通知：切节点失败。
                ToolboxEvents.record(appContext, "node", "切节点失败", "$group → $name")
                scope.launch {
                    CloudNotifyStore.push(
                        appContext,
                        CloudNotifyStore.Kind.NODE,
                        "切节点失败",
                        "$group → $name",
                    )
                }
            }
        }

    override suspend fun patchForceSelector(group: String, name: String): Boolean =
        dispatchSuspend(
            localCall = {
                withContext(Dispatchers.IO) { Clash.patchForceSelector(group, name) }
                    .also { patched -> if (patched) persistSelectionSafely(force = true, group, name) }
            },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.patchForceSelector(appContext, group, name) } },
            remoteCall = {
                remote.patchForceSelector(group, name)
                    .also { patched -> if (patched) persistSelectionSafely(force = true, group, name) }
            },
        ).also { patched ->
            if (patched) {
                ToolboxEvents.record(appContext, "node", "切节点（强制）", "$group → $name")
            } else {
                ToolboxEvents.record(appContext, "node", "切节点失败（强制）", "$group → $name")
                scope.launch {
                    CloudNotifyStore.push(
                        appContext,
                        CloudNotifyStore.Kind.NODE,
                        "切节点失败",
                        "$group → $name（强制）",
                    )
                }
            }
        }

    override suspend fun closeConnection(id: String): Boolean =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.closeConnection(id) } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.closeConnection(appContext, id) } },
            remoteCall = { remote.closeConnection(id) },
        )

    override suspend fun closeAllConnections() =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.closeAllConnections() } },
            rootCall = { withContext(Dispatchers.IO) { RootTunController.closeAllConnections(appContext) } },
            remoteCall = { remote.closeAllConnections() },
        )

    override suspend fun healthCheck(group: String) =
        dispatchSuspend(
            localCall = {
                Timber.d("ClashManager healthCheck: group=%s", group)
                withContext(Dispatchers.IO) { Clash.healthCheck(group).await() }
            },
            rootCall = { RootTunController.healthCheck(appContext, group) },
            remoteCall = { remote.healthCheck(group) },
        )

    override suspend fun healthCheckProxy(group: String, proxyName: String): Int =
        dispatchSuspend(
            localCall = {
                Timber.d("ClashManager healthCheckProxy: group=%s proxy=%s", group, proxyName)
                val json = withContext(Dispatchers.IO) { Clash.healthCheckProxy(proxyName).await() }
                parseDelayMillis(json)
            },
            rootCall = {
                val payload = RootTunController.healthCheckProxy(appContext, group, proxyName)
                parseDelayMillis(payload)
            },
            remoteCall = { remote.healthCheckProxy(group, proxyName) },
        )

    override suspend fun updateProvider(type: Provider.Type, name: String) =
        dispatchSuspend(
            localCall = { withContext(Dispatchers.IO) { Clash.updateProvider(type, name).await() } },
            rootCall = { RootTunController.updateProvider(appContext, type, name) },
            remoteCall = { remote.updateProvider(type, name) },
        )

    override suspend fun requestStop() =
        dispatchSuspend(
            localCall = {
                withContext(Dispatchers.IO) {
                    sessionHelpers.stopLocalServices(appContext.packageName)
                    Unit
                }
            },
            rootCall = { RootTunController.requestStop(appContext) },
            remoteCall = { remote.requestStop() },
        )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(logLock) {
            if (closed) {
                Timber.w("setLogObserver ignored: ClashGateway already closed")
                return
            }
            val generation = ++logGeneration
            // Mutual exclusion (B-31): whichever backend the new observer
            // targets, every previous subscription (local logcat, root
            // polling, remote stream) is torn down first. In particular,
            // switching to remote used to leave local/root subscriptions
            // running and double-delivering.
            tearDownLogSubscriptionsLocked()
            if (observer == null) return
            when {
                useRemote() -> remote.setLogObserver(observer)
                useRootRuntime() -> startRootLogPollingLocked(observer, generation)
                else -> startLocalLogObserverLocked(observer, generation)
            }
        }
    }

    /** Cancels root/local log jobs and clears the remote observer. Caller must hold [logLock]. */
    private fun tearDownLogSubscriptionsLocked() {
        rootLogJob?.cancel()
        rootLogJob = null
        localLogJob?.cancel()
        localLogJob = null
        val receiver = logReceiver
        logReceiver = null
        receiver?.cancel()
        if (receiver != null) {
            unsubscribeLogcatQuietly()
        }
        remote.setLogObserver(null)
    }

    private fun unsubscribeLogcatQuietly() {
        try {
            Clash.unsubscribeLogcat()
        } catch (error: Exception) {
            // Native core may not be ready (e.g. gateway closed before start).
            Timber.d(error, "unsubscribeLogcat failed")
        }
    }

    /** Caller must hold [logLock]. The polling sequence is per-job, never shared across generations. */
    private fun startRootLogPollingLocked(observer: ILogObserver, generation: Long) {
        rootLogJob = scope.launch {
            var seq = 0L
            PollingTimers.ticks(PollingTimerSpecs.RuntimeRootLogPolling)
                .throttleByScene(
                    screenOn = AppScreenState.screenOn,
                    appForeground = AppForegroundState.foreground,
                    backgroundIntervalMs = PollingTimerSpecs.RootLogPolling.BACKGROUND_INTERVAL_MS,
                    screenOffIntervalMs = PollingTimerSpecs.RootLogPolling.SCREEN_OFF_INTERVAL_MS,
                )
                .collect {
                    try {
                        val chunk = RootTunController.queryRecentLogs(appContext, seq)
                        // A newer observer/backend may have replaced this job
                        // while the binder call was in flight; drop stale items.
                        if (generation != logGeneration) return@collect
                        chunk.items.forEach { raw ->
                            observer.newItem(rootTunDecode<LogMessage>(raw))
                        }
                        seq = chunk.nextSeq
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Timber.d(error, "Root runtime log polling skipped")
                    }
                }
        }
    }

    /** In-process logcat subscription. Caller must hold [logLock]. */
    private fun startLocalLogObserverLocked(observer: ILogObserver, generation: Long) {
        val receiver = try {
            Clash.subscribeLogcat()
        } catch (error: Exception) {
            Timber.w(error, "subscribeLogcat failed; local log observer not installed")
            return
        }
        logReceiver = receiver
        localLogJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    observer.newItem(receiver.receive())
                }
            } catch (_: CancellationException) {
                // Normal teardown.
            } catch (error: Exception) {
                Timber.w(error, "Local log observer crashed")
            } finally {
                withContext(NonCancellable) {
                    receiver.cancel()
                    // Only this generation may unsubscribe (B-31): if a newer
                    // subscription already replaced this one, teardown has
                    // unsubscribed/re-subscribed already and this stale
                    // finally must not kill the new subscription.
                    synchronized(logLock) {
                        if (generation == logGeneration && logReceiver === receiver) {
                            logReceiver = null
                            localLogJob = null
                            unsubscribeLogcatQuietly()
                        }
                    }
                }
            }
        }
    }

    private suspend fun localQueryProfileProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> {
        val profileUuid = sessionHelpers.activeProfileUuid ?: return emptyList()
        val spec = when (configuredRunMode()) {
            RunMode.VpnService -> sessionHelpers.createSpec(SpecMode.Tun)
            RunMode.Tun -> sessionHelpers.createSpec(SpecMode.RootTun)
            RunMode.Ebpf -> sessionHelpers.createSpec(SpecMode.RootTun) // eBPF shares root daemon spec
        } ?: return emptyList()
        return sessionHelpers.resolvedGroups(spec, excludeNotSelectable, enrichLive = false)
    }

    private fun configuredRunMode(): RunMode {
        val raw =
            networkSettings.decodeString("runMode", RunMode.VpnService.name) ?: RunMode.VpnService.name
        return runCatching { RunMode.valueOf(raw) }.getOrDefault(RunMode.VpnService)
    }

    private fun activeRuntimeSpec(): RuntimeSpec? {
        val activeProfileUuid = sessionHelpers.activeProfileUuid ?: return null
        val spec = when (configuredRunMode()) {
            RunMode.VpnService -> sessionHelpers.createSpec(SpecMode.Tun)
            RunMode.Tun -> sessionHelpers.createSpec(SpecMode.RootTun)
            RunMode.Ebpf -> sessionHelpers.createSpec(SpecMode.RootTun) // eBPF shares root daemon spec
        }
        return spec?.takeIf { it.profileUuid == activeProfileUuid }
    }

    /**
     * Single backend decision source for this gateway (B-32): remote is
     * decided by the remote-controller store, root by the root status flow's
     * own [com.suanran.dreambox.runtime.api.root.RootTunStatus.isSessionActive].
     * Each dispatch evaluates this exactly once.
     *
     * Residual divergence: ProxyFacade's RuntimeBackendRouter instead keys
     * off the Facade snapshot owner, which this layer cannot see. Fully
     * unifying the two needs the Facade to inject an owner provider through
     * ServiceClient into this gateway (outside this file); until then, during
     * RootTun start/stop transitions the two layers can still disagree.
     */
    private fun useRootRuntime(): Boolean =
        RootTunStatusFlow.current(appContext).isSessionActive

    /** 当远程控制器激活时优先使用，否则通过 [queryWithRuntimeSuspend] 在根运行时和本地服务之间路由。 */
    private suspend inline fun <T> dispatchSuspend(
        crossinline localCall: suspend () -> T,
        crossinline rootCall: suspend () -> T,
        crossinline remoteCall: suspend () -> T,
    ): T {
        if (useRemote()) return remoteCall()
        return queryWithRuntimeSuspend({ localCall() }, { rootCall() })
    }

    private suspend inline fun <T> queryWithRuntimeSuspend(
        crossinline localCall: suspend () -> T,
        crossinline rootCall: suspend () -> T,
    ): T {
        if (!useRootRuntime()) {
            return localCall()
        }
        return try {
            rootCall()
        } catch (error: CancellationException) {
            // B-30: cancellation is not a root failure; never convert it into
            // a local fallback call or a binder-death recovery.
            throw error
        } catch (error: Exception) {
            // B-30: a root failure is reported as-is. Falling back to the
            // local core would mask the fault behind empty/stale local data.
            handleRootRuntimeFailure(error)
            throw error
        }
    }

    private fun handleRootRuntimeFailure(error: Throwable) {
        if (rootTunRecovery.isBinderConnectionFailure(error)) {
            synchronized(logLock) {
                rootLogJob?.cancel()
                rootLogJob = null
            }
            rootTunRecovery.handleBinderGone(
                appContext,
                rootTunRecovery.binderFailureReason(error),
            )
            Timber.w(error, "Root runtime binder died")
            return
        }
        Timber.w(error, "Root runtime query failed")
    }

    /**
     * Tears down every log subscription (local logcat, root polling, remote
     * stream) and cancels the gateway scope (B-21/B-31). Idempotent; called
     * by ServiceClient.disconnect().
     */
    fun close() {
        synchronized(logLock) {
            if (closed) return
            closed = true
            logGeneration++
            tearDownLogSubscriptionsLocked()
        }
        scope.cancel()
    }
}
