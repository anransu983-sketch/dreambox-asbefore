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

package com.suanran.dreambox.feature.dashboard.domain

import com.suanran.dreambox.core.contract.AppIdentityReader
import com.suanran.dreambox.core.contract.ConnectionRepository
import com.suanran.dreambox.core.model.ConnectionInfo
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.util.ProxyChainResolver
import com.suanran.dreambox.core.util.format.formatBytes
import com.suanran.dreambox.core.util.format.formatSpeed
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Encapsulates connection polling strategy, snapshot merging, speed computation,
 * and connection filtering/formatting logic extracted from ConnectionViewModel.
 */
class ConnectionPollingUseCase(
    private val connectionRepository: ConnectionRepository,
    private val appIdentityResolver: AppIdentityReader,
) {
    companion object {
        const val POLL_INTERVAL_FAST_MS = 1_000L
        const val POLL_INTERVAL_MEDIUM_MS = 2_000L
        const val POLL_INTERVAL_SLOW_MS = 5_000L
        private const val POLL_MEDIUM_THRESHOLD = 40
        private const val POLL_SLOW_THRESHOLD = 200
    }

    // ── Snapshot caching state ────────────────────────────────────────────────
    private val connectionDetailsById = LinkedHashMap<String, ConnectionInfo>()
    private var needsFullSnapshot = true

    /** Reset all cached state (call when stopping polling). */
    fun resetCache() {
        connectionDetailsById.clear()
        needsFullSnapshot = true
    }

    /** Mark that a full snapshot is needed on next poll. */
    fun markNeedsFullSnapshot() {
        needsFullSnapshot = true
    }

    // ── Polling strategy ──────────────────────────────────────────────────────

    /**
     * Query the next connection snapshot:
     * - Full snapshot on first poll or after reset
     * - Otherwise always fetch the lightweight overview and merge its fresh
     *   per-connection byte counts into the cached details.
     *
     * HOME-13: the previous generation short-circuit returned the stale
     * snapshot whenever no connection had joined/left, freezing byte counts
     * (and therefore speeds) for long-lived connections. The overview is the
     * cheap query, so there is no reason to skip it; a failed overview query
     * now propagates to the caller instead of masquerading as "no change".
     * [currentSnapshot] is kept for signature compatibility but no longer
     * reused as a fallback.
     */
    suspend fun queryPollingSnapshot(currentSnapshot: ConnectionSnapshot?): ConnectionSnapshot {
        if (needsFullSnapshot) {
            return queryAndCacheFullSnapshot()
        }
        val overview = connectionRepository.queryConnectionsOverview()
        return mergeOverviewSnapshot(overview) ?: queryAndCacheFullSnapshot()
    }

    /** Compute the adaptive polling interval based on active connection count. */
    fun computePollIntervalMs(activeConnectionCount: Int): Long = when {
        activeConnectionCount <= 0 -> POLL_INTERVAL_SLOW_MS
        activeConnectionCount <= POLL_MEDIUM_THRESHOLD -> POLL_INTERVAL_FAST_MS
        activeConnectionCount <= POLL_SLOW_THRESHOLD -> POLL_INTERVAL_MEDIUM_MS
        else -> POLL_INTERVAL_SLOW_MS
    }

    /**
     * Compute per-connection speeds (bytes/second) between two snapshots.
     *
     * HOME-14: the raw byte delta must be divided by the actual elapsed time
     * between the two successful polls — the poll interval adapts (1s/2s/5s)
     * and excludes query time, so treating the delta itself as "per second"
     * inflated speeds by 2–5x. [elapsedMs] <= 0 (first poll after start /
     * resume, or no previous snapshot) yields 0 rather than a fabricated rate.
     */
    fun computeSpeedDeltas(
        currentConnections: List<ConnectionInfo>,
        previousConnections: List<ConnectionInfo>,
        elapsedMs: Long,
    ): Map<String, Pair<Long, Long>> {
        if (elapsedMs <= 0L || previousConnections.isEmpty()) {
            return currentConnections.associate { it.id to Pair(0L, 0L) }
        }
        val prevMap = previousConnections.associateBy { it.id }
        fun perSecond(delta: Long): Long =
            if (delta <= 0L) 0L else delta * 1_000L / elapsedMs
        return currentConnections.associate { conn ->
            val prev = prevMap[conn.id]
            conn.id to Pair(
                perSecond(conn.upload - (prev?.upload ?: conn.upload)),
                perSecond(conn.download - (prev?.download ?: conn.download)),
            )
        }
    }

    // ── Connection filtering & formatting ─────────────────────────────────────

    /**
     * Filter, sort, and format connections into UI-ready card items.
     */
    fun buildFilteredConnections(
        connections: List<ConnectionInfo>,
        searchQuery: String,
        sortBy: ConnectionSortMode,
        connectionSpeeds: Map<String, Pair<Long, Long>>,
        showSpeeds: Boolean,
    ): List<ConnectionCardData> {
        val filtered = if (searchQuery.isEmpty()) {
            connections
        } else {
            val query = searchQuery.lowercase()
            connections.filter { conn ->
                val host = connectionDisplayTarget(conn).lowercase()
                val process = conn.metadata.stringField("process").lowercase()
                val chains = conn.chains.joinToString(" ").lowercase()
                val rule = conn.rule.lowercase()
                host.contains(query) || process.contains(query) || chains.contains(query) || rule.contains(query)
            }
        }

        val sorted = when (sortBy) {
            ConnectionSortMode.Time -> filtered.sortedByDescending { it.start }
            ConnectionSortMode.Upload -> filtered.sortedByDescending { it.upload }
            ConnectionSortMode.Download -> filtered.sortedByDescending { it.download }
            ConnectionSortMode.Host -> filtered.sortedBy { connectionDisplayTarget(it) }
        }

        return sorted.map { conn ->
            val metadata = conn.metadata
            val type = metadata.stringField("type")
            // HOME-20: missing network type is unknown, not implicitly TCP.
            val network = metadata.stringField("network").ifEmpty { "未知" }
            val processName = metadata.stringField("process")
            val speeds = if (showSpeeds) connectionSpeeds[conn.id] else null
            val chainParts = ProxyChainResolver.buildRuleChain(rule = conn.rule, chain = conn.chains)
            ConnectionCardData(
                connectionInfo = conn,
                displayHost = connectionDisplayTarget(conn),
                relativeTime = formatRelativeTime(conn.start),
                network = network,
                protocolAndNetwork = buildProtocolAndNetwork(type, network),
                processName = processName,
                ruleChain = ProxyChainResolver.formatProxyChain(chainParts),
                downloadSpeedText = formatSpeed(speeds?.second ?: 0L),
                downloadText = formatBytes(conn.download),
                totalText = formatBytes(conn.upload + conn.download),
                uploadSpeedText = formatSpeed(speeds?.first ?: 0L),
                uploadText = formatBytes(conn.upload),
            )
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private suspend fun queryAndCacheFullSnapshot(): ConnectionSnapshot {
        val snapshot = connectionRepository.queryConnections()
        cacheConnectionDetails(snapshot.connections)
        needsFullSnapshot = false
        return snapshot
    }

    private fun mergeOverviewSnapshot(overview: ConnectionOverviewSnapshot): ConnectionSnapshot? {
        val activeIds = overview.connections.mapTo(linkedSetOf()) { it.id }
        val mergedConnections = ArrayList<ConnectionInfo>(overview.connections.size)
        for (connection in overview.connections) {
            val detail = connectionDetailsById[connection.id] ?: return null
            mergedConnections += detail.copy(upload = connection.upload, download = connection.download)
        }
        connectionDetailsById.keys.retainAll(activeIds)
        return ConnectionSnapshot(
            downloadTotal = overview.downloadTotal,
            uploadTotal = overview.uploadTotal,
            connections = mergedConnections,
            memory = overview.memory,
        )
    }

    private fun cacheConnectionDetails(connections: List<ConnectionInfo>) {
        val activeIds = connections.mapTo(linkedSetOf()) { it.id }
        connections.forEach { connection -> connectionDetailsById[connection.id] = connection }
        connectionDetailsById.keys.retainAll(activeIds)
    }
}

// ── Data classes for domain layer ────────────────────────────────────────────

enum class ConnectionSortMode { Time, Upload, Download, Host }

data class ConnectionCardData(
    val connectionInfo: ConnectionInfo,
    val displayHost: String,
    val relativeTime: String,
    val network: String,
    val protocolAndNetwork: String,
    val processName: String,
    val ruleChain: String,
    val downloadSpeedText: String,
    val downloadText: String,
    val uploadSpeedText: String,
    val uploadText: String,
    val totalText: String = "",
)

// ── Shared formatting utilities ──────────────────────────────────────────────

/** Metadata values are expected to be primitives; anything else reads as empty instead of throwing. */
private fun JsonObject.stringField(key: String): String =
    (get(key) as? JsonPrimitive)?.content.orEmpty()

private fun hostPortText(host: String, port: String): String = when {
    host.isBlank() -> ""
    port.isBlank() -> host
    // Bracket IPv6 literals so host/port boundary stays readable.
    host.contains(':') && !host.startsWith("[") -> "[$host]:$port"
    else -> "$host:$port"
}

private fun connectionDisplayTarget(connection: ConnectionInfo): String {
    val metadata = connection.metadata
    val host = metadata.stringField("host")
    val destinationIp = metadata.stringField("destinationIP")
    val destinationPort = metadata.stringField("destinationPort")
    val sourceIp = metadata.stringField("sourceIP")
    val sourcePort = metadata.stringField("sourcePort")
    return when {
        host.isNotBlank() -> hostPortText(host, destinationPort)
        destinationIp.isNotBlank() -> hostPortText(destinationIp, destinationPort)
        sourceIp.isNotBlank() -> hostPortText(sourceIp, sourcePort)
        else -> ""
    }
}

private fun formatRelativeTime(start: String): String {
    if (start.isEmpty()) return ""
    return try {
        val startTime = java.time.OffsetDateTime.parse(start).toInstant()
        val now = java.time.Instant.now()
        val duration = java.time.Duration.between(startTime, now)
        val seconds = duration.seconds
        // HOME-20: a start time in the future (clock skew) must not render
        // as negative seconds.
        if (seconds < 0L) return if (seconds > -60L) "刚刚" else ""
        val minutes = seconds / 60
        val hours = minutes / 60
        val days = hours / 24
        when {
            seconds < 60 -> "${seconds}s"
            minutes < 60 -> "${minutes}m ${seconds % 60}s"
            hours < 24 -> "${hours}h ${minutes % 60}m"
            days < 7 -> "${days}d ${hours % 24}h"
            else -> "${days}d"
        }
    } catch (_: Exception) {
        ""
    }
}

private fun buildProtocolAndNetwork(type: String, network: String): String {
    val protocol = type.takeIf { it.isNotBlank() } ?: return network
    return "$protocol · $network"
}
