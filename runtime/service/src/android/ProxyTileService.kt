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

package com.suanran.dreambox.runtime.service.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.service.R
import com.suanran.dreambox.runtime.service.ServicePowerController
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.profile.ProfileManager
import com.suanran.dreambox.runtime.service.requestClashStop
import com.suanran.dreambox.runtime.service.root.RootTunServiceBridge
import com.suanran.dreambox.runtime.service.root.RootTunStateStore
import com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@SuppressLint("NewApi")
class ProxyTileService : TileService() {
    // D-39：保留 lazy delegate 本体，onDestroy 只关闭已创建的实例；
    // 旧实现 onDestroy 直接访问 lazy 属性，从未点按过的磁贴在销毁时
    // 被强制创建 ProfileManager（起 IO scope+mkdir）与
    // ServicePowerController（注册广播接收器）再立刻关闭。
    private val profileManagerDelegate = lazy { ProfileManager(applicationContext) }
    private val profileManager by profileManagerDelegate
    private val bootstrap get() = ServiceBootstrapHolder.reader
    private val rootTunStateStore by lazy { RootTunStateStore(applicationContext) }
    private val powerControllerDelegate = lazy {
        ServicePowerController(applicationContext).also { it.start() }
    }
    private val powerController by powerControllerDelegate
    private val tileLabelText: String by lazy {
        applicationInfo.loadLabel(packageManager).toString().ifBlank { "FlyCat" }
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var phaseReceiver: BroadcastReceiver? = null
    private var toggleJob: Job? = null
    private var liveRefreshJob: Job? = null

    override fun onDestroy() {
        super.onDestroy()
        if (powerControllerDelegate.isInitialized()) {
            runCatching { powerController.stop() }
        }
        unregisterPhaseReceiver()
        if (profileManagerDelegate.isInitialized()) {
            profileManager.close()
        }
        scope.cancel()
    }

    override fun onStartListening() {
        super.onStartListening()
        // 用广播接收器监听运行时状态变化，替代 3s 轮询。
        // D-39：先按 phase 槽对账后的持久化快照同步显示，再异步用
        // query-if-running 活状态复核陈旧 rootStatus（不拉起 root 进程）。
        updateTileState(persistedSnapshot().phase.isActiveOrStopping)
        refreshTileStateFromLiveStatus()
        if (phaseReceiver == null) {
            phaseReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    updateTileState(persistedSnapshot().phase.isActiveOrStopping)
                    refreshTileStateFromLiveStatus()
                }
            }
            val filter = IntentFilter(StatusProvider.ACTION_RUNTIME_PHASE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(phaseReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(phaseReceiver, filter)
            }
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        unregisterPhaseReceiver()
    }

    private fun unregisterPhaseReceiver() {
        phaseReceiver?.let { runCatching { unregisterReceiver(it) } }
        phaseReceiver = null
    }

    @Suppress("TooGenericExceptionCaught")
    override fun onClick() {
        super.onClick()
        if (toggleJob?.isActive == true) return

        toggleJob = scope.launch(Dispatchers.Main.immediate) {
            if (bootstrap.isRemoteControllerActive()) {
                updateTileState(true)
                return@launch
            }
            // D-39：点按决策以活状态为准。persisted rootStatus 陈旧
            // （root 已死仍记 Running）时 liveSnapshot 经 query-if-running
            // 复核后判 Idle，点按走启动而非 bind 拉起新 root 再停；
            // bridge.stop 本身也已是 query-if-running（D-20）。
            val snapshot = liveSnapshot()
            val isActive = snapshot.phase.isActiveOrStopping
            val currentMode = snapshot.mode

            // If the tile visual state is stale vs the actual runtime state, sync it
            // immediately but still perform the user's requested action — the user's tap
            // is their intent to toggle, not just to reconcile state.
            val tileState = qsTile?.state
            val tileStaleInactive = isActive && tileState == Tile.STATE_INACTIVE
            val tileStaleActive = !isActive && tileState == Tile.STATE_ACTIVE
            if (tileStaleInactive || tileStaleActive) {
                updateTileState(isActive)
            }

            try {
                if (isActive) {
                    AutoStartSessionGate.markManualPaused()
                    updateTilePendingState(isStarting = false)
                    withContext(Dispatchers.IO) {
                        if (snapshot.owner == RuntimeOwner.LocalTun) {
                            // requestClashStop 在 Vpn 活跃分支先 refresh 守护再停。
                            applicationContext.requestClashStop()
                        } else {
                            val result = RootTunServiceBridge.stop(applicationContext)
                            // D-09：停 RootTun 后必须拉隔离守护接管，绑定
                            // 应用不落回直连。停未确认时同样 refresh：
                            // fail-closed 优先，守护先捕获绑定应用，
                            // 失败再如实上报（与 RootTunService
                            // ACTION_STOP 的无条件 refresh 同口径）。
                            IsolationGuardService.refresh(applicationContext)
                            if (!result.success) {
                                error(result.error ?: "RootTun stop failed")
                            }
                        }
                    }
                } else {
                    val activeProfile = withContext(Dispatchers.IO) { profileManager.queryActive() }
                    if (activeProfile == null) {
                        updateTileInactiveState(subtitle = FlyTxt.Service.Tile.ClickToOpen)

                        val intent =
                            Intent(Intent.ACTION_MAIN).apply {
                                component = Components.MAIN_ACTIVITY
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        startActivityAndCollapseCompat(intent, requestCode = 1001)
                        return@launch
                    }

                    // D-42: tile tap to start is a manual resume; clear the
                    // persisted manual-pause marker so later auto recovery
                    // is not blocked by an earlier tile stop.
                    AutoStartSessionGate.clearManualPaused()
                    updateTilePendingState(isStarting = true)
                    when (currentMode) {
                        RunMode.VpnService -> {
                            val vpnIntent = VpnService.prepare(this@ProxyTileService)
                            if (vpnIntent != null) {
                                updateTileInactiveState(subtitle = FlyTxt.Service.Tile.ClickToOpen)
                                vpnIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivityAndCollapseCompat(vpnIntent, requestCode = 1002)
                                return@launch
                            }

                            RuntimeServiceLauncher.start(
                                this@ProxyTileService,
                                RunMode.VpnService,
                                ProxyServiceContracts.SOURCE_TILE,
                            )
                        }
                        RunMode.Tun, RunMode.Ebpf -> {
                            val result =
                                withContext(Dispatchers.IO) {
                                    RootTunServiceBridge.start(applicationContext, currentMode)
                                }
                            if (!result.success) {
                                error(result.error ?: "RootTun/eBPF start failed")
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // fault barrier: toggle spans root bridge / service start; the tile must recover
                // to the real runtime state instead of crashing the SystemUI-bound service.
                Timber.e(error, "Error toggling proxy from tile")
                if (!isActive) {
                    // 启动失败即代理未运行：守护接管绑定应用，不假报成功
                    // 也不留直连空窗（停失败分支已在上面 refresh）。
                    IsolationGuardService.refresh(applicationContext)
                }
            } finally {
                delay(300L)
                updateTileState(liveSnapshot().phase.isActiveOrStopping)
            }
        }
    }

    /**
     * D-39 磁贴决策快照。模式全程用 [RunMode] 传递，不再经
     * RuntimeTargetMode（Tun/RootTun 两值）往返——旧链
     * Ebpf→RootTun→Tun 使磁贴永远起 Tun 而非 eBPF。
     * [mode] 为点按应启动/停止的模式：运行中取实际槽位模式，
     * 空闲取配置模式（Ebpf 原样保留，内核未激活时由
     * RootTunServiceBridge 降级 Tun，与 UI 启动同口径）。
     */
    private data class TileSnapshot(
        val owner: RuntimeOwner,
        val phase: RuntimePhase,
        val mode: RunMode,
        /** phase 槽中活跃的 root 模式；槽空但 rootStatus 新鲜 Starting 时为 null。 */
        val rootSlotMode: RunMode? = null,
    )

    /**
     * 持久化对账快照（同步，供磁贴显示）：rootStatus 不再单独可信。
     * root 已死而 rootStatus 陈旧 Running、phase 槽已 Idle 时判空闲；
     * 只有 phase 槽（Tun/Ebpf）活跃、或 rootStatus 为宽限期内新鲜
     * Starting（启动窗口、RootTunService 尚未 syncStatus 写槽）才
     * 认 RootTun 活跃。queryRuntimePhase 本身会与 root 侧状态交叉
     * 验证并回收失效槽位（D-11）。
     */
    private fun persistedSnapshot(): TileSnapshot {
        val configuredMode = bootstrap.runMode
        val rootStatus = rootTunStateStore.snapshot()
        val rootSlotMode =
            listOf(RunMode.Ebpf, RunMode.Tun).firstOrNull { mode ->
                StatusProvider.queryRuntimePhase(mode).isActiveOrStopping
            }
        val rootSlotPhase = rootSlotMode?.let { StatusProvider.queryRuntimePhase(it) }
        val freshStarting =
            rootStatus.state == RuntimePhase.Starting &&
                rootStatus.startedAt?.let { startedAt ->
                    System.currentTimeMillis() - startedAt in 0..ROOT_STARTING_GRACE_MS
                } == true
        val vpnPhase = StatusProvider.queryRuntimePhase(RunMode.VpnService)

        return when {
            rootSlotMode != null || freshStarting ->
                TileSnapshot(
                    owner = RuntimeOwner.RootTun,
                    phase =
                        rootStatus.state.takeIf { it.isActiveOrStopping }
                            ?: rootSlotPhase
                            ?: RuntimePhase.Starting,
                    mode =
                        rootSlotMode
                            ?: configuredMode.takeIf { it != RunMode.VpnService }
                            ?: RunMode.Tun,
                    rootSlotMode = rootSlotMode,
                )
            vpnPhase.isActiveOrStopping ->
                TileSnapshot(
                    owner = RuntimeOwner.LocalTun,
                    phase = vpnPhase,
                    mode = RunMode.VpnService,
                )
            else ->
                TileSnapshot(
                    owner = RuntimeOwner.None,
                    phase = RuntimePhase.Idle,
                    mode = configuredMode,
                )
        }
    }

    /**
     * 活状态复核快照（点按决策与点按后显示）：持久化判 RootTun 活跃
     * 时经 query-if-running 查活状态（D-20，无 root 进程返回 Idle，
     * 绝不 bind 拉起新进程）。活状态 Idle/Failed 且非新鲜 Starting
     * 窗口，说明 rootStatus/phase 槽陈旧：回收槽位与陈旧 rootStatus，
     * 判空闲，点按走启动。查询本身抛错（不可达）时不误判已停止，
     * 回退持久化快照。
     */
    private suspend fun liveSnapshot(): TileSnapshot {
        val persisted = withContext(Dispatchers.Default) { persistedSnapshot() }
        if (persisted.owner != RuntimeOwner.RootTun) return persisted
        // 新鲜 Starting 且槽未写：binder 可能尚未发布，query 返回
        // Idle 不能证明未启动，不覆盖。
        if (persisted.rootSlotMode == null) return persisted

        val live =
            try {
                RootTunServiceBridge.queryStatus(applicationContext)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Tile live RootTun status query failed; keeping persisted state")
                return persisted
            }
        if (live.state.isActiveOrStopping || live.runtimeReady) {
            return persisted.copy(
                phase = live.state.takeIf { it.isActiveOrStopping } ?: RuntimePhase.Running,
            )
        }
        // 活进程已确认不在运行：回收陈旧镜像，避免磁贴恒显 Running、
        // 点按恒走 stop。markRuntimeIdle 清单槽 phase。
        persisted.rootSlotMode?.let { StatusProvider.markRuntimeIdle(it) }
        rootTunStateStore.markIdle(live.lastError)
        return TileSnapshot(
            owner = RuntimeOwner.None,
            phase = RuntimePhase.Idle,
            mode = bootstrap.runMode,
        )
    }

    /** 异步活状态复核后刷新磁贴显示（onStartListening/phase 广播）。 */
    private fun refreshTileStateFromLiveStatus() {
        // phase 广播可达 2s 一次（RootTunService 轮询 syncStatus）；
        // 合并进行中的复核，避免重复 binder 查询与乱序回写磁贴。
        if (liveRefreshJob?.isActive == true) return
        liveRefreshJob =
            scope.launch(Dispatchers.Main.immediate) {
                updateTileState(liveSnapshot().phase.isActiveOrStopping)
            }
    }

    private fun updateTileState(isRunning: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE

        tile.label = tileLabelText

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle =
                if (isRunning) {
                    FlyTxt.Service.Tile.ClickToStopProxy
                } else {
                    FlyTxt.Service.Tile.ClickToStartProxy
                }
        }

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_service_white)

        tile.updateTile()
    }

    private fun updateTilePendingState(isStarting: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (isStarting) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = tileLabelText

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle =
                if (isStarting) {
                    FlyTxt.Service.Tile.Connecting
                } else {
                    FlyTxt.Service.Tile.Disconnecting
                }
        }

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_service_white)
        tile.updateTile()
    }

    private fun updateTileInactiveState(subtitle: String) {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = tileLabelText

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_service_white)
        tile.updateTile()
    }

    private fun startActivityAndCollapseCompat(intent: Intent, requestCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntentFlags =
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent =
                PendingIntent.getActivity(this, requestCode, intent, pendingIntentFlags)
            startActivityAndCollapse(pendingIntent)
            return
        }

        @Suppress("DEPRECATION") startActivityAndCollapse(intent)
    }

    private companion object {
        /** 与 StatusProvider Starting 宽限同口径：新鲜 Starting 可信，超时陈旧。 */
        const val ROOT_STARTING_GRACE_MS = 60_000L
    }
}
