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

package com.suanran.dreambox.data.controller

import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.PollingTimers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Shared debounce engine for the settings controllers that restart the proxy after a change:
 * every [schedule] cancels the pending run, waits out the debounce tick, and only invokes the
 * action while the proxy is still running.
 */
class DebouncedProxyRestarter(
    private val timerName: String,
    private val debounceMillis: Long,
    private val isRunning: () -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    // C-18: job swap is synchronized, executions are serialized, and a generation counter
    // drops runs superseded while an earlier (non-cancellable) restart was still executing.
    private val jobLock = Any()
    private val executionMutex = Mutex()
    private var job: Job? = null
    private var generation = 0L

    fun schedule(action: suspend () -> Unit) {
        synchronized(jobLock) {
            val myGeneration = ++generation
            job?.cancel()
            job = scope.launch {
                PollingTimers.awaitTick(
                    PollingTimerSpecs.dynamic(
                        name = timerName,
                        intervalMillis = debounceMillis,
                        initialDelayMillis = debounceMillis,
                    )
                )
                if (!isRunning()) return@launch
                executionMutex.withLock {
                    if (synchronized(jobLock) { generation } != myGeneration) return@withLock
                    try {
                        action()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Timber.e(error, "DebouncedProxyRestarter(%s): restart failed", timerName)
                    }
                }
            }
        }
    }
}
