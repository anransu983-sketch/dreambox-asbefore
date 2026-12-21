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

package com.suanran.dreambox.runtime.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.runtime.service.util.asSocketAddressText
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

private data class NetworkInfo(
    @Volatile var losingMs: Long = 0,
    @Volatile var dnsList: List<InetAddress> = emptyList(),
) {
    fun isAvailable(): Boolean = losingMs < System.currentTimeMillis()
}

class ServiceNetworkObserver(
    private val context: Context,
    private val onNetworkChanged: (Network?) -> Unit = {},
) {
    private val networkInfos = ConcurrentHashMap<Network, NetworkInfo>()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    // D-16：回调在 binder 线程、start/stop 在调用方线程，此前
    // lastDnsList/lastTransport 无同步竞写。所有状态读写都在 lock 内；
    // 通知（JNI/文件 IO/binder）在锁外按代次顺序派发，避免持锁阻塞。
    private val lock = Any()
    private val dispatchLock = Any()
    private var started = false
    private var notifyGeneration = 0L
    private var lastDispatchedGeneration = 0L
    private var lastDnsList = emptyList<String>()
    // 1.254：记上一次的最佳网络类型，时间线里网络切换能写成“Wi-Fi → 蜂窝”，
    // 而不是只有一串 DNS；断网时单独记一条“网络断开”。
    private var lastTransport = ""
    private var lastHadNetwork = false

    /** 锁内算好的待派发通知；generation 用于锁外保序与 stop 后失效。 */
    private data class PendingNotify(
        val generation: Long,
        val dnsStrings: List<String>?,
        val network: Network?,
        val recordTitle: String?,
        val recordDetail: String?,
    )

    private val request =
        NetworkRequest.Builder()
            .apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
                }
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            }
            .build()

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // D-16：不覆盖已有条目——onLinkPropertiesChanged 可能先到，
                // 其 DNS 已存入条目，覆盖会把 DNS 丢掉。
                mutateAndNotify { networkInfos.getOrPut(network) { NetworkInfo() } }
            }

            override fun onLosing(network: Network, maxMsToLive: Int) {
                mutateAndNotify {
                    networkInfos[network]?.losingMs =
                        System.currentTimeMillis() + maxMsToLive
                }
            }

            override fun onLost(network: Network) {
                mutateAndNotify { networkInfos.remove(network) }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                // D-16：先于 onAvailable 到达时建条目保存 DNS，不再因
                // networkInfos 无此键而丢弃。
                mutateAndNotify {
                    networkInfos.getOrPut(network) { NetworkInfo() }.dnsList =
                        linkProperties.dnsServers
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                // 传输类型/可用性变化会影响最佳网络评分，触发重选。
                mutateAndNotify { networkInfos.getOrPut(network) { NetworkInfo() } }
            }
        }

    fun start() {
        val pending: PendingNotify?
        synchronized(lock) {
            if (started) return
            started = true
            try {
                // D-16：先注册再种子。此前先 updateDnsAndNotify（此时
                // networkInfos 为空）会 notifyDnsChanged(emptyList) 清空
                // 核心 DNS 并误报断网。注册后用当前网络种子，立即得到
                // 真实 DNS；回调与种子在同一把锁内合并，不重复不丢失。
                connectivity?.registerNetworkCallback(request, callback)
            } catch (error: Exception) {
                started = false
                throw error
            }
            seedCurrentNetworksLocked()
            pending = computePendingNotifyLocked()
        }
        pending?.let(::dispatch)
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            // 使已算好但未派发的通知失效，避免 stop 后又写 DNS/报断网；
            // 即使随后 restart，旧代次也因 <= lastDispatched 被丢弃。
            notifyGeneration++
            lastDispatchedGeneration = notifyGeneration
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
            networkInfos.clear()
            // D-16：stop 不再通知空 DNS、不报断网——观察者停止不等于
            // 网络消失，清核心 DNS 只会让启停瞬间解析失败。核心保留
            // 最后一份 DNS，下次 start 种子后会重新下发。
            lastDnsList = emptyList()
            lastTransport = ""
            lastHadNetwork = false
        }
    }

    /** 锁内用当前系统网络种子 networkInfos（与 request 同口径过滤）。 */
    private fun seedCurrentNetworksLocked() {
        val cm = connectivity ?: return
        val networks = runCatching { cm.allNetworks }.getOrNull() ?: return
        for (network in networks) {
            val capabilities = runCatching { cm.getNetworkCapabilities(network) }
                .getOrNull() ?: continue
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                continue
            }
            val dns = runCatching { cm.getLinkProperties(network)?.dnsServers }
                .getOrNull().orEmpty()
            val info = networkInfos.getOrPut(network) { NetworkInfo() }
            if (dns.isNotEmpty()) info.dnsList = dns
        }
    }

    private inline fun mutateAndNotify(mutate: () -> Unit) {
        val pending: PendingNotify?
        synchronized(lock) {
            if (!started) return
            mutate()
            pending = computePendingNotifyLocked()
        }
        pending?.let(::dispatch)
    }

    /** 锁外按代次保序派发；已被更新代次或 stop 超越的通知直接丢弃。 */
    private fun dispatch(pending: PendingNotify) {
        synchronized(dispatchLock) {
            synchronized(lock) {
                if (!started || pending.generation <= lastDispatchedGeneration) {
                    return
                }
                lastDispatchedGeneration = pending.generation
            }
            if (pending.recordTitle != null) {
                ToolboxEvents.record(
                    context,
                    "network",
                    pending.recordTitle,
                    pending.recordDetail.orEmpty(),
                )
            }
            pending.dnsStrings?.let { Clash.notifyDnsChanged(it) }
            onNetworkChanged(pending.network)
        }
    }

    /**
     * Combined DNS update and network selection in a single pass to avoid duplicate IPC calls to [ConnectivityManager.getNetworkCapabilities].
     *
     * D-16：必须在 [lock] 内调用；只更新状态并算出待派发通知，真正的
     * JNI/文件 IO/binder 通知由 [dispatch] 在锁外执行。
     */
    private fun computePendingNotifyLocked(): PendingNotify {
        val (network, dnsList) = selectBestNetworkAndDns()
        val dnsStrings = dnsList.map { it.asSocketAddressText(53) }
        val transport = transportLabel(network)
        var recordTitle: String? = null
        var recordDetail: String? = null
        if (network == null) {
            if (lastHadNetwork) {
                recordTitle = "网络断开"
                recordDetail = "无可用网络"
                lastHadNetwork = false
            }
            lastTransport = ""
        } else {
            lastHadNetwork = true
        }
        val dnsChanged = dnsStrings != lastDnsList
        val transportChanged = network != null && transport != lastTransport
        if (dnsChanged) {
            lastDnsList = dnsStrings
        }
        if (network != null && (dnsChanged || transportChanged)) {
            // 网络切换：类型变了就写“Wi-Fi → 蜂窝”，只 DNS 变就写类型 + DNS。
            // network==null 的真断网已在上方记“网络断开”，不被覆盖。
            recordDetail = if (transportChanged && lastTransport.isNotBlank()) {
                "$lastTransport → $transport · ${dnsStrings.joinToString("、")}"
            } else {
                listOf(transport, dnsStrings.joinToString("、"))
                    .filter { it.isNotBlank() }.joinToString(" · ")
            }
            recordTitle = "网络切换"
            if (network != null) lastTransport = transport
        }
        return PendingNotify(
            generation = ++notifyGeneration,
            dnsStrings = dnsStrings.takeIf { dnsChanged },
            network = network,
            recordTitle = recordTitle,
            recordDetail = recordDetail,
        )
    }

    /** 最佳网络的传输类型：Wi-Fi / 蜂窝 / 以太网 / USB / 蓝牙 / 卫星 / VPN。 */
    private fun transportLabel(network: Network?): String {
        if (network == null) return ""
        val capabilities = connectivity?.getNetworkCapabilities(network) ?: return "未知网络"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "蓝牙"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> "USB"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) -> "卫星"
            else -> "未知网络"
        }
    }

    /**
     * Single-pass selection of best network and its DNS servers.
     *
     * D-16：最佳网络 DNS 为空时（LinkProperties 未到/无 DNS）回退到
     * 次优网络的非空 DNS，而不是把空列表下发给核心；最佳网络本身
     * （underlying network 语义）不变。
     */
    private fun selectBestNetworkAndDns(): Pair<Network?, List<InetAddress>> {
        var bestNetwork: Network? = null
        var bestDns: List<InetAddress> = emptyList()
        var bestScore = Int.MAX_VALUE
        var fallbackDns: List<InetAddress> = emptyList()
        var fallbackScore = Int.MAX_VALUE
        for ((network, info) in networkInfos) {
            val score = networkToScore(network, info)
            if (score < bestScore) {
                bestScore = score
                bestNetwork = network
                bestDns = info.dnsList
            }
            if (info.dnsList.isNotEmpty() && score < fallbackScore) {
                fallbackScore = score
                fallbackDns = info.dnsList
            }
        }
        return bestNetwork to bestDns.ifEmpty { fallbackDns }
    }

    private fun networkToScore(network: Network, info: NetworkInfo): Int {
        val capabilities = connectivity?.getNetworkCapabilities(network)
        return when {
            capabilities == null -> 100
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 90
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 2
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 3
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) -> 5
            else -> 20
        } + if (info.isAvailable()) 0 else 10
    }
}
