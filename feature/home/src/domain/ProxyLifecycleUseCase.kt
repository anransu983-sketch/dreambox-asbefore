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

package com.suanran.dreambox.feature.home.domain

import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.runtime.api.contract.ProxyControlContract
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Encapsulates proxy lifecycle business logic: mode switching, tunnel mode
 * patching, and runtime reconciliation.
 *
 * Start/stop with VPN permission flow remains in [com.suanran.dreambox.feature.home.presentation.viewmodel.VpnProxyController]
 * because it is tightly coupled to Android Activity context and permission callbacks.
 */
class ProxyLifecycleUseCase(
    private val proxyFacade: ProxyControlContract,
    private val networkSettingsStore: NetworkSettingsReader,
) {
    /** Persist a new run mode and restart the proxy if currently running. */
    suspend fun switchRunMode(
        mode: com.suanran.dreambox.core.model.tunnel.RunMode,
        isRunning: Boolean,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        var previousMode: com.suanran.dreambox.core.model.tunnel.RunMode? = null
        var persisted = false
        try {
            if (networkSettingsStore.runMode.value == mode) return
            if (
                mode == com.suanran.dreambox.core.model.tunnel.RunMode.Tun ||
                    mode == com.suanran.dreambox.core.model.tunnel.RunMode.Ebpf
            ) {
                val rootStatus = proxyFacade.evaluateRootAccess()
                if (!rootStatus.canStartRootTun) {
                    onError(rootStatus.rootTunBlockedMessage())
                    return
                }
                if (
                    mode == com.suanran.dreambox.core.model.tunnel.RunMode.Ebpf &&
                        !com.suanran.dreambox.core.kernel.KernelManager.isEbpfKernelActive(
                            com.suanran.dreambox.core.Global.application
                        )
                ) {
                    onError("eBPF kernel is not active")
                    return
                }
            }
            previousMode = networkSettingsStore.runMode.value
            networkSettingsStore.runMode.set(mode)
            persisted = true
            if (isRunning) {
                withContext(Dispatchers.IO) {
                    AutoStartSessionGate.clearManualPaused()
                    proxyFacade.startProxy(mode)
                }
            }
            onSuccess()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            Timber.e(error, "Failed to switch proxy mode")
            // HOME-61：先持久化后重启，重启失败时回滚持久化的模式，
            // 避免界面显示新模式、运行的却是旧模式。
            val prevMode = previousMode
            val rollbackNote = if (persisted && prevMode != null) {
                runCatching { networkSettingsStore.runMode.set(prevMode) }.fold(
                    onSuccess = { "，已回滚到原模式" },
                    onFailure = { rollbackError ->
                        Timber.e(rollbackError, "Failed to roll back run mode")
                        "，且回滚原模式失败"
                    },
                )
            } else {
                ""
            }
            onError((error.message ?: "Unknown error") + rollbackNote)
        }
    }

    /** Patch the tunnel mode on a running proxy. */
    suspend fun switchTunnelMode(
        mode: com.suanran.dreambox.core.model.tunnel.TunnelState.Mode,
        currentMode: com.suanran.dreambox.core.model.tunnel.TunnelState.Mode?,
        isRunning: Boolean,
        onError: (String) -> Unit = {},
    ) {
        try {
            if (currentMode == mode) return
            // HOME-11/61：未运行时不静默吞掉，明确报错（界面侧已禁用）。
            if (!isRunning) {
                onError("连接后才能切换出站模式")
                return
            }
            val switched = withContext(Dispatchers.IO) { proxyFacade.patchTunnelMode(mode) }
            if (!switched) onError("patch tunnel mode failed")
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            Timber.e(error, "Failed to switch tunnel mode")
            onError(error.message ?: "Unknown error")
        }
    }

    /** Reconcile the runtime state and return the current snapshot. */
    suspend fun reconcileRuntimeState(): RuntimeSnapshot {
        proxyFacade.reconcileRuntimeState()
        return proxyFacade.runtimeSnapshot.value
    }

    /** Resolve the effective display run mode from the current snapshot and configured mode. */
    fun resolveDisplayMode(snapshot: RuntimeSnapshot): com.suanran.dreambox.core.model.tunnel.RunMode {
        return com.suanran.dreambox.runtime.api.contract.RuntimeStateMapper.resolveDisplayMode(
            snapshot,
            networkSettingsStore.runMode.value,
        )
    }
}
