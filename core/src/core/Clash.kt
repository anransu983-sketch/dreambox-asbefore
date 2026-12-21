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

package com.suanran.dreambox.core

import com.suanran.dreambox.core.bridge.Bridge
import com.suanran.dreambox.core.bridge.ClashException
import com.suanran.dreambox.core.bridge.FetchCallback
import com.suanran.dreambox.core.bridge.LogcatInterface
import com.suanran.dreambox.core.bridge.TunInterface
import com.suanran.dreambox.core.model.AgeKeyPair
import com.suanran.dreambox.core.model.CompileRawSummary
import com.suanran.dreambox.core.model.CompileRequest
import com.suanran.dreambox.core.model.CompileResult
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.FetchStatus
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.NativeInspectResult
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.core.model.traffic.Traffic
import com.suanran.dreambox.core.model.tunnel.TunConfig
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.core.util.network.parseInetSocketAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.invokeOnCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

// ─────────────────────────────────────────────────────────────────────────────
// ClashEngine (merged from ClashEngine.kt)
// ─────────────────────────────────────────────────────────────────────────────

interface ClashEngine {
    // Compilation
    fun compilePreview(request: CompileRequest): CompileResult
    fun compileAndLoadConfigSummary(request: CompileRequest, completable: CompletableDeferred<Unit>): CompileRawSummary
    fun compileAndInspectGroups(request: CompileRequest, profileDir: File, excludeNotSelectable: Boolean): List<ProxyGroup>
    fun compileAndInspectTunRouteExcludeAddress(request: CompileRequest): List<String>
    // Lifecycle
    fun reset()
    fun forceGc()
    // Tunnel state
    fun queryTunnelState(): TunnelState
    fun queryTrafficNow(): Traffic
    fun queryTrafficTotal(): Traffic
    // Connections
    fun queryConnections(): ConnectionSnapshot
    fun queryConnectionsOverview(): ConnectionOverviewSnapshot
    fun queryRules(): List<RuntimeRule>
    fun setRuleDisabled(index: Int, disabled: Boolean): Boolean
    fun closeConnection(id: String): Boolean
    fun closeAllConnections()
    // System notifications
    fun notifyDnsChanged(dns: List<String>)
    fun notifyTimeZoneChanged(name: String, offset: Int)
    // TUN management
    fun startTun(fd: Int, stack: String, gateway: String, portal: String, dns: String, markSocket: (Int) -> Boolean, querySocketOwner: (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> String)
    fun stopTun()
    // Root TUN management
    fun startRootTun(config: TunConfig): String?
    fun stopRootTun()
    // HTTP proxy
    fun startHttp(listenAt: String): String?
    fun stopHttp()
    // Proxy groups
    fun queryGroupNames(excludeNotSelectable: Boolean): List<String>
    fun inspectCompiledGroups(yamlText: String, profileDir: File, excludeNotSelectable: Boolean): List<ProxyGroup>
    fun inspectCompiledGroupNames(yamlText: String, excludeNotSelectable: Boolean): List<String>
    fun queryGroup(name: String, sort: ProxySort): ProxyGroup
    fun queryGroupsBatch(names: List<String>, sort: ProxySort): List<ProxyGroup>
    // Health checks
    fun healthCheck(name: String): CompletableDeferred<Unit>
    fun healthCheckProxy(proxyName: String): CompletableDeferred<String>
    fun healthCheckAll()
    // Configuration patching
    fun patchTunnelMode(mode: TunnelState.Mode): Boolean
    fun patchSelector(selector: String, name: String): Boolean
    fun patchForceSelector(selector: String, name: String): Boolean
    // Profile management
    fun fetchAndValid(path: File, url: String, force: Boolean, reportStatus: (FetchStatus) -> Unit): CompletableDeferred<Unit>
    // Providers
    fun queryProviders(): List<Provider>
    fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit>
    // Logging
    fun subscribeLogcat(): ReceiveChannel<LogMessage>
    fun unsubscribeLogcat()
    // Settings
    fun setCustomUserAgent(userAgent: String)
    fun setAgeSecretKey(key: String)
    fun genX25519KeyPair(): Pair<String, String>?
    fun genHybridKeyPair(): AgeKeyPair?
    fun genAgeKey(): AgeKeyPair?
    fun agePublicKey(secretKey: String): String?
    fun toPublicKeys(secretKeys: List<String>): List<String>?
    fun verifySecretKeys(secretKeys: List<String>): Boolean
    fun verifyPublicKeys(publicKeys: List<String>): Boolean
}

/**
 * Singleton gateway to the mihomo native engine via JNI.
 *
 * **Thread safety**: All methods in this object delegate to native code through [Bridge].
 * The native engine is responsible for its own synchronization. Kotlin callers may invoke these methods from any thread, but long-running operations (e.g. [compilePreview], [fetchAndValid]) should be called from a background dispatcher ([Dispatchers.IO] or [Dispatchers.Default]) to avoid blocking the main thread.
 */
object Clash : ClashEngine {
    // Native health checks time out each proxy at 5 s in parallel
    // (tunnel/connectivity.go), so 20 s only fires when native is wedged.
    private const val HEALTH_CHECK_TIMEOUT_MS = 20_000L
    // Provider update downloads a file through mihomo; allow slow links.
    private const val UPDATE_PROVIDER_TIMEOUT_MS = 180_000L
    // Fetch is 60 s per file in native and providers are fetched sequentially,
    // so the bound must cover several files on a slow subscription server.
    private const val FETCH_TIMEOUT_MS = 600_000L
    private const val LOGCAT_CHANNEL_CAPACITY = 256
    private const val FAILURE_LOG_THROTTLE_MS = 5_000L

    /** Scope for native-call watchdog timers; never cancelled. */
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val markSocketFailures = AtomicLong(0)
    private val lastMarkSocketFailureLogAtMs = AtomicLong(0)
    private val lastQueryOwnerFailureLogAtMs = AtomicLong(0)
    private val droppedLogMessages = AtomicLong(0)
    private val logcatLock = Any()
    private var logcatChannel: Channel<LogMessage>? = null

    /**
     * Number of times VpnService.protect() returned false (or threw) for a
     * core socket. Such sockets are NOT bypassing the TUN and may loop back
     * into it. The JNI signature cannot report this to native yet (see
     * [TunInterface.markSocket]), so this counter + the throttled error log
     * are the observable signal.
     */
    val markSocketFailureCount: Long get() = markSocketFailures.get()

    /** Wall-clock time of the most recent protect() failure, or 0 if none. */
    @Volatile
    var lastMarkSocketFailureAtMs: Long = 0L
        private set

    /** Log messages dropped because the subscriber did not drain fast enough. */
    val droppedLogMessageCount: Long get() = droppedLogMessages.get()

    private val ClashJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private fun recordMarkSocketFailure(fd: Int, error: Exception?) {
        val count = markSocketFailures.incrementAndGet()
        val now = System.currentTimeMillis()
        lastMarkSocketFailureAtMs = now
        val last = lastMarkSocketFailureLogAtMs.get()
        if (now - last >= FAILURE_LOG_THROTTLE_MS &&
            lastMarkSocketFailureLogAtMs.compareAndSet(last, now)
        ) {
            if (error != null) {
                Timber.e(error, "markSocket: protect(fd=%d) threw (total failures=%d); socket may loop into TUN", fd, count)
            } else {
                Timber.e("markSocket: protect(fd=%d) returned false (total failures=%d); socket may loop into TUN", fd, count)
            }
        }
    }

    /**
     * Bounds a native completable: if native never completes it (core restart,
     * wedged goroutine), the deferred fails with [TimeoutException] instead of
     * hanging the awaiting caller forever. A late native completion afterwards
     * is a harmless no-op (`complete` returns false).
     *
     * Cancellation: if the caller cancels the deferred itself we log it, but
     * there is no native cancel API to propagate to — the native work runs to
     * its own timeout. Cancelling only the *awaiting* coroutine likewise does
     * not cancel this deferred; callers that need that must cancel it
     * explicitly.
     */
    private fun <T> withNativeTimeout(
        deferred: CompletableDeferred<T>,
        timeoutMs: Long,
        operation: String,
    ): CompletableDeferred<T> {
        val watchdog = watchdogScope.launch {
            delay(timeoutMs)
            if (deferred.completeExceptionally(
                    TimeoutException("$operation timed out after ${timeoutMs}ms: native did not complete"),
                )
            ) {
                Timber.w("%s timed out after %dms: native did not complete", operation, timeoutMs)
            }
        }
        deferred.invokeOnCompletion { watchdog.cancel() }
        deferred.invokeOnCancellation { cause ->
            if (cause is CancellationException) {
                Timber.w("%s cancelled by caller; native work cannot be cancelled and runs to its own timeout", operation)
            }
        }
        return deferred
    }

    override fun compilePreview(request: CompileRequest): CompileResult {
        val payload = Bridge.requireReady().nativeCompile(ClashJson.encodeToString(CompileRequest.serializer(), request))
        return ClashJson.decodeFromString(CompileResult.serializer(), payload)
    }

    override fun compileAndLoadConfigSummary(
        request: CompileRequest,
        completable: CompletableDeferred<Unit>,
    ): CompileRawSummary {
        val payload = Bridge.requireReady().nativeCompileAndLoadConfigSummary(completable, ClashJson.encodeToString(CompileRequest.serializer(), request))
        return ClashJson.decodeFromString(CompileRawSummary.serializer(), payload)
    }

    override fun compileAndInspectGroups(
        request: CompileRequest,
        profileDir: File,
        excludeNotSelectable: Boolean,
    ): List<ProxyGroup> {
        val payload =
            Bridge.requireReady().nativeCompileAndInspectGroups(
                ClashJson.encodeToString(CompileRequest.serializer(), request),
                profileDir.absolutePath,
                excludeNotSelectable,
            ) ?: error("native compile-and-inspect groups failed")
        val result = ClashJson.decodeFromString(NativeInspectResult.serializer(), payload)
        check(result.success) { result.error ?: "native compile-and-inspect groups failed" }
        return YamlCodec.decode(ListSerializer(ProxyGroup.serializer()), result.payload)
    }

    override fun compileAndInspectTunRouteExcludeAddress(request: CompileRequest): List<String> {
        val payload = Bridge.requireReady().nativeCompileAndInspectTunRouteExcludeAddress(ClashJson.encodeToString(CompileRequest.serializer(), request)) ?: error("native compile-and-inspect tun route-exclude-address failed")
        val result = ClashJson.decodeFromString(NativeInspectResult.serializer(), payload)
        check(result.success) { result.error ?: "native compile-and-inspect tun route-exclude-address failed" }
        return Json.decodeFromString(ListSerializer(String.serializer()), result.payload)
    }

    override fun reset() {
        Bridge.requireReady().nativeReset()
    }

    override fun forceGc() {
        Bridge.requireReady().nativeForceGc()
    }

    override fun queryTunnelState(): TunnelState {
        val json = Bridge.requireReady().nativeQueryTunnelState()
        return Json.decodeFromString(TunnelState.serializer(), json)
    }

    override fun queryTrafficNow(): Traffic = Bridge.requireReady().nativeQueryTrafficNow()

    override fun queryTrafficTotal(): Traffic = Bridge.requireReady().nativeQueryTrafficTotal()

    override fun queryConnections(): ConnectionSnapshot {
        val rawJson = Bridge.requireReady().nativeQueryConnections()
        return try {
            // Hot path: avoid building a JsonElement tree for per-second polling.
            ClashJson.decodeFromString(ConnectionSnapshot.serializer(), rawJson)
        } catch (_: SerializationException) {
            val element = ClashJson.parseToJsonElement(rawJson)
            val normalized = if (element is JsonObject && element["connections"] == JsonNull) {
                JsonObject(element.toMutableMap().apply { put("connections", JsonArray(emptyList())) })
            } else {
                element
            }
            ClashJson.decodeFromJsonElement(
                ConnectionSnapshot.serializer(),
                normalized,
            )
        }
    }

    override fun queryConnectionsOverview(): ConnectionOverviewSnapshot {
        val rawJson = Bridge.requireReady().nativeQueryConnectionsOverview()
        return ClashJson.decodeFromString(ConnectionOverviewSnapshot.serializer(), rawJson)
    }

    override fun queryRules(): List<RuntimeRule> {
        val payload = Bridge.requireReady().nativeQueryRules()
        return Json.decodeFromString(ListSerializer(RuntimeRule.serializer()), payload)
    }

    override fun setRuleDisabled(index: Int, disabled: Boolean): Boolean =
        Bridge.requireReady().nativeSetRuleDisabled(index, disabled)

    override fun closeConnection(id: String): Boolean = Bridge.requireReady().nativeCloseConnection(id)

    override fun closeAllConnections() {
        Bridge.requireReady().nativeCloseAllConnections()
    }

    override fun notifyDnsChanged(dns: List<String>) {
        Bridge.requireReady().nativeNotifyDnsChanged(dns.toSet().joinToString(separator = ","))
    }

    override fun notifyTimeZoneChanged(name: String, offset: Int) {
        Bridge.requireReady().nativeNotifyTimeZoneChanged(name, offset)
    }

    override fun startTun(
        fd: Int,
        stack: String,
        gateway: String,
        portal: String,
        dns: String,
        markSocket: (Int) -> Boolean,
        querySocketOwner:
            (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> String,
    ) {
        Bridge.requireReady().nativeStartTun(
            fd,
            stack,
            gateway,
            portal,
            dns,
            object : TunInterface {
                override fun markSocket(fd: Int) {
                    // The Boolean result cannot cross JNI (see TunInterface),
                    // but a failed protect() must not be silent: count it and
                    // log (throttled — this runs per core socket).
                    val isProtected = try {
                        markSocket(fd)
                    } catch (error: Exception) {
                        recordMarkSocketFailure(fd, error)
                        return
                    }
                    if (!isProtected) recordMarkSocketFailure(fd, null)
                }

                override fun querySocketOwner(
                    protocol: Int,
                    source: String,
                    target: String,
                ): String = try {
                    querySocketOwner(
                        protocol,
                        parseInetSocketAddress(source),
                        parseInetSocketAddress(target),
                    )
                } catch (error: Exception) {
                    // Never let an exception cross the JNI boundary; report
                    // "unknown owner" (uid -1) exactly like the native side.
                    val now = System.currentTimeMillis()
                    val last = lastQueryOwnerFailureLogAtMs.get()
                    if (now - last >= FAILURE_LOG_THROTTLE_MS &&
                        lastQueryOwnerFailureLogAtMs.compareAndSet(last, now)
                    ) {
                        Timber.w(error, "querySocketOwner failed for %s -> %s", source, target)
                    }
                    "-1\t"
                }
            },
        )
    }

    override fun stopTun() {
        Bridge.requireReady().nativeStopTun()
    }

    override fun startRootTun(config: TunConfig): String? =
        Bridge.requireReady().nativeStartRootTun(YamlCodec.encode(TunConfig.serializer(), config))

    override fun stopRootTun() {
        Bridge.requireReady().nativeStopRootTun()
    }

    override fun startHttp(listenAt: String): String? = Bridge.requireReady().nativeStartHttp(listenAt)

    override fun stopHttp() {
        Bridge.requireReady().nativeStopHttp()
    }

    override fun queryGroupNames(excludeNotSelectable: Boolean): List<String> {
        val names =
            Json.decodeFromString(
                JsonArray.serializer(),
                Bridge.requireReady().nativeQueryGroupNames(excludeNotSelectable),
            )

        return names.map {
            require(it.jsonPrimitive.isString)
            it.jsonPrimitive.content
        }
    }

    override fun inspectCompiledGroups(yamlText: String, profileDir: File, excludeNotSelectable: Boolean): List<ProxyGroup> {
        val groupsYaml = Bridge.requireReady().nativeInspectCompiledGroups(yamlText, profileDir.absolutePath, excludeNotSelectable)
        if (groupsYaml == null) {
            Timber.w("inspectCompiledGroups: native returned null, treating as no groups")
            return emptyList()
        }
        return runCatching { YamlCodec.decode(ListSerializer(ProxyGroup.serializer()), groupsYaml) }
            .getOrElse { error ->
                // Distinguish parse failure from a genuinely empty result in logs.
                Timber.w(error, "inspectCompiledGroups: failed to decode native groups, treating as no groups")
                emptyList()
            }
    }

    override fun inspectCompiledGroupNames(yamlText: String, excludeNotSelectable: Boolean): List<String> {
        val namesJson = Bridge.requireReady().nativeInspectCompiledGroupNames(yamlText, excludeNotSelectable)
        if (namesJson == null) {
            Timber.w("inspectCompiledGroupNames: native returned null, treating as no groups")
            return emptyList()
        }
        return runCatching {
            val array = Json.decodeFromString(JsonArray.serializer(), namesJson)
            array.map {
                require(it.jsonPrimitive.isString)
                it.jsonPrimitive.content
            }
        }.getOrElse { error ->
            Timber.w(error, "inspectCompiledGroupNames: failed to decode native names, treating as no groups")
            emptyList()
        }
    }

    override fun queryGroup(name: String, sort: ProxySort): ProxyGroup =
        Bridge.requireReady().nativeQueryGroup(name, sort.name)?.let {
            ClashJson.decodeFromString(ProxyGroup.serializer(), it)
        } ?: ProxyGroup(name = name, type = Proxy.Type.Unknown, proxies = emptyList(), now = "")

    override fun queryGroupsBatch(names: List<String>, sort: ProxySort): List<ProxyGroup> {
        if (names.isEmpty()) return emptyList()
        val namesJson = ClashJson.encodeToString(names)
        val response = Bridge.requireReady().nativeQueryGroupsBatch(namesJson, sort.name)
        if (response == null) {
            Timber.w("queryGroupsBatch: native returned null for %d groups, treating as empty", names.size)
            return emptyList()
        }
        return runCatching {
            ClashJson.decodeFromString(ListSerializer(ProxyGroup.serializer()), response)
        }.getOrElse { error ->
            Timber.w(error, "queryGroupsBatch: failed to decode native response for %d groups, treating as empty", names.size)
            emptyList()
        }
    }

    override fun healthCheck(name: String): CompletableDeferred<Unit> =
        withNativeTimeout(
            CompletableDeferred<Unit>().apply { Bridge.requireReady().nativeHealthCheck(this, name) },
            HEALTH_CHECK_TIMEOUT_MS,
            "healthCheck($name)",
        )

    override fun healthCheckProxy(proxyName: String): CompletableDeferred<String> =
        withNativeTimeout(
            CompletableDeferred<String>().apply { Bridge.requireReady().nativeHealthCheckProxy(this, proxyName) },
            HEALTH_CHECK_TIMEOUT_MS,
            "healthCheckProxy($proxyName)",
        )

    override fun healthCheckAll() {
        Bridge.requireReady().nativeHealthCheckAll()
    }

    override fun patchSelector(selector: String, name: String): Boolean =
        Bridge.requireReady().nativePatchSelector(selector, name)

    override fun patchForceSelector(selector: String, name: String): Boolean =
        Bridge.requireReady().nativeForcePatchSelector(selector, name)

    override fun patchTunnelMode(mode: TunnelState.Mode): Boolean =
        run {
            val rawMode = when (mode) {
                TunnelState.Mode.Direct -> "direct"
                TunnelState.Mode.Global -> "global"
                TunnelState.Mode.Rule -> "rule"
                TunnelState.Mode.Script -> return false
            }
            Bridge.requireReady().nativePatchTunnelMode(rawMode)
        }

    override fun fetchAndValid(
        path: File,
        url: String,
        force: Boolean,
        reportStatus: (FetchStatus) -> Unit,
    ): CompletableDeferred<Unit> {
        val deferred = CompletableDeferred<Unit>()
        Bridge.requireReady().nativeFetchAndValid(
            object : FetchCallback {
                override fun report(statusJson: String) {
                    // Never throw across the JNI boundary on a bad payload or
                    // a misbehaving status observer.
                    try {
                        reportStatus(Json.decodeFromString(FetchStatus.serializer(), statusJson))
                    } catch (error: Exception) {
                        Timber.w(error, "fetchAndValid: dropping undecodable/unreportable status payload")
                    }
                }

                override fun complete(error: String?) {
                    val delivered = if (error != null) {
                        deferred.completeExceptionally(ClashException(error))
                    } else {
                        deferred.complete(Unit)
                    }
                    if (!delivered) {
                        Timber.w("fetchAndValid: native completed after timeout/cancellation, result discarded")
                    }
                }
            },
            path.absolutePath,
            url,
            force,
        )
        return withNativeTimeout(deferred, FETCH_TIMEOUT_MS, "fetchAndValid")
    }

    override fun queryProviders(): List<Provider> {
        val providers = Json.decodeFromString(JsonArray.serializer(), Bridge.requireReady().nativeQueryProviders())
        return List(providers.size) {
            Json.decodeFromJsonElement(Provider.serializer(), providers[it])
        }
    }

    override fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit> =
        withNativeTimeout(
            CompletableDeferred<Unit>().apply {
                Bridge.requireReady().nativeUpdateProvider(this, type.toString(), name)
            },
            UPDATE_PROVIDER_TIMEOUT_MS,
            "updateProvider($type/$name)",
        )

    override fun subscribeLogcat(): ReceiveChannel<LogMessage> {
        val channel = Channel<LogMessage>(LOGCAT_CHANNEL_CAPACITY)
        synchronized(logcatLock) {
            // Native keeps a single subscriber and replaces the previous one;
            // close the old channel so its consumer terminates instead of
            // hanging forever on a channel nobody feeds.
            logcatChannel?.close()
            logcatChannel = channel
        }
        Bridge.requireReady().nativeSubscribeLogcat(
            object : LogcatInterface {
                override fun received(jsonPayload: String) {
                    val message = try {
                        Json.decodeFromString(LogMessage.serializer(), jsonPayload)
                    } catch (error: Exception) {
                        // Bad payload must not throw back into the native thread.
                        Timber.w(error, "subscribeLogcat: dropping undecodable log payload")
                        return
                    }
                    if (channel.trySend(message).isFailure) {
                        // Consumer is not draining: drop, but count it so
                        // "logs are incomplete" is diagnosable.
                        val dropped = droppedLogMessages.incrementAndGet()
                        if (dropped == 1L || dropped % 100L == 0L) {
                            Timber.w("subscribeLogcat: channel full, dropped %d log messages so far", dropped)
                        }
                    }
                }
            },
        )
        return channel
    }

    override fun unsubscribeLogcat() {
        Bridge.requireReady().nativeUnsubscribeLogcat()
        synchronized(logcatLock) {
            // Close (not cancel) so buffered messages still drain and the
            // consumer's receive loop terminates normally.
            logcatChannel?.close()
            logcatChannel = null
        }
    }

    override fun setCustomUserAgent(userAgent: String) {
        Bridge.requireReady().nativeSetCustomUserAgent(userAgent)
    }

    override fun setAgeSecretKey(key: String) {
        Bridge.requireReady().nativeSetAgeSecretKey(key)
    }

    override fun genX25519KeyPair(): Pair<String, String>? {
        val json = Bridge.requireReady().nativeGenX25519KeyPair() ?: return null
        return runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(json)
                as kotlinx.serialization.json.JsonObject
            // jsonPrimitive.content unescapes JSON string escapes; stripping
            // quotes off toString() would leave \uXXXX / \\" sequences raw.
            val secretKey = obj["secretKey"]?.jsonPrimitive
                ?.takeIf { it.isString }?.content ?: return null
            val publicKey = obj["publicKey"]?.jsonPrimitive
                ?.takeIf { it.isString }?.content ?: return null
            secretKey to publicKey
        }.getOrElse { error ->
            Timber.w(error, "genX25519KeyPair: failed to decode native key pair")
            null
        }
    }

    override fun genHybridKeyPair(): AgeKeyPair? =
        Bridge.requireReady().nativeGenHybridKeyPair()?.let { Json.decodeFromString(AgeKeyPair.serializer(), it) }

    override fun genAgeKey(): AgeKeyPair? =
        Bridge.requireReady().nativeGenAgeKey()?.let { Json.decodeFromString(AgeKeyPair.serializer(), it) }

    override fun agePublicKey(secretKey: String): String? =
        Bridge.requireReady().nativeAgePublicKey(secretKey)

    override fun verifySecretKeys(secretKeys: List<String>): Boolean =
        Bridge.requireReady().nativeVerifySecretKeys(secretKeys.joinToString("\n"))

    override fun toPublicKeys(secretKeys: List<String>): List<String>? {
        val json = Bridge.requireReady().nativeToPublicKeys(secretKeys.joinToString("\n")) ?: return null
        return runCatching {
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(json)
        }.getOrElse { error ->
            Timber.w(error, "toPublicKeys: failed to decode native response")
            null
        }
    }

    override fun verifyPublicKeys(publicKeys: List<String>): Boolean =
        Bridge.requireReady().nativeVerifyPublicKeys(publicKeys.joinToString("\n"))

    fun convertMrsToText(filePath: String): String? =
        Bridge.requireReady().nativeConvertMrsToText(filePath)
}
