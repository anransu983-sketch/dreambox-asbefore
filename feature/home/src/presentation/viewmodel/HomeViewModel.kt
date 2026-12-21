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

package com.suanran.dreambox.feature.home.presentation.viewmodel

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.contract.ProxySyncPriority
import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.traffic.TrafficData
import com.suanran.dreambox.core.contract.TrafficStatisticsRepository
import com.suanran.dreambox.core.model.traffic.StatisticsTimeRange
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.feature.home.domain.ProfileManagementUseCase
import com.suanran.dreambox.feature.home.domain.ProxyLifecycleUseCase
import com.suanran.dreambox.presentation.viewmodel.AndroidContractStateViewModel
import com.suanran.dreambox.presentation.viewmodel.LoadableState
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import com.suanran.dreambox.runtime.api.contract.ProxyControlContract
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeStateMapper
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.suanran.dreambox.locale.FlyTxt
import timber.log.Timber

enum class HomeProxyControlState {
    Idle,
    Connecting,
    Running,
    Lost,
    Disconnecting;

    val canInteract: Boolean
        get() = this == Idle || this == Running
}

class HomeViewModel(
    application: Application,
    private val proxyFacade: ProxyControlContract,
    private val profilesRepository: ProfileRepositoryContract,
    private val networkSettingsStore: NetworkSettingsReader,
    private val remoteControllerStore: RemoteControllerStoreReader,
    private val profileUseCase: ProfileManagementUseCase,
    private val lifecycleUseCase: ProxyLifecycleUseCase,
    private val trafficStatisticsRepository: TrafficStatisticsRepository,
) :
    AndroidContractStateViewModel<HomeViewModel.HomeUiState, HomeViewModel.HomeUiEffect>(
        application,
        HomeUiState(),
    ) {
    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _recommendedProfile = MutableStateFlow<Profile?>(null)
    val recommendedProfile: StateFlow<Profile?> = _recommendedProfile.asStateFlow()

    private val _profilesLoaded = MutableStateFlow(false)
    val profilesLoaded: StateFlow<Boolean> = _profilesLoaded.asStateFlow()

    // HOME-60：配置读取失败与「确实没有配置」分开，界面据此提示重试，
    // 不再把读取失败误报成无可用配置。
    private val _profilesLoadError = MutableStateFlow<String?>(null)
    val profilesLoadError: StateFlow<String?> = _profilesLoadError.asStateFlow()

    val hasEnabledProfile: StateFlow<Boolean> = profiles.map { list -> list.any { it.active } }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val runtimeSnapshot = proxyFacade.runtimeSnapshot
    val isRunning =
        runtimeSnapshot
            .map(RuntimeStateMapper::isActuallyRunning)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                RuntimeStateMapper.isActuallyRunning(runtimeSnapshot.value),
            )
    val isRemoteController: StateFlow<Boolean> =
        runtimeSnapshot
            .map { it.owner == RuntimeOwner.RemoteController }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                runtimeSnapshot.value.owner == RuntimeOwner.RemoteController,
            )
    val currentProfile = proxyFacade.currentProfile

    data class HomeProfileState(val profiles: List<Profile>, val profilesLoaded: Boolean, val recommendedProfile: Profile?, val hasEnabledProfile: Boolean, val currentProfile: Profile?)

    val homeProfileState: StateFlow<HomeProfileState> = combine(profiles, profilesLoaded, recommendedProfile, hasEnabledProfile, currentProfile) { p, loaded, recommended, hasEnabled, current -> HomeProfileState(p, loaded, recommended, hasEnabled, current) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeProfileState(profiles.value, profilesLoaded.value, recommendedProfile.value, hasEnabledProfile.value, currentProfile.value))

    val trafficData: StateFlow<TrafficData> = proxyFacade.trafficNow.map(TrafficData::from).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TrafficData.zero)

    /** 今日流量总字节（上+下）；统计仓里还没有今天的行就给 null（居民会走无数据的台词，不报假数）。 */
    val todayTrafficBytes: StateFlow<Long?> =
        trafficStatisticsRepository.getDailyTrafficFlow(StatisticsTimeRange.DAY)
            .map { days ->
                val now = java.util.Calendar.getInstance()
                days.firstOrNull { d ->
                    val c = java.util.Calendar.getInstance().apply { timeInMillis = d.dateMillis }
                    c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
                        c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
                }?.let { it.totalUpload + it.totalDownload }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val vpnController = VpnProxyController(viewModelScope, proxyFacade)

    private val _runMode = MutableStateFlow(RunMode.VpnService)
    val runMode: StateFlow<RunMode> = _runMode.asStateFlow()

    private var pendingStartRequest: PendingStartRequest? = null

    val vpnPrepareIntent = vpnController.vpnPrepareIntent

    val controlState: StateFlow<HomeProxyControlState> =
        combine(runtimeSnapshot, vpnController.pendingTransition) { snapshot, pendingTransition ->
                resolveControlState(snapshot.owner, snapshot.phase, pendingTransition)
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                resolveControlState(
                    runtimeSnapshot.value.owner,
                    runtimeSnapshot.value.phase,
                    vpnController.pendingTransition.value,
                ),
            )

    val tunnelMode: StateFlow<TunnelState.Mode?> = proxyFacade.tunnelMode
    val proxyGroups = proxyFacade.proxyGroups
    val connectionSnapshot = proxyFacade.connectionSnapshot

    private val _exitIpInfo = MutableStateFlow<ExitIpInfo?>(null)
    val exitIpInfo: StateFlow<ExitIpInfo?> = _exitIpInfo.asStateFlow()

    private val _exitIpLoading = MutableStateFlow(false)
    val exitIpLoading: StateFlow<Boolean> = _exitIpLoading.asStateFlow()

    // HOME-01：最近一次探测是否失败。失败时保留上次成功值展示，
    // 但界面必须标明「刷新失败，显示上次结果」，与从未探测/探测成功区分。
    private val _exitIpRefreshFailed = MutableStateFlow(false)
    val exitIpRefreshFailed: StateFlow<Boolean> = _exitIpRefreshFailed.asStateFlow()

    private var exitIpJob: Job? = null

    // HOME-02：在途探测的连接引用。fetch 是阻塞读，cancel 协程停不掉它，
    // 取代/作废探测时主动 disconnect 才能真正中断旧探测。
    @Volatile
    private var exitIpConnection: java.net.HttpURLConnection? = null

    // HP-6：出口 IP 探测代次。fetch 是阻塞式 HttpURLConnection，cancel 停不掉
    // 在途读；只认最新代次的回写，旧节点/旧刷新的结果不覆盖新结果。
    private var exitIpGeneration = 0
    private var reconcileJob: Job? = null
    private var lastReconcileTime = 0L

    private val mainProxyNode: StateFlow<Proxy?> =
        proxyFacade.resolvedPrimaryNode

    val selectedServerName: StateFlow<String?> =
        mainProxyNode
            .map { it?.name }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val selectedServerPing: StateFlow<Int?> =
        mainProxyNode
            // HP-22：65535 是测速失败哨兵，不是延迟，只认 1..5000。
            .map { node -> node?.delay?.takeIf { delay -> delay in 1..5_000 } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    init {
        refreshProfiles()
        reconcileRuntimeState()
        observeControlState()
        vpnController.observeRuntimeState()
        observeControllerMessages()
        observeRuntimeFailures()
        syncRunModeState()
        observeProfileChanges()
        observeSelectedNodeForExitIp()
    }

    private fun observeSelectedNodeForExitIp() {
        viewModelScope.launch {
            var first = true
            selectedServerName.collect {
                if (first) {
                    first = false
                    return@collect
                }
                if (controlState.value == HomeProxyControlState.Running) {
                    // 节点已换：旧 IP 是上一个节点的，先清掉再探，探失败也不留假数。
                    refreshExitIp(clearStale = true)
                }
            }
        }
    }

    fun refreshProfiles() {
        viewModelScope.launch {
            val snapshot = profileUseCase.queryProfiles()
            if (snapshot.error != null) {
                // HOME-60：读取失败不覆盖已有列表、不冒充「无配置」，
                // 错误上屏且留状态供启动入口区分提示。
                _profilesLoadError.value = snapshot.error
                _profilesLoaded.value = true
                showError("读取配置失败：${snapshot.error}，请重试")
                return@launch
            }
            _profilesLoadError.value = null
            _profiles.value = snapshot.profiles
            _recommendedProfile.value = snapshot.recommendedProfile
            _profilesLoaded.value = snapshot.loaded
        }
    }

    // 控制器消息流此前无人收集：启动失败/授权被拒只进日志、界面零反馈。
    // 接进现有的错误通道（showError），失败原因直接上屏。
    private fun observeControllerMessages() {
        viewModelScope.launch {
            vpnController.messages.collect { message -> showError(message) }
        }
    }

    private fun observeProfileChanges() {
        viewModelScope.launch {
            // A-05: key on the displayed fields, not just uuid — an
            // auto-update of the same profile changes expire/usage in
            // place and the home card must refresh too. distinctUntilChanged
            // on this tuple keeps it to actual changes, no high-frequency
            // recomposition (source/ageSecretKey deliberately excluded).
            proxyFacade.currentProfile
                .map { profile ->
                    profile?.let {
                        listOf<Any?>(
                            it.uuid,
                            it.name,
                            it.active,
                            it.upload,
                            it.download,
                            it.total,
                            it.expire,
                            it.updatedAt,
                        )
                    }
                }
                .distinctUntilChanged()
                .collect { refreshProfiles() }
        }
    }

    private fun observeControlState() {
        viewModelScope.launch {
            controlState.collect { state ->
                // 仪表盘出口 IP 自动探测：连上就探一次，不用再点「点击刷新」。
                if (state == HomeProxyControlState.Running) {
                    refreshExitIp()
                } else if (state == HomeProxyControlState.Idle) {
                    clearExitIp()
                }
                _uiState.update {
                    it.copy(
                        isStartingProxy = state == HomeProxyControlState.Connecting,
                        loadingProgress =
                            if (state == HomeProxyControlState.Connecting) {
                                FlyTxt.Home.Message.Preparing
                            } else {
                                null
                            },
                    )
                }
            }
        }
    }

    private fun syncRunModeState() {
        viewModelScope.launch {
            runtimeSnapshot
                .map {
                    RuntimeStateMapper.resolveDisplayMode(it, networkSettingsStore.runMode.value)
                }
                .distinctUntilChanged()
                .collect { refreshRunMode() }
        }
    }

    private fun observeRuntimeFailures() {
        viewModelScope.launch {
            runtimeSnapshot
                .drop(1)
                .map { snapshot -> Triple(snapshot.phase, snapshot.lastError, snapshot.generation) }
                .distinctUntilChanged()
                .collect { (phase, lastError, _) ->
                    if (phase == RuntimePhase.Failed && !lastError.isNullOrBlank()) {
                        showError(lastError)
                    }
                }
        }
    }

    fun refreshExitIp(force: Boolean = false, clearStale: Boolean = false) {
        if (controlState.value != HomeProxyControlState.Running) {
            // 未运行：作废在途探测，防止它在重新连上后把旧结果写回来。
            exitIpGeneration++
            cancelExitIpProbe()
            _exitIpInfo.value = null
            _exitIpLoading.value = false
            _exitIpRefreshFailed.value = false
            return
        }
        // 自动触发（连上/进首页）不打断在途探测；手动刷新与节点变化
        // 取代旧探测，不被吞掉，旧结果因代次不符被丢弃。
        if (!force && !clearStale && exitIpJob?.isActive == true) return
        val generation = ++exitIpGeneration
        cancelExitIpProbe()
        if (clearStale) _exitIpInfo.value = null
        _exitIpRefreshFailed.value = false
        exitIpJob = viewModelScope.launch {
            _exitIpLoading.value = true
            try {
                val info = withContext(Dispatchers.IO) { fetchExitIpInfo() }
                if (
                    generation == exitIpGeneration &&
                        controlState.value == HomeProxyControlState.Running
                ) {
                    if (info != null) {
                        _exitIpInfo.value = info
                        _exitIpRefreshFailed.value = false
                    } else {
                        // HOME-01：探测失败保留上次成功值，但置失败标记，
                        // 界面标明是旧值，不与探测成功/从未探测混同。
                        _exitIpRefreshFailed.value = true
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } finally {
                // 只有最新代次能关 loading，旧 job 的 finally 不误关新探测的状态。
                if (generation == exitIpGeneration) {
                    _exitIpLoading.value = false
                }
            }
        }
    }

    // HOME-02：cancel 协程 + disconnect 在途连接，阻塞读一并中断。
    private fun cancelExitIpProbe() {
        exitIpJob?.cancel()
        exitIpConnection?.disconnect()
        exitIpConnection = null
    }

    // HOME-03：本机直连 ip-api.com 探测，核心未向首页暴露本地代理端口，
    // 无法强制经代理出站；界面已标注口径（被分流排除时可能为直连 IP）。
    private fun fetchExitIpInfo(): ExitIpInfo? {
        return try {
            val conn = java.net.URL("https://ip-api.com/json/?fields=status,query,country,countryCode,regionName,isp,as")
                .openConnection() as java.net.HttpURLConnection
            exitIpConnection = conn
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            try {
                if (conn.responseCode !in 200..299) return null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = org.json.JSONObject(body)
                if (obj.optString("status") != "success") return null
                val ip = obj.optString("query").trim()
                if (ip.isBlank()) return null
                val country = obj.optString("country").trim()
                val region = obj.optString("regionName").trim()
                val code = obj.optString("countryCode").trim().ifBlank { null }
                val ispRaw = obj.optString("isp").trim()
                val asRaw = obj.optString("as").trim()
                val ispLabel = listOf(ispRaw, asRaw.substringBefore(" ").takeIf { it.startsWith("AS") })
                    .filterNotNull()
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" · ")
                    .ifBlank { null }
                val label = listOf(country, region).filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { null }
                ExitIpInfo(ip = ip, regionLabel = label, countryCode = code, isp = ispLabel)
            } finally {
                conn.disconnect()
                if (exitIpConnection === conn) exitIpConnection = null
            }
        } catch (error: CancellationException) {
            // HOME-02：取消不吞，旧探测不能把取消当失败结果回写。
            throw error
        } catch (_: Exception) {
            null
        }
    }

    fun clearExitIp() {
        exitIpGeneration++
        cancelExitIpProbe()
        _exitIpInfo.value = null
        _exitIpLoading.value = false
        _exitIpRefreshFailed.value = false
    }

    private val _primaryDelayTesting = MutableStateFlow(false)
    val primaryDelayTesting: StateFlow<Boolean> = _primaryDelayTesting.asStateFlow()

    /**
     * HP-12：测速对象就是延迟卡显示的 resolvedPrimaryNode 本人。
     * 旧实现测名为 Proxy 的组（或第一个 Selector 组）的 now，
     * 主节点经链式组/URLTest 解析时测的是别的节点，数字纹丝不动。
     * testing 状态上屏防连点，失败明确报错不只写日志。
     */
    fun testPrimaryNodeDelay() {
        if (controlState.value != HomeProxyControlState.Running) {
            showError("连接后才能测速")
            return
        }
        if (_primaryDelayTesting.value) return
        val targetName = mainProxyNode.value?.name?.takeIf { it.isNotBlank() }
        if (targetName == null) {
            showError("当前没有可测速的节点")
            return
        }
        // 找包含该真实节点的组：优先当前选中就是它的组（链式组/自动组解析后
        // 叶子挂在所属组里），否则第一个包含它的组。
        val groups = proxyGroups.value
        val containing = groups.filter { group ->
            group.proxies.any { it.name == targetName && !it.isGroup }
        }
        val group = containing.firstOrNull { it.now == targetName }
            ?: containing.firstOrNull()
        if (group == null) {
            showError("节点「$targetName」不在当前策略组里，刷新后再试")
            return
        }
        _primaryDelayTesting.value = true
        viewModelScope.launch {
            try {
                val delay = proxyFacade.healthCheckProxy(group.name, targetName)
                proxyFacade.refreshProxyGroup(group.name)
                if (delay !in 1..5_000) {
                    showError("测速失败：「$targetName」无响应")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Failed to test primary node delay")
                showError("测速失败：${error.message ?: "未知错误"}")
            } finally {
                _primaryDelayTesting.value = false
            }
        }
    }

    /**
     * 首页策略组快捷选节点。返回是否已受理：未运行/组不存在/组类型不支持手动选
     * 时明确报错并返回 false，调用方据此不关弹窗，避免假成功。
     * URLTest/Fallback 与代理页一致走 forceSelect（再点已固定节点=取消固定），
     * 不能走 selectProxy（内核会拒绝/忽略，旧实现静默失败）。
     */
    fun selectProxyNode(
        groupName: String,
        proxyName: String,
        onResult: (Boolean) -> Unit = {},
    ): Boolean {
        if (controlState.value != HomeProxyControlState.Running) {
            showError(FlyTxt.Proxy.Selection.RequireRunning)
            onResult(false)
            return false
        }
        val group = proxyGroups.value.firstOrNull { it.name == groupName }
        if (group == null) {
            showError("策略组「$groupName」已不存在，刷新后再试")
            onResult(false)
            return false
        }
        // HOME-12：组类型有 select/url-test 等别名拼写，先归一再判定，
        // 否则别名组被误报不支持手动选。
        val canonicalType = Proxy.Type.canonicalGroupType(group.type)
        val force =
            canonicalType == Proxy.Type.URLTest || canonicalType == Proxy.Type.Fallback
        if (!force && canonicalType != Proxy.Type.Selector) {
            showError("「$groupName」是 ${group.type} 组，不支持手动选节点")
            onResult(false)
            return false
        }
        val target = if (force && proxyName == group.fixed) "" else proxyName
        viewModelScope.launch {
            runCatching {
                if (force && target.isNotBlank()) {
                    // 与代理页一致：未测速/测速失败的节点先测活，
                    // 否则内核存活判定会忽略强制选择。
                    val delay = group.proxies.firstOrNull { it.name == target }?.delay
                    if (delay == null || delay !in 1..5000) {
                        runCatching { proxyFacade.healthCheckProxy(groupName, target) }
                            .onFailure { error ->
                                if (error is CancellationException) throw error
                            }
                    }
                }
                val ok =
                    if (force) {
                        proxyFacade.forceSelectProxy(groupName, target)
                    } else {
                        proxyFacade.selectProxy(groupName, target)
                    }
                if (ok) {
                    proxyFacade.refreshProxyGroup(groupName)
                    showMessage(
                        FlyTxt.Proxy.Selection.Switched.format(
                            target.ifBlank { FlyTxt.Proxy.Mode.Direct }
                        )
                    )
                } else {
                    showError(FlyTxt.Proxy.Selection.Failed)
                }
                // HOME-12：异步结果出来才回调，调用方据此关窗，
                // 不再点完立即关窗假装已切换。
                onResult(ok)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Failed to select node $proxyName in $groupName")
                showError(FlyTxt.Proxy.Selection.Error.format(error.message))
                onResult(false)
            }
        }
        return true
    }

    fun refreshRunMode() {
        _runMode.value = lifecycleUseCase.resolveDisplayMode(runtimeSnapshot.value)
    }

    // 首页活跃态只剩同步优先级这一件实事（原先喂的 speedHistory/connections
    // 两个状态流已无任何消费方，随死流一并删除）。
    fun setHomeScreenActive(isActive: Boolean) {
        proxyFacade.setProxyGroupSyncPriority(
            priority = if (isActive) ProxySyncPriority.SLOW else ProxySyncPriority.OFF,
            source = "home",
        )
    }

    fun reconcileRuntimeState() {
        if (reconcileJob?.isActive == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastReconcileTime < RECONCILE_MIN_INTERVAL_MS) return
        lastReconcileTime = now
        reconcileJob = viewModelScope.launch {
            runCatching {
                lifecycleUseCase.reconcileRuntimeState()
                refreshProfiles()
                refreshRunMode()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Failed to reconcile runtime state for home")
            }
        }
    }

    fun isCurrentProfile(profileId: UUID): Boolean = proxyFacade.currentProfile.value?.uuid == profileId

    fun switchActiveProfile(profileId: String) {
        viewModelScope.launch {
            profileUseCase.switchActiveProfile(
                profileId = profileId,
                isRunning = controlState.value == HomeProxyControlState.Running,
                runMode = networkSettingsStore.runMode.value,
                onSuccess = { refreshProfiles() },
                onError = { msg -> showError(FlyTxt.Home.Message.ConfigSwitchFailed.format(msg)) },
            )
        }
    }

    fun reloadProfile() {
        viewModelScope.launch {
            profileUseCase.reloadProfile(
                isRunning = controlState.value == HomeProxyControlState.Running,
                runMode = networkSettingsStore.runMode.value,
                onSuccess = { refreshProfiles() },
                onError = { msg -> showError(FlyTxt.Home.Message.ConfigSwitchFailed.format(msg)) },
            )
        }
    }

    fun switchRunMode(mode: RunMode) {
        viewModelScope.launch {
            lifecycleUseCase.switchRunMode(
                mode = mode,
                isRunning = controlState.value == HomeProxyControlState.Running,
                onSuccess = { _runMode.value = mode; refreshRunMode() },
                onError = { msg -> showError(FlyTxt.Home.Message.StartFailed.format(msg)) },
            )
        }
    }

    fun switchTunnelMode(mode: TunnelState.Mode) {
        // HP-11：未运行时出站模式切换不生效，明确提示不静默吞掉
        // （界面侧同时禁用分段控件，视觉与行为一致）。
        if (controlState.value != HomeProxyControlState.Running) {
            showError("连接后才能切换出站模式")
            return
        }
        viewModelScope.launch {
            lifecycleUseCase.switchTunnelMode(
                mode = mode,
                currentMode = tunnelMode.value,
                isRunning = controlState.value == HomeProxyControlState.Running,
                onError = { msg -> showError(FlyTxt.Home.Message.StartFailed.format(msg)) },
            )
        }
    }

    fun startProxy(profileId: String, mode: RunMode? = null) {
        if (!controlState.value.canInteract || controlState.value != HomeProxyControlState.Idle) {
            return
        }

        val request =
            PendingStartRequest(
                profileId = profileId,
                mode = mode ?: networkSettingsStore.runMode.value,
            )
        startProxyInternal(request)
    }

    // 内部启动口：跳过 controlState 守卫。VPN 授权回调是同步栈，controlState
    // （stateIn 缓存）此刻还停在 Connecting，公开入口的守卫会把重试静默吞掉
    // （首次连接必须再点一次的根源）；授权重试由控制器侧的
    // AwaitingPermission 状态把关，不需要再过一遍 UI 状态守卫。
    private fun startProxyInternal(request: PendingStartRequest) {
        pendingStartRequest = request
        vpnController.startProxy(
            mode = request.mode,
            onPreStart = {
                _runMode.value = request.mode
                if (request.mode == RunMode.Tun) {
                    val rootStatus = proxyFacade.evaluateRootAccess()
                    if (!rootStatus.canStartRootTun) { showError(rootStatus.rootTunBlockedMessage()); throw CancellationException("RootTun not available") }
                }
                withContext(Dispatchers.IO) {
                    if (request.profileId.isNotBlank()) { profilesRepository.setActiveProfile(java.util.UUID.fromString(request.profileId)) }
                    AutoStartSessionGate.clearManualPaused()
                }
            },
            onSuccess = { Timber.i("Home startProxy completed, mode=${request.mode}"); if (proxyFacade.isRemoteControllerActive()) { clearPendingStart(); vpnController.clearPendingTransition() } },
        )
    }

    fun onVpnPermissionResult(granted: Boolean) {
        val request = pendingStartRequest ?: return
        if (!granted) {
            clearPendingStart()
            vpnController.onVpnPermissionResult(false) {}
            return
        }
        vpnController.onVpnPermissionResult(true) {
            startProxyInternal(request)
        }
    }

    // Fault barrier: any stop failure is surfaced as UI error state (CE rethrown).
    @Suppress("TooGenericExceptionCaught")
    suspend fun stopProxy() {
        // HOME-62：启动中（Connecting）也允许停止，控制器会取消/等待
        // 启动协程后再停，不会停完又自己开。
        if (
            controlState.value != HomeProxyControlState.Running &&
                controlState.value != HomeProxyControlState.Connecting
        ) {
            return
        }

        vpnController.stopProxy(onPreStop = { AutoStartSessionGate.markManualPaused() })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun showError(error: String) = postError(error, HomeUiEffect.ShowError(error))

    private fun showMessage(message: String) = postMessage(message, HomeUiEffect.ShowMessage(message))

    fun consumeMessage() = clearMessageState()

    fun consumeError() = clearErrorState()

    private fun clearPendingStart() {
        pendingStartRequest = null
    }

    private fun resolveControlState(
        owner: RuntimeOwner,
        phase: RuntimePhase,
        pendingTransition: VpnProxyController.PendingTransition,
    ): HomeProxyControlState {
        if (owner == RuntimeOwner.RemoteController && phase == RuntimePhase.Failed) {
            return HomeProxyControlState.Lost
        }
        if (pendingTransition == VpnProxyController.PendingTransition.Stopping && phase != RuntimePhase.Stopping && phase != RuntimePhase.Idle && phase != RuntimePhase.Failed) { return HomeProxyControlState.Disconnecting }
        return when (phase) {
            RuntimePhase.Running -> HomeProxyControlState.Running
            RuntimePhase.Starting -> HomeProxyControlState.Connecting
            RuntimePhase.Stopping -> HomeProxyControlState.Disconnecting
            RuntimePhase.Idle,
            RuntimePhase.Failed ->
                when (pendingTransition) {
                    VpnProxyController.PendingTransition.AwaitingPermission,
                    VpnProxyController.PendingTransition.Starting -> HomeProxyControlState.Connecting
                    VpnProxyController.PendingTransition.Stopping -> HomeProxyControlState.Idle
                    VpnProxyController.PendingTransition.None -> HomeProxyControlState.Idle
                }
        }
    }

    private data class PendingStartRequest(
        val profileId: String,
        val mode: RunMode,
    )

    companion object {
        private const val RECONCILE_MIN_INTERVAL_MS = 1_000L
    }

    data class HomeUiState(
        override val isLoading: Boolean = false,
        val isStartingProxy: Boolean = false,
        val loadingProgress: String? = null,
        override val message: String? = null,
        override val error: String? = null,
    ) : LoadableState<HomeUiState> {
        override fun withLoading(loading: Boolean): HomeUiState = copy(isLoading = loading)

        override fun withError(error: String?): HomeUiState = copy(error = error)

        override fun withMessage(message: String?): HomeUiState = copy(message = message)
    }

    sealed interface HomeUiEffect {
        data class ShowMessage(val message: String) : HomeUiEffect
        data class ShowError(val message: String) : HomeUiEffect
    }
}
