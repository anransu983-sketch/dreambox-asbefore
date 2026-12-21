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

import com.suanran.dreambox.core.model.ConnectionOverviewInfo
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.ProviderList
import com.suanran.dreambox.core.model.RemoteBackend
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.core.model.SubscriptionInfo
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.traffic.encodeTrafficValue
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.HttpClientProfile
import com.suanran.dreambox.core.util.createHttpClient
import com.suanran.dreambox.runtime.api.remote.IClashManager
import com.suanran.dreambox.runtime.api.remote.ILogObserver
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readLine
import java.time.Instant
import java.time.OffsetDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import timber.log.Timber

/**
 * [IClashManager] implementation that steers a remote mihomo backend through its
 * RESTful API (https://wiki.metacubex.one/api/) instead of a local core.
 *
 * The active backend (baseUrl + secret) is read from [backendProvider] once per
 * operation and that single snapshot drives both the URL and the Authorization
 * header, so switching the active backend mid-request can never send one
 * backend's secret to another backend's host (B-23). The next operation picks
 * up the new backend immediately.
 */
class HttpClashManager(
    private val backendProvider: () -> RemoteBackend?,
) : IClashManager {

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val logScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val logLock = Any()
    private var logJob: Job? = null

    @Volatile
    private var destroyed = false

    private val clientDelegate = lazy {
        createHttpClient(HttpClientProfile.API, json = json)
    }
    private val client: HttpClient by clientDelegate

    private fun requireBackend(): RemoteBackend {
        check(!destroyed) { "HttpClashManager has been destroyed" }
        return backendProvider() ?: error("No active remote controller backend")
    }

    /** Builds an absolute URL to [pathSegments] under [backend]'s base URL. Never re-reads the provider. */
    private fun buildUrl(
        backend: RemoteBackend,
        vararg pathSegments: String,
        query: Map<String, String> = emptyMap(),
    ): String =
        URLBuilder(backend.normalizedBaseUrl).apply {
            appendPathSegments(*pathSegments)
            query.forEach { (key, value) -> parameters.append(key, value) }
        }.buildString()

    private suspend fun request(
        method: HttpMethod,
        vararg pathSegments: String,
        query: Map<String, String> = emptyMap(),
        body: Any? = null,
        backend: RemoteBackend = requireBackend(),
        requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
    ): HttpResponse {
        val url = buildUrl(backend, *pathSegments, query = query)
        return when (method) {
            HttpMethod.Get ->
                client.get(url) { applyAuth(backend); applyTimeouts(requestTimeoutMs) }
            HttpMethod.Delete ->
                client.delete(url) { applyAuth(backend); applyTimeouts(requestTimeoutMs) }
            HttpMethod.Put ->
                client.put(url) {
                    applyAuth(backend)
                    applyTimeouts(requestTimeoutMs)
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }
            HttpMethod.Patch ->
                client.patch(url) {
                    applyAuth(backend)
                    applyTimeouts(requestTimeoutMs)
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }
            else -> error("Unsupported HTTP method: $method")
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyAuth(backend: RemoteBackend) {
        if (backend.secret.isNotBlank()) {
            header(HttpHeaders.Authorization, "Bearer ${backend.secret}")
        }
    }

    /** Per-request timeouts (B-26): the API profile only sets connect/socket, so bound the whole request too. */
    private fun io.ktor.client.request.HttpRequestBuilder.applyTimeouts(requestTimeoutMs: Long) {
        timeout {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
            this.requestTimeoutMillis = requestTimeoutMs
        }
    }

    /**
     * Consumes the body and returns it only on a 2xx status; a non-2xx response
     * (401 from a wrong secret, a reverse-proxy JSON error page, ...) throws
     * instead of being decoded as if it were data (B-24). The error body is
     * deliberately not included in the message.
     */
    private suspend fun HttpResponse.requireSuccessBody(operation: String): String {
        val text = bodyAsText()
        if (!status.isSuccess()) {
            error("Remote $operation failed: HTTP ${status.value}")
        }
        return text
    }

    /** Consumes (and discards) the body so the connection returns to the pool, then reports 2xx-ness. */
    private suspend fun HttpResponse.consumeBodyAndIsSuccess(): Boolean {
        consumeBodyQuietly()
        return status.isSuccess()
    }

    private suspend fun HttpResponse.consumeBodyQuietly() {
        try {
            bodyAsText()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Body already gone / connection dropped; the status is what matters here.
        }
    }

    // ---- Tunnel / traffic ------------------------------------------------

    override suspend fun queryTunnelState(): TunnelState =
        withContext(Dispatchers.IO) {
            val raw = request(HttpMethod.Get, "configs").requireSuccessBody("queryTunnelState")
            val configs = json.decodeFromString<RawConfigs>(raw)
            TunnelState(configs.mode)
        }

    /**
     * Reachability probe for the configured remote backend (`GET /configs`).
     * True only on a 2xx response; 401/404/500 (wrong secret, wrong service)
     * must not be mistaken for a reachable backend (B-24).
     */
    suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        val backend = backendProvider() ?: return@withContext false
        try {
            request(
                HttpMethod.Get,
                "configs",
                backend = backend,
                requestTimeoutMs = PROBE_TIMEOUT_MS,
            ).consumeBodyAndIsSuccess()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "Remote controller probe failed")
            false
        }
    }

    override suspend fun queryTrafficNow(): Long =
        withContext(Dispatchers.IO) {
            val sample = readTrafficSample() ?: return@withContext 0L
            (encodeTrafficValue(sample.up) shl 32) or encodeTrafficValue(sample.down)
        }

    override suspend fun queryTrafficTotal(): Long =
        withContext(Dispatchers.IO) {
            val sample = readTrafficSample() ?: return@withContext 0L
            (encodeTrafficValue(sample.upTotal) shl 32) or encodeTrafficValue(sample.downTotal)
        }

    /**
     * Reads the FIRST line of the streaming `/traffic` endpoint (one JSON line per second) and
     * closes the stream. `up`/`down` are realtime bytes/second; `upTotal`/`downTotal` cumulative.
     */
    private suspend fun readTrafficSample(): RawTraffic? {
        return try {
            val backend = requireBackend()
            client.prepareGet(buildUrl(backend, "traffic")) {
                applyAuth(backend)
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = TRAFFIC_SAMPLE_TIMEOUT_MS
                    requestTimeoutMillis = TRAFFIC_SAMPLE_TIMEOUT_MS
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    Timber.d("Remote traffic sample failed: HTTP %d", response.status.value)
                    return@execute null
                }
                val line = response.bodyAsChannel().readLine()
                line?.let { json.decodeFromString<RawTraffic>(it) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "Remote traffic sample failed")
            null
        }
    }

    override suspend fun queryConnections(): ConnectionSnapshot =
        withContext(Dispatchers.IO) { fetchConnections(requireBackend()) }

    override suspend fun queryConnectionsOverview(): ConnectionOverviewSnapshot =
        withContext(Dispatchers.IO) {
            val snapshot = fetchConnections(requireBackend())
            ConnectionOverviewSnapshot(
                downloadTotal = snapshot.downloadTotal,
                uploadTotal = snapshot.uploadTotal,
                memory = snapshot.memory,
                connections = snapshot.connections.map { connection ->
                    ConnectionOverviewInfo(
                        id = connection.id,
                        upload = connection.upload,
                        download = connection.download,
                    )
                },
            )
        }

    override suspend fun queryRules(): List<RuntimeRule> =
        withContext(Dispatchers.IO) {
            val raw = request(HttpMethod.Get, "rules").requireSuccessBody("queryRules")
            val response = json.decodeFromString<RawRulesResponse>(raw)
            response.rules.map { rule ->
                RuntimeRule(
                    index = rule.index,
                    type = rule.type,
                    payload = rule.payload,
                    proxy = rule.proxy,
                    size = rule.size,
                    disabled = rule.disabled ?: rule.extra?.disabled ?: false,
                    hitCount = rule.hitCount ?: rule.extra?.hitCount ?: 0L,
                    missCount = rule.missCount ?: rule.extra?.missCount ?: 0L,
                )
            }
        }

    override suspend fun setRuleDisabled(index: Int, disabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            try {
                request(
                    HttpMethod.Patch,
                    "rules",
                    "disable",
                    body = mapOf(index.toString() to disabled),
                ).consumeBodyAndIsSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.d(error, "Remote setRuleDisabled failed")
                false
            }
        }

    private suspend fun fetchConnections(backend: RemoteBackend): ConnectionSnapshot {
        val raw = request(HttpMethod.Get, "connections", backend = backend)
            .requireSuccessBody("queryConnections")
        return json.decodeFromString<ConnectionSnapshot>(raw)
    }

    // ---- Local-profile-only (irrelevant in pure-remote mode) -------------

    override suspend fun queryProfileProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> = emptyList()

    override suspend fun queryProfileProxyGroupNames(excludeNotSelectable: Boolean): List<String> = emptyList()

    override suspend fun queryActiveProfileTunRouteExcludeAddress(): List<String> = emptyList()

    // ---- Proxy groups ----------------------------------------------------

    override suspend fun queryAllProxyGroups(excludeNotSelectable: Boolean): List<ProxyGroup> =
        withContext(Dispatchers.IO) {
            val backend = requireBackend()
            val nodes = fetchProxies(backend)
            val groups = orderGroups(fetchGroups(backend), nodes)
            groups
                .filter { !excludeNotSelectable || Proxy.Type.isManuallySelectableType(it.type) }
                .map { buildGroup(it, nodes, ProxySort.Default) }
        }

    override suspend fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> =
        withContext(Dispatchers.IO) {
            val backend = requireBackend()
            val nodes = fetchProxies(backend)
            orderGroups(fetchGroups(backend), nodes)
                .filter { !excludeNotSelectable || Proxy.Type.isManuallySelectableType(it.type) }
                .map { it.name.trim() }
        }

    /** Stable group order: index in GLOBAL.all (config order); groups absent from it sort last by name. */
    private fun orderGroups(groups: List<RawProxy>, nodes: Map<String, RawProxy>): List<RawProxy> {
        val canonical = nodes["GLOBAL"]?.all?.map { it.trim() } ?: emptyList()
        val indexOf = canonical.withIndex().associate { (i, name) -> name to i }
        return groups.sortedWith(
            compareBy({ indexOf[it.name.trim()] ?: Int.MAX_VALUE }, { it.name.trim() })
        )
    }

    override suspend fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup =
        withContext(Dispatchers.IO) {
            val nodes = fetchProxies(requireBackend())
            val group = nodes[name.trim()]
                ?: return@withContext ProxyGroup(
                    name = name,
                    type = Proxy.Type.Unknown,
                    proxies = emptyList(),
                    now = "",
                )
            buildGroup(group, nodes, proxySort)
        }

    private suspend fun fetchProxies(backend: RemoteBackend): Map<String, RawProxy> {
        val raw = request(HttpMethod.Get, "proxies", backend = backend)
            .requireSuccessBody("queryProxies")
        // Key by trimmed name so lookups by trimmed now/member names line up (B-27).
        return json.decodeFromString<RawProxiesResponse>(raw).proxies
            .mapKeys { (name, _) -> name.trim() }
    }

    private suspend fun fetchGroups(backend: RemoteBackend): List<RawProxy> {
        val raw = request(HttpMethod.Get, "group", backend = backend)
            .requireSuccessBody("queryGroups")
        return json.decodeFromString<RawGroupResponse>(raw).proxies
    }

    // ---- Selection / connections mutation --------------------------------

    override suspend fun patchSelector(group: String, name: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                request(
                    HttpMethod.Put,
                    "proxies",
                    group,
                    body = SelectBody(name),
                ).consumeBodyAndIsSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) { // fault barrier: remote REST call must degrade to "not selected"
                Timber.d(error, "Remote patchSelector failed")
                false
            }
        }

    override suspend fun patchForceSelector(group: String, name: String): Boolean =
        patchSelector(group, name)

    override suspend fun patchTunnelMode(mode: TunnelState.Mode): Boolean =
        withContext(Dispatchers.IO) {
            try {
                request(
                    HttpMethod.Put,
                    "configs",
                    body = mapOf("mode" to mode.name.lowercase()),
                ).consumeBodyAndIsSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.d(error, "Remote patchTunnelMode failed")
                false
            }
        }

    override suspend fun closeConnection(id: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                request(HttpMethod.Delete, "connections", id).consumeBodyAndIsSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) { // fault barrier: remote REST call must degrade to "not closed"
                Timber.d(error, "Remote closeConnection failed")
                false
            }
        }

    override suspend fun closeAllConnections() {
        withContext(Dispatchers.IO) {
            try {
                request(HttpMethod.Delete, "connections").consumeBodyQuietly()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.d(error, "Remote closeAllConnections failed")
            }
        }
    }

    // ---- Health checks ---------------------------------------------------

    override suspend fun healthCheck(group: String) {
        // Triggers a group delay test on the backend; the result body is consumed and discarded.
        try {
            val response = request(
                HttpMethod.Get,
                "group",
                group,
                "delay",
                query = delayQuery,
                // Group delay tests every member; on a large group the
                // backend can legitimately take longer than a plain API call.
                requestTimeoutMs = LONG_REQUEST_TIMEOUT_MS,
            )
            if (!response.consumeBodyAndIsSuccess()) {
                Timber.d("Remote healthCheck for group %s failed: HTTP %d", group, response.status.value)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "Remote healthCheck failed")
        }
    }

    override suspend fun healthCheckProxy(group: String, proxyName: String): Int =
        try {
            val response = request(
                HttpMethod.Get,
                "proxies",
                proxyName,
                "delay",
                query = delayQuery,
            )
            if (response.status.isSuccess()) {
                val delay = json.decodeFromString<RawDelayResult>(response.bodyAsText()).delay
                // 65535 is the core's failure sentinel, not a real delay (B-27).
                if (delay in 1..MAX_VALID_DELAY_MS) delay else -1
            } else {
                response.consumeBodyQuietly()
                -1
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) { // fault barrier: remote REST delay test must degrade to timeout (-1)
            Timber.d(error, "Remote healthCheckProxy failed")
            -1
        }

    // ---- Providers -------------------------------------------------------

    override suspend fun queryProviders(): ProviderList =
        withContext(Dispatchers.IO) {
            val backend = requireBackend()
            val proxies = fetchProviderCategory(backend, "proxies")
            val rules = fetchProviderCategory(backend, "rules")
            ProviderList((proxies + rules).map { it.toProvider() })
        }

    private suspend fun fetchProviderCategory(
        backend: RemoteBackend,
        category: String,
    ): List<RawProvider> =
        try {
            val raw = request(HttpMethod.Get, "providers", category, backend = backend)
                .requireSuccessBody("queryProviders/$category")
            json.decodeFromString<RawProvidersResponse>(raw).providers.values.toList()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "Remote queryProviders/%s failed", category)
            emptyList()
        }

    private fun RawProvider.toProvider(): Provider = Provider(
        name = name,
        type = if (type.equals("Rule", ignoreCase = true)) Provider.Type.Rule else Provider.Type.Proxy,
        vehicleType = when (vehicleType.uppercase()) {
            "HTTP" -> Provider.VehicleType.HTTP
            "FILE" -> Provider.VehicleType.File
            "INLINE" -> Provider.VehicleType.Inline
            "COMPATIBLE" -> Provider.VehicleType.Compatible
            else -> Provider.VehicleType.HTTP
        },
        // A-02: mihomo sends updatedAt as an ISO-8601 string
        // ("2026-06-22T06:57:33Z", see website/api/openapi.json), not epoch
        // millis; tolerate a numeric epoch from non-mihomo backends too.
        updatedAt = parseProviderUpdatedAtMs(updatedAt),
        path = path,
        subscriptionInfo = subscriptionInfo?.let {
            SubscriptionInfo(upload = it.upload, download = it.download, total = it.total, expire = it.expire)
        },
        count = count,
        format = if (format.equals("MrsRule", ignoreCase = true)) Provider.Format.Mrs else Provider.Format.Yaml,
    )

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        val category = if (type == Provider.Type.Proxy) "proxies" else "rules"
        try {
            // Updating a provider makes the backend fetch it; that download
            // can outlast the plain API request timeout (C-28).
            request(
                HttpMethod.Put,
                "providers",
                category,
                name,
                requestTimeoutMs = LONG_REQUEST_TIMEOUT_MS,
            ).consumeBodyQuietly()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.d(error, "Remote updateProvider failed")
        }
    }

    // ---- Lifecycle -------------------------------------------------------

    override suspend fun requestStop() {
        synchronized(logLock) {
            logJob?.cancel()
            logJob = null
        }
    }

    /** Cancels all internal coroutines and closes the HTTP client. Idempotent. */
    fun destroy() {
        synchronized(logLock) {
            destroyed = true
            logJob?.cancel()
            logJob = null
        }
        logScope.cancel()
        // Only close if a request actually created the client; touching the
        // lazy delegate here would create one just to close it.
        if (clientDelegate.isInitialized()) {
            client.close()
        }
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(logLock) {
            logJob?.cancel()
            logJob = null
            if (observer == null || destroyed) return
            logJob = logScope.launch { streamLogs(observer) }
        }
    }

    /**
     * Streams `/logs`, reconnecting with capped exponential backoff when the
     * stream ends or fails (idle socket timeout, backend restart, network
     * blip) instead of silently going dead (B-26). Each attempt re-reads the
     * backend snapshot, so a backend switch is picked up on reconnect.
     * Cancellation (observer cleared / [destroy]) stops the loop immediately.
     */
    private suspend fun streamLogs(observer: ILogObserver) {
        var backoffMs = LOG_RECONNECT_INITIAL_MS
        while (currentCoroutineContext().isActive && !destroyed) {
            try {
                val backend = requireBackend()
                client.prepareGet(buildUrl(backend, "logs")) {
                    applyAuth(backend)
                    timeout {
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        // Longer than the plain API socket timeout so a quiet
                        // backend does not churn reconnects; the reconnect loop
                        // still covers a genuinely dead stream. No request
                        // timeout: this is an unbounded stream (explicit, so a
                        // future API-profile request timeout cannot kill it).
                        socketTimeoutMillis = LOG_SOCKET_TIMEOUT_MS
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        response.consumeBodyQuietly()
                        error("Remote log stream failed: HTTP ${response.status.value}")
                    }
                    backoffMs = LOG_RECONNECT_INITIAL_MS
                    val channel = response.bodyAsChannel()
                    while (currentCoroutineContext().isActive) {
                        val line = channel.readLine() ?: break
                        if (line.isBlank()) continue
                        try {
                            val raw = json.decodeFromString<RawLogEntry>(line)
                            observer.newItem(
                                LogMessage(
                                    level = when (raw.type) {
                                        "debug" -> LogMessage.Level.Debug
                                        "info" -> LogMessage.Level.Info
                                        "warning" -> LogMessage.Level.Warning
                                        "error" -> LogMessage.Level.Error
                                        else -> LogMessage.Level.Unknown
                                    },
                                    message = raw.payload,
                                    time = java.util.Date(),
                                ),
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Timber.d(error, "Remote log line dropped")
                        }
                    }
                }
                Timber.d("Remote log stream ended; reconnecting in %dms", backoffMs)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.d(error, "Remote log stream failed; reconnecting in %dms", backoffMs)
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(LOG_RECONNECT_MAX_MS)
        }
    }

    // ---- Adapters --------------------------------------------------------

    private fun RawProxy.toProxy(): Proxy =
        Proxy(
            name = name.trim(),
            title = name.trim(),
            subtitle = "",
            type = type,
            delay = latestValidDelay(),
        )

    /**
     * Delay from the newest history entry, or 0 (untested) when there is none,
     * when it is the 65535 failure sentinel / out of the valid range, or when
     * it is older than [DELAY_HISTORY_TTL_MS] and would masquerade as a current
     * measurement (B-27). Entries without a parseable timestamp (non-mihomo
     * backends) keep their delay if it is in range, since staleness cannot be
     * proven for them.
     */
    private fun RawProxy.latestValidDelay(): Int {
        val latest = history.lastOrNull() ?: return 0
        if (latest.delay !in 1..MAX_VALID_DELAY_MS) return 0
        val measuredAtMs = parseHistoryTimeMs(latest.time) ?: return latest.delay
        val ageMs = System.currentTimeMillis() - measuredAtMs
        return if (ageMs > DELAY_HISTORY_TTL_MS) 0 else latest.delay
    }

    private fun parseProviderUpdatedAtMs(raw: JsonElement?): Long {
        val primitive = raw as? JsonPrimitive ?: return 0L
        return if (primitive.isString) {
            parseHistoryTimeMs(primitive.content)
                ?: primitive.content.toLongOrNull()
                ?: 0L
        } else {
            primitive.longOrNull ?: 0L
        }
    }

    private fun parseHistoryTimeMs(raw: String): Long? {
        if (raw.isBlank()) return null
        return try {
            Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun buildGroup(group: RawProxy, nodes: Map<String, RawProxy>, sort: ProxySort): ProxyGroup {
        val members = group.all.map { memberName ->
            val trimmed = memberName.trim()
            nodes[trimmed]?.toProxy()
                ?: Proxy(
                    name = trimmed,
                    title = trimmed,
                    subtitle = "",
                    type = Proxy.Type.Unknown,
                    delay = 0,
                )
        }
        val sorted = when (sort) {
            ProxySort.Default -> members
            ProxySort.Title -> members.sortedBy { it.name }
            ProxySort.Delay ->
                members.sortedWith(
                    compareBy(
                        { if (it.delay > 0) 0 else 1 },
                        { if (it.delay > 0) it.delay else Int.MAX_VALUE },
                    )
                )
        }
        return ProxyGroup(
            name = group.name.trim(),
            type = group.type,
            proxies = sorted,
            now = group.now.trim(),
            icon = group.icon,
            hidden = group.hidden,
            fixed = group.fixed.trim(),
        )
    }

    // ---- DTOs ------------------------------------------------------------

    @Serializable
    private data class RawProxiesResponse(val proxies: Map<String, RawProxy> = emptyMap())

    @Serializable
    private data class RawGroupResponse(val proxies: List<RawProxy> = emptyList())

    @Serializable
    private data class RawProxy(
        val name: String,
        val type: String,
        val now: String = "",
        val all: List<String> = emptyList(),
        val history: List<RawDelay> = emptyList(),
        val hidden: Boolean = false,
        val icon: String? = null,
        val udp: Boolean = false,
        val fixed: String = "",
    )

    @Serializable
    private data class RawDelay(
        val delay: Int = 0,
        val time: String = "",
    )

    @Serializable
    private data class RawDelayResult(val delay: Int = 0)

    @Serializable
    private data class RawConfigs(val mode: TunnelState.Mode = TunnelState.Mode.Rule)

    @Serializable
    private data class RawTraffic(
        val up: Long = 0,
        val down: Long = 0,
        val upTotal: Long = 0,
        val downTotal: Long = 0,
    )

    @Serializable
    private data class SelectBody(val name: String)

    @Serializable
    private data class RawRulesResponse(val rules: List<RawRule> = emptyList())

    @Serializable
    private data class RawRule(
        val index: Int = -1,
        val type: String = "",
        val payload: String = "",
        val proxy: String = "",
        val size: Int = -1,
        val disabled: Boolean? = null,
        val hitCount: Long? = null,
        val missCount: Long? = null,
        val extra: RawRuleExtra? = null,
    )

    @Serializable
    private data class RawRuleExtra(
        val disabled: Boolean = false,
        val hitCount: Long = 0L,
        val missCount: Long = 0L,
    )

    @Serializable
    private data class RawProvidersResponse(val providers: Map<String, RawProvider> = emptyMap())

    @Serializable
    private data class RawProvider(
        val name: String = "",
        val type: String = "",
        val vehicleType: String = "",
        // A-02: ISO-8601 string on mihomo; JsonElement so a numeric epoch
        // from another backend cannot fail the whole category decode.
        val updatedAt: JsonElement? = null,
        val path: String = "",
        val subscriptionInfo: RawSubscriptionInfo? = null,
        // mihomo sends proxy objects here, not names; only the count is
        // used, so keep elements untyped instead of failing the decode.
        val proxies: List<JsonElement> = emptyList(),
        val format: String = "",
    ) {
        val count: Int get() = proxies.size
    }

    // A-02: server keys are capitalized (openapi.json + core
    // SubscriptionInfo @SerialName); lowercase keys decoded to all-zero.
    @Serializable
    private data class RawSubscriptionInfo(
        @SerialName("Upload") val upload: Long = 0,
        @SerialName("Download") val download: Long = 0,
        @SerialName("Total") val total: Long = 0,
        @SerialName("Expire") val expire: Long = 0,
    )

    @Serializable
    private data class RawLogEntry(
        val type: String = "",
        val payload: String = "",
    )

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val SOCKET_TIMEOUT_MS = 10_000L
        const val REQUEST_TIMEOUT_MS = 20_000L

        /** Whole-request bound for backend-side long work (provider update, group delay). */
        const val LONG_REQUEST_TIMEOUT_MS = 120_000L
        const val PROBE_TIMEOUT_MS = 5_000L
        const val TRAFFIC_SAMPLE_TIMEOUT_MS = 5_000L
        const val LOG_SOCKET_TIMEOUT_MS = 60_000L
        const val LOG_RECONNECT_INITIAL_MS = 1_000L
        const val LOG_RECONNECT_MAX_MS = 30_000L

        /** Delays above this (incl. the 65535 sentinel) are failures, matching the UI's validity rule. */
        const val MAX_VALID_DELAY_MS = 5_000

        /** History delays older than this are reported as untested (0), aligned with the local delay-cache TTL. */
        const val DELAY_HISTORY_TTL_MS = 5 * 60_000L

        val delayQuery = mapOf(
            "url" to "http://www.gstatic.com/generate_204",
            "timeout" to "5000",
        )
    }
}
