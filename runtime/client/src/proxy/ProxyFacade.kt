package com.suanran.dreambox.runtime.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.contract.ConnectionRepository
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.contract.ProxyGroupRepository
import com.suanran.dreambox.core.contract.ProxySyncPriority
import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.core.contract.RuntimeRuleRepository
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.RemoteBackend
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.traffic.Traffic
import com.suanran.dreambox.core.kernel.KernelManager
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.PollingTimers
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.core.util.coroutine.safeRun
import com.suanran.dreambox.core.util.coroutine.safeRunSilent
import com.suanran.dreambox.core.util.throttleByScene
import com.suanran.dreambox.runtime.api.contract.LocalRuntimePhase
import com.suanran.dreambox.runtime.api.contract.ProxyControlContract
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.api.contract.RuntimeStateMapper
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.contract.VpnPermissionRequired
import com.suanran.dreambox.runtime.api.contract.toRuntimeTargetMode
import com.suanran.dreambox.runtime.api.root.RootAccessStatus
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.client.internal.ProxyEventBus
import com.suanran.dreambox.runtime.client.internal.ProxyGroupManager
import com.suanran.dreambox.runtime.client.internal.ProxyServiceEvent
import com.suanran.dreambox.runtime.client.internal.RootTunManager
import com.suanran.dreambox.runtime.client.internal.TrafficStatsPoller
import com.suanran.dreambox.runtime.client.proxy.RemoteSwitch
import com.suanran.dreambox.runtime.client.remote.HttpClashManager
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class ProxyFacade(private val context: Context, private val networkSettingsStorage: NetworkSettingsReader, private val remoteControllerStore: RemoteControllerStoreReader,) : ProxyControlContract, ProxyGroupRepository, ConnectionRepository, RuntimeRuleRepository {
    private companion object {
        const val DEFAULT_SYNC_PRIORITY_SOURCE = "default"
        const val TCP_PING_TIMEOUT_MS = 5_000
        const val TCP_DNS_TIMEOUT_MS = 3_000L
        const val RULES_QUERY_TIMEOUT_MS = 5_000L
    }

    private val appContext: Context = context.appContextOrSelf
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventBus = ProxyEventBus(appContext)
    private val router = RuntimeBackendRouter(
        appContext = appContext,
        ownerProvider = { _runtimeSnapshot.value.owner },
        runningProvider = { _runtimeSnapshot.value.running },
    )
    private val traffic = TrafficStatsPoller(
        router = router,
        screenOn = eventBus.screenOn,
        onTrafficUpdated = ::updateTrafficReady,
        onPayloadRefreshDue = ::refreshAllSafely,
        shouldRefreshPayload = ::shouldRefreshRuntimePayload,
    )
    private val runtimeControl = ProxyRuntimeControl(appContext) { eventBus.actionClashRequestStop }
    private val proxyGroupManager = ProxyGroupManager(
        onProxyGroupsPublished = ::handleProxyGroupsPublished,
        scope = scope,
        router = router,
        appContext = appContext,
        snapshotProvider = { _runtimeSnapshot.value },
        isRootSessionActive = { rootTunManager.isRootSessionActive() },
        connectCurrentBackend = { connectCurrentBackend() },
        onScheduleFullRefresh = { delayMillis -> scheduleRuntimeProxyGroupsRefresh(delayMillis) },
    )
    private val rootTunManager = RootTunManager(appContext)
    private val _runtimeSnapshot =
        MutableStateFlow(RuntimeStateMapper.idleSnapshot(networkSettingsStorage.runMode.value))
    override val runtimeSnapshot: StateFlow<RuntimeSnapshot> = _runtimeSnapshot.asStateFlow()

    override val isRunning: StateFlow<Boolean> = runtimeSnapshot
        .map { it.running }
        .stateIn(
            scope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L),
            runtimeSnapshot.value.running,
        )

    override val proxyGroups: StateFlow<List<ProxyGroupInfo>> = proxyGroupManager.proxyGroups
    override val resolvedPrimaryNode: StateFlow<Proxy?> = proxyGroupManager.resolvedPrimaryNode
    val rootTunStatus: StateFlow<RootTunStatus> = rootTunManager.rootTunStatus

    private val _currentProfile = MutableStateFlow<Profile?>(null)
    override val currentProfile: StateFlow<Profile?> = _currentProfile.asStateFlow()

    override val trafficNow: StateFlow<Traffic> get() = traffic.trafficNow
    val trafficTotal: StateFlow<Traffic> get() = traffic.trafficTotal
    override val connectionSnapshot: StateFlow<ConnectionSnapshot> get() = traffic.connectionSnapshot
    val connectionCloseEvents get() = traffic.connectionCloseEvents
    val connectionJoinEvents get() = traffic.connectionJoinEvents
    val reliableConnectionCloseEvents get() = traffic.reliableConnectionCloseEvents
    val reliableConnectionJoinEvents get() = traffic.reliableConnectionJoinEvents
    override val tunnelMode: StateFlow<TunnelState.Mode?> get() = traffic.tunnelMode
    @Volatile private var proxyGroupSyncJob: Job? = null
    @Volatile private var previewWarmupJob: Job? = null
    private val isShutdown = AtomicBoolean(false)
    private val operationMutex = Mutex()
    private val proxyGroupSyncMutex = Mutex()
    private val syncPriorityRequests =
        MutableStateFlow<Map<String, ProxySyncPriority>>(emptyMap())
    @Volatile private var activeProxyGroupSyncPriority = ProxySyncPriority.OFF
    private val generationCounter = AtomicLong(0L)
    private val remoteSwitch = RemoteSwitch(
        scope = scope,
        store = remoteControllerStore,
        screenOn = eventBus.screenOn,
        operationMutex = operationMutex,
        snapshot = { _runtimeSnapshot.value },
        publishRemoteRunning = {
            publishRuntimeSnapshot(
                RuntimeSnapshot(
                    owner = RuntimeOwner.RemoteController,
                    phase = RuntimePhase.Running,
                    targetMode = networkSettingsStorage.runMode.value.toRuntimeTargetMode(),
                    generation = nextGeneration(),
                    startedAt = System.currentTimeMillis(),
                )
            )
        },
        reconcile = suspend { reconcileRuntimeState() },
        startLocal = suspend { owner: RuntimeOwner, mode: RunMode -> startProxy(mode) },
        startTrafficPolling = { startTrafficPolling() },
        stopTrafficPolling = { stopTrafficPolling() },
        connectBackend = suspend { connectCurrentBackend() },
        onAfterRunning = suspend { refreshAllSafely() },
        detectActiveOwner = { detectActiveOwner() },
        localModeForOwner = { owner: RuntimeOwner -> localModeForOwner(owner) },
        configuredMode = { networkSettingsStorage.runMode.value },
        stopOwner = suspend { owner: RuntimeOwner -> runtimeControl.stop(owner) },
        reconcilePersistedRuntimeState = { RuntimeContractResolver.localRuntimeStatus.reconcilePersistedRuntimeState() },
    )

    val screenOn: StateFlow<Boolean> get() = eventBus.screenOn

    init {
        RuntimeContractResolver.warmUp(appContext)
        eventBus.register()
        observeServiceEvents()
        observeProxyGroupSyncPriority()
        initializeRuntimeSnapshot()
        observeRemoteController()
    }

    fun shutdown() {
        if (!isShutdown.compareAndSet(false, true)) return
        // B-20: 退订 native 流量/连接回调并停 bootstrap/sync/remote 探测，避免旧 Facade 回调与新实例双写。
        safeRunSilent("ProxyFacade", "Shutdown remote switch") { remoteSwitch.shutdown() }
        safeRunSilent("ProxyFacade", "Stop traffic poller") { traffic.stop() }
        safeRunSilent("ProxyFacade", "Stop root bootstrap") { rootTunManager.stopRootTunBootstrap() }
        safeRunSilent("ProxyFacade", "Cancel proxy group sync") {
            proxyGroupSyncJob?.cancel()
            proxyGroupSyncJob = null
            activeProxyGroupSyncPriority = ProxySyncPriority.OFF
        }
        safeRunSilent("ProxyFacade", "Cancel preview warmup") {
            previewWarmupJob?.cancel()
            previewWarmupJob = null
        }
        safeRunSilent("ProxyFacade", "Unregister event bus") { eventBus.unregister() }
        safeRunSilent("ProxyFacade", "Disconnect service client") { ServiceClient.disconnect() }
        safeRunSilent("ProxyFacade", "Cancel scope") { scope.cancel() }
    }

    override fun isRemoteControllerActive(): Boolean = remoteControllerStore.isActive()

    override fun applyRemoteControllerState() = remoteSwitch.apply()

    /**
     * Test connectivity to a remote mihomo backend.
     * Creates a temporary [HttpClashManager] and queries the tunnel state.
     */
    override suspend fun testRemoteConnection(backend: RemoteBackend): Result<TunnelState> =
        safeRun("ProxyFacade", "Test remote connection") { HttpClashManager(backendProvider = { backend }).queryTunnelState() }

    private fun observeRemoteController() {
        scope.launch {
            remoteControllerStore.controllerEnabled.state.collect { applyRemoteControllerState() }
        }
    }

    private fun markRemoteControllerLost(error: Throwable) {
        var lost = false
        // B-15/B-17: 在 CAS transform 内按当前快照判定，避免旧快照把已切走的会话打成 Failed。
        updateRuntimeSnapshot { current ->
            if (current.owner != RuntimeOwner.RemoteController) {
                current
            } else {
                lost = true
                current.copy(
                    phase = RuntimePhase.Failed,
                    trafficReady = false,
                    lastError = error.message ?: error::class.simpleName ?: "remote backend lost",
                    generation = nextGeneration(),
                )
            }
        }
        if (lost) {
            traffic.reset()
        }
    }

    private fun observeServiceEvents() {
        eventBus.events
            .onEach { event ->
                when (event) {
                    ProxyServiceEvent.ClashStarted ->
                        reconcileAndRefreshRuntimeState()
                    is ProxyServiceEvent.ClashStopped ->
                        handleRuntimeStopped(event.reason)
                    ProxyServiceEvent.ProfileLoaded,
                    ProxyServiceEvent.ProfileChanged,
                    ProxyServiceEvent.OverrideChanged,
                    ProxyServiceEvent.ServiceRecreated -> {
                        // 配置文件/覆写/服务重建后重置连接，强制下次 connect() 重新初始化，避免使用失效的 ServiceClient 连接导致代理操作挂起。
                        ServiceClient.disconnect()
                        reconcileAndRefreshRuntimeState()
                    }
                    is ProxyServiceEvent.RootRuntimeFailed -> {
                        Timber.w("Root runtime failed: ${event.error}")
                        handleRuntimeFailure(event.error)
                    }
                }
            }
            .launchIn(scope)
    }

    override fun setProxyGroupSyncPriority(priority: ProxySyncPriority, source: String) {
        syncPriorityRequests.update { current ->
            if (priority == ProxySyncPriority.OFF) {
                current - source
            } else {
                current + (source to priority)
            }
        }
    }

    override fun warmUpProxyGroups() {
        if (previewWarmupJob?.isActive == true) return
        previewWarmupJob = launchPreviewWarmup()
    }

    override fun markDelayTestActive(active: Boolean) {
        proxyGroupManager.markDelayTestActive(active)
    }

    suspend fun awaitProxyGroupWarmUp() {
        previewWarmupJob?.let { existing ->
            when {
                existing.isActive -> {
                    existing.join()
                    return
                }

                existing.isCompleted -> return
            }
        }

        val job = launchPreviewWarmup()
        previewWarmupJob = job
        job.join()
    }

    override suspend fun reconcileRuntimeState() {
        if (remoteControllerStore.isWanted()) {
            applyRemoteControllerState()
        }
        if (isRemoteControllerActive()) {
            return
        }
        // 刷新是慢速 I/O（含至 8s 的编译查询），锁内只做状态切换，避免拖住 start/stop 与 RemoteSwitch。
        var deferredRefresh: (suspend () -> Unit)? = null
        operationMutex.withLock {
            val configuredMode = networkSettingsStorage.runMode.value
            RuntimeContractResolver.localRuntimeStatus.reconcilePersistedRuntimeState()
            val shouldBootstrapRootTun = rootTunManager.shouldBootstrapRootTunRuntime()
            val rootStatus = rootTunManager.queryLiveRootTunStatus()
            rootTunManager.applyRootTunStatus(rootStatus)
            val owner = ProxyRuntimeOwnership.detectOwner(rootStatus, ::isLocalSessionActive)

            if (owner == RuntimeOwner.None) {
                stopTrafficPolling()
                clearRuntimeState(resetGroups = false)
                publishRuntimeSnapshot(
                    RuntimeStateMapper.idleSnapshot(
                        configuredMode,
                        generation = generationForOwnerChange(RuntimeOwner.None),
                    )
                )
                if (shouldBootstrapRootTun) {
                    scheduleRootTunBootstrap()
                } else {
                    rootTunManager.stopRootTunBootstrap()
                }
                deferredRefresh = ::refreshPreviewStateSafely
                return@withLock
            }

            if (owner != RuntimeOwner.RootTun) {
                rootTunManager.stopRootTunBootstrap()
            }
            if (owner == RuntimeOwner.RootTun) {
                rootTunManager.ensureRootTunServiceAttached(rootStatus)
            }

            publishRuntimeSnapshot(
                ProxyRuntimeOwnership.activeSnapshot(
                    owner = owner,
                    configuredMode = configuredMode,
                    rootStatus = rootStatus,
                    localPhase = localRuntimePhaseForOwner(owner),
                    localStartedAt = localRuntimeStartedAtForOwner(owner),
                    generation = generationForOwnerChange(owner),
                )
            )

            if (_runtimeSnapshot.value.phase.running) {
                startTrafficPolling()
                deferredRefresh = ::refreshAllSafely
            } else {
                stopTrafficPolling()
                deferredRefresh = ::refreshPreviewStateSafely
            }
            if (owner == RuntimeOwner.RootTun) {
                scheduleRootTunBootstrap()
            }
        }
        deferredRefresh?.invoke()
    }

    private suspend fun reconcileAndRefreshRuntimeState() {
        reconcileRuntimeState()
        if (_runtimeSnapshot.value.phase == RuntimePhase.Running) {
            refreshAllSafely()
        } else {
            refreshPreviewStateSafely()
        }
    }

    private fun launchPreviewWarmup(): Job {
        return scope.launch {
            safeRunSilent("ProxyFacade", "Warm up proxy groups") { refreshProxyGroups(force = true) }
        }
    }

    override suspend fun startProxy(mode: RunMode) {
        // eBPF needs a kernel build with eBPF support; the bundled core rejects the
        // ebpf listener outright. A persisted Ebpf mode (e.g. after switching back to
        // the bundled kernel) must fall back to Tun instead of failing every start.
        val mode =
            if (mode == RunMode.Ebpf && !KernelManager.isEbpfKernelActive(appContext)) {
                Timber.w("eBPF kernel not active; falling back to Tun")
                networkSettingsStorage.runMode.set(RunMode.Tun)
                RunMode.Tun
            } else {
                mode
            }
        Timber.i("Start proxy: mode=$mode")

        // B-12: remote 检查、connect、查 activeProfile、VPN 权限检查全部进 operationMutex 内复核，
        // 避免等待锁期间 stop/切 profile/开远程后仍按锁外捕获的旧状态启动。
        operationMutex.withLock {
            if (isRemoteControllerActive()) {
                Timber.i("Ignoring startProxy: remote controller mode active")
                return@withLock
            }

            ServiceClient.connect(appContext)

            val activeProfile = ServiceClient.profile().queryActive()
            check(activeProfile != null) { "No profile selected" }

            if (mode == RunMode.VpnService) {
                val vpnIntent = VpnService.prepare(context)
                if (vpnIntent != null) {
                    throw VpnPermissionRequired(vpnIntent)
                }
            }

            val targetOwner = ProxyRuntimeOwnership.ownerForMode(mode)
            val currentOwner =
                detectActiveOwner().takeIf { it != RuntimeOwner.None }
                    ?: _runtimeSnapshot.value.owner
            if (currentOwner != RuntimeOwner.None) {
                stopProxyInternal(targetMode = mode, completeImmediately = true)
            }
            // detectOwner 优先报 RootTun，主 VPN 残留会被遮住：目标是 RootTun 时把残留主 TUN 一并停掉。
            if (targetOwner == RuntimeOwner.RootTun && isLocalSessionActive(RunMode.VpnService)) {
                safeRunSilent("ProxyFacade", "Stop stale TUN fd") { Clash.stopTun() }
                safeRun("ProxyFacade", "Stop stale LocalTun") {
                    runtimeControl.stop(RuntimeOwner.LocalTun)
                }
            }

            val generation = nextGeneration()

            clearRuntimeState(resetGroups = false)
            _currentProfile.value = activeProfile
            publishRuntimeSnapshot(
                ProxyRuntimeOwnership.startingSnapshot(
                    owner = targetOwner,
                    targetMode = mode,
                    profile = activeProfile,
                    generation = generation,
                )
            )

            // B-13: 启动部分失败必须回滚 stop 清理，不能只发 idle 让已半启动的代理继续跑。
            val startResult =
                try {
                    safeRun("ProxyFacade", "Start runtime control") {
                        runtimeControl.start(targetOwner, mode)
                    }
                } catch (error: CancellationException) {
                    withContext(NonCancellable) { rollbackFailedStart(targetOwner, error) }
                    throw error
                }
            if (startResult.isFailure) {
                val error =
                    startResult.exceptionOrNull()
                        ?: IllegalStateException("Start runtime control failed")
                rollbackFailedStart(targetOwner, error)
                clearRuntimeState(resetGroups = false)
                publishRuntimeSnapshot(
                    RuntimeStateMapper.idleSnapshot(
                        configuredMode = mode,
                        generation = generation,
                        lastError = error.message,
                    )
                )
                stopTrafficPolling()
                scope.launch { refreshPreviewStateSafely() }
                throw error
            }
            if (targetOwner == RuntimeOwner.RootTun) {
                rootTunManager.applyRootTunStatus(
                    RootTunStatus(
                        state = RuntimePhase.Starting
                    )
                )
                scheduleRootTunBootstrap()
            }
        }
        if (
            ProxyRuntimeOwnership.ownerForMode(mode) == RuntimeOwner.RootTun &&
                !isRemoteControllerActive() &&
                _runtimeSnapshot.value.owner == RuntimeOwner.RootTun &&
                _runtimeSnapshot.value.phase == RuntimePhase.Starting
        ) {
            handleRuntimeStarted(forceOwner = RuntimeOwner.RootTun)
        }
    }

    /** B-13: 启动失败回滚——停掉可能已部分拉起的运行时，避免 UI idle 而代理仍在跑。 */
    private suspend fun rollbackFailedStart(owner: RuntimeOwner, error: Throwable) {
        if (owner == RuntimeOwner.LocalTun) {
            safeRunSilent("ProxyFacade", "Rollback TUN fd") { Clash.stopTun() }
        }
        safeRun("ProxyFacade", "Rollback failed start") { runtimeControl.stop(owner) }
        if (owner == RuntimeOwner.RootTun) {
            rootTunManager.stopRootTunBootstrap()
            rootTunManager.markIdle(error.message)
        }
    }

    override suspend fun stopProxy(mode: RunMode?) {
        val targetMode = mode ?: networkSettingsStorage.runMode.value

        operationMutex.withLock { stopProxyInternal(targetMode, completeImmediately = true) }
    }

    suspend fun queryProxyGroupNames(excludeNotSelectable: Boolean = false): List<String> =
        proxyGroupManager.queryProxyGroupNames(excludeNotSelectable)

    suspend fun queryProfileProxyGroups(excludeNotSelectable: Boolean = false): List<ProxyGroup> =
        proxyGroupManager.queryProfileProxyGroups(excludeNotSelectable)

    suspend fun queryProxyGroup(name: String, sort: ProxySort = ProxySort.Default): ProxyGroup =
        proxyGroupManager.queryProxyGroup(name, sort)

    override suspend fun selectProxy(group: String, proxyName: String): Boolean =
        proxyGroupManager.selectProxy(group, proxyName)

    override suspend fun forceSelectProxy(group: String, proxyName: String): Boolean =
        proxyGroupManager.forceSelectProxy(group, proxyName)

    override suspend fun patchTunnelMode(mode: TunnelState.Mode): Boolean {
        connectCurrentBackend()
        val ok = ServiceClient.clash().patchTunnelMode(mode)
        if (ok) {
            traffic.refreshTunnelMode()
        }
        return ok
    }

    override suspend fun healthCheck(group: String) =
        proxyGroupManager.healthCheck(group)

    override suspend fun healthCheckAll() =
        proxyGroupManager.healthCheckAll()

    override suspend fun healthCheckProxy(group: String, proxyName: String): Int =
        proxyGroupManager.healthCheckProxy(group, proxyName)

    // ---- TCP 握手测速 ------------------------------------------------------
    private val _tcpDelays = MutableStateFlow<Map<String, Int>>(emptyMap())
    override val tcpDelays: StateFlow<Map<String, Int>> = _tcpDelays.asStateFlow()

    // B-18: 缓存键含 profileId+updatedAt+config 文件 mtime/length，订阅更新同 id 也失效；
    // 字段 volatile + 双重检查锁，迟到结果按缓存键/代次丢弃。
    private data class TcpPingAddressCache(
        val key: String,
        val addresses: Map<String, Pair<String, Int>>,
    )

    private data class ResolvedProxyAddress(
        val cacheKey: String,
        val host: String,
        val port: Int,
    )

    @Volatile private var tcpPingAddrCache: TcpPingAddressCache? = null
    private val tcpPingCacheLock = Any()

    override suspend fun tcpPingProxy(proxyName: String): Int =
        withContext(Dispatchers.IO) {
            val resolved = resolveProxyAddress(proxyName)
            if (resolved == null) {
                _tcpDelays.update { it - proxyName }
                return@withContext -1
            }
            val generationAtStart = _runtimeSnapshot.value.generation
            // 绕开自家 VPN：把 socket 绑到非 VPN 的物理网络上，否则握手会被 TUN 吃掉绕回代理。
            val bypassNetwork = findBypassNetwork()
            val snapshot = _runtimeSnapshot.value
            if (
                bypassNetwork == null &&
                    snapshot.phase == RuntimePhase.Running &&
                    snapshot.owner != RuntimeOwner.RemoteController
            ) {
                // B-18: 代理运行中无物理网络时不回落系统解析（VPN Fake-IP 污染），明确失败。
                Timber.w("TCP ping aborted: no bypass network while proxy running")
                _tcpDelays.update { it - proxyName }
                return@withContext -1
            }
            val inetAddr = resolveHostAddress(resolved.host, bypassNetwork)
            if (inetAddr == null) {
                if (isTcpPingResultCurrent(resolved.cacheKey, generationAtStart)) {
                    _tcpDelays.update { it - proxyName }
                }
                return@withContext -1
            }
            // DNS 时间不计入握手延迟。
            val startMs = SystemClock.elapsedRealtime()
            val ok =
                runCatching {
                    Socket().use { socket ->
                        bypassNetwork?.bindSocket(socket)
                        socket.connect(
                            InetSocketAddress(inetAddr, resolved.port),
                            TCP_PING_TIMEOUT_MS,
                        )
                    }
                }.isSuccess
            val ms =
                if (ok) {
                    (SystemClock.elapsedRealtime() - startMs).toInt().coerceAtLeast(1)
                } else {
                    -1
                }
            // B-18: 测速期间切 profile/启停则迟到结果不发布。
            if (isTcpPingResultCurrent(resolved.cacheKey, generationAtStart)) {
                _tcpDelays.update { current ->
                    if (ms > 0) current + (proxyName to ms) else current - proxyName
                }
            }
            ms
        }

    /**
     * DNS 解析带超时；有物理网络时只走物理网络，失败不回落系统解析（避免 Fake-IP）。
     * 阻塞式 DNS 放在独立 async 中，超时后遗弃其结果（线程自行结束）。
     */
    private suspend fun resolveHostAddress(host: String, bypassNetwork: Network?): InetAddress? {
        val deferred =
            scope.async(Dispatchers.IO) {
                runCatching {
                    if (bypassNetwork != null) {
                        bypassNetwork.getAllByName(host).firstOrNull()
                    } else {
                        InetAddress.getAllByName(host).firstOrNull()
                    }
                }.getOrNull()
            }
        return withTimeoutOrNull(TCP_DNS_TIMEOUT_MS) { deferred.await() }
    }

    private suspend fun isTcpPingResultCurrent(cacheKey: String, generation: Long): Boolean {
        if (_runtimeSnapshot.value.generation != generation) return false
        return currentTcpPingCacheKey() == cacheKey
    }

    private suspend fun currentTcpPingCacheKey(): String? {
        val profile = ServiceClient.profile().queryActive() ?: return null
        return tcpPingCacheKey(profile)
    }

    private fun tcpPingCacheKey(profile: Profile): String {
        val configFile =
            appContext.importedDir.resolve(profile.uuid.toString()).resolve("config.yaml")
        return "${profile.uuid}:${profile.updatedAt}:${configFile.lastModified()}:${configFile.length()}"
    }

    /**
     * 找到一条非 VPN、有公网能力的物理网络（Wi-Fi/蜂窝），用于 TCP 握手测速绕开 TUN。
     * 找不到时返回 null；代理运行中调用方明确失败，不回落系统解析。
     */
    private fun findBypassNetwork(): Network? =
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }.getOrNull()

    private suspend fun resolveProxyAddress(proxyName: String): ResolvedProxyAddress? {
        val profile = ServiceClient.profile().queryActive() ?: return null
        val key = tcpPingCacheKey(profile)
        val cached = tcpPingAddrCache
        val addresses =
            if (cached != null && cached.key == key) {
                cached.addresses
            } else {
                synchronized(tcpPingCacheLock) {
                    val again = tcpPingAddrCache
                    if (again != null && again.key == key) {
                        again.addresses
                    } else {
                        loadProxyAddresses(profile.uuid.toString()).also { loaded ->
                            tcpPingAddrCache = TcpPingAddressCache(key, loaded)
                            // 配置已变，旧延迟展示一并失效。
                            _tcpDelays.value = emptyMap()
                        }
                    }
                }
            }
        val (host, port) = addresses[proxyName] ?: return null
        return ResolvedProxyAddress(cacheKey = key, host = host, port = port)
    }

    private fun loadProxyAddresses(profileId: String): Map<String, Pair<String, Int>> {
        // C-34: profileId is spliced into a path; fail closed on an unsafe id
        // instead of reading config.yaml outside imported/ (callers pass a UUID
        // string today, this keeps that true if the source ever changes).
        if (!OverrideMetadata.isSafeId(profileId)) return emptyMap()
        val configFile = appContext.importedDir.resolve(profileId).resolve("config.yaml")
        if (!configFile.isFile) return emptyMap()
        return runCatching {
            val root = YamlCodec.loadMap(configFile.readText())
            val proxies = root["proxies"] as? List<*> ?: return emptyMap()
            proxies.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                val map = item as? Map<String, Any?> ?: return@mapNotNull null
                val name = map["name"] as? String ?: return@mapNotNull null
                val server = map["server"] as? String ?: return@mapNotNull null
                val port = (map["port"] as? Number)?.toInt() ?: return@mapNotNull null
                if (port <= 0 || port > 65535) return@mapNotNull null
                name to (server to port)
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    suspend fun queryTunnelState(): TunnelState = traffic.queryTunnelState()

    override suspend fun queryConnections(): ConnectionSnapshot = traffic.queryConnections()

    override suspend fun queryConnectionsOverview(): ConnectionOverviewSnapshot = traffic.queryConnectionsOverview()

    // B-55: 规则查询/禁用在 Facade 层做 running 检查+超时；未运行不 connect、不直达 native。
    // Root 模式 root 内核规则未经 AIDL 暴露（B-28），明确失败而非查主进程本地内核。
    override suspend fun queryRules(): List<RuntimeRule> {
        checkRulesQueryable("queryRules")
        connectCurrentBackend()
        checkRulesQueryable("queryRules")
        return withTimeout(RULES_QUERY_TIMEOUT_MS) { ServiceClient.clash().queryRules() }
    }

    override suspend fun setRuleDisabled(index: Int, disabled: Boolean): Boolean {
        checkRulesQueryable("setRuleDisabled")
        connectCurrentBackend()
        checkRulesQueryable("setRuleDisabled")
        return withTimeout(RULES_QUERY_TIMEOUT_MS) {
            ServiceClient.clash().setRuleDisabled(index, disabled)
        }
    }

    private fun checkRulesQueryable(operation: String) {
        val snapshot = _runtimeSnapshot.value
        check(snapshot.phase == RuntimePhase.Running) {
            "$operation requires a running runtime (phase=${snapshot.phase})"
        }
        check(snapshot.owner != RuntimeOwner.RootTun) {
            "$operation is not supported in RootTun mode: root kernel rules are not exposed via AIDL"
        }
    }

    override suspend fun closeConnection(id: String): Boolean = traffic.closeConnection(id)

    override suspend fun closeAllConnections() = traffic.closeAllConnections()

    suspend fun queryTrafficTotal(): Long = traffic.queryTrafficTotal()

    suspend fun queryTrafficNow(): Long = traffic.queryTrafficNow()

    override suspend fun evaluateRootAccess(): RootAccessStatus {
        return rootTunManager.evaluateRootAccess()
    }

    override fun hasRootPackageAccess(): Boolean {
        return rootTunManager.hasRootPackageAccess()
    }

    override fun queryInstalledRootPackageNames(): Set<String>? {
        return rootTunManager.queryInstalledRootPackageNames()
    }

    override suspend fun refreshProxyGroups(force: Boolean) {
        proxyGroupManager.setPreviewProfile(_currentProfile.value)
        proxyGroupManager.refreshProxyGroups(
            appContext = appContext,
            snapshot = _runtimeSnapshot.value,
            isRootSessionActive = { rootTunManager.isRootSessionActive() },
            connectCurrentBackend = { connectCurrentBackend() },
            force = force,
        )
    }

    override suspend fun refreshProxyGroup(name: String, sort: ProxySort) {
        proxyGroupManager.refreshProxyGroup(
            appContext = appContext,
            name = name,
            sort = sort,
            snapshot = _runtimeSnapshot.value,
            isRootSessionActive = { rootTunManager.isRootSessionActive() },
            connectCurrentBackend = { connectCurrentBackend() },
        )
    }

    /** 用于UI触发操作的非阻塞刷新。 如果互斥锁被后台同步占用则跳过，以避免阻塞UI。 */
    suspend fun refreshProxyGroupsNonBlocking() {
        proxyGroupManager.setPreviewProfile(_currentProfile.value)
        proxyGroupManager.refreshProxyGroupsNonBlocking(
            appContext = appContext,
            snapshot = _runtimeSnapshot.value,
            isRootSessionActive = { rootTunManager.isRootSessionActive() },
            connectCurrentBackend = { connectCurrentBackend() },
        )
    }

    /** 用于 UI 触发操作的非阻塞单组刷新。 */
    suspend fun refreshProxyGroupNonBlocking(name: String, sort: ProxySort = ProxySort.Default) {
        proxyGroupManager.refreshProxyGroupNonBlocking(
            appContext = appContext,
            name = name,
            sort = sort,
            snapshot = _runtimeSnapshot.value,
            isRootSessionActive = { rootTunManager.isRootSessionActive() },
            connectCurrentBackend = { connectCurrentBackend() },
        )
    }

    /** 用于后台同步的尝试锁定刷新。如果互斥锁已被占用则立即返回，防止后台同步阻塞UI操作。 */
    suspend fun refreshProxyGroupsTryLock() {
        proxyGroupManager.setPreviewProfile(_currentProfile.value)
        proxyGroupManager.refreshProxyGroupsTryLock(
            appContext = appContext,
            snapshot = _runtimeSnapshot.value,
            isRootSessionActive = { rootTunManager.isRootSessionActive() },
            connectCurrentBackend = { connectCurrentBackend() },
        )
    }

    override suspend fun refreshCurrentProfile() {
        if (isRemoteControllerActive()) {
            _currentProfile.value = null
            updateProfileReady(null)
            return
        }
        when {
            _runtimeSnapshot.value.owner == RuntimeOwner.RootTun &&
                _runtimeSnapshot.value.phase == RuntimePhase.Running -> {
                val status = rootTunManager.currentRootTunStatus()
                rootTunManager.applyRootTunStatus(status)
                refreshRootCurrentProfile(status)
            }

            else -> {
                safeRun("ProxyFacade", "Refresh current profile") {
                        connectCurrentBackend()
                        val profile = ServiceClient.profile().queryActive()
                        _currentProfile.value = profile
                        updateProfileReady(profile)
                    }
            }
        }
    }

    suspend fun refreshAll() = refreshAll(expectedGeneration = null)

    private suspend fun refreshAll(expectedGeneration: Long?) {
        refreshCurrentProfile()
        // B-17: 刷新期间会话代次变化（启停/切换）则中止，迟到结果不发布到新会话。
        if (expectedGeneration != null && _runtimeSnapshot.value.generation != expectedGeneration) {
            return
        }
        refreshProxyGroups(force = true)
        if (expectedGeneration != null && _runtimeSnapshot.value.generation != expectedGeneration) {
            return
        }
        if (_runtimeSnapshot.value.phase == RuntimePhase.Running) {
            traffic.queryTrafficNow(notify = false)
            traffic.queryTrafficTotal(notify = false)
            traffic.notifyTrafficUpdated()
            traffic.refreshTunnelMode()
            traffic.refreshConnectionSnapshot()
        } else {
            traffic.reset()
        }
    }

    private suspend fun stopProxyInternal(
        targetMode: RunMode,
        completeImmediately: Boolean = false,
    ) {
        val owner =
            detectActiveOwner().takeIf { it != RuntimeOwner.None } ?: _runtimeSnapshot.value.owner
        val generation = nextGeneration()

        if (owner == RuntimeOwner.None) {
            rootTunManager.stopRootTunBootstrap()
            clearRuntimeState(resetGroups = false)
            publishRuntimeSnapshot(
                RuntimeStateMapper.idleSnapshot(targetMode, generation = generation)
            )
            stopTrafficPolling()
            scope.launch { refreshPreviewStateSafely() }
            return
        }

        val previousSnapshot = _runtimeSnapshot.value
        publishRuntimeSnapshot(
            previousSnapshot.copy(
                owner = owner,
                phase = RuntimePhase.Stopping,
                targetMode = targetMode.toRuntimeTargetMode(),
                profileReady = false,
                groupsReady = false,
                trafficReady = false,
                lastError = null,
                generation = generation,
            )
        )
        // Close TUN fd first so Android unbinds the VpnService.
        // stopService() cannot destroy a bound VpnService — the TUN fd must be closed first.
        if (owner == RuntimeOwner.LocalTun) {
            safeRunSilent("ProxyFacade", "Stop TUN fd") { Clash.stopTun() }
        }

        safeRun("ProxyFacade", "Stop runtime control") { runtimeControl.stop(owner) }
            .onFailure { error ->
                // B-14: stop 失败不恢复旧 Running 快照（LocalTun 的 TUN fd 已关、旧 generation 倒退）。
                // owner 仍在发 Failed 并保留错误，owner 已消失发 idle+错误；代次一律前进。
                stopTrafficPolling()
                if (detectActiveOwner() != RuntimeOwner.None) {
                    publishRuntimeSnapshot(
                        previousSnapshot.copy(
                            owner = owner,
                            phase = RuntimePhase.Failed,
                            targetMode = targetMode.toRuntimeTargetMode(),
                            profileReady = false,
                            groupsReady = false,
                            trafficReady = false,
                            lastError = error.message ?: "stop failed",
                            generation = nextGeneration(),
                        )
                    )
                } else {
                    publishRuntimeSnapshot(
                        RuntimeStateMapper.idleSnapshot(
                            targetMode,
                            generation = nextGeneration(),
                            lastError = error.message,
                        )
                    )
                }
                throw error
            }
        if (owner == RuntimeOwner.RootTun) {
            rootTunManager.stopRootTunBootstrap()
            rootTunManager.applyRootTunStatus(
                RootTunStatus(
                    state = RuntimePhase.Stopping
                )
            )
        }

        stopTrafficPolling()
        if (!completeImmediately) {
            return
        }

        clearRuntimeState(resetGroups = false)
        publishRuntimeSnapshot(RuntimeStateMapper.idleSnapshot(targetMode, generation = generation))
        scope.launch { refreshPreviewStateSafely() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun startTrafficPolling() {
        traffic.start(scope)
    }

    private fun stopTrafficPolling() {
        traffic.stop()
    }

    private fun initializeRuntimeSnapshot() {
        if (remoteControllerStore.isWanted()) {
            applyRemoteControllerState()
        }
        if (isRemoteControllerActive()) {
            return
        }
        val configuredMode = networkSettingsStorage.runMode.value
        rootTunManager.clearLegacyRuntimeCaches()
        RuntimeContractResolver.localRuntimeStatus.reconcilePersistedRuntimeState()
        val persistedRootStatus = rootTunManager.resolveObservedRootTunStatus()
        val shouldBootstrapRootTun = rootTunManager.shouldBootstrapRootTunRuntime(persistedRootStatus)
        val rootStatus =
            persistedRootStatus.takeIf { rootTunManager.shouldAttachRootTunForegroundService(it) } ?: RootTunStatus()
        rootTunManager.applyRootTunStatus(rootStatus)
        val owner = ProxyRuntimeOwnership.detectOwner(rootStatus, ::isLocalSessionActive)

        if (owner == RuntimeOwner.None) {
            clearRuntimeState(resetGroups = false)
            publishRuntimeSnapshot(
                RuntimeStateMapper.idleSnapshot(
                    configuredMode,
                    generation = generationForOwnerChange(RuntimeOwner.None),
                )
            )
            if (shouldBootstrapRootTun) {
                scheduleRootTunBootstrap()
            } else {
                rootTunManager.stopRootTunBootstrap()
            }
            scope.launch { refreshPreviewStateSafely() }
            return
        }

        if (owner != RuntimeOwner.RootTun) {
            rootTunManager.stopRootTunBootstrap()
        }
        if (owner == RuntimeOwner.RootTun) {
            rootTunManager.ensureRootTunServiceAttached(rootStatus)
        }

        publishRuntimeSnapshot(
            ProxyRuntimeOwnership.activeSnapshot(
                owner = owner,
                configuredMode = configuredMode,
                rootStatus = rootStatus,
                localPhase = localRuntimePhaseForOwner(owner),
                localStartedAt = localRuntimeStartedAtForOwner(owner),
                generation = generationForOwnerChange(owner),
            )
        )
        if (_runtimeSnapshot.value.phase.running) {
            startTrafficPolling()
            scope.launch { refreshAllSafely() }
        } else {
            stopTrafficPolling()
            scope.launch { refreshPreviewStateSafely() }
        }
        if (owner == RuntimeOwner.RootTun) {
            scheduleRootTunBootstrap()
            scope.launch { reconcileRootTunRuntimeStateSafely() }
        }
    }

    private fun detectActiveOwner(): RuntimeOwner {
        RuntimeContractResolver.localRuntimeStatus.reconcilePersistedRuntimeState()
        return ProxyRuntimeOwnership.detectOwner(rootTunManager.rootTunStatus.value, ::isLocalSessionActive)
    }

    private fun isLocalSessionActive(mode: RunMode?): Boolean {
        if (mode == null) return false
        return RuntimeContractResolver.localRuntimeStatus.isRuntimeActive(mode.toRuntimeTargetMode())
    }

    private fun localRuntimePhaseForOwner(owner: RuntimeOwner): LocalRuntimePhase {
        val localMode = localModeForOwner(owner) ?: return LocalRuntimePhase.Idle
        return RuntimeContractResolver.localRuntimeStatus.queryRuntimePhase(localMode.toRuntimeTargetMode())
    }

    private fun localRuntimeStartedAtForOwner(owner: RuntimeOwner): Long? {
        val localMode = localModeForOwner(owner) ?: return null
        return RuntimeContractResolver.localRuntimeStatus.queryRuntimeStartedAt(localMode.toRuntimeTargetMode())
            ?: _runtimeSnapshot.value.startedAt?.takeIf { _runtimeSnapshot.value.owner == owner }
    }

    private fun localModeForOwner(owner: RuntimeOwner): RunMode? {
        return when (owner) {
            RuntimeOwner.LocalTun -> RunMode.VpnService
            RuntimeOwner.RootTun,
            RuntimeOwner.RemoteController,
            RuntimeOwner.None -> null
        }
    }

    private suspend fun handleRuntimeStarted(forceOwner: RuntimeOwner? = null) {
        val currentSnapshot = _runtimeSnapshot.value
        val owner =
            forceOwner
                ?: currentSnapshot.owner.takeIf { it != RuntimeOwner.None }
                ?: detectActiveOwner()
        if (owner == RuntimeOwner.None) return

        publishRuntimeSnapshot(
            ProxyRuntimeOwnership.startedSnapshot(
                current = currentSnapshot,
                owner = owner,
                configuredMode = networkSettingsStorage.runMode.value,
            )
        )
        startTrafficPolling()
        refreshAllSafely()
    }

    private fun scheduleDelayedReconcile() {
        scope.launch {
            delay(1_500L)
            if (!isShutdown.get()) {
                reconcileRuntimeState()
            }
        }
    }

    // B-16: stopped 事件不带代次，持 operationMutex 并核实 owner 真实状态后才清，
    // 快速停→启时旧事件不得打停新会话；状态未反映时延迟 reconcile 兜底。
    private suspend fun handleRuntimeStopped(reason: String?) {
        if (isRemoteControllerActive()) {
            applyRemoteControllerState()
            return
        }
        val before = _runtimeSnapshot.value
        if (before.owner == RuntimeOwner.None || before.phase == RuntimePhase.Idle) return
        // root 先活查（锁外，避免 binder 探测拖住启停），锁内再核实。
        val liveRootStatus =
            if (before.owner == RuntimeOwner.RootTun) {
                rootTunManager.queryLiveRootTunStatus()
            } else {
                null
            }
        operationMutex.withLock {
            val snapshot = _runtimeSnapshot.value
            if (
                snapshot.owner == RuntimeOwner.None ||
                    snapshot.phase == RuntimePhase.Idle ||
                    snapshot.phase == RuntimePhase.Failed
            ) {
                return@withLock
            }
            if (liveRootStatus != null && snapshot.owner == RuntimeOwner.RootTun) {
                rootTunManager.applyRootTunStatus(liveRootStatus)
                if (liveRootStatus.state.isActive || liveRootStatus.runtimeReady) {
                    Timber.w("Ignoring ClashStopped: root runtime still active")
                    scheduleDelayedReconcile()
                    return@withLock
                }
            }
            val detected = detectActiveOwner()
            if (detected == snapshot.owner) {
                Timber.w("Ignoring stale ClashStopped: owner $detected still active")
                scheduleDelayedReconcile()
                return@withLock
            }
            if (detected != RuntimeOwner.None) {
                Timber.w(
                    "Ignoring ClashStopped for ${snapshot.owner}: active owner is $detected"
                )
                scheduleDelayedReconcile()
                return@withLock
            }
            if (
                snapshot.phase == RuntimePhase.Starting ||
                    snapshot.phase == RuntimePhase.Stopping
            ) {
                // 启停进行中，状态由操作本身发布；延迟 reconcile 核实最终态。
                scheduleDelayedReconcile()
                return@withLock
            }
            val configuredMode = networkSettingsStorage.runMode.value
            val generation = nextGeneration()
            rootTunManager.stopRootTunBootstrap()
            if (!rootTunManager.isRootSessionActive()) {
                rootTunManager.markIdle(reason)
            }
            clearRuntimeState(resetGroups = false)
            publishRuntimeSnapshot(
                RuntimeStateMapper.idleSnapshot(
                    configuredMode = configuredMode,
                    generation = generation,
                    lastError = reason,
                )
            )
            stopTrafficPolling()
            scope.launch { refreshPreviewStateSafely() }
        }
    }

    // B-36: reload 失败也会广播 RootRuntimeFailed；先核实 root 是否仍 Running，
    // 仍在跑则不打 idle、不停轮询/bootstrap，只记录错误。
    private suspend fun handleRuntimeFailure(error: String?) {
        if (isRemoteControllerActive()) {
            applyRemoteControllerState()
            return
        }
        val before = _runtimeSnapshot.value
        if (before.owner != RuntimeOwner.RootTun) {
            Timber.w("Ignoring root runtime failure for owner ${before.owner}: $error")
            return
        }
        val liveRootStatus = rootTunManager.queryLiveRootTunStatus()
        operationMutex.withLock {
            val snapshot = _runtimeSnapshot.value
            if (snapshot.owner != RuntimeOwner.RootTun) {
                return@withLock
            }
            rootTunManager.applyRootTunStatus(liveRootStatus)
            if (liveRootStatus.state.isActive || liveRootStatus.runtimeReady) {
                Timber.w("Root runtime failure reported but root still active: $error")
                updateRuntimeSnapshot { current ->
                    if (current.owner == RuntimeOwner.RootTun) {
                        current.copy(lastError = error ?: current.lastError)
                    } else {
                        current
                    }
                }
                if (snapshot.phase == RuntimePhase.Running) {
                    startTrafficPolling()
                }
                scheduleDelayedReconcile()
                return@withLock
            }
            val generation = nextGeneration()
            rootTunManager.stopRootTunBootstrap()
            if (!rootTunManager.isRootSessionActive()) {
                rootTunManager.markIdle(error)
            }
            clearRuntimeState(resetGroups = false)
            publishRuntimeSnapshot(
                RuntimeStateMapper.idleSnapshot(
                    configuredMode = networkSettingsStorage.runMode.value,
                    generation = generation,
                    lastError = error ?: "root runtime failed",
                )
            )
            stopTrafficPolling()
            scope.launch { refreshPreviewStateSafely() }
        }
    }

    private suspend fun refreshAllSafely() {
        val snapshot = _runtimeSnapshot.value
        if (snapshot.phase != RuntimePhase.Running && snapshot.owner != RuntimeOwner.RemoteController) {
            return
        }
        val capturedGeneration = snapshot.generation
        val capturedOwner = snapshot.owner
        safeRun("ProxyFacade", "Refresh all runtime data") {
            val completed =
                withTimeoutOrNull(10_000L) {
                    refreshAll(expectedGeneration = capturedGeneration)
                    true
                } ?: false
            if (!completed) {
                Timber.w("refreshAll timed out after 10s")
                // B-17: 超时后遗弃的底层查询可能迟到发布；若会话已变，清掉 ready 标记，
                // 且 update*Ready 的 CAS/running 守卫保证迟到发布不复活已停状态。
                updateRuntimeSnapshot { current ->
                    if (
                        current.generation != capturedGeneration &&
                            current.phase != RuntimePhase.Running
                    ) {
                        current.copy(groupsReady = false, trafficReady = false)
                    } else {
                        current
                    }
                }
            }
        }.onFailure { error ->
            // B-17: 按当前快照（且代次未变）判 remote 丢失，不用刷新前捕获的旧快照。
            val current = _runtimeSnapshot.value
            if (
                capturedOwner == RuntimeOwner.RemoteController &&
                    current.owner == RuntimeOwner.RemoteController &&
                    current.generation == capturedGeneration
            ) {
                markRemoteControllerLost(error)
            }
            Timber.d(error, "Refresh runtime data skipped")
        }
    }

    private suspend fun refreshPreviewStateSafely() {
        safeRunSilent("ProxyFacade", "Refresh preview data") {
                refreshCurrentProfile()
                refreshProxyGroups(force = true)
            }
    }

    private fun shouldRefreshRuntimePayload(): Boolean {
        val snapshot = _runtimeSnapshot.value
        return snapshot.phase == RuntimePhase.Running &&
            (!snapshot.profileReady ||
                !snapshot.groupsReady ||
                proxyGroupManager.proxyGroups.value.isEmpty() ||
                _currentProfile.value == null)
    }

    private fun observeProxyGroupSyncPriority() {
        scope.launch {
            combine(_runtimeSnapshot, syncPriorityRequests, AppForegroundState.foreground) { snapshot, requests, foreground ->
                    resolveEffectiveProxyGroupSyncPriority(snapshot, requests, foreground)
                }
                .distinctUntilChanged()
                .collect { priority -> restartProxyGroupSyncLoop(priority) }
        }
    }

    private fun resolveEffectiveProxyGroupSyncPriority(
        snapshot: RuntimeSnapshot,
        requests: Map<String, ProxySyncPriority>,
        appForeground: Boolean,
    ): ProxySyncPriority {
        if (snapshot.phase != RuntimePhase.Running && snapshot.owner != RuntimeOwner.RemoteController) {
            return ProxySyncPriority.OFF
        }
        // App 不在前台时暂停 UI 驱动的分组同步（Tab 选中态不能代替生命周期）。
        // 回前台由 ON_RESUME 强刷补齐；后台保留请求值以便恢复。
        if (!appForeground) {
            return ProxySyncPriority.OFF
        }
        return requests.values.maxByOrNull { it.ordinal } ?: ProxySyncPriority.OFF
    }

    // B-19: 在 collect 协程内串行执行重启（不再 launch 排队抢锁），保证最后优先级胜出；
    // FAST→OFF 连发时 OFF 必为最终态。
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun restartProxyGroupSyncLoop(priority: ProxySyncPriority) {
        proxyGroupSyncMutex.withLock {
            if (isShutdown.get()) {
                return@withLock
            }
            if (activeProxyGroupSyncPriority == priority && proxyGroupSyncJob?.isActive == true) {
                return@withLock
            }
            activeProxyGroupSyncPriority = priority
            proxyGroupSyncJob?.cancel()
            proxyGroupSyncJob = null
            if (priority == ProxySyncPriority.OFF) {
                return@withLock
            }
            val timerSpec = when (priority) {
                ProxySyncPriority.FAST -> PollingTimerSpecs.RuntimeProxyGroupSyncFast
                ProxySyncPriority.SLOW -> PollingTimerSpecs.RuntimeProxyGroupSyncSlow
                ProxySyncPriority.OFF -> return@withLock
            }
            val (bgInterval, screenOffInterval) = when (priority) {
                ProxySyncPriority.FAST -> PollingTimerSpecs.ProxyGroupSync.FAST_BACKGROUND_MS to PollingTimerSpecs.ProxyGroupSync.FAST_SCREEN_OFF_MS
                ProxySyncPriority.SLOW -> PollingTimerSpecs.ProxyGroupSync.SLOW_BACKGROUND_MS to PollingTimerSpecs.ProxyGroupSync.SLOW_SCREEN_OFF_MS
                ProxySyncPriority.OFF -> return@withLock
            }
            proxyGroupSyncJob = scope.launch {
                PollingTimers.ticks(timerSpec)
                    .throttleByScene(
                        screenOn = screenOn,
                        appForeground = AppForegroundState.foreground,
                        backgroundIntervalMs = bgInterval,
                        screenOffIntervalMs = screenOffInterval,
                    )
                    .collect {
                        refreshRuntimeProxyGroupsSafely()
                    }
            }
        }
    }

    private suspend fun refreshRuntimeProxyGroupsSafely() {
        val snapshot = _runtimeSnapshot.value
        if (snapshot.phase != RuntimePhase.Running && snapshot.owner != RuntimeOwner.RemoteController) {
            return
        }
        // 延迟测试进行中时跳过轮询刷新，避免用旧快照覆盖测试结果。
        if (proxyGroupManager.isDelayTestActive) {
            Timber.d("Delay test active, skipping polling refresh")
            return
        }
        safeRun("ProxyFacade", "Sync runtime proxy groups") { refreshProxyGroupsTryLock() }
            .onFailure { error ->
                // B-17: 失败时按当前快照判 remote，不用同步前捕获的旧快照。
                if (_runtimeSnapshot.value.owner == RuntimeOwner.RemoteController) {
                    markRemoteControllerLost(error)
                }
                Timber.d(error, "Runtime proxy group sync skipped")
            }
    }

    private fun scheduleRuntimeProxyGroupsRefresh(delayMillis: Long = 0L) {
        proxyGroupManager.scheduleRuntimeProxyGroupsRefresh(scope, delayMillis) { refreshRuntimeProxyGroupsSafely() }
    }

    private suspend fun reconcileRootTunRuntimeStateSafely() {
        rootTunManager.reconcileRootTunRuntimeState(
            snapshotProvider = { _runtimeSnapshot.value },
            onStartTrafficPolling = { startTrafficPolling() },
            onRefreshAll = { refreshAllSafely() },
        )
    }

    private fun scheduleRootTunBootstrap() {
        val scheduledGeneration = _runtimeSnapshot.value.generation
        rootTunManager.scheduleRootTunBootstrap(
            scope = scope,
            snapshotProvider = { _runtimeSnapshot.value },
            onStatusResolved = { status, snapshot ->
                val current = _runtimeSnapshot.value
                // B-15/B-16: 调度后会话已变（停/切）且当前不是 RootTun 时，迟到 bootstrap 不发布。
                if (
                    current.generation != scheduledGeneration &&
                        current.owner != RuntimeOwner.RootTun
                ) {
                    Timber.w("Ignoring stale root bootstrap result")
                } else {
                    val configuredMode = networkSettingsStorage.runMode.value
                    publishRuntimeSnapshot(
                        ProxyRuntimeOwnership.activeSnapshot(
                            owner = RuntimeOwner.RootTun,
                            configuredMode = configuredMode,
                            rootStatus = status,
                            localPhase = localRuntimePhaseForOwner(RuntimeOwner.RootTun),
                            localStartedAt = localRuntimeStartedAtForOwner(RuntimeOwner.RootTun),
                            generation = generationForOwnerChange(RuntimeOwner.RootTun),
                        )
                    )
                }
            },
            onStartTrafficPolling = { startTrafficPolling() },
            onRefreshAll = { refreshAllSafely() },
        )
    }

    private fun clearRuntimeState(resetGroups: Boolean = true) {
        _currentProfile.value = null
        traffic.reset()
        if (resetGroups) {
            proxyGroupManager.clearGroups()
        }
    }

    // B-15: ready 标记一律 CAS update{} 基于当前快照变换，迟到回调不复活已停状态。
    private fun updateProfileReady(profile: Profile?) {
        updateRuntimeSnapshot { current ->
            current.copy(
                profileReady = profile != null,
                profileUuid = profile?.uuid?.toString() ?: current.profileUuid,
                profileName = profile?.name ?: current.profileName,
            )
        }
    }

    private fun updateGroupsReady(ready: Boolean) {
        updateRuntimeSnapshot { current ->
            if (current.owner == RuntimeOwner.None && ready) {
                current
            } else {
                current.copy(groupsReady = ready)
            }
        }
    }

    private fun handleProxyGroupsPublished(groups: List<ProxyGroupInfo>) {
        updateGroupsReady(groups.isNotEmpty())
        proxyGroupManager.updateResolvedPrimaryNode(_runtimeSnapshot.value, groups)
    }

    private fun updateTrafficReady() {
        updateRuntimeSnapshot { current ->
            if (current.phase == RuntimePhase.Running && !current.trafficReady) {
                current.copy(trafficReady = true)
            } else {
                current
            }
        }
    }

    private fun publishRuntimeSnapshot(snapshot: RuntimeSnapshot) {
        _runtimeSnapshot.update { current ->
            when {
                // B-15: 代次更旧的迟到发布直接丢弃；generation 单调不回退、不回 0。
                snapshot.generation != 0L && snapshot.generation < current.generation -> current
                else ->
                    snapshot.copy(
                        running = snapshot.phase.running,
                        generation = maxOf(snapshot.generation, current.generation),
                    )
            }
        }
    }

    private fun updateRuntimeSnapshot(transform: (RuntimeSnapshot) -> RuntimeSnapshot) {
        _runtimeSnapshot.update { current ->
            val next = transform(current)
            next.copy(
                running = next.phase.running,
                generation = maxOf(next.generation, current.generation),
            )
        }
    }

    /** 同 owner 延续会话保持代次，owner 变化才推进代次（B-15）。 */
    private fun generationForOwnerChange(owner: RuntimeOwner): Long {
        val current = _runtimeSnapshot.value
        return if (current.owner == owner && current.generation != 0L) {
            current.generation
        } else {
            nextGeneration()
        }
    }

    private suspend fun refreshRootCurrentProfile(status: RootTunStatus) {
        safeRun("ProxyFacade", "Refresh root current profile") {
                connectCurrentBackend()
                val profile =
                    status.profileUuid
                        ?.takeIf { it.isNotBlank() }
                        ?.let { uuid -> ServiceClient.profile().queryByUUID(java.util.UUID.fromString(uuid)) }
                        ?: ServiceClient.profile().queryActive()

                if (profile != null) {
                    _currentProfile.value = profile
                }
                updateProfileReady(profile)
            }
    }

    private fun nextGeneration(): Long = generationCounter.incrementAndGet()

    private suspend fun connectCurrentBackend() {
        ServiceClient.connect(appContext)
    }
}
