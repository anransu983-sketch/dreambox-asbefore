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

package com.suanran.dreambox.runtime.api.contract

import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.LocalRuntimePhase
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import kotlinx.serialization.Serializable

@Serializable
enum class RuntimeTargetMode {
    Tun,
    RootTun,
}

fun RuntimeTargetMode.toRunMode(): RunMode = when (this) {
    RuntimeTargetMode.Tun -> RunMode.VpnService
    RuntimeTargetMode.RootTun -> RunMode.Tun
}

fun RunMode.toRuntimeTargetMode(): RuntimeTargetMode = when (this) {
    RunMode.VpnService -> RuntimeTargetMode.Tun
    RunMode.Tun -> RuntimeTargetMode.RootTun
    RunMode.Ebpf -> RuntimeTargetMode.RootTun // eBPF shares root daemon path
}

@Serializable
enum class RuntimeOwner {
    None,
    LocalTun,
    RootTun,
    RemoteController,
}

@Serializable
enum class RuntimePhase {
    Idle,
    Starting,
    Running,
    Stopping,
    Failed;
    val running: Boolean
        get() = this == Running

    /** B-53: canonical liveness — Starting/Running/Stopping, never Failed.
     *  Same semantics as [LocalRuntimePhase.isActive]. */
    val isActive: Boolean
        get() = this == Starting || this == Running || this == Stopping
    val isNotIdle: Boolean
        get() = this != Idle

    /** Alias of [isActive] kept for existing call sites. */
    val isActiveOrStopping: Boolean
        get() = isActive
    val isRecovering: Boolean
        get() = this == Starting || this == Stopping
}

@Serializable
data class RuntimeSnapshot(
    val owner: RuntimeOwner = RuntimeOwner.None,
    val phase: RuntimePhase = RuntimePhase.Idle,
    val targetMode: RuntimeTargetMode = RuntimeTargetMode.Tun,
    val profileReady: Boolean = false,
    val groupsReady: Boolean = false,
    val trafficReady: Boolean = false,
    val configReady: Boolean = false,
    val transportReady: Boolean = false,
    val logReady: Boolean = false,
    val profileUuid: String? = null,
    val profileName: String? = null,
    val lastError: String? = null,
    val startedAt: Long? = null,
    val effectiveFingerprint: String? = null,
    val generation: Long = 0L,
    /**
     * Derived from [phase] (`phase == Running`). It stays a constructor
     * property for serialization/`copy(running = …)` compatibility with
     * existing publish points, so a bare `copy(phase = …)` can desync it;
     * publishers must pass snapshots through [normalized] (ProxyFacade and
     * SessionRuntime already normalize at their publish boundaries).
     */
    val running: Boolean = phase.running,
) {
    val payloadReady: Boolean
        get() = profileReady && groupsReady && trafficReady

    /** B-53: re-derive [running] from [phase]; identity if already in sync. */
    fun normalized(): RuntimeSnapshot =
        if (running == phase.running) this else copy(running = phase.running)
}

fun LocalRuntimePhase.toRuntimePhase(): RuntimePhase = when (this) {
    LocalRuntimePhase.Idle -> RuntimePhase.Idle
    LocalRuntimePhase.Starting -> RuntimePhase.Starting
    LocalRuntimePhase.Running -> RuntimePhase.Running
    LocalRuntimePhase.Stopping -> RuntimePhase.Stopping
    LocalRuntimePhase.Failed -> RuntimePhase.Failed
}

fun RuntimePhase.toLocalRuntimePhase(): LocalRuntimePhase = when (this) {
    RuntimePhase.Idle -> LocalRuntimePhase.Idle
    RuntimePhase.Starting -> LocalRuntimePhase.Starting
    RuntimePhase.Running -> LocalRuntimePhase.Running
    RuntimePhase.Stopping -> LocalRuntimePhase.Stopping
    RuntimePhase.Failed -> LocalRuntimePhase.Failed
}

fun RootTunStatus.detectRuntimeOwner(isLocalActive: (RunMode) -> Boolean): RuntimeOwner =
    when {
        state.isActiveOrStopping || runtimeReady -> RuntimeOwner.RootTun
        isLocalActive(RunMode.VpnService) -> RuntimeOwner.LocalTun
        else -> RuntimeOwner.None
    }
