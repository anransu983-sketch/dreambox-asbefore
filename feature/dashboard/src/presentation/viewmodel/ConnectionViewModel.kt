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

package com.suanran.dreambox.feature.dashboard.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.AppIdentityReader
import com.suanran.dreambox.core.contract.ConnectionRepository
import com.suanran.dreambox.core.model.AppIdentity
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.util.ConnectionHistoryManager
import com.suanran.dreambox.feature.dashboard.domain.ConnectionCardData
import com.suanran.dreambox.feature.dashboard.domain.ConnectionPollingUseCase
import com.suanran.dreambox.feature.dashboard.domain.ConnectionSortMode
import com.suanran.dreambox.presentation.viewmodel.BaseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import timber.log.Timber

// Re-export domain types for backward compatibility with Screen files
typealias ConnectionSort = ConnectionSortMode
typealias ConnectionCardItem = ConnectionCardData

enum class ConnectionTab {
    ACTIVE,
    CLOSED,
}

data class ConnectionState(
    val snapshot: ConnectionSnapshot? = null,
    val connectionSpeeds: Map<String, ConnectionSpeed> = emptyMap(),
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val searchQuery: String = "",
    val sortBy: ConnectionSortMode = ConnectionSortMode.Time,
    val selectedTab: ConnectionTab = ConnectionTab.ACTIVE,
    val error: String? = null,
) {
    val totalConnections: Int
        get() = snapshot?.connections?.size ?: 0
}

data class ConnectionSpeed(
    val uploadPerSecond: Long = 0L,
    val downloadPerSecond: Long = 0L,
)

class ConnectionViewModel(
    private val connectionRepository: ConnectionRepository,
    private val appIdentityResolver: AppIdentityReader,
    private val pollingUseCase: ConnectionPollingUseCase,
) : BaseViewModel<ConnectionState>(ConnectionState()) {

    private var pollingJob: Job? = null

    /**
     * nanoTime of the last successful poll, for per-second speed math
     * (HOME-14). 0 = no usable previous sample (start/resume), so the first
     * snapshot reports speed 0 instead of dividing by a stale interval.
     */
    @Volatile
    private var lastSuccessfulPollNanos: Long = 0L

    val state: StateFlow<ConnectionState> get() = uiState

    fun resolveIdentity(metadata: JsonObject): AppIdentity = appIdentityResolver.resolve(metadata)

    companion object {
        const val UNKNOWN_APP_NAME: String = AppIdentityReader.UNKNOWN_APP_NAME
    }

    val filteredConnections: StateFlow<List<ConnectionCardItem>> = state
        .map { currentState ->
            val connections = when (currentState.selectedTab) {
                ConnectionTab.ACTIVE -> currentState.snapshot?.connections ?: emptyList()
                ConnectionTab.CLOSED -> ConnectionHistoryManager.getClosedConnections()
            }
            pollingUseCase.buildFilteredConnections(
                connections = connections,
                searchQuery = currentState.searchQuery,
                sortBy = currentState.sortBy,
                connectionSpeeds = currentState.connectionSpeeds.mapValues { Pair(it.value.uploadPerSecond, it.value.downloadPerSecond) },
                showSpeeds = currentState.selectedTab == ConnectionTab.ACTIVE,
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /**
     * HOME-17: entering the connection page must not wipe the closed-
     * connection history — it is scoped to the app process (see the hint on
     * the Closed tab), not to one visit of this page. Only the polling
     * snapshot cache is reset here.
     */
    fun resetHistory() {
        pollingUseCase.resetCache()
        lastSuccessfulPollNanos = 0L
    }

    @Suppress("TooGenericExceptionCaught")
    fun startPolling() {
        if (pollingJob?.isActive == true) return
        // First snapshot after (re)start has no valid speed baseline.
        lastSuccessfulPollNanos = 0L

        pollingJob = viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                var nextDelayMs = ConnectionPollingUseCase.POLL_INTERVAL_FAST_MS
                runCatching {
                    val previousConnections = currentState.snapshot?.connections.orEmpty()
                    val snapshot = pollingUseCase.queryPollingSnapshot(currentState.snapshot)
                    val nowNanos = System.nanoTime()
                    val elapsedMs = if (lastSuccessfulPollNanos == 0L) {
                        0L
                    } else {
                        (nowNanos - lastSuccessfulPollNanos) / 1_000_000L
                    }
                    lastSuccessfulPollNanos = nowNanos
                    nextDelayMs = pollingUseCase.computePollIntervalMs(snapshot.connections.size)
                    val speedDeltas = pollingUseCase.computeSpeedDeltas(
                        snapshot.connections,
                        previousConnections,
                        elapsedMs,
                    )
                    val connectionSpeeds = speedDeltas.mapValues { (_, v) ->
                        ConnectionSpeed(uploadPerSecond = v.first, downloadPerSecond = v.second)
                    }
                    ConnectionHistoryManager.updateConnections(snapshot.connections)
                    updateState {
                        it.copy(
                            snapshot = snapshot,
                            connectionSpeeds = connectionSpeeds,
                            error = null,
                            isLoading = false,
                            isRefreshing = false,
                        )
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Timber.w(error, "Failed to poll connections")
                    nextDelayMs = ConnectionPollingUseCase.POLL_INTERVAL_SLOW_MS
                    // HOME-15: a failed poll must end the loading state and
                    // surface an error; the screen renders state.error and
                    // marks any retained snapshot as possibly stale.
                    updateState {
                        it.copy(
                            error = error.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: "连接查询失败，核心可能未运行",
                            isLoading = false,
                            isRefreshing = false,
                        )
                    }
                }
                delay(nextDelayMs)
            }
        }
    }

    fun pausePolling() {
        pollingJob?.cancel()
        pollingJob = null
        lastSuccessfulPollNanos = 0L
    }

    fun resumePolling() {
        if (pollingJob?.isActive == true) return
        startPolling()
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
        lastSuccessfulPollNanos = 0L
        pollingUseCase.resetCache()
    }

    fun setSearchQuery(query: String) {
        updateState { it.copy(searchQuery = query) }
    }

    fun setSortBy(sort: ConnectionSort) {
        updateState { it.copy(sortBy = sort) }
    }

    fun setTab(tab: ConnectionTab) {
        updateState { it.copy(selectedTab = tab) }
    }

    fun clearError() {
        updateState { it.copy(error = null) }
    }

    suspend fun closeConnection(id: String): Boolean {
        return withContext(Dispatchers.IO) {
            runCatching { connectionRepository.closeConnection(id) }
                .onFailure { error ->
                    Timber.w(error, "Failed to close connection: %s", id)
                    updateState {
                        it.copy(
                            error = error.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: "关闭连接失败",
                        )
                    }
                }
                .getOrDefault(false)
        }
    }

    suspend fun closeAllConnections(): Boolean {
        return withContext(Dispatchers.IO) {
            runCatching {
                connectionRepository.closeAllConnections()
                true
            }.onFailure { error ->
                Timber.w(error, "Failed to close all connections")
                updateState {
                    it.copy(
                        error = error.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: "关闭全部连接失败",
                    )
                }
            }.getOrDefault(false)
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopPolling()
    }
}
