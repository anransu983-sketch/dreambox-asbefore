package com.suanran.dreambox.runtime.client.internal

import android.content.Context
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.api.root.RootAccessStatus
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.client.RuntimeContractResolver
import com.suanran.dreambox.runtime.client.root.RootTunController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

class RootTunManager(private val context: Context) {
    private companion object {
        // B-41: a slow root cold start can take well over the old ~8s budget
        // (10x300ms + 5x1000ms); allow roughly 23s of polling before giving
        // up, and even then do not markIdle while the session still looks
        // active (see scheduleRootTunBootstrap).
        const val ROOT_TUN_BOOTSTRAP_ATTEMPTS = 30
        const val ROOT_TUN_BOOTSTRAP_FAST_DELAY_MS = 300L
        const val ROOT_TUN_BOOTSTRAP_SLOW_DELAY_MS = 1000L
        const val ROOT_TUN_BOOTSTRAP_FAST_PHASE = 10
    }
    private val appContext: Context = context.appContextOrSelf
    // B-33/B-41: do not lazy-cache the store; if contracts were unregistered
    // on first access the NoOp store would be poisoned for this manager's
    // lifetime. The factory create is a cheap wrapper construction.
    private val rootTunStateStore
        get() = RuntimeContractResolver.rootTunStateStore(appContext)
    private val rootTunBootstrapLock = Any()
    private var rootTunBootstrapJob: Job? = null
    private val _rootTunStatus = MutableStateFlow(RootTunStatus())
    val rootTunStatus: StateFlow<RootTunStatus> = _rootTunStatus.asStateFlow()
    fun applyRootTunStatus(status: RootTunStatus) {
        _rootTunStatus.value = status
    }
    fun isRootSessionActive(): Boolean {
        val status = _rootTunStatus.value
        return status.state.isActive || status.runtimeReady
    }
    suspend fun evaluateRootAccess(): RootAccessStatus {
        return RuntimeContractResolver.rootAccessSupport.evaluateAsync(appContext)
    }
    fun hasRootPackageAccess(): Boolean {
        return RuntimeContractResolver.rootPackageQuery.hasRootAccess()
    }
    fun queryInstalledRootPackageNames(): Set<String>? {
        return RuntimeContractResolver.rootPackageQuery.queryInstalledPackageNames()
    }
    fun resolveObservedRootTunStatus(): RootTunStatus {
        return rootTunStateStore.snapshot()
    }
    suspend fun queryLiveRootTunStatus(): RootTunStatus {
        val shouldProbeRuntime = shouldBootstrapRootTunRuntime() || _rootTunStatus.value.state.isActive
        if (!shouldProbeRuntime) {
            return RootTunStatus()
        }
        return runCatching { RootTunController.queryStatus(appContext) }
            .onSuccess { status -> rootTunStateStore.updateStatus(status) }
            .getOrElse { error ->
                // B-41: do not swallow cancellation.
                if (error is CancellationException) throw error
                Timber.d(error, "RootTun live status unavailable during runtime reconcile")
                rootTunStateStore.snapshot()
            }
    }
    fun shouldBootstrapRootTunRuntime(
        status: RootTunStatus = rootTunStateStore.snapshot()
    ): Boolean {
        return shouldAttachRootTunForegroundService(status)
    }
    fun shouldAttachRootTunForegroundService(status: RootTunStatus): Boolean {
        return status.state.isActive || status.runtimeReady
    }
    suspend fun currentRootTunStatus(): RootTunStatus {
        return runCatching { RootTunController.queryStatus(appContext) }
            .getOrElse { error ->
                if (error is CancellationException) throw error
                rootTunStateStore.snapshot()
            }
    }
    fun ensureRootTunServiceAttached(status: RootTunStatus = rootTunStateStore.snapshot()) {
        if (!shouldAttachRootTunForegroundService(status)) {
            return
        }
        runCatching { RuntimeContractResolver.rootTunForegroundService.start(appContext) }
            .onFailure { error -> Timber.d(error, "Attach RootTun foreground service skipped") }
    }
    fun scheduleRootTunBootstrap(
        scope: CoroutineScope,
        snapshotProvider: () -> RuntimeSnapshot,
        onStatusResolved: (RootTunStatus, RuntimeSnapshot) -> Unit,
        onStartTrafficPolling: () -> Unit,
        onRefreshAll: suspend () -> Unit,
    ) {
        // B-41: register the job before launching it. The old code launched
        // first and registered inside a mutex, so stopRootTunBootstrap()
        // could run before registration, cancel nothing, and the queued
        // bootstrap would resurrect a stopped session. A LAZY job is
        // registered under the lock first; cancelling it before start()
        // prevents execution entirely.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                repeat(ROOT_TUN_BOOTSTRAP_ATTEMPTS) { attempt ->
                    val persistedStatus = rootTunStateStore.snapshot()
                    if (!shouldAttachRootTunForegroundService(persistedStatus)) {
                        return@launch
                    }
                    val status = try {
                        ensureRootTunServiceAttached(persistedStatus)
                        RootTunController.queryStatus(appContext)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Timber.d(error, "RootTun bootstrap status query failed (attempt=%d)", attempt)
                        null
                    }
                    if (status != null) {
                        rootTunStateStore.updateStatus(status)
                        applyRootTunStatus(status)
                        onStatusResolved(status, snapshotProvider())
                        if (status.state == RuntimePhase.Running) {
                            onStartTrafficPolling()
                            onRefreshAll()
                            return@launch
                        }
                    }
                    if (attempt < ROOT_TUN_BOOTSTRAP_ATTEMPTS - 1) {
                        val delayMs = if (attempt < ROOT_TUN_BOOTSTRAP_FAST_PHASE) {
                            ROOT_TUN_BOOTSTRAP_FAST_DELAY_MS
                        } else {
                            ROOT_TUN_BOOTSTRAP_SLOW_DELAY_MS
                        }
                        delay(delayMs)
                    }
                }
                // B-41: attempts exhausted. A slow start is not a dead
                // session: if the persisted/live status still looks active
                // (e.g. Starting), do not markIdle or publish an empty
                // status; leave the state for reconcile/next bootstrap to
                // resolve against the live root process.
                val finalStatus = try {
                    RootTunController.queryStatus(appContext)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Timber.d(error, "RootTun bootstrap final status query failed")
                    rootTunStateStore.snapshot()
                }
                if (shouldAttachRootTunForegroundService(finalStatus)) {
                    Timber.w(
                        "RootTun bootstrap timed out after %d attempts but session still active (state=%s); not marking idle",
                        ROOT_TUN_BOOTSTRAP_ATTEMPTS,
                        finalStatus.state,
                    )
                    rootTunStateStore.updateStatus(finalStatus)
                    applyRootTunStatus(finalStatus)
                    onStatusResolved(finalStatus, snapshotProvider())
                } else {
                    Timber.w("RootTun bootstrap failed after %d attempts", ROOT_TUN_BOOTSTRAP_ATTEMPTS)
                    rootTunStateStore.markIdle(error = "RootTun bootstrap timed out after ${ROOT_TUN_BOOTSTRAP_ATTEMPTS} attempts")
                    applyRootTunStatus(RootTunStatus())
                    onStatusResolved(RootTunStatus(), snapshotProvider())
                }
            } finally {
                val self = currentCoroutineContext()[Job]
                synchronized(rootTunBootstrapLock) {
                    if (rootTunBootstrapJob === self) {
                        rootTunBootstrapJob = null
                    }
                }
            }
        }
        val shouldStart = synchronized(rootTunBootstrapLock) {
            if (rootTunBootstrapJob?.isActive == true) {
                false
            } else {
                rootTunBootstrapJob = job
                true
            }
        }
        if (shouldStart) {
            job.start()
        } else {
            job.cancel()
        }
    }
    fun stopRootTunBootstrap() {
        val job = synchronized(rootTunBootstrapLock) {
            val current = rootTunBootstrapJob
            rootTunBootstrapJob = null
            current
        }
        job?.cancel()
    }
    suspend fun reconcileRootTunRuntimeState(
        snapshotProvider: () -> RuntimeSnapshot,
        onStartTrafficPolling: () -> Unit,
        onRefreshAll: suspend () -> Unit,
    ) {
        runCatching {
                val persistedStatus = rootTunStateStore.snapshot()
                if (!shouldAttachRootTunForegroundService(persistedStatus)) {
                    return@runCatching
                }
                ensureRootTunServiceAttached(persistedStatus)
                val status = RootTunController.queryStatus(appContext)
                rootTunStateStore.updateStatus(status)
                applyRootTunStatus(status)
                val snapshot = snapshotProvider()
                if (status.state == RuntimePhase.Running) {
                    onStartTrafficPolling()
                    onRefreshAll()
                }
            }
            .onFailure { error ->
                // B-41: do not swallow cancellation.
                if (error is CancellationException) throw error
                Timber.d(error, "RootTun bootstrap reconcile skipped")
            }
    }
    fun clearLegacyRuntimeCaches() {
        val rootStatus = rootTunStateStore.snapshot()
        if (!rootStatus.state.isActive && !rootStatus.runtimeReady) {
            runCatching { rootTunStateStore.clear() }
        }
        applyRootTunStatus(RootTunStatus())
    }
    fun markIdle(reason: String?) {
        val status = rootTunStateStore.snapshot()
        if (status.state.isActive) {
            rootTunStateStore.markIdle(reason ?: status.lastError)
        }
        applyRootTunStatus(rootTunStateStore.snapshot())
    }
}
