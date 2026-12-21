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

package com.suanran.dreambox.runtime.client.proxy

import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.core.model.PausedLocalRuntime
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.PollingTimers
import com.suanran.dreambox.core.util.enumByNameOrNull
import com.suanran.dreambox.core.util.throttleByScene
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/** 外部控制器模式的探测/挂载/回退机制。所需的首选项存储在仓库中；此对象负责实时接管，这样[ProxyFacade]就不会发展出第二个生命周期。 */
internal class RemoteSwitch(
    private val scope: CoroutineScope,
    private val store: RemoteControllerStoreReader,
    private val screenOn: StateFlow<Boolean>,
    private val operationMutex: Mutex,
    private val snapshot: () -> RuntimeSnapshot,
    private val publishRemoteRunning: () -> Unit,
    private val reconcile: suspend () -> Unit,
    private val startLocal: suspend (RuntimeOwner, RunMode) -> Unit,
    private val startTrafficPolling: () -> Unit,
    private val stopTrafficPolling: () -> Unit,
    private val connectBackend: suspend () -> Unit,
    private val onAfterRunning: suspend () -> Unit,
    private val detectActiveOwner: () -> RuntimeOwner,
    private val localModeForOwner: (RuntimeOwner) -> RunMode?,
    private val configuredMode: () -> RunMode,
    private val stopOwner: suspend (RuntimeOwner) -> Unit,
    private val reconcilePersistedRuntimeState: () -> Unit,
) {
    private companion object {
        const val PROBE_FAILURE_THRESHOLD = 3
        // B-46: 自动回退后冷却期内不立即重新 attach，避免本地刚恢复又被暂停的抖动。
        const val REATTACH_COOLDOWN_MS = 30_000L
        const val PROBE_BACKGROUND_INTERVAL_MS = 30_000L
        const val PROBE_SCREEN_OFF_INTERVAL_MS = 60_000L
    }
    private val mutex = Mutex()
    @Volatile private var probeJob: Job? = null
    // B-46: apply 代次——快速开关时排队的陈旧 apply 在持锁后按代次丢弃。
    private val applyGeneration = AtomicLong(0L)
    @Volatile private var detachCooldownUntilMs = 0L
    @Volatile private var closed = false
    private var consecutiveFailures = 0

    fun apply() {
        val generation = applyGeneration.incrementAndGet()
        scope.launch {
            mutex.withLock {
                if (!closed && generation == applyGeneration.get()) {
                    applyLocked(generation)
                }
            }
        }
    }

    /** B-20: Facade shutdown 时停探测并使排队 apply 失效。 */
    fun shutdown() {
        closed = true
        applyGeneration.incrementAndGet()
        stopWatch()
    }

    private fun isCurrent(generation: Long): Boolean =
        !closed && generation == applyGeneration.get()

    private fun inReattachCooldown(): Boolean =
        System.currentTimeMillis() < detachCooldownUntilMs

    private suspend fun applyLocked(generation: Long) {
        if (!store.isWanted()) {
            consecutiveFailures = 0
            detachCooldownUntilMs = 0L
            detachIfHolding()
            stopWatch()
            return
        }
        startWatch()
        if (reachable()) {
            // B-46: 探测期间已被更新的 apply/detach 取代则不 attach。
            if (!isCurrent(generation) || !store.isWanted()) return
            if (inReattachCooldown()) return
            consecutiveFailures = 0
            attach(generation)
            return
        }
        if (!isCurrent(generation)) return
        handleProbeMiss()
    }

    /** 单次探测失败不得重启本地运行时：仅当确有挂载时计数，连续失败达阈值才回退。 */
    private suspend fun handleProbeMiss() {
        val holding = store.controllerAttached.value || snapshot().owner == RuntimeOwner.RemoteController
        if (!holding) return
        consecutiveFailures += 1
        if (consecutiveFailures < PROBE_FAILURE_THRESHOLD) return
        consecutiveFailures = 0
        detach()
    }

    private suspend fun watchdogTick(generation: Long) {
        if (!isCurrent(generation)) return
        if (!store.isWanted()) {
            consecutiveFailures = 0
            detachIfHolding()
            return
        }
        if (reachable()) {
            if (!isCurrent(generation) || !store.isWanted()) return
            if (inReattachCooldown()) return
            consecutiveFailures = 0
            attach(generation)
            return
        }
        if (!isCurrent(generation)) return
        handleProbeMiss()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startWatch() {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            PollingTimers.ticks(PollingTimerSpecs.RemoteControllerProbe).throttleByScene(
                screenOn = screenOn,
                appForeground = AppForegroundState.foreground,
                backgroundIntervalMs = PROBE_BACKGROUND_INTERVAL_MS,
                screenOffIntervalMs = PROBE_SCREEN_OFF_INTERVAL_MS,
            ).collect {
                // tick 时读最新代次，避免每次 apply 重置探测 job 导致 watchdog 饿死。
                mutex.withLock { watchdogTick(applyGeneration.get()) }
            }
        }
    }

    private fun stopWatch() {
        probeJob?.cancel()
        probeJob = null
    }

    private suspend fun reachable(): Boolean = runCatching { ServiceClient.probe() }.onFailure { error ->
        if (error is CancellationException) throw error
        Timber.d(error, "Remote controller probe skipped")
    }.getOrDefault(false)
    private fun isWatchingRemote(): Boolean {
        val current = snapshot()
        return current.owner == RuntimeOwner.RemoteController &&
            current.phase == RuntimePhase.Running
    }
    private suspend fun attach(generation: Long) {
        var attachedNow = false
        operationMutex.withLock {
            // B-46: 持锁后复核代次与开关状态，detach 后陈旧 apply 不复活。
            if (!isCurrent(generation) || !store.isWanted()) {
                return@withLock
            }
            if (isWatchingRemote()) {
                store.controllerAttached.set(true)
                attachedNow = true
                return@withLock
            }
            // B-45: 先暂停本地，成功后才置 attached 并发布 remote Running；
            // 暂停失败不发布、不置 attached，避免本地与远程双跑而 UI 显示 remote。
            if (!pauseLocalIfRunning()) {
                store.controllerAttached.set(false)
                Timber.w("Remote attach aborted: failed to pause local runtime")
                return@withLock
            }
            store.controllerAttached.set(true)
            publishRemoteRunning()
            attachedNow = true
        }
        if (!attachedNow) return
        runCatching { connectBackend() }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.d(error, "Remote controller backend connect skipped")
        }
        if (!isCurrent(generation) || !store.isWanted()) return
        startTrafficPolling()
        onAfterRunning()
    }

    private suspend fun detachIfHolding() {
        if (store.controllerAttached.value || snapshot().owner == RuntimeOwner.RemoteController) {
            detach()
        }
    }

    private suspend fun detach() {
        // B-46: 仍 wanted 时的自动回退进入冷却，reconcile 触发的排队 apply 不立即重新 attach；
        // 手动关闭（!isWanted）不冷却，用户再打开可立即挂载。
        if (store.isWanted()) {
            detachCooldownUntilMs = System.currentTimeMillis() + REATTACH_COOLDOWN_MS
        }
        store.controllerAttached.set(false)
        stopTrafficPolling()
        val paused = store.takePausedLocal()?.toTypedOrNull()
        if (snapshot().owner == RuntimeOwner.RemoteController) {
            reconcile()
        }
        if (paused == null) return
        Timber.i("Controller fallback: resuming local runtime owner=${paused.owner} mode=${paused.mode}")
        runCatching { startLocal(paused.owner, paused.mode) }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.w(error, "Failed to resume local runtime after controller fallback")
        }
    }

    /** B-45: 返回是否成功暂停（无本地运行时视为成功）；失败清掉 paused 记录，避免 detach 时误恢复仍在跑的本地。 */
    private suspend fun pauseLocalIfRunning(): Boolean {
        val owner = detectActiveOwner()
        if (owner != RuntimeOwner.LocalTun && owner != RuntimeOwner.RootTun) return true
        val mode = localModeForOwner(owner) ?: configuredMode()
        store.rememberPausedLocal(owner.name, mode.name)
        Timber.i("Controller switch: pausing local runtime owner=$owner mode=$mode")
        val stopped =
            runCatching {
                stopOwner(owner)
                true
            }.onFailure { error ->
                store.takePausedLocal()
                if (error is CancellationException) throw error
                Timber.w(error, "Failed to pause local runtime on controller switch")
            }.getOrDefault(false)
        if (!stopped) return false
        stopTrafficPolling()
        runCatching { reconcilePersistedRuntimeState() }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.d(error, "Reconcile persisted runtime state skipped")
        }
        return true
    }

    private data class TypedPausedLocal(val owner: RuntimeOwner, val mode: RunMode)
    private fun PausedLocalRuntime.toTypedOrNull(): TypedPausedLocal? {
        val owner = enumByNameOrNull<RuntimeOwner>(ownerName) ?: return null
        val mode = enumByNameOrNull<RunMode>(modeName) ?: return null
        return when (owner) {
            RuntimeOwner.LocalTun,
            RuntimeOwner.RootTun -> TypedPausedLocal(owner, mode)
            RuntimeOwner.RemoteController,
            RuntimeOwner.None -> null
        }
    }
}
