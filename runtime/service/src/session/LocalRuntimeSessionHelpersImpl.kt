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
 * MERCHANTABILITY OR FITNESS FOR ANY PURPOSE. See the GNU Affero
 * General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service.session

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.runtime.api.constants.Intents.actionClashRequestStop
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.session.LocalRuntimeSessionHelpers
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.api.session.SpecMode
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.android.TunService
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.session.spec.CompiledConfigPipeline
import com.suanran.dreambox.runtime.service.session.spec.SessionRuntimeSpecFactory

/**
 * runtime:service-side implementation of [LocalRuntimeSessionHelpers].
 *
 * Delegates to the existing service-layer collaborators (ServiceStore,
 * SessionRuntimeSpecFactory, CompiledConfigPipeline, RuntimeProxyGroupResolver)
 * so that ClashGateway in runtime:client does not need to import any
 * runtime:service classes directly.
 */
class LocalRuntimeSessionHelpersImpl(context: Context) : LocalRuntimeSessionHelpers {
    private val store = ServiceStore()
    private val compiledConfigPipeline = CompiledConfigPipeline(context)
    private val proxyGroupResolver = RuntimeProxyGroupResolver(compiledConfigPipeline)
    private val runtimeSpecFactory = SessionRuntimeSpecFactory(context)

    override val serviceRunning: Boolean
        get() = StatusProvider.serviceRunning

    override val activeProfileUuid: String?
        get() = store.activeProfile?.toString()

    override fun resolveOverrideSpecs(profileUuid: String): List<OverrideSpec> {
        return compiledConfigPipeline.resolveOverrideSpecs(profileUuid)
    }

    override suspend fun previewTunRouteExcludeAddress(profileUuid: String): List<String> {
        val spec = runtimeSpecFactory.createTunSpec()
        return compiledConfigPipeline.previewTunRouteExcludeAddress(spec)
    }

    override suspend fun previewGroups(
        spec: RuntimeSpec,
        excludeNotSelectable: Boolean,
    ): List<ProxyGroup> {
        return compiledConfigPipeline.previewGroups(spec, excludeNotSelectable)
    }

    override suspend fun resolvedGroups(
        spec: RuntimeSpec,
        excludeNotSelectable: Boolean,
        enrichLive: Boolean,
    ): List<ProxyGroup> {
        return proxyGroupResolver.resolvedGroups(spec, excludeNotSelectable, enrichLive)
    }

    override suspend fun resolvedGroupNames(
        spec: RuntimeSpec,
        excludeNotSelectable: Boolean,
    ): List<String> {
        return proxyGroupResolver.resolvedGroupNames(spec, excludeNotSelectable)
    }

    override fun createSpec(mode: SpecMode): RuntimeSpec? {
        return runCatching {
            when (mode) {
                SpecMode.Tun -> runtimeSpecFactory.createTunSpec()
                SpecMode.RootTun -> runtimeSpecFactory.createRootTunSpec()
            }
        }.getOrNull()
    }

    override fun persistManualSelection(group: String, name: String) {
        if (!serviceRunning) return
        val profileUuid = store.activeProfile ?: return
        com.suanran.dreambox.runtime.service.records.SelectionDao
            .upsertManualSelection(profileUuid, group, name)
    }

    override fun persistForcePinnedSelection(group: String, name: String) {
        if (!serviceRunning) return
        val profileUuid = store.activeProfile ?: return
        val supportsPinned =
            runCatching {
                    val refreshed = com.suanran.dreambox.core.Clash.queryGroup(
                        group,
                        com.suanran.dreambox.core.model.proxy.ProxySort.Default,
                    )
                    refreshed.type == com.suanran.dreambox.core.model.proxy.Proxy.Type.URLTest ||
                        refreshed.type == com.suanran.dreambox.core.model.proxy.Proxy.Type.Fallback
                }
                .getOrDefault(false)
        com.suanran.dreambox.runtime.service.records.SelectionDao.persistForcePinnedSelection(
            profileUUID = profileUuid,
            proxyGroup = group,
            requestedNode = name,
            patched = true,
            supportsPinnedSelection = supportsPinned,
        )
    }

    override fun stopLocalServices(packageName: String) {
        val intent = ProxyServiceContracts
            .intentSelf(
                action = actionClashRequestStop(packageName),
                packageName = packageName,
            )
        runCatching {
            Global.application.let { app ->
                app.sendBroadcast(intent.setPackage(app.packageName))
            }
        }
        runCatching {
            Global.application.let { app ->
                app.stopService(Intent(app, TunService::class.java))
            }
        }
    }
}
