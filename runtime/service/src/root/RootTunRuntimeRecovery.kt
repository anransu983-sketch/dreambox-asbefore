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
import android.content.Intent
import android.os.DeadObjectException
import android.os.IInterface
import android.os.RemoteException
import android.os.TransactionTooLargeException
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.root.RootTunRuntimeRecoveryContract
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.android.RootTunService
import com.topjohnwu.superuser.ipc.RootService

object RootTunRuntimeRecovery : RootTunRuntimeRecoveryContract {
    private val bindingFailureMarkers =
        listOf("root tun binder is null", "root tun service returned null binding", "binding died")

    // D-24：通用 RemoteException 的连接失败消息特征。业务异常（ServiceSpecific /
    // TransactionTooLarge / 服务端抛错被封送）不带这些特征，不应触发整套恢复。
    private val connectionFailureMarkers =
        listOf(
            "died",
            "dead object",
            "binder has died",
            "remote process",
            "disconnected",
            "not alive",
            "broken pipe",
            "transaction failed",
        )

    override fun isBinderAlive(service: IInterface?): Boolean {
        val remote = service?.asBinder() ?: return false
        return remote.isBinderAlive && remote.pingBinder()
    }

    override fun isBinderConnectionFailure(error: Throwable): Boolean {
        val causes = generateSequence(error) { it.cause }.toList()
        // D-24：区分连接失败与业务异常。旧实现把所有 RemoteException 都算连接
        // 失败，服务端业务异常也触发 handleBinderGone 整套恢复（误抹 phase/误停服务）。
        if (causes.any { it is DeadObjectException }) return true
        if (
            causes.any {
                it.javaClass.name == "android.os.ServiceSpecificException" ||
                    it is TransactionTooLargeException
            }
        ) {
            return false
        }
        return causes.any { cause ->
            when (cause) {
                is RemoteException ->
                    connectionFailureMarkers.any { marker ->
                        cause.message?.contains(marker, ignoreCase = true) == true
                    }
                is IllegalStateException ->
                    bindingFailureMarkers.any { marker ->
                        cause.message?.contains(marker, ignoreCase = true) == true
                    }
                else -> false
            }
        }
    }

    override fun binderFailureReason(error: Throwable): String =
        generateSequence(error) { it.cause }
            .mapNotNull { cause -> cause.message?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull() ?: "RootTun IPC disconnected"

    override fun handleBinderGone(context: Context, reason: String?) {
        val appContext = context.appContextOrSelf
        val previous = RootTunStatusFlow.current(appContext)
        val hadRuntime = previous.state.isActiveOrStopping || previous.runtimeReady
        val message = reason?.takeIf { it.isNotBlank() } ?: previous.lastError

        if (hadRuntime || !message.isNullOrBlank()) {
            RootTunStatusFlow.markIdle(message)
        }

        // D-24：只清 root 模式（Tun/Ebpf）自己的 phase 槽并判模式。旧实现无条件
        // markRuntimeIdle(runningMode ?: Tun) + stop RootTunService，bind 重试路径
        // cachedBinder 判死时也会触发，可能误抹正在运行的 VpnService phase、
        // 误停前台服务。持久化槽位模式为 VpnService 时 queryRuntimePhase(Tun/Ebpf)
        // 均为 Idle，不清任何槽。
        val rootModes = listOf(RunMode.Tun, RunMode.Ebpf)
        val activeRootModes =
            rootModes.filter { StatusProvider.queryRuntimePhase(it).isNotIdle }
        activeRootModes.forEach { StatusProvider.markRuntimeIdle(it) }

        val rootSessionEvidence =
            hadRuntime ||
                activeRootModes.isNotEmpty() ||
                StatusProvider.runningMode?.let { it in rootModes } == true
        if (rootSessionEvidence) {
            runCatching { RootTunService.stop(appContext) }
            runCatching { RootService.stop(Intent(appContext, RootTunRootService::class.java)) }
        }

        if (!hadRuntime) return

        runCatching {
            appContext.sendBroadcast(
                Intent(Intents.actionClashStopped(appContext.packageName))
                    .setPackage(appContext.packageName)
                    .putExtra(Intents.EXTRA_STOP_REASON, message)
            )
        }
    }
}
