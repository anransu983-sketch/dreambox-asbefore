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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.TrafficStatisticsRepository
import com.suanran.dreambox.core.model.traffic.AppTrafficUsage
import com.suanran.dreambox.core.model.traffic.DailyTraffic
import com.suanran.dreambox.core.model.traffic.DailyTrafficSummary
import com.suanran.dreambox.core.model.traffic.FootprintDay
import com.suanran.dreambox.core.model.traffic.HostTrafficUsage
import com.suanran.dreambox.core.model.traffic.NodeTrafficUsage
import com.suanran.dreambox.core.model.traffic.StatisticsTimeRange
import com.suanran.dreambox.presentation.component.chart.TimeSlotTrafficItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import timber.log.Timber

enum class AppSortMode { NAME, UPLOAD, DOWNLOAD, TOTAL }

class TrafficStatisticsViewModel(private val trafficStatisticsStore: TrafficStatisticsRepository) :
    ViewModel() {
    private val selectedTimeRange = MutableStateFlow(StatisticsTimeRange.DAY)
    private val appSortMode = MutableStateFlow(AppSortMode.NAME)
    private val appSortAscending = MutableStateFlow(true)

    fun setAppSortMode(mode: AppSortMode) {
        if (appSortMode.value == mode) {
            appSortAscending.value = !appSortAscending.value
        } else {
            appSortMode.value = mode
            // HOME-25: name defaults to A→Z (↑); numeric modes default to
            // largest-first, which is descending (↓). The arrow in the UI
            // must describe the actual order.
            appSortAscending.value = mode == AppSortMode.NAME
        }
    }

    fun setTimeRange(range: StatisticsTimeRange) {
        selectedTimeRange.value = range
    }

    /**
     * HOME-21: request clearing all statistics.
     *
     * The repository contract is fire-and-forget (`clearAll(): Unit`, the
     * store launches the actual delete internally), so success of the
     * underlying delete cannot be confirmed here. Returns false only when
     * the request itself throws; callers must word the feedback as
     * "已请求清除", not "清除成功".
     */
    fun clearAllStatistics(): Boolean =
        runCatching { trafficStatisticsStore.clearAll() }
            .onFailure { Timber.w(it, "Failed to request clearing traffic statistics") }
            .isSuccess

    /**
     * HOME-23: emits the current local date, re-checked every minute, so a
     * process that stays alive across midnight re-subscribes the store
     * flows with a fresh range cutoff instead of pinning "today" to the
     * day the page/process started.
     */
    private val currentDayFlow: Flow<LocalDate> = flow {
        while (true) {
            emit(LocalDate.now())
            delay(DAY_CHECK_INTERVAL_MS)
        }
    }.distinctUntilChanged()

    /**
     * HOME-24: all range-dependent flows are subscribed inside one
     * flatMapLatest keyed by (range, day). Switching range cancels the old
     * inner flows and combine() waits for every new flow's first emission,
     * so the UI never shows a new range label over the previous range's
     * numbers. The sort mode/ascending travel with the sorted list itself
     * instead of being re-read from the StateFlows at build time.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<TrafficStatisticsUiState> =
        combine(selectedTimeRange, currentDayFlow) { range, day -> range to day }
            .flatMapLatest { (range, _) ->
                combine(
                    sortedAppsFlow(range),
                    barChartFlow(range),
                    footprintFlow(),
                    trafficStatisticsStore.getRouteUsagesFlow(range),
                    trafficStatisticsStore.getHostUsagesFlow(range),
                ) { sortedApps, barChart, footprint, nodes, hosts ->
                    buildUiState(range, sortedApps, barChart, footprint, nodes, hosts)
                }
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                TrafficStatisticsUiState(),
            )

    private fun sortedAppsFlow(
        range: StatisticsTimeRange,
    ): Flow<Triple<List<AppTrafficUsage>, AppSortMode, Boolean>> =
        combine(
            trafficStatisticsStore.getAppUsagesFlow(range),
            appSortMode,
            appSortAscending,
        ) { apps, mode, ascending ->
            Triple(sortApps(apps, mode, ascending), mode, ascending)
        }.distinctUntilChanged()

    private fun barChartFlow(
        range: StatisticsTimeRange,
    ): Flow<Pair<List<TimeSlotTrafficItem>, List<String>>> =
        when (range) {
            StatisticsTimeRange.DAY -> {
                trafficStatisticsStore.getTimeSlotTrafficFlow(range).map { slots ->
                    val allSlots = (0..23).map { s ->
                        slots.firstOrNull { it.slotIndex == s }
                            ?: com.suanran.dreambox.core.model.traffic.TimeSlotTraffic(s, 0L, 0L)
                    }
                    val items = allSlots.map {
                        TimeSlotTrafficItem(slotIndex = it.slotIndex, upload = it.totalUpload, download = it.totalDownload)
                    }
                    val labels = (0..23).map { "%02d".format(it) }
                    items to labels
                }
            }
            StatisticsTimeRange.WEEK, StatisticsTimeRange.MONTH -> {
                trafficStatisticsStore.getDailyTrafficFlow(range).map { days ->
                    val dayMap = days.associateBy { it.dateMillis }
                    // HOME-23: walk calendar dates and convert each local
                    // midnight to millis. Subtracting fixed 24h steps from
                    // a cached "today" misaligns the dateMillis keys across
                    // DST transitions (23h/25h days) and after midnight.
                    val zone = ZoneId.systemDefault()
                    val today = LocalDate.now(zone)
                    val allDays = (range.days - 1 downTo 0).map { offset ->
                        val date = today.minusDays(offset.toLong())
                        val millis = date.atStartOfDay(zone).toInstant().toEpochMilli()
                        dayMap[millis] ?: DailyTraffic(millis, 0L, 0L)
                    }
                    val items = allDays.map { d ->
                        TimeSlotTrafficItem(slotIndex = 0, upload = d.totalUpload, download = d.totalDownload)
                    }
                    val labels = allDays.map { d ->
                        DATE_LABEL_FORMATTER.format(
                            java.time.Instant.ofEpochMilli(d.dateMillis).atZone(zone).toLocalDate(),
                        )
                    }
                    items to labels
                }
            }
        }.distinctUntilChanged()

    /**
     * 流量足迹：近30天每天的小结，每天取流量最高的应用。
     * Returns (activeDays for the timeline, continuousDays for the heat wall).
     * HOME-25: the heat wall needs a continuous calendar — zero-traffic days
     * are filled in instead of being dropped and spliced together.
     */
    private fun footprintFlow(): Flow<Pair<List<FootprintDay>, List<FootprintDay>>> =
        trafficStatisticsStore.getDailyAppBreakdownFlow(StatisticsTimeRange.MONTH)
            .map { rows ->
                val byDate = rows.groupBy { it.dateMillis }
                    .mapValues { (dateMillis, apps) ->
                        val topApp = apps.maxByOrNull { it.totalBytes }
                        FootprintDay(
                            dateMillis = dateMillis,
                            totalUpload = apps.sumOf { it.totalUpload },
                            totalDownload = apps.sumOf { it.totalDownload },
                            topAppName = topApp?.appName.orEmpty(),
                            topAppKey = topApp?.appKey.orEmpty(),
                        )
                    }
                val zone = ZoneId.systemDefault()
                val today = LocalDate.now(zone)
                val continuous = (StatisticsTimeRange.MONTH.days - 1 downTo 0).map { offset ->
                    val date = today.minusDays(offset.toLong())
                    val millis = date.atStartOfDay(zone).toInstant().toEpochMilli()
                    byDate[millis] ?: FootprintDay(millis, 0L, 0L, "", "")
                }
                val active = byDate.values
                    .filter { it.total > 0L }
                    .sortedByDescending { it.dateMillis }
                active to continuous
            }
            .distinctUntilChanged()

    private fun sortApps(
        apps: List<AppTrafficUsage>,
        mode: AppSortMode,
        ascending: Boolean,
    ): List<AppTrafficUsage> {
        // HOME-25: ascending means ascending for every mode.
        val sorted = when (mode) {
            AppSortMode.NAME -> apps.sortedBy { it.appName.lowercase() }
            AppSortMode.UPLOAD -> apps.sortedBy { it.totalUpload }
            AppSortMode.DOWNLOAD -> apps.sortedBy { it.totalDownload }
            AppSortMode.TOTAL -> apps.sortedBy { it.totalBytes }
        }
        return if (ascending) sorted else sorted.reversed()
    }

    private fun buildUiState(
        range: StatisticsTimeRange,
        sortedApps: Triple<List<AppTrafficUsage>, AppSortMode, Boolean>,
        barChart: Pair<List<TimeSlotTrafficItem>, List<String>>,
        footprint: Pair<List<FootprintDay>, List<FootprintDay>>,
        nodes: List<NodeTrafficUsage>,
        hosts: List<HostTrafficUsage>,
    ): TrafficStatisticsUiState {
        val (apps, sortMode, sortAscending) = sortedApps
        val (barItems, barLabels) = barChart
        val (footprintDays, heatDays) = footprint
        // Summary is the per-app aggregation total. Node/host shares must
        // use their own aggregation totals as denominators (HOME-22, done
        // in the content layer), not this number.
        val totalUpload = apps.sumOf(AppTrafficUsage::totalUpload)
        val totalDownload = apps.sumOf(AppTrafficUsage::totalDownload)

        return TrafficStatisticsUiState(
            selectedTimeRange = range,
            summary =
                DailyTrafficSummary(
                    dateMillis = range.days.toLong(),
                    totalUpload = totalUpload,
                    totalDownload = totalDownload,
                ),
            topApps = apps,
            barChartItems = barItems,
            barChartLabels = barLabels,
            footprintDays = footprintDays,
            heatDays = heatDays,
            nodeUsages = nodes,
            hostUsages = hosts,
            appSortMode = sortMode,
            appSortAscending = sortAscending,
        )
    }

    companion object {
        private const val DAY_CHECK_INTERVAL_MS = 60_000L
        private val DATE_LABEL_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("M/d")
    }
}

data class TrafficStatisticsUiState(
    val selectedTimeRange: StatisticsTimeRange = StatisticsTimeRange.DAY,
    val summary: DailyTrafficSummary = DailyTrafficSummary.empty,
    val topApps: List<AppTrafficUsage> = emptyList(),
    val barChartItems: List<TimeSlotTrafficItem> = emptyList(),
    val barChartLabels: List<String> = emptyList(),
    val footprintDays: List<FootprintDay> = emptyList(),
    /** Continuous last-30-days calendar (zero days filled) for the heat wall. */
    val heatDays: List<FootprintDay> = emptyList(),
    val nodeUsages: List<NodeTrafficUsage> = emptyList(),
    val hostUsages: List<HostTrafficUsage> = emptyList(),
    val appSortMode: AppSortMode = AppSortMode.NAME,
    val appSortAscending: Boolean = true,
)
