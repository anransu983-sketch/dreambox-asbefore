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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class ProxyFacade(private val context: Context, private val networkSettingsStorage: NetworkSettingsReader, private val remoteControllerStore: RemoteControllerStoreReader,) : ProxyControlContract, ProxyGroupRepository, ConnectionRepository, RuntimeRuleRepository {
    private companion object {
        const val DEFAULT_SYNC_PRIORITY_SOURCE = "default"
        const val TCP_PING_TIMEOUT_MS = 5_000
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
    private var proxyGroupSyncJob: Job? = null
    private var previewWarmupJob: Job? = null
    private val operationMutex = Mutex()
    private val proxyGroupSyncMutex = Mutex()
    private val syncPriorityRequests =
        MutableStateFlow<Map<String, ProxySyncPriority>>(emptyMap())
    private var activeProxyGroupSyncPriority = ProxySyncPriority.OFF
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
        val snapshot = _runtimeSnapshot.value
        if (snapshot.owner != RuntimeOwner.RemoteController) return

        publishRuntimeSnapshot(
            snapshot.copy(
                phase = RuntimePhase.Failed,
                trafficReady = false,
                lastError = error.message ?: error::class.simpleName ?: "remote backend lost",
                generation = nextGeneration(),
            )
        )
        traffic.reset()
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
                publishRuntimeSnapshot(RuntimeStateMapper.idleSnapshot(configuredMode))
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

        if (isRemoteControllerActive()) {
            Timber.i("Ignoring startProxy: remote controller mode active")
            return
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

        operationMutex.withLock {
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

            safeRun("ProxyFacade", "Start runtime control") { runtimeControl.start(targetOwner, mode) }
                .onFailure { error ->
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
        if (ProxyRuntimeOwnership.ownerForMode(mode) == RuntimeOwner.RootTun) {
            handleRuntimeStarted(forceOwner = RuntimeOwner.RootTun)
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

    private var tcpPingAddrCacheProfileId: String? = null
    private var tcpPingAddrCache: Map<String, Pair<String, Int>> = emptyMap()

    override suspend fun tcpPingProxy(proxyName: String): Int =
        withContext(Dispatchers.IO) {
            val address = resolveProxyAddress(proxyName)
            if (address == null) {
                _tcpDelays.update { it - proxyName }
                return@withContext -1
            }
            val (host, port) = address
            // 绕开自家 VPN：把 socket 绑到非 VPN 的物理网络上，否则握手会被 TUN 吃掉绕回代理。
            val bypassNetwork = findBypassNetwork()
            val startMs = SystemClock.elapsedRealtime()
            val ok =
                runCatching {
                    // DNS 同样走物理网络，避免 VPN 的 Fake-IP 污染解析结果。
                    val inetAddr =
                        runCatching {
                            if (bypassNetwork != null) bypassNetwork.getAllByName(host) else null
                        }.getOrNull()?.firstOrNull()
                            ?: InetAddress.getByName(host)
                    Socket().use { socket ->
                        bypassNetwork?.bindSocket(socket)
                        socket.connect(InetSocketAddress(inetAddr, port), TCP_PING_TIMEOUT_MS)
                    }
                }.isSuccess
            if (ok) {
                val ms = (SystemClock.elapsedRealtime() - startMs).toInt().coerceAtLeast(1)
                _tcpDelays.update { it + (proxyName to ms) }
                ms
            } else {
                _tcpDelays.update { it - proxyName }
                -1
            }
        }

    /**
     * 找到一条非 VPN、有公网能力的物理网络（Wi-Fi/蜂窝），用于 TCP 握手测速绕开 TUN。
     * 找不到时返回 null，调用方降级为普通直连（VPN 开启时结果可能经过代理，仅供参考）。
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

    private suspend fun resolveProxyAddress(proxyName: String): Pair<String, Int>? {
        val profile = ServiceClient.profile().queryActive() ?: return null
        val profileId = profile.uuid.toString()
        if (profileId != tcpPingAddrCacheProfileId) {
            tcpPingAddrCache = loadProxyAddresses(profileId)
            tcpPingAddrCacheProfileId = profileId
        }
        return tcpPingAddrCache[proxyName]
    }

    private fun loadProxyAddresses(profileId: String): Map<String, Pair<String, Int>> {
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

    override suspend fun queryRules(): List<RuntimeRule> {
        connectCurrentBackend()
        return ServiceClient.clash().queryRules()
    }

    override suspend fun setRuleDisabled(index: Int, disabled: Boolean): Boolean {
        connectCurrentBackend()
        return ServiceClient.clash().setRuleDisabled(index, disabled)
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

    suspend fun refreshAll() {
        refreshCurrentProfile()
        refreshProxyGroups(force = true)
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
            .onFailure {
                // Publish what is actually true now: still running only if the owner
                // is still active, otherwise idle with the stop error attached.
                if (detectActiveOwner() != RuntimeOwner.None) {
                    publishRuntimeSnapshot(previousSnapshot)
                } else {
                    publishRuntimeSnapshot(
                        RuntimeStateMapper.idleSnapshot(targetMode, generation = generation)
                            .copy(lastError = it.message)
                    )
                }
                throw it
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
            publishRuntimeSnapshot(RuntimeStateMapper.idleSnapshot(configuredMode))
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

    private suspend fun handleRuntimeStopped(reason: String?) {
        if (isRemoteControllerActive()) {
            applyRemoteControllerState()
            return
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

    private fun handleRuntimeFailure(error: String?) {
        if (isRemoteControllerActive()) {
            applyRemoteControllerState()
            return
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

    private suspend fun refreshAllSafely() {
        val snapshot = _runtimeSnapshot.value
        if (snapshot.phase != RuntimePhase.Running && snapshot.owner != RuntimeOwner.RemoteController) {
            return
        }
        safeRun("ProxyFacade", "Refresh all runtime data") {
            withTimeoutOrNull(10_000L) { refreshAll() } ?: Timber.w("refreshAll timed out after 10s")
        }.onFailure { error ->
                if (snapshot.owner == RuntimeOwner.RemoteController) {
                    markRemoteControllerLost(error)
                }
                Timber.d(error, "Refresh runtime data skipped") }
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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun restartProxyGroupSyncLoop(priority: ProxySyncPriority) {
        scope.launch {
            proxyGroupSyncMutex.withLock {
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
                if (snapshot.owner == RuntimeOwner.RemoteController) {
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
        rootTunManager.scheduleRootTunBootstrap(
            scope = scope,
            snapshotProvider = { _runtimeSnapshot.value },
            onStatusResolved = { status, snapshot ->
                val configuredMode = networkSettingsStorage.runMode.value
                publishRuntimeSnapshot(
                    ProxyRuntimeOwnership.activeSnapshot(
                        owner = RuntimeOwner.RootTun,
                        configuredMode = configuredMode,
                        rootStatus = status,
                        localPhase = localRuntimePhaseForOwner(RuntimeOwner.RootTun),
                        localStartedAt = localRuntimeStartedAtForOwner(RuntimeOwner.RootTun),
                    )
                )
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

    private fun updateProfileReady(profile: Profile?) {
        val snapshot = _runtimeSnapshot.value
        publishRuntimeSnapshot(
            snapshot.copy(
                profileReady = profile != null,
                profileUuid = profile?.uuid?.toString() ?: snapshot.profileUuid,
                profileName = profile?.name ?: snapshot.profileName,
            )
        )
    }

    private fun updateGroupsReady(ready: Boolean) {
        publishRuntimeSnapshot(_runtimeSnapshot.value.copy(groupsReady = ready))
    }

    private fun handleProxyGroupsPublished(groups: List<ProxyGroupInfo>) {
        updateGroupsReady(groups.isNotEmpty())
        proxyGroupManager.updateResolvedPrimaryNode(_runtimeSnapshot.value, groups)
    }

    private fun updateTrafficReady() {
        if (!_runtimeSnapshot.value.trafficReady) {
            publishRuntimeSnapshot(_runtimeSnapshot.value.copy(trafficReady = true))
        }
    }

    private fun publishRuntimeSnapshot(snapshot: RuntimeSnapshot) {
        val normalized = snapshot.copy(running = snapshot.phase.running)
        _runtimeSnapshot.value = normalized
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
