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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
    val exitIpRefreshFailed by homeViewModel.exitIpRefreshFailed.collectAsStateWithLifecycle()
    val profilesLoadError by homeViewModel.profilesLoadError.collectAsStateWithLifecycle()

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
    // message 此前只 consume 不显示（死通道）：成功提示用系统 Toast 上屏，
    // 不走 context.toast 的模态弹窗，避免每次切节点都要手动关闭。
    LaunchedEffect(uiState.message) {
        uiState.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            homeViewModel.consumeMessage()
        }
    }

    val isRunning = controlState == HomeProxyControlState.Running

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
            // HP-11：远程/Lost 态开关点不动要说明原因，不无声无息
            // （界面侧同时禁用并显示提示，视觉与行为一致）。
            if (isRemoteController) {
                context.toast("远程控制中，连接开关由远程端控制")
                return@click
            }
            if (controlState == HomeProxyControlState.Lost) {
                context.toast("连接已丢失，请检查远程控制器或重启应用后重试")
                return@click
            }
            // HOME-62：启动中允许点停（控制器串行化启动/停止），
            // 只有停止中才忽略点击。
            if (controlState == HomeProxyControlState.Disconnecting) return@click
            hapticFeedback.performHapticFeedback(HapticFeedbackType.VirtualKey)
            if (isRunning || controlState == HomeProxyControlState.Connecting) {
                coroutineScope.launch { homeViewModel.stopProxy() }
            } else {
                val target = homeProfileState.recommendedProfile
                if (profilesLoadError != null) {
                    // HOME-60：读取失败不是没有配置，提示并重试读取。
                    context.toast("读取配置失败：$profilesLoadError，正在重试")
                    homeViewModel.refreshProfiles()
                } else if (!homeProfileState.hasEnabledProfile || target == null) {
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
        exitIpRefreshFailed = exitIpRefreshFailed,
        onToggleConnection = onToggleConnection,
        onOpenProxyTab = { mainPagerState.animateToPage(1) },
        onOpenTraffic = { openSecondary(Route.TrafficStatistics) },
        onOpenConnections = { openSecondary(Route.Connection) },
        onOpenDashboardPanel = onOpenDashboard,
        isRemoteController = isRemoteController,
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
    exitIpRefreshFailed: Boolean = false,
    onToggleConnection: () -> Unit,
    onOpenProxyTab: () -> Unit,
    onOpenTraffic: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenDashboardPanel: (() -> Unit)?,
    isRemoteController: Boolean = false,
) {
    val activeNodeName by homeViewModel.selectedServerName.collectAsStateWithLifecycle()
    val primaryPing by homeViewModel.selectedServerPing.collectAsStateWithLifecycle()
    val traffic by homeViewModel.trafficData.collectAsStateWithLifecycle()
    val currentProfile by homeViewModel.currentProfile.collectAsStateWithLifecycle()
    val snapshot by homeViewModel.runtimeSnapshot.collectAsStateWithLifecycle()
    val proxyGroups by homeViewModel.proxyGroups.collectAsStateWithLifecycle()
    val connectionSnapshot by homeViewModel.connectionSnapshot.collectAsStateWithLifecycle()

    var aggregate by remember { mutableStateOf(DashboardAggregateSnapshot()) }
    val primaryDelayTesting by homeViewModel.primaryDelayTesting.collectAsStateWithLifecycle()

    // HP-7：聚合只在首页活跃时按 1 秒节拍跑，读各流的最新值。
    // 旧实现任一流变化（流量/连接/组刷新）都触发 aggregate，后台预加载页
    // 也全速做 JSON 编解码+JNI，且每次调用都追加速率采样灌水曲线。
    val latestStartedAt by rememberUpdatedState(snapshot.startedAt)
    val latestPrimaryPing by rememberUpdatedState(primaryPing)
    val latestTraffic by rememberUpdatedState(traffic)
    val latestConnections by rememberUpdatedState(connectionSnapshot.connections)
    val latestGroups by rememberUpdatedState(proxyGroups)
    LaunchedEffect(isActive, isRunning) {
        if (!isActive) return@LaunchedEffect
        while (true) {
            aggregate = HomeDashboardBridge.aggregate(
                isRunning = isRunning,
                startedAtMs = latestStartedAt,
                nowMs = System.currentTimeMillis(),
                primaryDelayMs = latestPrimaryPing,
                downloadBps = latestTraffic.download,
                uploadBps = latestTraffic.upload,
                connections = latestConnections,
                groups = latestGroups,
                maxShortcuts = 6,
            )
            delay(1_000L)
        }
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
        exitIpRefreshFailed = exitIpRefreshFailed,
        aggregate = aggregate,
        connectionCount = connectionCount,
        totalTrafficBytes = totalTrafficBytes,
        proxyGroups = proxyGroups,
        onToggleConnection = onToggleConnection,
        onSelectTunnelMode = { mode -> homeViewModel.switchTunnelMode(mode) },
        onRefreshExitIp = { homeViewModel.refreshExitIp(force = true) },
        onTestPrimaryDelay = { homeViewModel.testPrimaryNodeDelay() },
        onSelectNode = { groupName, nodeName, onResult ->
            homeViewModel.selectProxyNode(groupName, nodeName, onResult)
        },
        onOpenConnections = onOpenConnections,
        onOpenProxyTab = onOpenProxyTab,
        onOpenTraffic = onOpenTraffic,
        onOpenDashboardPanel = onOpenDashboardPanel,
        isRemoteController = isRemoteController,
        isTestingDelay = primaryDelayTesting,
    )
}
