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
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.ConnectionOverviewSnapshot
import com.suanran.dreambox.core.model.ConnectionSnapshot
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.proxy.ProxySort
import com.suanran.dreambox.runtime.api.root.RootTunOperationResult
import com.suanran.dreambox.runtime.api.root.RootTunStartRequest
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.root.rootTunDecode
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.runtime.service.android.IsolationGuardService
import com.suanran.dreambox.runtime.service.android.RootTunService
import com.suanran.dreambox.service.root.IRootTunService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object RootTunServiceBridge {
    private val binding = RootTunBinding.shared

    /**
     * D-20：query-if-running。无 root 进程时返回 [fallback]，绝不经 bind
     * 把已停的 root 进程拉起（通知轮询/流量查询曾可复活空转孤儿）。
     */
    private suspend fun <T> queryCall(
        context: Context,
        fallback: () -> T,
        block: (IRootTunService) -> T,
    ): T = binding.queryCall(context, fallback, block)

    private suspend fun bind(context: Context): IRootTunService = binding.bind(context)

    private suspend fun disconnect(): Boolean = binding.disconnect()

    suspend fun start(
        context: Context,
        mode: com.suanran.dreambox.core.model.tunnel.RunMode =
            com.suanran.dreambox.core.model.tunnel.RunMode.Tun,
    ): RootTunOperationResult {
        val appContext = context.appContextOrSelf
        val effectiveMode =
            if (
                mode == com.suanran.dreambox.core.model.tunnel.RunMode.Ebpf &&
                    !com.suanran.dreambox.core.kernel.KernelManager.isEbpfKernelActive(appContext)
            ) {
                com.suanran.dreambox.core.model.tunnel.RunMode.Tun
            } else {
                mode
            }
        val request = RootTunStartRequest(source = "service.bridge.start", mode = effectiveMode)
        val result =
            withContext(Dispatchers.IO) {
                val service = bind(context)
                val resultJson = service.startRootTun(rootTunEncode(request))
                rootTunDecode<RootTunOperationResult>(resultJson)
            }
        if (result.success) {
            // RootTun 已起：停残留主 VPN 与隔离守护，避免 VPN 接口残留（常驻链不撤销）。
            runCatching { com.suanran.dreambox.core.Clash.stopTun() }
            runCatching {
                com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher.stop(
                    appContext,
                    com.suanran.dreambox.core.model.tunnel.RunMode.VpnService,
                )
            }
            IsolationGuardService.stop(appContext)
            RootTunService.start(appContext)
        }
        return result
    }

    suspend fun stop(context: Context): RootTunOperationResult {
        // D-19：binder 失败不等于已停止。旧实现 onBinderFailure 返回
        // success=true，且 disconnect 因 binder 已被 invalidate 置 null
        // 早返回不杀进程，root TUN 成孤儿继续捕获全流量。现：binder 失败
        // 先记失败，再无条件 disconnect（binder null 也杀进程并确认），
        // 只有进程确认已死才报 success。
        var binderError: String? = null
        val result =
            try {
                // queryCall 而非 remoteCall：无 root 进程时不拉起一个再停；
                // fallback（无进程/binder 失败）统一由下面 disconnect 杀+确认。
                queryCall(
                    context = context,
                    fallback = {
                        binderError = "RootTun stop via disconnect (no live binder)"
                        RootTunOperationResult(success = false, error = binderError)
                    },
                ) { service ->
                    val resultJson = service.stopRootTun()
                    rootTunDecode<RootTunOperationResult>(resultJson)
                }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                binderError = error.message ?: error.javaClass.simpleName
                RootTunOperationResult(success = false, error = binderError)
            }
        val processStopped = disconnect()
        return when {
            processStopped && result.success -> result
            processStopped ->
                // stopRootTun 报错/binder 瞬断，但进程已被杀并确认死亡：
                // 停止目标达成，如实以成功上报（错误信息保留在 error 供日志）。
                RootTunOperationResult(success = true, error = result.error ?: binderError)
            else ->
                RootTunOperationResult(
                    success = false,
                    error =
                        result.error
                            ?: binderError
                            ?: "RootTun root process still alive after stop",
                )
        }
    }

    // D-20：以下 query* 全部 query-if-running，无进程返回未运行/空，不拉起。
    suspend fun queryStatus(context: Context): RootTunStatus =
        queryCall(context, fallback = { RootTunStatus() }) { service ->
            val statusJson = service.queryStatus()
            rootTunDecode<RootTunStatus>(statusJson)
        }

    suspend fun queryTrafficNow(context: Context): Long =
        queryCall(context, fallback = { 0L }) { service -> service.queryTrafficNow() }

    suspend fun queryTrafficTotal(context: Context): Long =
        queryCall(context, fallback = { 0L }) { service -> service.queryTrafficTotal() }

    suspend fun queryProxyGroupNames(
        context: Context,
        excludeNotSelectable: Boolean = false,
    ): List<String> =
        queryCall(context, fallback = { emptyList() }) { service ->
            rootTunDecode<List<String>>(service.queryProxyGroupNamesJson(excludeNotSelectable))
        }

    suspend fun queryProxyGroup(
        context: Context,
        name: String,
        sort: ProxySort = ProxySort.Default,
    ): ProxyGroup? =
        queryCall(context, fallback = { null }) { service ->
            service.queryProxyGroupJson(name, sort.name)?.let {
                rootTunDecode<ProxyGroup>(it)
            }
        }

    suspend fun queryAllProxyGroups(
        context: Context,
        excludeNotSelectable: Boolean = false,
    ): List<ProxyGroup> =
        queryCall(context, fallback = { emptyList() }) { service ->
            rootTunDecode<List<ProxyGroup>>(service.queryAllProxyGroupsJson(excludeNotSelectable))
        }

    suspend fun queryConnections(context: Context): ConnectionSnapshot =
        queryCall(context, fallback = { ConnectionSnapshot() }) { service ->
            rootTunDecode<ConnectionSnapshot>(service.queryConnectionsJson())
        }

    suspend fun queryConnectionsOverview(context: Context): ConnectionOverviewSnapshot =
        queryCall(context, fallback = { ConnectionOverviewSnapshot() }) { service ->
            rootTunDecode<ConnectionOverviewSnapshot>(service.queryConnectionsOverviewJson())
        }

    // close* 不是纯 query，但无进程时同样不应拉起进程再关连接：走 queryCall。
    suspend fun closeConnection(context: Context, id: String): Boolean =
        queryCall(context, fallback = { false }) { service -> service.closeConnection(id) }

    suspend fun closeAllConnections(context: Context) {
        queryCall(context, fallback = { Unit }) { service -> service.closeAllConnections() }
    }

}
