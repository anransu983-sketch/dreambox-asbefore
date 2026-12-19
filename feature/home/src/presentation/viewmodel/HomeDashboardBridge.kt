package com.suanran.dreambox.feature.home.presentation.viewmodel

import com.suanran.dreambox.core.bridge.Bridge
import com.suanran.dreambox.core.model.ConnectionInfo
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import java.util.ArrayDeque
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class DashboardSpeedSample(
    @SerialName("download_bps") val downloadBps: Long = 0L,
    @SerialName("upload_bps") val uploadBps: Long = 0L,
)

@Serializable
data class DashboardSpeedBuffer(
    val samples: List<DashboardSpeedSample> = emptyList(),
    @SerialName("current_download_bps") val currentDownloadBps: Long = 0L,
    @SerialName("current_upload_bps") val currentUploadBps: Long = 0L,
    @SerialName("peak_download_bps") val peakDownloadBps: Long = 0L,
    @SerialName("peak_upload_bps") val peakUploadBps: Long = 0L,
    @SerialName("peak_bps") val peakBps: Long = 0L,
)

@Serializable
data class DashboardTrafficShare(
    @SerialName("proxy_bytes") val proxyBytes: Long = 0L,
    @SerialName("direct_bytes") val directBytes: Long = 0L,
    @SerialName("reject_bytes") val rejectBytes: Long = 0L,
    @SerialName("total_bytes") val totalBytes: Long = 0L,
    @SerialName("proxy_ratio") val proxyRatio: Double = 0.0,
    @SerialName("direct_ratio") val directRatio: Double = 0.0,
    @SerialName("reject_ratio") val rejectRatio: Double = 0.0,
    @SerialName("has_data") val hasData: Boolean = false,
)

@Serializable
data class DashboardPolicyShortcut(
    val name: String,
    @SerialName("group_type") val groupType: String,
    val selected: String,
    @SerialName("delay_ms") val delayMs: Int? = null,
    @SerialName("node_count") val nodeCount: Int = 0,
)

@Serializable
data class DashboardAggregateSnapshot(
    @SerialName("uptime_hms") val uptimeHms: String? = null,
    @SerialName("latency_ms") val latencyMs: Int? = null,
    val speed: DashboardSpeedBuffer = DashboardSpeedBuffer(),
    @SerialName("traffic_share") val trafficShare: DashboardTrafficShare = DashboardTrafficShare(),
    val shortcuts: List<DashboardPolicyShortcut> = emptyList(),
)

data class ExitIpInfo(
    val ip: String,
    val regionLabel: String? = null,
    val countryCode: String? = null,
    val isp: String? = null,
)

@Serializable
private data class NativeConnectionEntry(
    val upload: Long = 0L,
    val download: Long = 0L,
    val chains: List<String> = emptyList(),
)

@Serializable
private data class NativePolicyGroupInput(
    val name: String,
    @SerialName("group_type") val groupType: String,
    val selected: String,
    @SerialName("delay_ms") val delayMs: Int? = null,
    @SerialName("node_count") val nodeCount: Int = 0,
    val hidden: Boolean = false,
)

@Serializable
private data class NativeDashboardRequest(
    @SerialName("is_running") val isRunning: Boolean,
    @SerialName("started_at_ms") val startedAtMs: Long? = null,
    @SerialName("now_ms") val nowMs: Long,
    @SerialName("primary_delay_ms") val primaryDelayMs: Int? = null,
    @SerialName("download_bps") val downloadBps: Long,
    @SerialName("upload_bps") val uploadBps: Long,
    val connections: List<NativeConnectionEntry>,
    val groups: List<NativePolicyGroupInput>,
    @SerialName("max_shortcuts") val maxShortcuts: Int = 6,
)

/**
 * Thin adapter over the Rust `liboverride` dashboard engine (`lib/native/rust/src/dashboard/mod.rs`).
 * Falls back cleanly to identical pure-Kotlin logic if the loaded `.so` predates these JNI exports.
 */
object HomeDashboardBridge {
    private const val MAX_SAMPLES = 48
    private const val MAX_VALID_LATENCY_MS = 5_000
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile private var nativeAvailable = true
    private val fallbackBuffer = ArrayDeque<DashboardSpeedSample>(MAX_SAMPLES)

    fun resetSpeed() {
        synchronized(fallbackBuffer) { fallbackBuffer.clear() }
        if (!nativeAvailable) return
        try {
            Bridge.nativeDashboardResetSpeed()
        } catch (_: UnsatisfiedLinkError) {
            nativeAvailable = false
        } catch (_: Throwable) {
            // Keep UI resilient if native runtime isn't initialized yet.
        }
    }

    /**
     * 沿选中链解析延迟：组选中的可能是另一个组（如 Proxy 选链式组、链式组选链路节点），
     * 逐级跟 now 往下找，任一级的选中项带有效延迟就用它；全程没有测速记录才返回 null，
     * 界面显示 --，不编数。
     */
    private fun resolveDelay(groups: List<ProxyGroupInfo>, start: ProxyGroupInfo): Int? {
        val byName = groups.associateBy { it.name }
        val visited = mutableSetOf<String>()
        var group: ProxyGroupInfo? = start
        while (group != null && visited.add(group.name)) {
            val selected = group.proxies.firstOrNull { it.name == group.now }
            val delay = selected?.delay?.takeIf { it in 1..MAX_VALID_LATENCY_MS }
            if (delay != null) return delay
            group = byName[group.now]
        }
        return null
    }

    fun aggregate(
        isRunning: Boolean,
        startedAtMs: Long?,
        nowMs: Long,
        primaryDelayMs: Int?,
        downloadBps: Long,
        uploadBps: Long,
        connections: List<ConnectionInfo>,
        groups: List<ProxyGroupInfo>,
        maxShortcuts: Int = 6,
    ): DashboardAggregateSnapshot {
        val safeDown = downloadBps.coerceAtLeast(0L)
        val safeUp = uploadBps.coerceAtLeast(0L)

        if (nativeAvailable) {
            try {
                val request = NativeDashboardRequest(
                    isRunning = isRunning,
                    startedAtMs = startedAtMs,
                    nowMs = nowMs,
                    primaryDelayMs = primaryDelayMs?.takeIf { it in 1..MAX_VALID_LATENCY_MS }
                        ?: groups.firstOrNull { it.name.equals("Proxy", ignoreCase = true) }
                            ?.let { resolveDelay(groups, it) },
                    downloadBps = safeDown,
                    uploadBps = safeUp,
                    connections = connections.map {
                        NativeConnectionEntry(
                            upload = it.upload.coerceAtLeast(0L),
                            download = it.download.coerceAtLeast(0L),
                            chains = it.chains,
                        )
                    },
                    groups = groups.map { g ->
                        NativePolicyGroupInput(
                            name = g.name,
                            groupType = g.type,
                            selected = g.now,
                            delayMs = resolveDelay(groups, g),
                            nodeCount = g.proxies.size,
                            hidden = g.hidden,
                        )
                    },
                    maxShortcuts = maxShortcuts,
                )
                val raw = Bridge.nativeDashboardAggregate(json.encodeToString(request))
                if (raw.isNotBlank() && !raw.contains("\"error\"")) {
                    return json.decodeFromString<DashboardAggregateSnapshot>(raw)
                }
            } catch (_: UnsatisfiedLinkError) {
                nativeAvailable = false
            } catch (_: Throwable) {
                // Fall through to exact-semantics Kotlin implementation.
            }
        }

        return aggregateFallback(
            isRunning = isRunning,
            startedAtMs = startedAtMs,
            nowMs = nowMs,
            primaryDelayMs = primaryDelayMs,
            downloadBps = safeDown,
            uploadBps = safeUp,
            connections = connections,
            groups = groups,
            maxShortcuts = maxShortcuts,
        )
    }

    private fun aggregateFallback(
        isRunning: Boolean,
        startedAtMs: Long?,
        nowMs: Long,
        primaryDelayMs: Int?,
        downloadBps: Long,
        uploadBps: Long,
        connections: List<ConnectionInfo>,
        groups: List<ProxyGroupInfo>,
        maxShortcuts: Int,
    ): DashboardAggregateSnapshot {
        val speed = synchronized(fallbackBuffer) {
            if (!isRunning) {
                fallbackBuffer.clear()
            } else {
                if (fallbackBuffer.size >= MAX_SAMPLES) {
                    fallbackBuffer.removeFirst()
                }
                fallbackBuffer.addLast(DashboardSpeedSample(downloadBps, uploadBps))
            }
            val list = fallbackBuffer.toList()
            val peakDown = list.maxOfOrNull { it.downloadBps } ?: 0L
            val peakUp = list.maxOfOrNull { it.uploadBps } ?: 0L
            val last = list.lastOrNull()
            DashboardSpeedBuffer(
                samples = list,
                currentDownloadBps = last?.downloadBps ?: 0L,
                currentUploadBps = last?.uploadBps ?: 0L,
                peakDownloadBps = peakDown,
                peakUploadBps = peakUp,
                peakBps = maxOf(peakDown, peakUp),
            )
        }

        val share = if (isRunning) computeTrafficShareFallback(connections) else DashboardTrafficShare()
        val uptime = if (isRunning && startedAtMs != null) {
            val sec = ((nowMs - startedAtMs) / 1_000L).coerceAtLeast(0L)
            "%02d:%02d:%02d".format(sec / 3600L, (sec % 3600L) / 60L, sec % 60L)
        } else {
            null
        }
        val validLatency = if (!isRunning) {
            null
        } else {
            primaryDelayMs?.takeIf { it in 1..MAX_VALID_LATENCY_MS }
                ?: groups.firstOrNull { it.name.equals("Proxy", ignoreCase = true) }
                    ?.let { resolveDelay(groups, it) }
        }
        val shortcuts = groups
            .filter { !it.hidden && it.name.isNotBlank() }
            .take(maxShortcuts.coerceIn(1, 12))
            .map { g ->
                val delay = if (isRunning) resolveDelay(groups, g) else null
                DashboardPolicyShortcut(
                    name = g.name,
                    groupType = g.type,
                    selected = g.now,
                    delayMs = delay,
                    nodeCount = g.proxies.size,
                )
            }

        return DashboardAggregateSnapshot(
            uptimeHms = uptime,
            latencyMs = validLatency,
            speed = speed,
            trafficShare = share,
            shortcuts = shortcuts,
        )
    }

    private fun computeTrafficShareFallback(connections: List<ConnectionInfo>): DashboardTrafficShare {
        var proxy = 0L
        var direct = 0L
        var reject = 0L
        for (conn in connections) {
            val bytes = conn.upload.coerceAtLeast(0L) + conn.download.coerceAtLeast(0L)
            if (bytes <= 0L) continue
            val lower = conn.chains.map { it.trim().lowercase() }
            when {
                lower.any { it == "reject" || it == "rejectdrop" || it == "reject-drop" || it.contains("reject") || it == "block" } ->
                    reject += bytes
                lower.firstOrNull() == "direct" || lower.firstOrNull() == "pass" ||
                    lower.lastOrNull() == "direct" || lower.lastOrNull() == "pass" ->
                    direct += bytes
                else -> proxy += bytes
            }
        }
        val total = proxy + direct + reject
        if (total <= 0L) return DashboardTrafficShare()
        val totalF = total.toDouble()
        return DashboardTrafficShare(
            proxyBytes = proxy,
            directBytes = direct,
            rejectBytes = reject,
            totalBytes = total,
            proxyRatio = proxy / totalF,
            directRatio = direct / totalF,
            rejectRatio = reject / totalF,
            hasData = true,
        )
    }
}
