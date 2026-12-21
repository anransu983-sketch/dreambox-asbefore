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

package com.suanran.dreambox.runtime.service.session.transport

import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import timber.log.Timber

class RootTunTransport : RuntimeTransport {
    private val startupLogStore =
        RuntimeStartupLogStore(
            com.suanran.dreambox.core.Global.application,
            RuntimeStartupLogStore.Scope.ROOT_TUN,
        )

    override fun start(spec: RuntimeSpec) {
        when (spec.runMode) {
            RunMode.Tun -> {
                val config = spec.rootTunConfig ?: error("root tun config missing")
                startupLogStore.append("ROOT_TUN transport start: begin (TUN mode)")
                Clash.startRootTun(config)?.let { error(it) }
                startupLogStore.append("ROOT_TUN transport start: done (TUN mode)")
            }
            RunMode.Ebpf -> {
                startupLogStore.append("ROOT_TUN transport start: begin (eBPF mode)")
                val config = spec.rootTunConfig ?: error("eBPF profile config missing")
                Clash.startRootTun(config)?.let { error(it) }
                startupLogStore.append("ROOT_TUN transport start: done (eBPF mode)")
            }
            else -> error("RootTunTransport does not support ${spec.runMode}")
        }
    }

    override fun stop() {
        // 防御性措施：无论模式如何，停止所有可能的监听器；空操作无害。
        // 每个清理独立尝试：一个抛错不得跳过其余监听器（见 RuntimeTransport 契约）。
        runCatching { Clash.stopRootTun() }
            .onFailure { Timber.w(it, "stopRootTun failed during transport stop") }
        runCatching { Clash.stopHttp() }
            .onFailure { Timber.w(it, "stopHttp failed during transport stop") }
        runCatching { Clash.stopTun() }
            .onFailure { Timber.w(it, "stopTun failed during transport stop") }
    }
    // A-49: findMihomoPid removed — it had no callers in the repo, blocked on a root shell
    // with no timeout, and picked an arbitrary PID when several daemons existed. Reintroduce
    // only with a timeout and multi-instance handling if a caller appears.
}
