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

package com.suanran.dreambox.runtime.service.root

import android.content.Context
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.session.RuntimeHost
import com.suanran.dreambox.runtime.service.util.sendClashStarted
import com.suanran.dreambox.runtime.service.util.sendClashStopped
import com.suanran.dreambox.runtime.service.util.sendProfileLoaded
import java.util.UUID

/**
 * Runs in the root process. The runtime phase is published exclusively through
 * [RootTunStatePublisher] (`root_tun_state` single-writer rule); the main-process
 * `service_cache` phase mirror is written only by the main process (RootTunService),
 * never from here — two processes writing the same MMKV keys races the phase back.
 */
internal class RootTunRuntimeHost(
    private val service: RootTunRootService,
    internal val statePublisher: RootTunStatePublisher,
) : RuntimeHost {
    private var startedBroadcastSent = false
    private var lastRuntimeSpec: RuntimeSpec? = null

    override val context: Context = service
    private var _mode: RunMode = RunMode.Tun
    override val mode: RunMode get() = _mode

    // D-23：root 进程只写 root_tun_state 权威状态（statePublisher），绝不写主进程
    // service_cache 阶段镜像。旧实现 onStarting/onStarted/onStopped/reportFailure
    // 都调 StatusProvider.markRuntime*，与主进程 RootTunService.syncStatus 跨进程
    // 竞写同一 phase 槽（且 syncStatus 恒写 Tun 槽，Ebpf 模式槽位错位在主进程侧，
    // 见报告越界项）。clearLegacyStateFiles 主进程 RuntimeForegroundController 已调。
    override fun onStarting(spec: RuntimeSpec) {
        startedBroadcastSent = false
        lastRuntimeSpec = spec
        _mode = spec.runMode
        val current = statePublisher.snapshot()
        statePublisher.update(
            current.copy(
                state = RuntimePhase.Starting,
                running = true,
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                runtimeReady = false,
                controllerReady = true,
                startedAt =
                    if (current.state == RuntimePhase.Starting) {
                        current.startedAt ?: System.currentTimeMillis()
                    } else {
                        System.currentTimeMillis()
                    },
                staticPlanFingerprint = spec.staticPlanFingerprint,
                transportFingerprint = spec.transportFingerprint,
                overrideFingerprint = spec.effectiveFingerprint,
                profileFingerprint = spec.profileFingerprint,
                lastError = null,
            )
        )
    }

    override fun onStarted(spec: RuntimeSpec) {
        lastRuntimeSpec = spec
        _mode = spec.runMode
        val current = statePublisher.snapshot()
        if (current.state != RuntimePhase.Failed) {
            statePublisher.update(
                current.copy(
                    state = RuntimePhase.Running,
                    running = true,
                    profileUuid = spec.profileUuid,
                    profileName = spec.profileName,
                    runtimeReady = true,
                    controllerReady = true,
                    staticPlanFingerprint = spec.staticPlanFingerprint,
                    transportFingerprint = spec.transportFingerprint,
                    overrideFingerprint = spec.effectiveFingerprint,
                    profileFingerprint = spec.profileFingerprint,
                    lastError = null,
                )
            )
        }
        service.sendClashStarted()
        startedBroadcastSent = true
    }

    override fun onStopped(reason: String?) {
        val current = statePublisher.snapshot()
        // 失败态不被随后的 onStopped 抹成 Idle（reportFailure 已写 Failed+error）；
        // 其余情况补写 Idle，确保主进程镜像同步有据可依。
        if (current.state != RuntimePhase.Failed && current.state != RuntimePhase.Idle) {
            statePublisher.update(
                current.copy(
                    state = RuntimePhase.Idle,
                    running = false,
                    runtimeReady = false,
                    lastError = reason ?: current.lastError,
                )
            )
        }
        service.sendClashStopped(reason)
    }

    /** D-22：reload 成功后同步当前 spec，使后续 onSnapshotChanged 的指纹不滞后。 */
    internal fun noteSpec(spec: RuntimeSpec) {
        lastRuntimeSpec = spec
        _mode = spec.runMode
    }

    override fun onProfileLoaded(profileUuid: String) {
        service.sendProfileLoaded(UUID.fromString(profileUuid))
    }

    override fun onSnapshotChanged(snapshot: RuntimeSnapshot) {
        statePublisher.update(snapshot.toRootTunStatus(lastRuntimeSpec))
        if (snapshot.phase == RuntimePhase.Running && !startedBroadcastSent) {
            service.sendClashStarted()
            startedBroadcastSent = true
        }
    }

    override fun onLogReady(ready: Boolean) {
        val current = statePublisher.snapshot()
        statePublisher.update(
            current.copy(controllerReady = true, runtimeReady = ready || current.runtimeReady)
        )
    }

    override fun onLogItem(log: LogMessage) = Unit

    override fun reportFailure(error: String) {
        statePublisher.update(
            statePublisher
                .snapshot()
                .copy(
                    state = RuntimePhase.Failed,
                    running = false,
                    lastError = error,
                    runtimeReady = false,
                )
        )
        service.sendClashStopped(error)
    }

    private fun RuntimeSnapshot.toRootTunStatus(spec: RuntimeSpec?): RootTunStatus {
        val state =
            when (phase) {
                RuntimePhase.Idle -> RuntimePhase.Idle
                RuntimePhase.Starting -> RuntimePhase.Starting
                RuntimePhase.Running -> RuntimePhase.Running
                RuntimePhase.Stopping -> RuntimePhase.Stopping
                RuntimePhase.Failed -> RuntimePhase.Failed
            }
        return RootTunStatus(
            state = state,
            running = state.isActiveOrStopping,
            lastError = lastError,
            profileUuid = profileUuid,
            profileName = profileName,
            runtimeReady = phase == RuntimePhase.Running,
            controllerReady = true,
            startedAt = startedAt,
            staticPlanFingerprint = spec?.staticPlanFingerprint,
            transportFingerprint = spec?.transportFingerprint,
            overrideFingerprint = effectiveFingerprint ?: spec?.effectiveFingerprint,
            profileFingerprint = spec?.profileFingerprint,
        )
    }
}
