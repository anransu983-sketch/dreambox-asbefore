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

package com.suanran.dreambox.runtime.api.root

import android.content.Context
import android.content.Intent
import android.os.IInterface
import android.util.Log
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object RootTunJson {
    val Default = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}

/** Reified shorthand for [RootTunJson] marshalling — reuses the shared `Default` config. */
inline fun <reified T> rootTunEncode(value: T): String = RootTunJson.Default.encodeToString(value)

inline fun <reified T> rootTunDecode(json: String): T = RootTunJson.Default.decodeFromString(json)

@Serializable data class RootTunStartRequest(val source: String = "", val mode: RunMode = RunMode.Tun)

@Serializable data class RootTunOperationResult(val success: Boolean, val error: String? = null)

@Serializable
data class RootTunStatus(
    val state: RuntimePhase = RuntimePhase.Idle,
    /**
     * Derived from [state] (`state.isActiveOrStopping`; note this is wider
     * than [com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot.running],
     * which is Running-only). Kept as a constructor property for
     * serialization/`copy(running = …)` compatibility, so a bare
     * `copy(state = …)` can desync it — publishers go through [normalized]
     * (RootTunStatusFlow and the root-side store already do).
     */
    val running: Boolean = state.isActiveOrStopping,
    val lastError: String? = null,
    val profileUuid: String? = null,
    val profileName: String? = null,
    val runtimeReady: Boolean = false,
    val controllerReady: Boolean = false,
    val startedAt: Long? = null,
    val staticPlanFingerprint: String? = null,
    val transportFingerprint: String? = null,
    val overrideFingerprint: String? = null,
    val profileFingerprint: String? = null,
    /** Monotonic stamp assigned by the root-side publisher; 0 marks locally built statuses. */
    val seq: Long = 0L,
) {
    /** A root session counts as live while its phase is active/stopping or the runtime is ready. */
    val isSessionActive: Boolean
        get() = state.isActiveOrStopping || runtimeReady

    /** B-53: re-derive [running] from [state]; identity if already in sync. */
    fun normalized(): RootTunStatus =
        if (running == state.isActiveOrStopping) this
        else copy(running = state.isActiveOrStopping)
}

@Serializable
data class RootTunRuntimeSnapshot(
    val status: RootTunStatus = RootTunStatus(),
    val profileUuid: String? = null,
    val profileName: String? = null,
    val proxyGroups: List<ProxyGroup> = emptyList(),
    val providers: List<Provider> = emptyList(),
    val trafficNow: Long = 0L,
    val trafficTotal: Long = 0L,
    val transportFingerprint: String = "",
    val overrideFingerprint: String = "",
    val profileFingerprint: String = "",
)

data class RootAccessStatus(
    val rootAccessGranted: Boolean,
    val blockedMessage: String = "Root access is required to start the TUN.",
) {
    val canStartRootTun: Boolean
        get() = rootAccessGranted

    fun rootTunBlockedMessage(): String = blockedMessage
}

interface RootAccessSupportContract {
    fun evaluate(context: Context): RootAccessStatus
    suspend fun evaluateAsync(context: Context): RootAccessStatus
    suspend fun requireRootTunAccess(context: Context): RootAccessStatus
}

interface RootTunRuntimeRecoveryContract {
    fun isBinderAlive(service: IInterface?): Boolean
    fun isBinderConnectionFailure(error: Throwable): Boolean
    fun binderFailureReason(error: Throwable): String
    fun handleBinderGone(context: Context, reason: String?)
}

interface RootTunForegroundServiceContract {
    fun start(context: Context)
    fun stop(context: Context)
}

@Serializable
data class RootTunLogChunk(val nextSeq: Long = 0L, val items: List<String> = emptyList())

interface RootTunStateStoreContract {
    fun snapshot(): RootTunStatus
    fun isRunning(): Boolean
    fun updateStatus(status: RootTunStatus)
    fun markIdle(error: String? = null)
    fun clear()
}

interface RootTunStateStoreFactoryContract {
    fun create(context: Context): RootTunStateStoreContract
}

interface RootPackageQueryContract {
    fun hasRootAccess(): Boolean
    fun queryInstalledPackageNames(): Set<String>?
}

// ── RootTunBindingContract ──────────────────────────────────────────────

/**
 * Contract for managing the libsu RootTun IPC binding lifecycle.
 * Implementations live in runtime:service; consumed by RootTunController in runtime:client.
 */
interface RootTunBindingContract {
    suspend fun <T> remoteCall(
        context: Context,
        onBinderFailure: (() -> T)? = null,
        block: (Any) -> T,
    ): T

    /**
     * Query-if-running (D-20): like [remoteCall] but only against an
     * already-running root process. When none exists (or its binder is
     * dead), returns [fallback] instead of binding — binding launches the
     * root process, so a status/traffic poll after stop would resurrect it
     * as an idle orphan. Read-only queries must use this; start/stop/reload
     * keep [remoteCall]/[bind].
     */
    suspend fun <T> queryCall(
        context: Context,
        fallback: () -> T,
        block: (Any) -> T,
    ): T
    suspend fun bind(context: Context): Any
    fun cachedBinder(context: Context): Any?
    fun createIntent(context: Context): Intent
    suspend fun disconnect()
    fun afterBind(callback: ((Any) -> Unit)?)
    fun beforeUnbind(callback: ((Any) -> Unit)?)
}

// ── RootTunStatusFlow ───────────────────────────────────────────────────

/**
 * Process-global main-process view of the RootTun runtime status.
 *
 * After the root process became the single authoritative writer of the `root_tun_state` MMKV (via RootTunStatePublisher), the main process no longer writes that store.
 * Instead it keeps this in-process flow fed by:
 *  - a one-time read-only seed from the durable root-written store ([ensureSeeded]),
 *  - the push observer (`IRootTunStateObserver`) registered by RootTunController, and
 *  - its own optimistic/pull updates ([update]/[markIdle]).
 */
object RootTunStatusFlow {
    private const val TAG = "RootTunStatusFlow"
    private val _flow = MutableStateFlow(RootTunStatus())
    val flow: StateFlow<RootTunStatus> = _flow.asStateFlow()

    // B-51: every read-modify-write of the flow and its seq bookkeeping is
    // serialised under [lock]; previously the seq check and the assignment
    // were separate steps, so concurrent push/pull could apply out of order.
    private val lock = Any()
    private var seeded = false // guarded by lock
    private var hasUpdate = false // guarded by lock: any update() applied
    // Highest root seq accepted in the current epoch. Kept separately from
    // the flow value so a local markIdle (seq == 0) cannot reset the floor
    // and let a stale pull resurrect the stopped session.
    private var seqFloor = 0L // guarded by lock
    // Newest session start seen; distinguishes a root-process restart whose
    // seq restarted from a merely stale pull with a smaller seq.
    private var maxStartedAt = 0L // guarded by lock

    fun ensureSeeded(context: Context) {
        synchronized(lock) {
            if (seeded) return
            val factory = RuntimeServiceContractRegistry.rootTunStateStoreFactory
            if (factory == null) {
                // B-51: contracts not registered yet — do not latch `seeded`,
                // a later call must still be able to seed.
                return
            }
            val seed = runCatching {
                factory.create(context.appContextOrSelf).snapshot()
            }.onFailure { error ->
                Log.w(TAG, "Failed to seed root status from store", error)
            }.getOrNull() ?: return
            seeded = true
            if (hasUpdate) {
                // B-51: a push/local update already landed; the durable seed
                // is by construction no fresher and must not overwrite it.
                // Still adopt its seq/startedAt as bookkeeping floors so a
                // stale pull cannot resurrect a session a local markIdle
                // already closed before seeding happened.
                seqFloor = maxOf(seqFloor, seed.seq)
                maxStartedAt = maxOf(maxStartedAt, seed.startedAt ?: 0L)
                return
            }
            val normalized = seed.normalized()
            _flow.value = normalized
            seqFloor = maxOf(seqFloor, normalized.seq)
            maxStartedAt = maxOf(maxStartedAt, normalized.startedAt ?: 0L)
        }
    }

    fun current(context: Context): RootTunStatus {
        ensureSeeded(context)
        return _flow.value
    }

    fun update(status: RootTunStatus) {
        synchronized(lock) {
            val current = _flow.value
            val normalized = status.normalized()
            when {
                normalized.seq == 0L -> {
                    // Locally built status (optimistic update / markIdle).
                    // Preserve the seq floor in the published value so older
                    // root-stamped pulls stay rejected after a local stop.
                    _flow.value = normalized.copy(seq = seqFloor)
                    hasUpdate = true
                    maxStartedAt = maxOf(maxStartedAt, normalized.startedAt ?: 0L)
                }
                normalized.seq >= seqFloor -> {
                    _flow.value = normalized
                    seqFloor = normalized.seq
                    hasUpdate = true
                    maxStartedAt = maxOf(maxStartedAt, normalized.startedAt ?: 0L)
                }
                isNewEpoch(normalized) -> {
                    // Root process restarted and its seq restarted below our
                    // floor (the publisher normally seeds seq from the
                    // persisted store, so this is the store-cleared path).
                    // A strictly newer session start proves this is a new
                    // epoch rather than a stale pull: accept and re-floor.
                    Log.i(
                        TAG,
                        "Accepting root status seq rollback ${normalized.seq} < $seqFloor " +
                            "as new epoch (startedAt=${normalized.startedAt})",
                    )
                    _flow.value = normalized
                    seqFloor = normalized.seq
                    hasUpdate = true
                    maxStartedAt = normalized.startedAt ?: maxStartedAt
                }
                else -> {
                    // Stale pull/push from before the last accepted status.
                    Log.d(
                        TAG,
                        "Ignoring stale root status seq=${normalized.seq} " +
                            "state=${normalized.state} (floor=$seqFloor, current=${current.state})",
                    )
                }
            }
        }
    }

    /**
     * A seq rollback is a new root epoch only if it belongs to a session
     * that started after every session seen so far. Without an epoch id in
     * the protocol this is the strongest available signal; a rollback with
     * no/older startedAt is treated as stale and logged in [update].
     */
    private fun isNewEpoch(status: RootTunStatus): Boolean {
        val startedAt = status.startedAt ?: return false
        return status.state.isActiveOrStopping && startedAt > maxStartedAt
    }

    fun markIdle(error: String? = null) =
        update(
            RootTunStatus(
                state = RuntimePhase.Idle,
                lastError = error,
                runtimeReady = false,
                controllerReady = true,
            )
        )
}
