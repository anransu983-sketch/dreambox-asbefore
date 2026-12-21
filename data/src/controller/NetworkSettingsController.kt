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

import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.contract.Preference
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.data.store.NetworkSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

class NetworkSettingsController(
    private val store: NetworkSettingsStore,
    private val isRunning: () -> Boolean,
    private val commandExecutor: NetworkSettingsCommandExecutor,
) : NetworkSettingsControllerContract, java.io.Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // C-18: synchronized job swap + serialized, generation-checked restarts.
    private val jobLock = Any()
    private val restartMutex = Mutex()
    private var restartJob: Job? = null
    private var generation = 0L
    override fun close() { scope.cancel() }

    override fun setRunMode(mode: RunMode) {
        store.runMode.set(mode)
    }

    override fun <T> setAndRestartIfNeeded(preference: Preference<T>, value: T) {
        if (preference.value == value) return
        preference.set(value)
        scheduleRestart()
    }

    override suspend fun startService(mode: RunMode): Result<Unit> = runCatching {
        commandExecutor.startService(mode).getOrThrow()
    }

    override fun requestRestartIfRunning() {
        scheduleRestart()
    }

    private fun scheduleRestart() {
        synchronized(jobLock) {
            val myGeneration = ++generation
            restartJob?.cancel()
            restartJob = scope.launch {
                delay(RESTART_DEBOUNCE_DELAY_MS)
                if (!isRunning()) return@launch
                restartMutex.withLock {
                    if (synchronized(jobLock) { generation } != myGeneration) return@withLock
                    try {
                        commandExecutor.restartConfiguredService()
                            .onFailure { error ->
                                Timber.e(error, "NetworkSettingsController: restart failed; settings saved but not applied")
                            }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Timber.e(error, "NetworkSettingsController: restart failed; settings saved but not applied")
                    }
                }
            }
        }
    }

    companion object {
        private const val RESTART_DEBOUNCE_DELAY_MS = 300L
    }
}

class NetworkSettingsCommandExecutor(private val store: NetworkSettingsStore, private val restartProxy: suspend (RunMode) -> Unit, private val beforeRestart: suspend (RunMode) -> Unit = {}) {
    suspend fun startService(mode: RunMode): Result<Unit> = runCatching { store.runMode.set(mode); beforeRestart(mode); withContext(Dispatchers.IO) { restartProxy(mode) } }
    suspend fun restartConfiguredService(): Result<Unit> { val targetMode = store.runMode.value; return startService(targetMode) }
}
