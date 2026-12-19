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

package com.suanran.dreambox.feature.home.presentation.screen

import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.feature.home.presentation.viewmodel.DashboardAggregateSnapshot
import com.suanran.dreambox.feature.home.presentation.viewmodel.HomeDashboardBridge
import com.suanran.dreambox.feature.home.presentation.viewmodel.HomeProxyControlState
import com.suanran.dreambox.feature.home.presentation.viewmodel.HomeViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.navigation.LocalDetailNavigator
import com.suanran.dreambox.presentation.component.navigation.LocalMainPagerState
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

@Composable
fun HomePager(
    mainInnerPadding: PaddingValues,
    onOpenDashboard: (() -> Unit)? = null,
    isActive: Boolean,
) {
    val homeViewModel = koinViewModel<HomeViewModel>()
    val navigator = LocalNavigator.current
    val detailNavigator = LocalDetailNavigator.current
    val mainPagerState = LocalMainPagerState.current
    val openSecondary: (Route) -> Unit = { route ->
        if (detailNavigator != null) {
            detailNavigator.replaceAll(listOf(route))
        } else {
            navigator.push(route)
        }
    }

    val controlState by homeViewModel.controlState.collectAsStateWithLifecycle()
    val uiState by homeViewModel.uiState.collectAsStateWithLifecycle()
    val homeProfileState by homeViewModel.homeProfileState.collectAsStateWithLifecycle()
    val isRemoteController by homeViewModel.isRemoteController.collectAsStateWithLifecycle()
    val tunnelMode by homeViewModel.tunnelMode.collectAsStateWithLifecycle()
    val exitIpInfo by homeViewModel.exitIpInfo.collectAsStateWithLifecycle()
    val exitIpLoading by homeViewModel.exitIpLoading.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) { homeViewModel.refreshRunMode() }
    LaunchedEffect(isActive) { homeViewModel.setHomeScreenActive(isActive) }
    DisposableEffect(homeViewModel) { onDispose { homeViewModel.setHomeScreenActive(false) } }

    DisposableEffect(lifecycleOwner, homeViewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                homeViewModel.reconcileRuntimeState()
                homeViewModel.refreshRunMode()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(uiState.error) {
        uiState.error?.let {
            context.toast(it, Toast.LENGTH_LONG)
            homeViewModel.consumeError()
        }
    }
    LaunchedEffect(uiState.message) { uiState.message?.let { homeViewModel.consumeMessage() } }

    val isRunning = controlState == HomeProxyControlState.Running
    val isBusy =
        controlState == HomeProxyControlState.Connecting ||
            controlState == HomeProxyControlState.Disconnecting

    LaunchedEffect(isRunning, isActive) {
        if (isRunning && isActive) {
            homeViewModel.refreshExitIp()
        } else if (!isRunning) {
            homeViewModel.clearExitIp()
            HomeDashboardBridge.resetSpeed()
        }
    }

    val onToggleConnection: () -> Unit =
        click@{
            if (isRemoteController || isBusy) return@click
            hapticFeedback.performHapticFeedback(HapticFeedbackType.VirtualKey)
            if (isRunning) {
                coroutineScope.launch { homeViewModel.stopProxy() }
            } else {
                val target = homeProfileState.recommendedProfile
                if (!homeProfileState.hasEnabledProfile || target == null) {
                    context.toast(FlyTxt.ProfilesVM.Error.ProfileNotExist)
                } else {
                    homeViewModel.startProxy(profileId = target.uuid.toString(), mode = null)
                }
            }
        }

    val statusText = when (controlState) {
        HomeProxyControlState.Running -> FlyTxt.Home.Status.Connected
        HomeProxyControlState.Connecting -> FlyTxt.Home.Status.Connecting
        HomeProxyControlState.Disconnecting -> FlyTxt.Home.Status.Disconnecting
        HomeProxyControlState.Lost -> FlyTxt.Home.Status.Lost
        HomeProxyControlState.Idle -> FlyTxt.Home.Status.Disconnected
    }

    HomeDashboardHost(
        mainInnerPadding = mainInnerPadding,
        homeViewModel = homeViewModel,
        controlState = controlState,
        isRunning = isRunning,
        isActive = isActive,
        statusText = statusText,
        tunnelMode = tunnelMode,
        exitIpInfo = exitIpInfo,
        exitIpLoading = exitIpLoading,
        onToggleConnection = onToggleConnection,
        onOpenProxyTab = { mainPagerState.animateToPage(1) },
        onOpenTraffic = { openSecondary(Route.TrafficStatistics) },
        onOpenConnections = { openSecondary(Route.Connection) },
        onOpenDashboardPanel = onOpenDashboard,
    )
}

/**
 * Collects 1Hz runtime telemetry separately from [HomePager] and feeds it through the
 * Rust-backed [HomeDashboardBridge] (speed ring buffer, traffic share, latency filter,
 * uptime formatting, and policy group shortcuts).
 */
@Composable
private fun HomeDashboardHost(
    mainInnerPadding: PaddingValues,
    homeViewModel: HomeViewModel,
    controlState: HomeProxyControlState,
    isRunning: Boolean,
    isActive: Boolean,
    statusText: String,
    tunnelMode: com.suanran.dreambox.core.model.tunnel.TunnelState.Mode?,
    exitIpInfo: com.suanran.dreambox.feature.home.presentation.viewmodel.ExitIpInfo?,
    exitIpLoading: Boolean,
    onToggleConnection: () -> Unit,
    onOpenProxyTab: () -> Unit,
    onOpenTraffic: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenDashboardPanel: (() -> Unit)?,
) {
    val activeNodeName by homeViewModel.selectedServerName.collectAsStateWithLifecycle()
    val primaryPing by homeViewModel.selectedServerPing.collectAsStateWithLifecycle()
    val traffic by homeViewModel.trafficData.collectAsStateWithLifecycle()
    val currentProfile by homeViewModel.currentProfile.collectAsStateWithLifecycle()
    val snapshot by homeViewModel.runtimeSnapshot.collectAsStateWithLifecycle()
    val proxyGroups by homeViewModel.proxyGroups.collectAsStateWithLifecycle()
    val connectionSnapshot by homeViewModel.connectionSnapshot.collectAsStateWithLifecycle()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var aggregate by remember { mutableStateOf(DashboardAggregateSnapshot()) }

    LaunchedEffect(isRunning, isActive) {
        while (isRunning && isActive) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    LaunchedEffect(
        isRunning,
        nowMs,
        snapshot.startedAt,
        primaryPing,
        traffic.download,
        traffic.upload,
        connectionSnapshot.connections,
        proxyGroups,
    ) {
        aggregate = HomeDashboardBridge.aggregate(
            isRunning = isRunning,
            startedAtMs = snapshot.startedAt,
            nowMs = nowMs,
            primaryDelayMs = primaryPing,
            downloadBps = traffic.download,
            uploadBps = traffic.upload,
            connections = connectionSnapshot.connections,
            groups = proxyGroups,
            maxShortcuts = 6,
        )
    }

    val connectionCount = connectionSnapshot.connections.size
    val totalTrafficBytes = (connectionSnapshot.downloadTotal + connectionSnapshot.uploadTotal).coerceAtLeast(0L)

    DashboardHomeScreen(
        mainInnerPadding = mainInnerPadding,
        controlState = controlState,
        statusText = statusText,
        activeNodeName = activeNodeName,
        profileName = currentProfile?.name,
        tunnelMode = tunnelMode,
        exitIpInfo = exitIpInfo,
        exitIpLoading = exitIpLoading,
        aggregate = aggregate,
        connectionCount = connectionCount,
        totalTrafficBytes = totalTrafficBytes,
        proxyGroups = proxyGroups,
        onToggleConnection = onToggleConnection,
        onSelectTunnelMode = { mode -> homeViewModel.switchTunnelMode(mode) },
        onRefreshExitIp = { homeViewModel.refreshExitIp() },
        onTestPrimaryDelay = { homeViewModel.testPrimaryNodeDelay() },
        onSelectNode = { groupName, nodeName -> homeViewModel.selectProxyNode(groupName, nodeName) },
        onOpenConnections = onOpenConnections,
        onOpenProxyTab = onOpenProxyTab,
        onOpenTraffic = onOpenTraffic,
        onOpenDashboardPanel = onOpenDashboardPanel,
    )
}
