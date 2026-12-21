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

package com.suanran.dreambox.feature.proxy.presentation.viewmodel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.AppSettingsReader
import com.suanran.dreambox.core.contract.ConnectionRepository
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.contract.ProxyDisplaySettingsReader
import com.suanran.dreambox.core.contract.ProxyGroupRepository
import com.suanran.dreambox.core.contract.ProxySelectTimeoutException
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.AccessControlMode
import com.suanran.dreambox.core.model.proxy.DelayTestMode
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyDisplayMode
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.core.model.proxy.ProxySortMode
import com.suanran.dreambox.core.util.AppBinding
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.core.util.ChainGroup
import com.suanran.dreambox.core.util.ChainGroupLogic
import com.suanran.dreambox.core.util.ChainGroupStore
import com.suanran.dreambox.core.util.ChainNodeCatalog
import com.suanran.dreambox.core.util.EnvironmentProbe
import com.suanran.dreambox.core.util.NodeVisibility
import com.suanran.dreambox.core.util.NodeVisibilityStore
import com.suanran.dreambox.feature.proxy.domain.ProxyHealthCheckUseCase
import com.suanran.dreambox.presentation.viewmodel.ContractStateViewModel
import com.suanran.dreambox.presentation.viewmodel.LoadableState
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.suanran.dreambox.locale.FlyTxt

class ProxyViewModel(
    private val proxyGroupRepository: ProxyGroupRepository,
    private val connectionRepository: ConnectionRepository,
    private val proxyDisplaySettingsStore: ProxyDisplaySettingsReader,
    appSettings: AppSettingsReader,
    private val healthCheck: ProxyHealthCheckUseCase,
    private val networkSettings: NetworkSettingsReader,
    private val profileRepository: ProfileRepositoryContract,
    private val networkSettingsController: NetworkSettingsControllerContract,
    private val privilegedAccess: com.suanran.dreambox.core.contract.PrivilegedAccessReader,
    private val runtimeRuleRepository: com.suanran.dreambox.core.contract.RuntimeRuleRepository,
    private val appContext: Context,
) :
    ContractStateViewModel<ProxyViewModel.ProxyUiState, ProxyViewModel.ProxyUiEffect>(
        ProxyUiState()
    ) {
    private val _testingGroupNames = MutableStateFlow<Set<String>>(emptySet())
    val testingGroupNames: StateFlow<Set<String>> = _testingGroupNames.asStateFlow()

    private val _testingProxyNames = MutableStateFlow<Set<String>>(emptySet())
    val testingProxyNames: StateFlow<Set<String>> = _testingProxyNames.asStateFlow()

    /** 当前策略组延迟测试进度（已测节点数/总节点数），null 表示无逐节点进度。 */
    private val _delayTestProgress = MutableStateFlow<DelayTestProgress?>(null)
    val delayTestProgress: StateFlow<DelayTestProgress?> = _delayTestProgress.asStateFlow()

    data class DelayTestProgress(val tested: Int, val total: Int)

    /** 防止并发分组测试（DreamBox: groupDelayTestInProgress boolean lock） */
    @Volatile
    private var groupDelayTestInProgress = false
    /** 防止单节点重复测试（DreamBox: pendingProxyDelayTests Set） */
    private val pendingProxyDelayTests = mutableSetOf<String>()
    @Volatile
    private var lastForceRefreshAtMs = 0L

    private companion object {
        const val FORCE_REFRESH_COOLDOWN_MS = 30_000L
        // HP-24：应用列表缓存有效期，过期后开抽屉后台刷新。
        const val BINDABLE_APPS_TTL_MS = 60_000L

        val BUILTIN_PROXY_TYPES =
            setOf(
                Proxy.Type.Direct,
                Proxy.Type.Reject,
                Proxy.Type.RejectDrop,
                Proxy.Type.Compatible,
                Proxy.Type.Pass,
                Proxy.Type.Dns,
                Proxy.Type.PassRule,
                Proxy.Type.Unknown,
            )
    }

    /** Shared selected group name for tablet dual-pane (left=groups, right=nodes). */
    private val _uiSelectedGroupName = MutableStateFlow<String?>(null)
    val uiSelectedGroupName: StateFlow<String?> = _uiSelectedGroupName.asStateFlow()

    fun selectUiGroup(name: String?) {
        _uiSelectedGroupName.value = name
    }

    private val groupSorter = ProxyGroupSorter()

    val sortMode: StateFlow<ProxySortMode> =
        proxyDisplaySettingsStore.sortMode.state.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            ProxySortMode.DEFAULT,
        )

    val displayMode: StateFlow<ProxyDisplayMode> = proxyDisplaySettingsStore.displayMode.state
        .map { it.normalized() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ProxyDisplayMode.DOUBLE_DETAILED)

    // 测速方式恒为面板测速（TCP 握手入口已删，见 NodeSortPopup 注释）。
    val delayTestMode: StateFlow<DelayTestMode> =
        networkSettings.delayTestMode.state
            .map { DelayTestMode.PANEL }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                DelayTestMode.PANEL,
            )

    fun setDelayTestMode(mode: DelayTestMode) {
        // 纯客户端展示/测速方式切换，无需重启内核。
        networkSettings.delayTestMode.set(mode)
    }

    /** 当前配置的节点隐藏/删除状态；隐藏可恢复，删除只能重新配置恢复（见 NodeVisibilityStore）。 */
    private val _nodeVisibility = MutableStateFlow(NodeVisibility())
    val nodeVisibility: StateFlow<NodeVisibility> = _nodeVisibility.asStateFlow()

    /** 可被隔离绑定的已安装应用（绑定抽屉打开时懒加载）。 */
    data class BindableApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        /** 该包存在的 Android 用户（主用户/工作资料等）。 */
        val userIds: List<Int> = emptyList(),
    ) {
        val userBadge: String
            get() =
                when {
                    userIds.size > 1 -> "多用户"
                    userIds.isNotEmpty() &&
                        userIds.first() != android.os.Process.myUid() / 100000 -> "其他用户"
                    else -> ""
                }
    }

    /** 应用隔离绑定（全局存储，见 AppBindingStore）：绑定的应用只走指定节点，节点不在或不通就断网。 */
    private val _appBindings = MutableStateFlow<List<AppBinding>>(emptyList())
    val appBindings: StateFlow<List<AppBinding>> = _appBindings.asStateFlow()

    /** 链式组定义（全局存储，见 ChainGroupStore）：入口→出口 dialer-proxy，手动 select 不漂移。 */
    private val _chainGroups = MutableStateFlow<List<ChainGroup>>(emptyList())
    val chainGroups: StateFlow<List<ChainGroup>> = _chainGroups.asStateFlow()

    /** 跨全部配置的真实节点目录（链式组入口/出口选择器用，1.276）。 */
    private val _chainScan = MutableStateFlow(ChainNodeCatalog.Scan())
    val chainScan: StateFlow<ChainNodeCatalog.Scan> = _chainScan.asStateFlow()

    /** 链式组一键自检状态（1.277）：按链式组 id 存，逐段结果+结论。 */
    data class ChainSelfCheckState(
        val running: Boolean = false,
        val segments: List<ChainGroupLogic.SegmentResult> = emptyList(),
        val conclusion: String? = null,
    )

    private val _chainSelfChecks =
        MutableStateFlow<Map<String, ChainSelfCheckState>>(emptyMap())
    val chainSelfChecks: StateFlow<Map<String, ChainSelfCheckState>> =
        _chainSelfChecks.asStateFlow()

    /** 触发时强停绑定应用（需 Shizuku，默认关）。 */
    private val _appBindingForceStopOnTrip = MutableStateFlow(false)
    val appBindingForceStopOnTrip: StateFlow<Boolean> =
        _appBindingForceStopOnTrip.asStateFlow()

    /** 触发时冻结绑定应用（需 root/Shizuku，默认关）。 */
    private val _appBindingFreezeOnTrip = MutableStateFlow(false)
    val appBindingFreezeOnTrip: StateFlow<Boolean> = _appBindingFreezeOnTrip.asStateFlow()

    /** 强隔离特权状态：root / Shizuku 是否已授权，决定强停与冻结开关能不能开。 */
    data class AppBindingPrivilegeStatus(
        val rootGranted: Boolean = false,
        val shizukuGranted: Boolean = false,
        val checked: Boolean = false,
    ) {
        val available: Boolean
            get() = rootGranted || shizukuGranted
    }

    private val _appBindingPrivilege = MutableStateFlow(AppBindingPrivilegeStatus())
    val appBindingPrivilege: StateFlow<AppBindingPrivilegeStatus> =
        _appBindingPrivilege.asStateFlow()

    /** 打开应用隔离页时重新检测 root / Shizuku 授权状态。 */
    fun refreshAppBindingPrivilege() {
        viewModelScope.launch {
            val status =
                withContext(Dispatchers.IO) {
                    AppBindingPrivilegeStatus(
                        rootGranted = privilegedAccess.hasRootAccess(),
                        shizukuGranted =
                            privilegedAccess.isShizukuRunning() &&
                                privilegedAccess.hasShizukuPermission(),
                        checked = true,
                    )
                }
            _appBindingPrivilege.value = status
        }
    }

    /** 一键自检单项结果：状态只认实查证据，查不到就是不过/未核并写清原因。 */
    data class IsolationSelfCheckItem(
        val name: String,
        val status: String,
        val detail: String,
    )

    private val _isolationSelfCheckRunning = MutableStateFlow(false)
    val isolationSelfCheckRunning: StateFlow<Boolean> = _isolationSelfCheckRunning.asStateFlow()

    private val _isolationSelfCheckItems =
        MutableStateFlow<List<IsolationSelfCheckItem>>(emptyList())
    val isolationSelfCheckItems: StateFlow<List<IsolationSelfCheckItem>> =
        _isolationSelfCheckItems.asStateFlow()

    /**
     * 一键自检：常驻链、出口一致、DNS、STUN 回显、进程归属、VPN 可见性一次查完。
     * 每一项都以实查证据判定；探针不通、链读不到、基线缺失分别报不过/未核，不假过。
     */
    fun runIsolationSelfCheck() {
        if (_isolationSelfCheckRunning.value) return
        _isolationSelfCheckRunning.value = true
        viewModelScope.launch {
            val items =
                withContext(Dispatchers.IO) {
                    runCatching { buildIsolationSelfCheckItems() }
                        .getOrElse { error ->
                            listOf(
                                IsolationSelfCheckItem(
                                    "自检",
                                    "不过",
                                    "自检异常：${error.message ?: error.javaClass.simpleName}",
                                )
                            )
                        }
                }
            _isolationSelfCheckItems.value = items
            _isolationSelfCheckRunning.value = false
            timber.log.Timber.i(
                "isolation self-check: " +
                    items.joinToString(" | ") { "${it.name}=${it.status}(${it.detail})" }
            )
        }
    }

    /**
     * 绑定应用路径上 STUN 是否先被拦截：比较生效规则里绑定 PROCESS-NAME 规则与首条
     * STUN 拦截规则的顺序。返回说明文本；拦截在前时 intercepted=true。
     */
    private suspend fun stunRuleOrder(packageName: String): Pair<Boolean, String> {
        val rules = runCatching { runtimeRuleRepository.queryRules() }.getOrNull()
            ?: return false to "规则读取失败"
        val stunPorts = setOf(3478, 3479, 5349, 19302, 19305)
        fun payloadHitsStunPort(payload: String): Boolean {
            for (token in payload.split(',', '/', '(', ')')) {
                val parts = token.trim().split('-')
                val nums = parts.mapNotNull { it.trim().toIntOrNull() }
                if (nums.size == 1 && nums[0] in stunPorts) return true
                if (nums.size == 2 && stunPorts.any { it in nums[0]..nums[1] }) return true
            }
            return false
        }
        val bindingIndex =
            rules.indexOfFirst { rule ->
                !rule.disabled &&
                    (rule.proxy.startsWith("__appbind_") ||
                        (rule.type.equals("PROCESS-NAME", ignoreCase = true) &&
                            rule.payload.contains(packageName)))
            }
        val stunRejectIndex =
            rules.indexOfFirst { rule ->
                !rule.disabled &&
                    (rule.proxy.equals("REJECT", ignoreCase = true) ||
                        rule.proxy.equals("REJECT-DROP", ignoreCase = true)) &&
                    (rule.payload.contains("stun", ignoreCase = true) ||
                        payloadHitsStunPort(rule.payload))
            }
        return when {
            stunRejectIndex < 0 -> false to "生效规则无 STUN 拦截规则"
            bindingIndex < 0 -> false to "绑定规则未找到"
            stunRejectIndex < bindingIndex ->
                true to "STUN 拦截规则在绑定规则之前（第 ${stunRejectIndex + 1} 条）"
            else -> false to "绑定规则在 STUN 拦截之前，STUN 经绑定节点出"
        }
    }

    private suspend fun buildIsolationSelfCheckItems(): List<IsolationSelfCheckItem> {
        val filesDir = appContext.filesDir
        val enabled = AppBindingStore.load(filesDir).filter { it.enabled }
        if (enabled.isEmpty()) {
            return listOf(IsolationSelfCheckItem("绑定", "未核", "没有启用的隔离绑定"))
        }
        val items = mutableListOf<IsolationSelfCheckItem>()
        val boundUids = enabled.flatMap { resolveBindingUids(it) }.distinct().sorted()
        val chain = privilegedAccess.readIsolationChain(boundUids)

        // 1) 常驻链
        items +=
            when {
                chain == null ->
                    IsolationSelfCheckItem("常驻链", "不过", "无 root 或链读取失败，无法核")
                !chain.v4ChainPresent || !chain.v6ChainPresent ->
                    IsolationSelfCheckItem(
                        "常驻链",
                        "不过",
                        "链缺失（v4=${chain.v4ChainPresent}，v6=${chain.v6ChainPresent}）",
                    )
                !chain.v4ShapeOk || !chain.v6ShapeOk ->
                    IsolationSelfCheckItem("常驻链", "不过", "链形态异常（DROP 不在链尾）")
                boundUids.isEmpty() ->
                    IsolationSelfCheckItem("常驻链", "未核", "绑定 UID 解析不到")
                !chain.coveredUids.containsAll(boundUids) ->
                    IsolationSelfCheckItem(
                        "常驻链",
                        "不过",
                        "覆盖 ${chain.coveredUids.size}/${boundUids.size} 个绑定 UID",
                    )
                else ->
                    IsolationSelfCheckItem(
                        "常驻链",
                        "过",
                        "v4/v6 链在位，覆盖 ${boundUids.size} 个绑定 UID" +
                            "，DROP 计数 v4 ${chain.dropPacketsV4}/v6 ${chain.dropPacketsV6}",
                    )
            }

        val credentials = EnvironmentProbe.readProbeCredentials(filesDir)
        val probeExitByIndex = mutableMapOf<Int, String?>()

        // 2) 出口一致（逐绑定）
        for ((index, binding) in enabled.withIndex()) {
            val exitIp =
                EnvironmentProbe.probeExitIpViaSocks(
                    EnvironmentProbe.probePort(index),
                    credentials.first,
                    credentials.second,
                )
            probeExitByIndex[index] = exitIp
            items +=
                when {
                    exitIp == null ->
                        IsolationSelfCheckItem(
                            "出口·${binding.appLabel}",
                            "不过",
                            "出口探针不通（代理未运行或节点不通）",
                        )
                    binding.baselineExitIp.isBlank() ->
                        IsolationSelfCheckItem(
                            "出口·${binding.appLabel}",
                            "未核",
                            "出口 $exitIp，基线未建立",
                        )
                    exitIp == binding.baselineExitIp ->
                        IsolationSelfCheckItem("出口·${binding.appLabel}", "过", "出口 $exitIp 与基线一致")
                    else ->
                        IsolationSelfCheckItem(
                            "出口·${binding.appLabel}",
                            "不过",
                            "出口 $exitIp 与基线 ${binding.baselineExitIp} 不一致",
                        )
                }
        }

        // 3) DNS：链覆盖保证 53/853 无直连出口，且 DNS 能经绑定通道往返，两项都真才算过。
        val chainCoversDns =
            chain != null &&
                chain.v4ShapeOk &&
                chain.v6ShapeOk &&
                boundUids.isNotEmpty() &&
                chain.coveredUids.containsAll(boundUids)
        for ((index, binding) in enabled.withIndex()) {
            val dnsOk =
                EnvironmentProbe.probeDnsViaSocks(
                    EnvironmentProbe.probePort(index),
                    credentials.first,
                    credentials.second,
                )
            items +=
                when {
                    !chainCoversDns ->
                        IsolationSelfCheckItem(
                            "DNS·${binding.appLabel}",
                            "不过",
                            "常驻链未覆盖，53/853 直连旁路未堵实",
                        )
                    !dnsOk ->
                        IsolationSelfCheckItem("DNS·${binding.appLabel}", "不过", "DNS 经绑定通道不通")
                    else ->
                        IsolationSelfCheckItem(
                            "DNS·${binding.appLabel}",
                            "过",
                            "链堵直连，DNS 经绑定通道往返正常",
                        )
                }
        }

        // 4) STUN 回显（探针 listener 直绑节点不走规则，拦截与否按绑定应用路径的规则顺序判定）
        for ((index, binding) in enabled.withIndex()) {
            val probe =
                EnvironmentProbe.probeStunSrflxViaSocks(
                    EnvironmentProbe.probePort(index),
                    credentials.first,
                    credentials.second,
                )
            val srflx = probe.srflx
            val expected = binding.baselineExitIp.ifBlank { probeExitByIndex[index].orEmpty() }
            val (intercepted, ruleDiag) = stunRuleOrder(binding.packageName)
            items +=
                when {
                    srflx == null && intercepted ->
                        IsolationSelfCheckItem(
                            "STUN·${binding.appLabel}",
                            "过",
                            "STUN 被拦截（$ruleDiag）",
                        )
                    srflx == null ->
                        IsolationSelfCheckItem(
                            "STUN·${binding.appLabel}",
                            "未核",
                            "STUN 未查到回显（${probe.failures.joinToString("；")}；$ruleDiag）",
                        )
                    expected.isBlank() ->
                        IsolationSelfCheckItem(
                            "STUN·${binding.appLabel}",
                            "未核",
                            "回显 $srflx，无基线可比",
                        )
                    srflx == expected ->
                        IsolationSelfCheckItem("STUN·${binding.appLabel}", "过", "回显 $srflx 与出口一致")
                    else ->
                        IsolationSelfCheckItem(
                            "STUN·${binding.appLabel}",
                            "不过",
                            "回显 $srflx 与出口 $expected 不一致",
                        )
                }
        }

        // 5) 进程归属：绑定 UID 全被链覆盖才算过；系统代发归属自检不了，单列未核。
        items +=
            when {
                chain == null ->
                    IsolationSelfCheckItem("进程归属", "不过", "无 root，无法核 UID 覆盖")
                boundUids.isEmpty() ->
                    IsolationSelfCheckItem("进程归属", "未核", "绑定 UID 解析不到")
                chain.coveredUids.containsAll(boundUids) ->
                    IsolationSelfCheckItem(
                        "进程归属",
                        "过",
                        "绑定 UID ${boundUids.size} 个全被常驻链覆盖",
                    )
                else ->
                    IsolationSelfCheckItem(
                        "进程归属",
                        "不过",
                        "覆盖 ${chain.coveredUids.size}/${boundUids.size} 个绑定 UID",
                    )
            }
        // 6) 系统代发归属：扫当前连接里绑定应用相关域名是否由绑定进程发出。
        items += systemDelegatedItem(enabled.map { it.packageName })
        // 7) VPN 可见性：只读核应用能看到的面——系统 VPN 网络与隧道网卡枚举。
        items += vpnVisibilityItem()
        return items
    }

    /**
     * 系统代发归属扫描：当前连接里出现绑定应用相关域名（anthropic/claude）时，
     * 核对发出进程是否为绑定包。无样本只能报未核，样本全归绑定进程才报过。
     */
    private suspend fun systemDelegatedItem(boundPackages: List<String>): IsolationSelfCheckItem {
        val snapshot =
            runCatching { connectionRepository.queryConnections() }.getOrNull()
                ?: return IsolationSelfCheckItem("系统代发归属", "未核", "连接列表读取失败")
        fun field(conn: com.suanran.dreambox.core.model.ConnectionInfo, key: String): String =
            Regex(""""$key"\s*:\s*"([^"]*)"""")
                .find(conn.toString())
                ?.groupValues
                ?.get(1)
                ?.trim()
                .orEmpty()
        val relevant =
            snapshot.connections.filter { conn ->
                val host = (field(conn, "sniffHost") + " " + field(conn, "host")).lowercase()
                "anthropic" in host || "claude" in host
            }
        if (relevant.isEmpty()) {
            return IsolationSelfCheckItem(
                "系统代发归属",
                "未核",
                "当前连接无 Claude 相关域名样本，代发流量无从核",
            )
        }
        val foreign =
            relevant.filter { conn ->
                val pkg = field(conn, "packageName")
                val process = field(conn, "process")
                boundPackages.none { pkg == it || process.contains(it) }
            }
        return if (foreign.isEmpty()) {
            IsolationSelfCheckItem(
                "系统代发归属",
                "过",
                "当前 ${relevant.size} 条 Claude 相关连接均归绑定进程",
            )
        } else {
            val first = foreign.first()
            IsolationSelfCheckItem(
                "系统代发归属",
                "不过",
                "${field(first, "host")} 由 ${field(first, "process").ifBlank { "未知进程" }} 发出",
            )
        }
    }

    /**
     * VPN 可见性：以普通应用的视角只读核两件事——系统里有没有 VPN 网络
     * （ConnectivityManager 可直接查到），以及隧道网卡能否被枚举。
     * 有 VPN 网络即报不过；无 VPN 网络但隧道网卡可枚举时报未核（可见面存在，
     * 应用是否据此识别取决于它自己的查法）；两项都查不到才报过。
     */
    private fun vpnVisibilityItem(): IsolationSelfCheckItem {
        val connectivity =
            appContext.getSystemService(ConnectivityManager::class.java)
                ?: return IsolationSelfCheckItem("VPN可见性", "未核", "连接服务读取失败")
        val vpnOwners =
            runCatching {
                connectivity.allNetworks.mapNotNull { network ->
                    val caps =
                        connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        return@mapNotNull null
                    }
                    if (android.os.Build.VERSION.SDK_INT < 31) return@mapNotNull ""
                    appContext.packageManager.getPackagesForUid(caps.ownerUid)
                        ?.firstOrNull()
                        .orEmpty()
                }
            }.getOrNull()
                ?: return IsolationSelfCheckItem("VPN可见性", "未核", "网络列表读取失败")
        val vpnNetworks = vpnOwners.size
        val tunnelInterfaces =
            runCatching {
                java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                    .filter { iface ->
                        runCatching { iface.isUp && !iface.isLoopback && iface.isPointToPoint }
                            .getOrDefault(false)
                    }
                    .map { it.name }
            }.getOrNull()
        val runningServices =
            runCatching {
                appContext.getSystemService(android.app.ActivityManager::class.java)
                    ?.getRunningServices(Int.MAX_VALUE)
                    ?.map { it.service.className }
                    .orEmpty()
            }.getOrDefault(emptyList())
        val serviceDetail =
            when {
                "com.suanran.dreambox.runtime.service.android.IsolationGuardService" in runningServices ->
                    "，守护运行中"
                "com.suanran.dreambox.runtime.service.android.TunService" in runningServices ->
                    "，主VPN运行中"
                else -> ""
            }
        return when {
            vpnNetworks > 0 ->
                IsolationSelfCheckItem(
                    "VPN可见性",
                    "不过",
                    "系统存在 $vpnNetworks 个 VPN 网络" +
                        vpnOwners.filter { it.isNotBlank() }.distinct().takeIf { it.isNotEmpty() }
                            ?.let { "（归属 ${it.joinToString("、")}）" }
                            .orEmpty() +
                        serviceDetail +
                        "，应用可直接查到",
                )
            tunnelInterfaces == null ->
                IsolationSelfCheckItem("VPN可见性", "未核", "无 VPN 网络，网卡枚举读取失败")
            tunnelInterfaces.isNotEmpty() ->
                IsolationSelfCheckItem(
                    "VPN可见性",
                    "未核",
                    "无 VPN 网络，但隧道网卡可枚举：${tunnelInterfaces.joinToString("、")}",
                )
            else ->
                IsolationSelfCheckItem("VPN可见性", "过", "无 VPN 网络，网卡枚举无隧道网卡")
        }
    }

    private fun resolveBindingUids(binding: AppBinding): List<Int> {
        val appId =
            runCatching {
                    appContext.packageManager.getPackageUid(binding.packageName, 0) % 100000
                }
                .getOrNull()
                ?: return emptyList()
        val userIds =
            binding.userIds.ifEmpty { listOf(android.os.Process.myUid() / 100000) }
        return userIds.map { userId -> userId * 100000 + appId }
    }

    private val _bindableApps = MutableStateFlow<List<BindableApp>>(emptyList())
    val bindableApps: StateFlow<List<BindableApp>> = _bindableApps.asStateFlow()

    private val _bindableAppsLoading = MutableStateFlow(false)
    val bindableAppsLoading: StateFlow<Boolean> = _bindableAppsLoading.asStateFlow()

    val proxyGroups: StateFlow<List<ProxyGroupInfo>> =
        combine(
            proxyGroupRepository.proxyGroups,
            proxyGroupRepository.tcpDelays,
            delayTestMode,
            _nodeVisibility,
        ) { groups, tcpOverlay, mode, visibility ->
            val excluded = visibility.excluded
            val visible =
                groups
                    .filterNot(ProxyGroupInfo::hidden)
                    // 应用隔离的内部组不进代理页：它不是用户可选的策略组。
                    .filterNot { it.name.startsWith("__appbind_") }
                    .map { group ->
                    if (excluded.isEmpty()) {
                        group
                    } else {
                        group.copy(proxies = group.proxies.filterNot { it.name in excluded })
                    }
                }
            if (mode == DelayTestMode.TCP && tcpOverlay.isNotEmpty()) {
                // TCP 模式：用直连握手测速结果覆盖展示。
                visible.map { group ->
                    group.copy(
                        proxies = group.proxies.map { proxy ->
                            tcpOverlay[proxy.name]?.let { proxy.copy(delay = it) } ?: proxy
                        },
                    )
                }
            } else {
                visible
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val activeSyncSources = mutableSetOf<String>()

    init {
        proxyGroupRepository.warmUpProxyGroups()
        // 保活 isRunning 的 WhileSubscribed 上游，保证点击时读到的是当前运行状态。
        viewModelScope.launch { connectionRepository.isRunning.collect { } }
        viewModelScope.launch {
            proxyGroups
                .distinctUntilChangedBy { groups -> groups.map(ProxyGroupInfo::name) }
                .collect { groups -> groupSorter.track(groups) }
        }
        viewModelScope.launch {
            // 隐藏/删除状态按配置存：原始组/成员集合变化（切配置、订阅更新）时跟着重读，
            // 不能只看组名——两个配置的组名可能完全一样。
            proxyGroupRepository.proxyGroups
                .distinctUntilChangedBy { groups ->
                    groups.map { group -> group.name to group.proxies.map { it.name } }
                }
                .collect { reloadNodeVisibility() }
        }
        viewModelScope.launch { reloadAppBindings() }
        viewModelScope.launch { reloadChainGroups() }
    }

    val sortedProxyGroups: StateFlow<List<ProxyGroupInfo>> =
        groupSorter.bind(scope = viewModelScope, proxyGroups = proxyGroups, sortMode = sortMode)

    fun ensureCoreLoaded(isActive: Boolean, source: String = "proxy_page") {
        val changed =
            if (isActive) {
                activeSyncSources.add(source)
            } else {
                activeSyncSources.remove(source)
            }
        if (!changed) return
        healthCheck.updateSyncPriority(isActive, source)
        if (isActive) {
            viewModelScope.launch {
                runCatching { healthCheck.warmUpIfNeeded(isActive, proxyGroups.value) }
                    .onFailure { error -> if (error is CancellationException) throw error }
            }
        }
    }

    /**
     * 当应用在代理页面激活时返回前台时调用。
     * 使用短超时避免阻塞UI；强刷带冷却，避免多窗口/分屏下 ON_RESUME 连发导致全量 JNI 查询。
     */
    fun onForegroundResume() {
        if (activeSyncSources.isEmpty()) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastForceRefreshAtMs < FORCE_REFRESH_COOLDOWN_MS) return
        lastForceRefreshAtMs = nowMs
        viewModelScope.launch {
            runCatching {
                withTimeoutOrNull(800L) {
                    proxyGroupRepository.refreshProxyGroups(force = true)
                }
            }.onFailure { error -> if (error is CancellationException) throw error }
        }
    }

    fun refreshGroup(groupName: String) {
        viewModelScope.launch {
            runCatching {
                withTimeoutOrNull(500L) {
                    proxyGroupRepository.refreshProxyGroup(groupName)
                }
            }.onFailure { error -> if (error is CancellationException) throw error }
        }
    }

    fun testDelay(groupName: String? = null) {
        if (groupDelayTestInProgress) return
        groupDelayTestInProgress = true
        viewModelScope.launch {
            var markedTargets: Set<String> = emptySet()
            try {
                setLoading(true)
                clearError()
                val currentGroups = proxyGroups.value
                if (groupName != null) {
                    // 只报一条：此前连发两条 message，提示接通后会连弹两次。
                    showMessage(FlyTxt.Proxy.Testing.Group.format(groupName))
                    val targets = currentGroups.firstOrNull { group -> group.name == groupName }?.proxies.orEmpty().map { proxy -> proxy.name }
                    markedTargets = setOf(groupName)
                    _testingGroupNames.update { it + markedTargets }
                    if (targets.isNotEmpty()) {
                        _delayTestProgress.value = DelayTestProgress(tested = 0, total = targets.size)
                    }
                    setLoading(false)
                    val error =
                        healthCheck.runGroupHealthCheck(groupName, targets) { tested, total ->
                            _delayTestProgress.value = DelayTestProgress(tested = tested, total = total)
                        }
                    error?.let { thrown ->
                        showError(FlyTxt.Proxy.Testing.Failed.format(thrown.message))
                    }
                } else {
                    showMessage(FlyTxt.Proxy.Testing.All)
                    markedTargets = currentGroups.mapTo(linkedSetOf()) { it.name }
                    _testingGroupNames.update { it + markedTargets }
                    setLoading(false)
                    val result = healthCheck.runHealthCheck(groupName, currentGroups)
                    if (result.testingTargets.isNotEmpty()) {
                        delay(result.settleDelayMs)
                    }
                    result.error?.let { thrown ->
                        showError(FlyTxt.Proxy.Testing.Failed.format(thrown.message))
                    }
                }
            } finally {
                if (markedTargets.isNotEmpty()) {
                    _testingGroupNames.update { it - markedTargets }
                }
                _delayTestProgress.value = null
                groupDelayTestInProgress = false
            }
        }
    }

    fun setSortMode(mode: ProxySortMode) {
        proxyDisplaySettingsStore.sortMode.set(mode)
    }

    fun setDisplayMode(mode: ProxyDisplayMode) {
        proxyDisplaySettingsStore.displayMode.set(mode)
    }

    fun selectProxy(groupName: String, proxyName: String) {
        // 预览态没有可切换的内核，patchSelector 必然失败；明确提示而不是让点击看似无响应。
        if (!connectionRepository.isRunning.value) {
            showMessage(FlyTxt.Proxy.Selection.RequireRunning)
            return
        }
        viewModelScope.launch {
            runCatching {
                    val success = proxyGroupRepository.selectProxy(groupName, proxyName)
                    if (success) {
                        showMessage(FlyTxt.Proxy.Selection.Switched.format(proxyName))
                    } else {
                        showError(FlyTxt.Proxy.Selection.Failed)
                    }
                }
                .onFailure { error ->
                    if (error is ProxySelectTimeoutException) {
                        showError(FlyTxt.Proxy.Selection.Timeout)
                    } else {
                        showError(FlyTxt.Proxy.Selection.Error.format(error.message))
                    }
                }
        }
    }

    fun forceSelectProxy(groupName: String, proxyName: String) {
        if (!connectionRepository.isRunning.value) {
            showMessage(FlyTxt.Proxy.Selection.RequireRunning)
            return
        }
        viewModelScope.launch {
            runCatching {
                if (proxyName.isNotBlank() && isNodeLivenessUnknown(groupName, proxyName)) {
                    // Go 侧 URLTest/Fallback 的存活判定会忽略未测速/测速失败节点的强制选择，先测活再固定
                    _testingProxyNames.update { it + proxyName }
                    try {
                        runCatching { healthCheck.runProxyHealthCheck(groupName, proxyName) }.onFailure { error -> if (error is CancellationException) throw error }
                    } finally {
                        _testingProxyNames.update { it - proxyName }
                    }
                }
                val success = proxyGroupRepository.forceSelectProxy(groupName, proxyName)
                if (success) {
                    val target = proxyName.ifBlank { FlyTxt.Proxy.Mode.Direct }
                    showMessage(FlyTxt.Proxy.Selection.Switched.format(target))
                } else {
                    showError(FlyTxt.Proxy.Selection.Failed)
                }
            }.onFailure { error ->
                if (error is ProxySelectTimeoutException) {
                    showError(FlyTxt.Proxy.Selection.Timeout)
                } else {
                    showError(FlyTxt.Proxy.Selection.Error.format(error.message))
                }
            }
        }
    }

    /** 节点当前无有效延迟（未测速或测速失败）时需要先测活，否则 Go 侧存活判定会忽略强制选择。 */
    private fun isNodeLivenessUnknown(groupName: String, proxyName: String): Boolean {
        val proxy = proxyGroups.value.firstOrNull { group -> group.name == groupName }?.proxies?.firstOrNull { proxy -> proxy.name == proxyName }?: return false
        return proxy.delay !in 1..5000
    }

    fun testProxyDelay(proxyName: String) {
        val groupName = proxyGroups.value.firstOrNull { group ->
            group.proxies.any { it.name == proxyName }
        }?.name ?: return
        testProxyDelay(groupName, proxyName)
    }

    fun testProxyDelay(groupName: String, proxyName: String) {
        if (!pendingProxyDelayTests.add(proxyName)) return
        viewModelScope.launch {
            _testingProxyNames.update { it + proxyName }
            try {
                runCatching { healthCheck.runProxyHealthCheck(groupName, proxyName) }
                delay(500L)
            } finally {
                _testingProxyNames.update { it - proxyName }
                pendingProxyDelayTests.remove(proxyName)
            }
        }
    }

    /** 隐藏节点：从列表与编译配置里滤掉，但保留在「已隐藏节点」里可恢复。 */
    fun hideNode(proxyName: String) {
        updateNodeVisibility(proxyName, hide = true)
    }

    /** 删除节点：滤掉且不提供恢复入口，想恢复只能重新配置（重新导入该配置）。 */
    fun deleteNode(proxyName: String) {
        updateNodeVisibility(proxyName, hide = false)
    }

    /** 恢复一个已隐藏节点。已删除节点没有恢复入口，不走这里。 */
    fun restoreNode(proxyName: String) {
        viewModelScope.launch {
            val profileDir = resolveActiveProfileDir() ?: return@launch
            val updated =
                withContext(Dispatchers.IO) {
                    val current = NodeVisibilityStore.load(profileDir)
                    val next = current.copy(hidden = current.hidden - proxyName)
                    NodeVisibilityStore.save(profileDir, next)
                    next
                }
            _nodeVisibility.value = updated
            networkSettingsController.requestRestartIfRunning()
            showMessage("已恢复「$proxyName」")
        }
    }

    private fun updateNodeVisibility(proxyName: String, hide: Boolean) {
        viewModelScope.launch {
            val profileDir = resolveActiveProfileDir()
            if (profileDir == null) {
                showError("没有当前配置，无法${if (hide) "隐藏" else "删除"}节点")
                return@launch
            }
            if (!isRemovableNode(proxyName)) {
                showError("策略组与内置节点不能${if (hide) "隐藏" else "删除"}")
                return@launch
            }
            val blockingGroup = groupThatWouldEmpty(proxyName)
            if (blockingGroup != null) {
                showError("「$proxyName」是策略组「$blockingGroup」里最后一个节点，不能${if (hide) "隐藏" else "删除"}")
                return@launch
            }
            val updated =
                withContext(Dispatchers.IO) {
                    val current = NodeVisibilityStore.load(profileDir)
                    val next =
                        if (hide) {
                            current.copy(hidden = current.hidden + proxyName)
                        } else {
                            current.copy(
                                hidden = current.hidden - proxyName,
                                deleted = current.deleted + proxyName,
                            )
                        }
                    NodeVisibilityStore.save(profileDir, next)
                    next
                }
            _nodeVisibility.value = updated
            networkSettingsController.requestRestartIfRunning()
            showMessage(
                if (hide) "已隐藏「$proxyName」，可在已隐藏节点里恢复" else "已删除「$proxyName」"
            )
        }
    }

    private suspend fun reloadNodeVisibility() {
        val profileDir = resolveActiveProfileDir() ?: return
        _nodeVisibility.value = withContext(Dispatchers.IO) { NodeVisibilityStore.load(profileDir) }
    }

    // HP-24：应用列表加载时刻。过期后抽屉再打开会重读，新装应用不用等 VM 重建。
    private var bindableAppsLoadedAtMs = 0L

    /**
     * 绑定抽屉打开时调用：首次加载已安装应用列表；列表超过
     * [BINDABLE_APPS_TTL_MS] 后打开抽屉会后台刷新。
     * 后台刷新不置 loading、不先清空旧列表：HP-4 的保存门闩只在首次
     * 加载（列表为空）时生效，刷新中保存仍按旧列表整表替换，
     * 不可见绑定的保留逻辑兜底；刷新读到空（读取失败）时保留旧列表
     * 且不更新时刻，下次打开再试。
     */
    fun ensureBindableAppsLoaded() {
        if (_bindableAppsLoading.value) return
        val now = System.currentTimeMillis()
        if (
            _bindableApps.value.isNotEmpty() &&
                now - bindableAppsLoadedAtMs < BINDABLE_APPS_TTL_MS
        ) {
            return
        }
        val firstLoad = _bindableApps.value.isEmpty()
        viewModelScope.launch {
            if (firstLoad) _bindableAppsLoading.value = true
            try {
                val loaded = withContext(Dispatchers.IO) { loadBindableApps() }
                if (loaded.isNotEmpty()) {
                    _bindableApps.value = loaded
                    bindableAppsLoadedAtMs = System.currentTimeMillis()
                } else if (firstLoad) {
                    _bindableApps.value = loaded
                }
            } finally {
                if (firstLoad) _bindableAppsLoading.value = false
            }
        }
    }

    private fun loadBindableApps(): List<BindableApp> {
        val packageManager = appContext.packageManager
        val apps =
            runCatching {
                    packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                }
                .getOrDefault(emptyList<ApplicationInfo>())
        val currentUserId = android.os.Process.myUid() / 100000
        val profilePackages = loadProfilePackages()
        return apps
            .filter { it.packageName != appContext.packageName }
            .map { info ->
                BindableApp(
                    packageName = info.packageName,
                    label =
                        runCatching { info.loadLabel(packageManager).toString().trim() }
                            .getOrDefault(info.packageName)
                            .ifBlank { info.packageName },
                    isSystem = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                    userIds =
                        (listOf(currentUserId) + profilePackages[info.packageName].orEmpty())
                            .distinct()
                            .sorted(),
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(
                compareBy<BindableApp> { it.isSystem }
                    .thenBy { it.label.lowercase() }
                    .thenBy { it.packageName },
            )
    }

    /** 其他用户资料（工作资料等）里有启动器入口的包：包名 -> 用户 id 列表。 */
    private fun loadProfilePackages(): Map<String, List<Int>> {
        return runCatching {
                val launcherApps =
                    appContext.getSystemService(android.content.pm.LauncherApps::class.java)
                        ?: return@runCatching emptyMap()
                val currentUserId = android.os.Process.myUid() / 100000
                val result = mutableMapOf<String, MutableList<Int>>()
                for (profile in launcherApps.profiles) {
                    val userId =
                        runCatching {
                                profile.javaClass.getMethod("getIdentifier").invoke(profile) as Int
                            }
                            .getOrNull()
                            ?: continue
                    if (userId == currentUserId) continue
                    for (activity in launcherApps.getActivityList(null, profile)) {
                        val pkg = activity.componentName.packageName
                        if (pkg != appContext.packageName) {
                            result.getOrPut(pkg) { mutableListOf() } += userId
                        }
                    }
                }
                result
            }
            .getOrDefault(emptyMap())
    }

    /**
     * 节点详情里的「绑定应用」保存：[selectedApps] 成为绑定到 [nodeName] 的全部应用；
     * 原先绑在该节点但这次没勾选的应用解除绑定，勾选了别的应用则改绑到该节点。
     */
    fun setNodeBindings(nodeName: String, selectedApps: List<BindableApp>) {
        // HP-4 防线：应用列表未加载完时整表替换会清空绑定，宁可拒绝保存。
        // （抽屉侧已禁用保存按钮，这里兜住任何其他调用路径。）
        if (_bindableAppsLoading.value || _bindableApps.value.isEmpty()) {
            showError("应用列表还没加载完，已取消保存，绑定未改动")
            return
        }
        // 已绑定但不在当前应用列表里的包（已卸载/其他用户不可见）用户在抽屉里
        // 看不见也勾不掉，保存时必须保留，不能被整表替换顺手删掉。
        val bindablePackages = _bindableApps.value.map { it.packageName }.toSet()
        viewModelScope.launch {
            val selectedPackages = selectedApps.map { it.packageName }.toSet()
            val baseline =
                if (selectedApps.isEmpty()) Baseline.EMPTY else captureBaseline(nodeName)
            val updated =
                withContext(Dispatchers.IO) {
                    val current = AppBindingStore.load(appContext.filesDir)
                    val currentByPackage = current.associateBy { it.packageName }
                    val kept =
                        current.filter {
                            it.nodeName != nodeName && it.packageName !in selectedPackages
                        }
                    val preservedInvisible =
                        current.filter {
                            it.nodeName == nodeName &&
                                it.packageName !in selectedPackages &&
                                it.packageName !in bindablePackages
                        }
                    val next =
                        kept +
                            preservedInvisible +
                            selectedApps.map { app ->
                                val existing = currentByPackage[app.packageName]
                                if (
                                    existing != null &&
                                        existing.nodeName == nodeName &&
                                        existing.baselineEndpoint.isNotBlank()
                                ) {
                                    existing.copy(appLabel = app.label, userIds = app.userIds)
                                } else {
                                    AppBinding(
                                        packageName = app.packageName,
                                        appLabel = app.label,
                                        nodeName = nodeName,
                                        enabled = existing?.enabled ?: true,
                                        userIds = app.userIds,
                                        baselineEndpoint = baseline.endpoint,
                                        baselineIp = baseline.ip,
                                        baselineAsn = baseline.asn,
                                    )
                                }
                            }
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
            val preservedCount =
                updated.count {
                    it.nodeName == nodeName &&
                        it.packageName !in selectedPackages &&
                        it.packageName !in bindablePackages
                }
            val preservedNote =
                if (preservedCount > 0) {
                    "（另有 $preservedCount 个不可见应用的绑定已保留）"
                } else {
                    ""
                }
            showMessage(
                if (selectedApps.isEmpty() && preservedCount == 0) {
                    "已解除「$nodeName」的全部应用隔离"
                } else {
                    "已把 ${selectedApps.size} 个应用隔离到「$nodeName」$preservedNote"
                },
            )
        }
    }

    /** 总览里添加单条绑定：把 [app] 改绑到 [nodeName]（原绑定被替换）。 */
    fun bindApp(app: BindableApp, nodeName: String) {
        viewModelScope.launch {
            val baseline = captureBaseline(nodeName)
            val updated =
                withContext(Dispatchers.IO) {
                    val current = AppBindingStore.load(appContext.filesDir)
                    val existing = current.firstOrNull { it.packageName == app.packageName }
                    val binding =
                        if (
                            existing != null &&
                                existing.nodeName == nodeName &&
                                existing.baselineEndpoint.isNotBlank()
                        ) {
                            existing.copy(appLabel = app.label, enabled = true, userIds = app.userIds)
                        } else {
                            AppBinding(
                                packageName = app.packageName,
                                appLabel = app.label,
                                nodeName = nodeName,
                                enabled = true,
                                userIds = app.userIds,
                                baselineEndpoint = baseline.endpoint,
                                baselineIp = baseline.ip,
                                baselineAsn = baseline.asn,
                            )
                        }
                    val next = current.filter { it.packageName != app.packageName } + binding
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
            showMessage("已把「${app.label}」隔离到「$nodeName」")
        }
    }

    fun unbindApp(packageName: String) {
        viewModelScope.launch {
            val label =
                _appBindings.value.firstOrNull { it.packageName == packageName }?.appLabel
                    ?: packageName
            val updated =
                withContext(Dispatchers.IO) {
                    val next =
                        AppBindingStore.load(appContext.filesDir)
                            .filter { it.packageName != packageName }
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
            showMessage("已解除「$label」的隔离")
        }
    }

    fun setBindingEnabled(packageName: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated =
                withContext(Dispatchers.IO) {
                    val next =
                        AppBindingStore.load(appContext.filesDir).map {
                            if (it.packageName == packageName) it.copy(enabled = enabled) else it
                        }
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
        }
    }

    /** 环境变化触发断网后，用户确认新环境：以当前端点/IP/ASN 为新基线，恢复隔离。 */
    fun confirmBindingEnvironment(packageName: String) {
        viewModelScope.launch {
            val binding =
                _appBindings.value.firstOrNull { it.packageName == packageName } ?: return@launch
            val fresh = captureBaseline(binding.nodeName)
            val updated =
                withContext(Dispatchers.IO) {
                    val next =
                        AppBindingStore.load(appContext.filesDir).map {
                            if (it.packageName == packageName) {
                                it.copy(
                                    baselineEndpoint =
                                        fresh.endpoint.ifBlank { it.baselineEndpoint },
                                    baselineIp = fresh.ip.ifBlank { it.observedIp },
                                    baselineAsn = fresh.asn.ifBlank { it.observedAsn },
                                    // 出口基线清空，由监视器下一次成功探针重新采纳。
                                    baselineExitIp = "",
                                    baselineExitAsn = "",
                                    guardTripped = false,
                                    observedIp = "",
                                    observedAsn = "",
                                )
                            } else {
                                it
                            }
                        }
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
            showMessage("已确认「${binding.appLabel.ifBlank { packageName }}」的新环境")
        }
    }

    /**
     * A-15 空 baseline 恢复入口：绑定时没采到端点指纹（baselineEndpoint 空）时，
     * 环境指纹校验整体被跳过、隔离看似启用实则少一层守护。UI 明示后由用户点
     * 「重新采集基线」走这里：采到才写回（出口基线不动，仍由监视器采纳），
     * 采不到明确报失败、不清现有字段、不假成功。
     */
    fun regenerateBindingBaseline(packageName: String) {
        viewModelScope.launch {
            val binding =
                _appBindings.value.firstOrNull { it.packageName == packageName } ?: return@launch
            val fresh = captureBaseline(binding.nodeName)
            if (fresh.endpoint.isBlank()) {
                showMessage(
                    "基线采集失败：当前配置里找不到节点「${binding.nodeName}」的端点，" +
                        "请先切到含该节点的配置并确保代理可用后再试",
                )
                return@launch
            }
            val updated =
                withContext(Dispatchers.IO) {
                    val next =
                        AppBindingStore.load(appContext.filesDir).map {
                            if (it.packageName == packageName) {
                                it.copy(
                                    baselineEndpoint = fresh.endpoint,
                                    baselineIp = fresh.ip.ifBlank { it.baselineIp },
                                    baselineAsn = fresh.asn.ifBlank { it.baselineAsn },
                                )
                            } else {
                                it
                            }
                        }
                    AppBindingStore.save(appContext.filesDir, next)
                    AppBindingStore.load(appContext.filesDir)
                }
            _appBindings.value = updated
            networkSettingsController.requestRestartIfRunning()
            refreshIsolationGuardIfStopped()
            showMessage("已为「${binding.appLabel.ifBlank { packageName }}」重新采集环境基线")
        }
    }

    private data class Baseline(
        val endpoint: String,
        val ip: String,
        val asn: String,
    ) {
        companion object {
            val EMPTY = Baseline("", "", "")
        }
    }

    /**
     * 绑定时抓环境基线：当前配置里该节点的端点指纹（server|port|type）+ 端点解析 IP + 该 IP 的 ASN。
     * 任一步失败就留空对应字段，守卫只查抓到的部分，不因抓取失败误伤。
     */
    private suspend fun captureBaseline(nodeName: String): Baseline {
        val profileDir = resolveActiveProfileDir() ?: return Baseline.EMPTY
        return withContext(Dispatchers.IO) {
            val endpoint = parseNodeEndpoint(profileDir, nodeName) ?: return@withContext Baseline.EMPTY
            val host = endpoint.substringBefore('|')
            val ip = EnvironmentProbe.resolveHostIp(host).orEmpty()
            val asn = if (ip.isBlank()) "" else EnvironmentProbe.lookupAsn(ip)
            Baseline(endpoint = endpoint, ip = ip, asn = asn)
        }
    }

    /**
     * 从编译后配置（runtime.yaml，缺失时退回 config.yaml）的 proxies 段里读某个节点的
     * server/port/type，拼成与 AppBindingOverride 里一致的指纹格式。只做行扫描，不引 YAML 库。
     */
    private fun parseNodeEndpoint(profileDir: java.io.File, nodeName: String): String? {
        val configFile =
            listOf("runtime.yaml", "config.yaml")
                .map { profileDir.resolve(it) }
                .firstOrNull { it.isFile }
                ?: return null
        val lines = runCatching { configFile.readLines() }.getOrNull() ?: return null
        var inProxies = false
        var inTarget = false
        var server = ""
        var port = ""
        var type = ""
        var dialer = ""
        var sni = ""
        var servername = ""
        var network = ""
        var wsPath = ""
        var realityKey = ""
        var iface = ""
        fun unquote(value: String): String =
            value.trim().trim('"', '\'').trim()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!inProxies) {
                if (line == "proxies:") inProxies = true
                continue
            }
            // proxies 段结束：回到顶层键。
            if (rawLine.isNotEmpty() && !rawLine[0].isWhitespace() && !line.startsWith("-")) {
                break
            }
            val nameMatch = Regex("""^-\s+name:\s*(.+)$""").find(line)
            if (nameMatch != null) {
                if (inTarget) break
                inTarget = unquote(nameMatch.groupValues[1]) == nodeName
                continue
            }
            if (!inTarget) continue
            when {
                line.startsWith("server:") -> server = unquote(line.removePrefix("server:"))
                line.startsWith("port:") -> port = unquote(line.removePrefix("port:"))
                line.startsWith("type:") -> type = unquote(line.removePrefix("type:"))
                line.startsWith("dialer-proxy:") ->
                    dialer = unquote(line.removePrefix("dialer-proxy:"))
                line.startsWith("sni:") -> sni = unquote(line.removePrefix("sni:"))
                line.startsWith("servername:") ->
                    servername = unquote(line.removePrefix("servername:"))
                line.startsWith("network:") -> network = unquote(line.removePrefix("network:"))
                line.startsWith("interface-name:") ->
                    iface = unquote(line.removePrefix("interface-name:"))
                line.startsWith("path:") -> wsPath = unquote(line.removePrefix("path:"))
                line.startsWith("public-key:") ->
                    realityKey = unquote(line.removePrefix("public-key:"))
            }
        }
        if (!inTarget || server.isBlank()) return null
        val effectiveSni = sni.ifBlank { servername }
        return listOf(server, port, type, dialer, effectiveSni, network, wsPath, realityKey, iface)
            .joinToString("|") { it.lowercase() }
    }

    /**
     * 绑定应用会被运行时强制纳入 VPN 捕获（见 VpnTunTransport / RootTun 的 per-app 路由），
     * 接入控制排除不了它，因此不再有「接入控制让隔离失效」的提醒。
     */
    fun bindingBypassWarning(packageName: String): String? = null

    private suspend fun reloadChainGroups() {
        val profiles = runCatching { profileRepository.queryAllProfiles() }
            .getOrDefault(emptyList())
        val (chains, scan) = withContext(Dispatchers.IO) {
            ChainGroupStore.load(appContext.filesDir) to ChainNodeCatalog.scan(
                appContext.filesDir,
                profiles.map { ChainNodeCatalog.ProfileRef(it.uuid.toString(), it.name) },
            )
        }
        _chainGroups.value = chains
        _chainScan.value = scan
    }

    /** 打开链式组抽屉时刷新：订阅刚更新/配置刚导入也要立刻可选。 */
    fun refreshChainGroups() {
        viewModelScope.launch { reloadChainGroups() }
    }

    /**
     * 一键建链式组：校验不过返回原因文案（界面原样显示），成功返回 null。
     * 同名冲突自动改名（与现有节点/组/链式组都不撞），改名结果在成功提示里写明。
     */
    fun createChainGroup(
        desiredName: String,
        entry: ChainGroupLogic.Candidate,
        exit: ChainGroupLogic.Candidate,
        takenNames: Set<String>,
    ): String? {
        val existing = _chainGroups.value
        if (desiredName.isBlank()) return "链式组名字不能为空"
        // C-12 接线：先 uniqueName 定名（撞已有组/节点名自动改名，保留
        // 既有体验），再 validate(定名, externalNames=takenNames) 做最后
        // 把关，堵住成员名/保留名与当前配置现存组/节点的冲突。顺序反了
        // 会把「自动改名」变成「报错拦截」。
        val taken = takenNames + existing.flatMap {
            listOf(it.name, it.chainProxyName, it.entryDirectName, it.exitDirectName)
        }
        val name = ChainGroupLogic.uniqueName(desiredName, taken)
        val chainId = "chain-" + System.currentTimeMillis().toString(36)
        ChainGroupLogic.validate(
            name, entry, exit, existing,
            externalNames = takenNames,
            newChainId = chainId,
        )?.let { return it }
        val chain = ChainGroup(
            id = chainId,
            name = name,
            entryName = entry.name,
            exitName = exit.name,
            entryProfileUuid = entry.profileUuid,
            entryProfileName = entry.profileName,
            exitProfileUuid = exit.profileUuid,
            exitProfileName = exit.profileName,
            enabled = true,
            createdAt = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                val next = ChainGroupStore.load(appContext.filesDir) + chain
                ChainGroupStore.save(appContext.filesDir, next)
                ChainGroupStore.load(appContext.filesDir)
            }
            _chainGroups.value = updated
            networkSettingsController.requestRestartIfRunning()
            showMessage(
                if (name == desiredName.trim()) {
                    "链式组「$name」已创建，去代理页选它里面的链式节点"
                } else {
                    "名字冲突，已自动改名为「$name」并创建"
                },
            )
        }
        return null
    }

    fun deleteChainGroup(id: String) {
        viewModelScope.launch {
            val name = _chainGroups.value.firstOrNull { it.id == id }?.name
            val updated = withContext(Dispatchers.IO) {
                val next = ChainGroupStore.load(appContext.filesDir).filter { it.id != id }
                ChainGroupStore.save(appContext.filesDir, next)
                ChainGroupStore.load(appContext.filesDir)
            }
            _chainGroups.value = updated
            networkSettingsController.requestRestartIfRunning()
            if (name != null) showMessage("链式组「$name」已删除，注入同步移除")
        }
    }

    fun setChainGroupEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                val next = ChainGroupStore.load(appContext.filesDir).map {
                    if (it.id == id) it.copy(enabled = enabled) else it
                }
                ChainGroupStore.save(appContext.filesDir, next)
                ChainGroupStore.load(appContext.filesDir)
            }
            _chainGroups.value = updated
            networkSettingsController.requestRestartIfRunning()
        }
    }

    /**
     * A-34 空 profileUuid 链式组重新绑定入口：旧定义只存节点名，注入侧按当前
     * 配置同名节点解析，可能串到同名节点。仅当某侧节点名在全部配置里恰好
     * 只有一个候选时才自动补上来源 uuid；多候选/无候选不猜，明确提示用户
     * 删除后按来源配置重新创建。已绑定的侧不动。
     */
    fun rebindChainGroup(id: String) {
        viewModelScope.launch {
            val chain = _chainGroups.value.firstOrNull { it.id == id } ?: return@launch
            if (chain.entryProfileUuid.isNotBlank() && chain.exitProfileUuid.isNotBlank()) {
                showMessage("链式组「${chain.name}」入口/出口都已绑定来源配置，无需重新绑定")
                return@launch
            }
            // 重新扫一遍目录，避免用抽屉打开时的旧候选表误绑。
            reloadChainGroups()
            val candidates = _chainScan.value.candidates
            fun uniqueCandidate(nodeName: String) =
                candidates.filter { it.name == nodeName && it.profileUuid.isNotBlank() }
                    .distinctBy { it.key }
                    .singleOrNull()
            val entryCandidate =
                if (chain.entryProfileUuid.isBlank()) uniqueCandidate(chain.entryName) else null
            val exitCandidate =
                if (chain.exitProfileUuid.isBlank()) uniqueCandidate(chain.exitName) else null
            val unresolved = buildList {
                if (chain.entryProfileUuid.isBlank() && entryCandidate == null) {
                    add("入口「${chain.entryName}」")
                }
                if (chain.exitProfileUuid.isBlank() && exitCandidate == null) {
                    add("出口「${chain.exitName}」")
                }
            }
            if (unresolved.isNotEmpty()) {
                showMessage(
                    "无法自动重新绑定：${unresolved.joinToString("、")}在全部配置里不是唯一同名节点" +
                        "（没有或多份），不猜来源。请删除该链式组后按来源配置重新创建",
                )
                return@launch
            }
            val updated = withContext(Dispatchers.IO) {
                val next = ChainGroupStore.load(appContext.filesDir).map {
                    if (it.id == id) {
                        it.copy(
                            entryProfileUuid = entryCandidate?.profileUuid ?: it.entryProfileUuid,
                            entryProfileName = entryCandidate?.profileName ?: it.entryProfileName,
                            exitProfileUuid = exitCandidate?.profileUuid ?: it.exitProfileUuid,
                            exitProfileName = exitCandidate?.profileName ?: it.exitProfileName,
                        )
                    } else {
                        it
                    }
                }
                ChainGroupStore.save(appContext.filesDir, next)
                ChainGroupStore.load(appContext.filesDir)
            }
            _chainGroups.value = updated
            networkSettingsController.requestRestartIfRunning()
            showMessage("链式组「${chain.name}」已重新绑定来源配置，不再按节点名猜测")
        }
    }

    /**
     * 链式组一键自检：依次测入口直连、出口直连、链路三段延迟，
     * 逐段显示并给结论。只调用单节点测速，不切换任何策略组选中项，
     * 不查运行时规则（queryRules 类调用会断代理，禁止）。
     */
    fun runChainSelfCheck(chain: ChainGroup) {
        if (_chainSelfChecks.value[chain.id]?.running == true) return
        fun publish(state: ChainSelfCheckState) {
            _chainSelfChecks.update { it + (chain.id to state) }
        }
        if (!connectionRepository.isRunning.value) {
            publish(
                ChainSelfCheckState(
                    conclusion = "结论：代理没在运行，先连接再自检",
                ),
            )
            return
        }
        val group = proxyGroups.value.firstOrNull { it.name == chain.name }
        if (group == null) {
            publish(
                ChainSelfCheckState(
                    conclusion = "结论：代理页还没有「${chain.name}」组" +
                        "（刚创建等重载完成，或链式组已停用）",
                ),
            )
            return
        }
        val members = group.proxies
        fun findMember(prefix: String, exact: String, legacy: String): String? =
            members.firstOrNull { it.name.startsWith(prefix) }?.name
                ?: members.firstOrNull { it.name == exact || it.name == legacy }?.name
        // 成员序由注入保证 [链路, 出口直连, 入口直连]，短名分类优先、顺序兜底。
        val chainMember = findMember("链路·", chain.chainProxyName, "${chain.name}·链路")
            ?: members.getOrNull(0)?.name?.takeIf { it != "REJECT" }
        val exitMember = findMember("出口直连·", chain.exitName, "${chain.name}·出口直连")
            ?: members.getOrNull(1)?.name
        val entryMember = findMember("入口直连·", chain.entryName, "${chain.name}·入口直连")
            ?: members.getOrNull(2)?.name
        viewModelScope.launch {
            publish(ChainSelfCheckState(running = true))
            val results = mutableListOf<ChainGroupLogic.SegmentResult>()
            suspend fun probe(label: String, member: String?) {
                val result = if (member.isNullOrBlank() || member == "REJECT") {
                    ChainGroupLogic.SegmentResult(label, member.orEmpty(), null, "组里没有这个成员（已失效或未注入）")
                } else {
                    val delayMs = runCatching {
                        healthCheck.runProxyHealthCheckDelay(chain.name, member)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                    }.getOrDefault(0)
                    ChainGroupLogic.SegmentResult(label, member, delayMs)
                }
                results += result
                publish(ChainSelfCheckState(running = true, segments = results.toList()))
            }
            probe("入口直连", entryMember)
            probe("出口直连", exitMember)
            probe("链路", chainMember)
            publish(
                ChainSelfCheckState(
                    running = false,
                    segments = results.toList(),
                    conclusion = ChainGroupLogic.selfCheckConclusion(
                        results[0], results[1], results[2],
                    ),
                ),
            )
        }
    }

    private suspend fun reloadAppBindings() {
        _appBindings.value =
            withContext(Dispatchers.IO) { AppBindingStore.load(appContext.filesDir) }
        _appBindingForceStopOnTrip.value =
            withContext(Dispatchers.IO) { AppBindingStore.loadForceStopOnTrip(appContext.filesDir) }
        _appBindingFreezeOnTrip.value =
            withContext(Dispatchers.IO) { AppBindingStore.loadFreezeOnTrip(appContext.filesDir) }
    }

    fun setAppBindingForceStopOnTrip(enabled: Boolean) {
        if (enabled && _appBindingPrivilege.value.checked && !_appBindingPrivilege.value.available) {
            return
        }
        _appBindingForceStopOnTrip.value = enabled
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                AppBindingStore.saveForceStopOnTrip(appContext.filesDir, enabled)
            }
        }
    }

    fun setAppBindingFreezeOnTrip(enabled: Boolean) {
        if (enabled && _appBindingPrivilege.value.checked && !_appBindingPrivilege.value.available) {
            return
        }
        _appBindingFreezeOnTrip.value = enabled
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                AppBindingStore.saveFreezeOnTrip(appContext.filesDir, enabled)
            }
        }
    }

    /**
     * 代理没在跑时同步隔离守护：有启用绑定就拉起守护让绑定应用保持断网，没有就撤掉守护。
     * 代理在跑时由重启路径处理，这里不插手。守护服务在 service 模块，用组件名启动避免模块依赖。
     */
    private fun refreshIsolationGuardIfStopped() {
        val running = runCatching { connectionRepository.isRunning.value }.getOrDefault(false)
        if (running) return
        // RootTun 启动/运行中 isRunning 可能还没同步，不能误判已停止去拉守护。
        val rootTunActive =
            runCatching {
                com.suanran.dreambox.runtime.api.root.RootTunStatusFlow.current(appContext)
                    .state.isActiveOrStopping
            }.getOrDefault(false)
        if (rootTunActive) return
        val intent =
            android.content.Intent()
                .setComponent(
                    android.content.ComponentName(
                        appContext.packageName,
                        "com.suanran.dreambox.runtime.service.android.IsolationGuardService",
                    ),
                )
        runCatching {
            if (_appBindings.value.any { it.enabled }) {
                appContext.startForegroundService(intent)
            } else {
                appContext.stopService(intent)
            }
        }
    }

    private suspend fun resolveActiveProfileDir(): java.io.File? {
        val uuid = runCatching { profileRepository.queryActiveProfile()?.uuid }.getOrNull()
            ?: return null
        return appContext.importedDir.resolve(uuid.toString())
    }

    /** 只有真实出站节点可隐藏/删除；策略组条目与 DIRECT/REJECT 等内置节点不行。 */
    private fun isRemovableNode(proxyName: String): Boolean {
        val proxy =
            proxyGroupRepository.proxyGroups.value
                .firstOrNull { group -> group.proxies.any { it.name == proxyName } }
                ?.proxies
                ?.firstOrNull { it.name == proxyName }
                ?: return false
        if (proxy.isGroup) return false
        return proxy.type !in BUILTIN_PROXY_TYPES
    }

    /** 若移除该节点会让某个策略组一个成员都不剩，返回该组名；否则 null。 */
    private fun groupThatWouldEmpty(proxyName: String): String? {
        val excluded = _nodeVisibility.value.excluded
        return proxyGroupRepository.proxyGroups.value.firstOrNull { group ->
            group.proxies.any { it.name == proxyName } &&
                group.proxies.none { it.name != proxyName && it.name !in excluded }
        }?.name
    }

    private fun showMessage(message: String) {
        postMessage(message, ProxyUiEffect.ShowMessage(message))
    }

    private fun showError(error: String) {
        postError(error, ProxyUiEffect.ShowError(error))
    }

    fun clearError() {
        clearErrorState()
    }

    fun clearMessage() {
        clearMessageState()
    }

    data class ProxyUiState(
        override val isLoading: Boolean = false,
        override val message: String? = null,
        override val error: String? = null,
    ) : LoadableState<ProxyUiState> {
        override fun withLoading(loading: Boolean): ProxyUiState = copy(isLoading = loading)

        override fun withError(error: String?): ProxyUiState = copy(error = error)

        override fun withMessage(message: String?): ProxyUiState = copy(message = message)
    }

    sealed interface ProxyUiEffect {
        data class ShowMessage(val message: String) : ProxyUiEffect

        data class ShowError(val message: String) : ProxyUiEffect
    }
}
