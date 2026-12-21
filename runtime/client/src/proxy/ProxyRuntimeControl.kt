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

package com.suanran.dreambox.runtime.client

import android.content.Context
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.contract.toRuntimeTargetMode
import com.suanran.dreambox.runtime.client.root.RootTunController

internal class ProxyRuntimeControl(
    context: Context,
    private val clashRequestStopAction: () -> String,
) {
    private val appContext = context.appContextOrSelf

    suspend fun start(owner: RuntimeOwner, mode: RunMode) {
        when (owner) {
            RuntimeOwner.LocalTun ->
                RuntimeContractResolver.localRuntimeService.start(
                    context = appContext,
                    mode = mode.toRuntimeTargetMode(),
                    source = ProxyServiceContracts.SOURCE_UI,
                )

            RuntimeOwner.RootTun -> {
                RuntimeContractResolver.rootAccessSupport.requireRootTunAccess(appContext)
                val result = RootTunController.start(appContext, mode)
                if (!result.success) {
                    error(result.error ?: "RootTun start failed")
                }
            }

            // B-13: Remote/None 不是可启动的本地运行时，不假报成功。
            RuntimeOwner.RemoteController ->
                error("RemoteController cannot be started via ProxyRuntimeControl")
            RuntimeOwner.None -> error("No runtime owner to start")
        }
    }

    suspend fun stop(owner: RuntimeOwner) {
        when (owner) {
            RuntimeOwner.LocalTun -> RuntimeContractResolver.localRuntimeService.stop(
                context = appContext,
                clashRequestStopAction = clashRequestStopAction(),
            )

            RuntimeOwner.RootTun -> {
                val result = RootTunController.stop(appContext)
                if (!result.success) {
                    error(result.error ?: "RootTun stop failed")
                }
            }

            RuntimeOwner.RemoteController,
            RuntimeOwner.None -> Unit
        }
    }
}
