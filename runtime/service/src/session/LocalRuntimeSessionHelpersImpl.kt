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
import com.suanran.dreambox.runtime.service.android.IsolationGuardService
import com.suanran.dreambox.runtime.service.android.TunService
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.session.spec.CompiledConfigPipeline
import com.suanran.dreambox.runtime.service.session.spec.SessionRuntimeSpecFactory
import timber.log.Timber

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
        // The spec factory can only build for the active profile; previewing a different
        // profile would silently return the active profile's excludes (A-44). Refuse with
        // an empty result instead of misattributed data. (Building the spec still
        // materializes override files — a factory side effect outside this file.)
        val active = store.activeProfile?.toString()
        if (profileUuid != active) {
            Timber.w(
                "previewTunRouteExcludeAddress for non-active profile %s (active=%s), returning empty",
                profileUuid,
                active,
            )
            return emptyList()
        }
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
        // Interface returns nullable, so the cause cannot reach the caller; at least make
        // it diagnosable instead of an unexplained null (A-44).
        return runCatching {
                when (mode) {
                    SpecMode.Tun -> runtimeSpecFactory.createTunSpec()
                    SpecMode.RootTun -> runtimeSpecFactory.createRootTunSpec()
                }
            }
            .onFailure { Timber.e(it, "createSpec(%s) failed", mode) }
            .getOrNull()
    }

    // A-25 boundary: this helper cannot obtain the *running* session's profile UUID — no
    // such state is exposed to it (StatusProvider has serviceRunning/currentProfile-name,
    // ServiceStore has activeProfile; the running spec lives inside SessionRuntime, which
    // this class does not reference). Memory is therefore keyed by activeProfile, and the
    // guard below is verification against the live core: if the selection is not actually
    // in effect (patch failed, reload to another profile in flight, group absent), nothing
    // is recorded. Residual: active switched but core still on the old profile with an
    // identically named group/node selected — indistinguishable from here; fixing that
    // needs the running profile plumbed through LocalRuntimeSessionHelpers.
    override fun persistManualSelection(group: String, name: String) {
        if (!serviceRunning) return
        val profileUuid = store.activeProfile ?: return
        val refreshed =
            runCatching {
                    com.suanran.dreambox.core.Clash.queryGroup(
                        group,
                        com.suanran.dreambox.core.model.proxy.ProxySort.Default,
                    )
                }
                .onFailure { Timber.w(it, "persistManualSelection: queryGroup(%s) failed", group) }
                .getOrNull()
        if (refreshed == null || refreshed.now != name) {
            Timber.w(
                "persistManualSelection skipped: group=%s requested=%s actual=%s",
                group,
                name,
                refreshed?.now,
            )
            return
        }
        com.suanran.dreambox.runtime.service.records.SelectionDao
            .upsertManualSelection(profileUuid, group, name)
    }

    override fun persistForcePinnedSelection(group: String, name: String) {
        if (!serviceRunning) return
        val profileUuid = store.activeProfile ?: return
        val refreshed =
            runCatching {
                    com.suanran.dreambox.core.Clash.queryGroup(
                        group,
                        com.suanran.dreambox.core.model.proxy.ProxySort.Default,
                    )
                }
                .onFailure {
                    Timber.w(it, "persistForcePinnedSelection: queryGroup(%s) failed", group)
                }
                .getOrNull()
        val supportsPinned =
            refreshed != null &&
                (com.suanran.dreambox.core.model.proxy.Proxy.Type
                    .canonicalGroupType(refreshed.type) in
                    setOf(
                        com.suanran.dreambox.core.model.proxy.Proxy.Type.URLTest,
                        com.suanran.dreambox.core.model.proxy.Proxy.Type.Fallback,
                    ))
        // patched must reflect reality, not be hardcoded (A-25): the pin is in effect only
        // if the core reports it fixed/selected (or cleared, for an unpin). SelectionDao
        // treats patched=false as "keep existing memory", so a failed verification never
        // deletes a pin.
        val patched =
            refreshed != null &&
                if (name.isBlank()) {
                    refreshed.fixed.isBlank()
                } else {
                    refreshed.fixed == name || refreshed.now == name
                }
        if (!patched) {
            Timber.w(
                "persistForcePinnedSelection not verified: group=%s requested=%s now=%s fixed=%s",
                group,
                name,
                refreshed?.now,
                refreshed?.fixed,
            )
        }
        com.suanran.dreambox.runtime.service.records.SelectionDao.persistForcePinnedSelection(
            profileUUID = profileUuid,
            proxyGroup = group,
            requestedNode = name,
            patched = patched,
            supportsPinnedSelection = supportsPinned,
        )
    }

    override fun stopLocalServices(packageName: String) {
        val intent = ProxyServiceContracts
            .intentSelf(
                action = actionClashRequestStop(packageName),
                packageName = packageName,
            )
        val app = Global.application
        runCatching { app.sendBroadcast(intent.setPackage(app.packageName)) }
            .onFailure { Timber.w(it, "stopLocalServices: request-stop broadcast failed") }
        // Same isolation-guard refresh as RuntimeServiceLauncher.stop (A-44): pull the guard
        // up before the main TUN goes away so bound apps have no direct-connection window.
        IsolationGuardService.refresh(app)
        runCatching { app.stopService(Intent(app, TunService::class.java)) }
            .onFailure { Timber.w(it, "stopLocalServices: stopService(TunService) failed") }
        StatusProvider.clearTunStarting()
    }
}
