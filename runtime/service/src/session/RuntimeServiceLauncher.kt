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

package com.suanran.dreambox.runtime.service.session

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.LocalRuntimeServiceContract
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.contract.toRunMode
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.android.IsolationGuardService
import com.suanran.dreambox.runtime.service.android.TunService
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import timber.log.Timber

object RuntimeServiceLauncher : LocalRuntimeServiceContract {
    const val EXTRA_REQUEST_SOURCE = "runtime_request_source"

    const val SOURCE_UI = "ui"
    const val SOURCE_TILE = "tile"
    const val SOURCE_AUTO_RESTART = "auto_restart"
    const val SOURCE_AUTO_RESTART_BOOT = "auto_restart_boot"
    const val SOURCE_AUTO_RESTART_REPLACED = "auto_restart_replaced"
    const val SOURCE_UNKNOWN = "unknown"
    const val SOURCE_WIFI_AUTOMATION = "wifi_automation"

    // Serializes the check-then-mark sequence in-process (A-43). The persisted flags live in
    // multi-process MMKV, so a cross-process race (UI vs tile process) can still interleave;
    // that residual needs an atomic primitive in StatusProvider, outside this file.
    private val startLock = Any()

    fun start(context: Context, mode: RunMode, source: String = ProxyServiceContracts.SOURCE_UNKNOWN) {
        require(mode == RunMode.VpnService) { "RuntimeServiceLauncher only supports VpnService mode; use RootTunServiceBridge for root modes" }

        val appContext = context.appContextOrSelf
        val logScope = RuntimeStartupLogStore.scopeForMode(mode)
        val startupLogStore = RuntimeStartupLogStore(appContext, logScope)

        synchronized(startLock) {
            // Skip checks first, clear the startup log only for a start that will actually
            // happen: a redundant start must not wipe the running session's diagnostics.
            if (ServiceBootstrapHolder.reader.isRemoteControllerActive()) {
                startupLogStore.append(
                    "${logScope.tag} launcher: skipped start source=$source, remote controller active"
                )
                return
            }

            // A redundant start against an already-running service would re-mark the persisted
            // phase as Starting with nothing to flip it back to Running afterwards.
            if (StatusProvider.queryRuntimePhase(mode) == RuntimePhase.Running) {
                startupLogStore.append(
                    "${logScope.tag} launcher: skipped start source=$source, already running"
                )
                return
            }

            if (StatusProvider.isTunStarting()) {
                // A-43: if TunService died before marking Running/Idle/Failed, the starting
                // flag would swallow every later start forever. A Starting phase older than
                // any plausible startup (compile timeout is 30s) is stale: clear and proceed.
                val startedAt = StatusProvider.queryRuntimeStartedAt(mode)
                val ageMs =
                    startedAt?.let { System.currentTimeMillis() - it } ?: Long.MAX_VALUE
                if (ageMs in 0..STALE_STARTING_MS) {
                    startupLogStore.append("LOCAL_TUN launcher: skipped, already starting")
                    return
                }
                Timber.w("Clearing stale tun-starting flag, ageMs=%d", ageMs)
                startupLogStore.append(
                    "LOCAL_TUN launcher: clearing stale starting flag ageMs=$ageMs"
                )
                StatusProvider.clearTunStarting()
            }

            StatusProvider.markRuntimeRequestSource(source)
            startupLogStore.clear()
            startupLogStore.append(
                "${logScope.tag} launcher: request start source=$source mode=${mode.name}"
            )
            StatusProvider.markTunStarting()
            StatusProvider.markRuntimeStarting(mode)

            // 不预先撤隔离守护：主 TUN 建立时系统会替换守护接口并触发其 onRevoke 自行停止，
            // 启动期间绑定应用始终被守护捕获，不出现直连空窗。

            val intent =
                Intent(appContext, TunService::class.java).putExtra(EXTRA_REQUEST_SOURCE, source)

            runCatching { appContext.startForegroundService(intent) }
                .onFailure { error ->
                    StatusProvider.clearTunStarting()
                    StatusProvider.markRuntimeIdle(mode)
                    startupLogStore.append("${logScope.tag} launcher: failed=${error.message}")
                    // Rethrown on purpose: the suspend caller (ProxyRuntimeControl) surfaces
                    // start failures; swallowing here would report a start that never began.
                    throw error
                }
        }
    }

    fun stop(context: Context, mode: RunMode) {
        require(mode == RunMode.VpnService) { "RuntimeServiceLauncher only supports VpnService mode" }

        val appContext = context.appContextOrSelf
        // 先拉守护再停主服务，缩小绑定应用直连空窗（与 stop(action) 同口径，A-43）。
        IsolationGuardService.refresh(appContext)
        runCatching { appContext.stopService(Intent(appContext, TunService::class.java)) }
            .onFailure { Timber.w(it, "stopService(TunService) failed") }
        StatusProvider.clearTunStarting()
        StatusProvider.markRuntimeIdle(mode)
    }

    override fun start(
        context: Context,
        mode: RuntimeTargetMode,
        source: String,
    ) {
        start(context = context, mode = mode.toRunMode(), source = source)
    }

    override fun stop(
        context: Context,
        clashRequestStopAction: String,
    ) {
        val appContext = context.appContextOrSelf
        runCatching {
                appContext.sendBroadcast(
                    Intent(clashRequestStopAction).setPackage(appContext.packageName)
                )
            }
            .onFailure { Timber.w(it, "request-stop broadcast failed") }
        // 先拉守护再停主服务，缩小绑定应用直连空窗（重复启动只是刷新接口）。
        IsolationGuardService.refresh(appContext)
        runCatching { appContext.stopService(Intent(appContext, TunService::class.java)) }
            .onFailure { Timber.w(it, "stopService(TunService) failed") }
        // Clear a possibly-stale starting flag so the next start is not swallowed. Phase is
        // deliberately not forced Idle here: the broadcast path's controller owns phase
        // transitions during teardown (stop(mode) is the synchronous variant).
        StatusProvider.clearTunStarting()
    }

    private const val STALE_STARTING_MS = 180_000L
}
