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

package com.suanran.dreambox.core.util.coroutine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Coordinates the one-shot process warmup.
 *
 * Semantics:
 * - [startWarmup] is idempotent while a warmup is running or has succeeded;
 *   after a failure/cancellation it may be called again to retry (a failed
 *   warmup does not poison the process forever).
 * - [awaitWarmup] called before [startWarmup] waits briefly for the warmup to
 *   be started instead of silently pretending it already finished; if it is
 *   never started it logs and returns `false`.
 * - A warmup failure (including its scope being cancelled) is logged and
 *   reported as `false` rather than rethrown into unrelated callers such as
 *   auto-start, which should proceed in a degraded state. Cancellation of the
 *   *calling* coroutine still propagates as [CancellationException].
 */
object StartupTaskCoordinator {
    /** How long [awaitWarmup] waits for [startWarmup] to be called at all. */
    private const val START_WAIT_TIMEOUT_MS = 15_000L

    private val lock = Any()
    private var warmup: Deferred<Unit>? = null
    private var startedSignal = CompletableDeferred<Unit>()

    @Suppress("TooGenericExceptionCaught")
    fun startWarmup(scope: CoroutineScope, block: suspend () -> Unit) {
        synchronized(lock) {
            val existing = warmup
            if (existing != null && (existing.isActive || (existing.isCompleted && existing.getCompletionExceptionOrNull() == null))) {
                return
            }
            // No warmup yet, or the previous one failed/was cancelled: (re)start.
            warmup = scope.async {
                try {
                    block()
                } catch (error: Throwable) { // fault barrier: log any warmup failure before rethrowing
                    if (error is CancellationException) throw error
                    Timber.e(error, "Runtime warmup failed")
                    throw error
                }
            }
            if (!startedSignal.isCompleted) startedSignal.complete(Unit)
        }
    }

    /**
     * Waits for warmup to finish.
     * @return true if warmup completed successfully; false if it failed, was
     *   cancelled, or was never started within [START_WAIT_TIMEOUT_MS].
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun awaitWarmup(): Boolean {
        val deferred = synchronized(lock) { warmup }
            ?: run {
                val signal = synchronized(lock) { startedSignal }
                val started = withTimeoutOrNull(START_WAIT_TIMEOUT_MS) { signal.await() }
                if (started == null) {
                    Timber.w("awaitWarmup: warmup was never started, proceeding without it")
                    return false
                }
                synchronized(lock) { warmup }
            }
            ?: return false
        return try {
            deferred.await()
            true
        } catch (error: CancellationException) {
            // Distinguish our own cancellation (propagate) from the warmup
            // scope being cancelled (degraded, but not this caller's fault).
            if (!currentCoroutineContext().isActive) throw error
            Timber.w(error, "awaitWarmup: warmup was cancelled, proceeding without it")
            clearIfCurrent(deferred)
            false
        } catch (error: Exception) {
            Timber.w(error, "awaitWarmup: warmup failed, proceeding without it")
            clearIfCurrent(deferred)
            false
        }
    }

    private fun clearIfCurrent(deferred: Deferred<Unit>) {
        synchronized(lock) {
            if (warmup === deferred) {
                warmup = null
                // A future startWarmup must re-signal awaiters that arrive
                // before the retry begins.
                startedSignal = CompletableDeferred()
            }
        }
    }
}
