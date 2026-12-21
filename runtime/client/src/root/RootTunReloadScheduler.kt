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

package com.suanran.dreambox.runtime.client.root

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.root.RootTunOperationResult
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

private const val RELOAD_DEBOUNCE_MS = 100L
private const val MAX_RERUN_COUNT = 2  // Prevent infinite reload loops

object RootTunReloadScheduler {
    enum class Reason {
        PROFILE_CHANGED,
        PROFILE_OVERRIDE_CHANGED,
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var debounceJob: Job? = null
    private var reloadJob: Job? = null
    private val pendingReasons = linkedSetOf<Reason>()
    private var dirtyWhileRunning = false
    private var rerunCount = 0  // Track consecutive reruns

    fun schedule(context: Context, reason: Reason) {
        val appContext = context.appContextOrSelf
        synchronized(lock) {
            pendingReasons += reason
            if (reloadJob?.isActive == true) {
                dirtyWhileRunning = true
                return
            }
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(RELOAD_DEBOUNCE_MS)
                runReload(appContext)
            }
        }
    }

    private fun runReload(context: Context) {
        // Read the runtime state before taking the lock (ensureSeeded may touch
        // storage); the decision and the job registration below are atomic
        // under the lock so two debounce jobs cannot both launch a reload.
        val state = RootTunStatusFlow.current(context)
        val runtimeActive = state.state.isActiveOrStopping || state.runtimeReady
        synchronized(lock) {
            if (reloadJob?.isActive == true) {
                // B-37: keep the reasons; the running job's finally reruns.
                dirtyWhileRunning = true
                return
            }
            if (pendingReasons.isEmpty()) {
                return
            }
            if (!runtimeActive) {
                // B-37: do not drop the reasons just because the runtime is
                // not up yet; keep them pending so the next schedule (e.g.
                // after start) still reloads with the latest configuration.
                Timber.i(
                    "RootTun reload deferred: runtime not active, keeping reasons=%s",
                    pendingReasons.joinToString(","),
                )
                return
            }
            val reasons = pendingReasons.toSet()
            pendingReasons.clear()
            dirtyWhileRunning = false
            // B-35/B-37: register the job inside the same critical section as
            // the active-check. The rerun is launched from the job's finally
            // after reloadJob is cleared, never from inside the job itself
            // (where reloadJob?.isActive was trivially true and the rerun
            // silently never executed).
            reloadJob = scope.launch {
                try {
                    val result = syncAndReload(context, reasons)
                    if (!result.success) {
                        notifyFailure(context, result.error ?: "root runtime reload failed")
                    }
                } finally {
                    val self = currentCoroutineContext()[Job]
                    val shouldRunAgain =
                        synchronized(lock) {
                            if (reloadJob === self) {
                                reloadJob = null
                            }
                            val hasPending = dirtyWhileRunning || pendingReasons.isNotEmpty()
                            dirtyWhileRunning = false
                            when {
                                !hasPending -> {
                                    rerunCount = 0
                                    false
                                }
                                rerunCount < MAX_RERUN_COUNT -> {
                                    rerunCount++
                                    true
                                }
                                else -> {
                                    // Cap consecutive reruns to avoid a reload
                                    // loop, but keep pendingReasons: the next
                                    // schedule() will pick them up.
                                    Timber.w(
                                        "RootTun reload rerun cap reached; keeping reasons=%s for next schedule",
                                        pendingReasons.joinToString(","),
                                    )
                                    rerunCount = 0
                                    false
                                }
                            }
                        }
                    // B-39: a cancelled reload must not schedule a rerun.
                    if (shouldRunAgain && currentCoroutineContext().isActive) {
                        scope.launch {
                            delay(RELOAD_DEBOUNCE_MS)
                            runReload(context)
                        }
                    }
                }
            }
        }
    }

    private suspend fun syncAndReload(
        context: Context,
        reasons: Set<Reason>,
    ): RootTunOperationResult {
        Timber.i("RootTun reload: reasons=%s", reasons.joinToString(","))
        return retryReload(context)
    }

    private suspend fun retryReload(
        context: Context
    ): RootTunOperationResult {
        val delays = longArrayOf(0L, 250L, 500L, 1000L)
        var lastResult =
            RootTunOperationResult(success = false, error = "root runtime reload not attempted")
        for (index in delays.indices) {
            if (delays[index] > 0L) {
                delay(delays[index])
            }
            // B-39: RootTunController.reload rethrows CancellationException, so
            // a cancelled reload aborts the retry loop here instead of being
            // converted into a failure result and retried up to 4 times.
            lastResult = RootTunController.reload(context)
            if (lastResult.success) {
                return lastResult
            }
            Timber.w("RootTun reload failed attempt=${index + 1}: ${lastResult.error}")
        }
        return lastResult
    }

    private suspend fun notifyFailure(context: Context, error: String) {
        // B-36: a failed reload usually means the old configuration keeps
        // running; broadcasting actionRootRuntimeFailed would make the UI
        // treat a live session as crashed. Only broadcast when a live check
        // shows the root runtime is actually gone. This pairs with the
        // ProxyFacade side, which also live-checks before marking idle.
        val liveStatus = try {
            RootTunController.queryStatus(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (queryError: Throwable) {
            Timber.w(queryError, "RootTun reload failed and live status check failed: %s", error)
            RootTunStatusFlow.current(context)
        }
        if (liveStatus.state.isActiveOrStopping || liveStatus.runtimeReady) {
            Timber.w(
                "RootTun reload failed but root runtime still active (state=%s); " +
                    "keeping current session, not broadcasting runtime failure: %s",
                liveStatus.state,
                error,
            )
            return
        }
        Timber.e("RootTun reload failed and root runtime is not active: %s", error)
        runCatching {
            context.sendBroadcast(
                Intent(Intents.actionRootRuntimeFailed(context.packageName))
                    .setPackage(context.packageName)
                    .putExtra("error", error)
            )
        }
    }
}
