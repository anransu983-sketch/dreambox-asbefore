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

package com.suanran.dreambox.runtime.api.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunConfig
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import kotlinx.serialization.Serializable

// ── RuntimeSpec ─────────────────────────────────────────────────────────

@Serializable
data class RuntimeSpec(
    val owner: RuntimeOwner,
    val profileUuid: String,
    val profileName: String,
    val profileDir: String,
    val runtimeConfigPath: String = "",
    val ageSecretKey: String? = null,
    val overrideSpecs: List<OverrideSpec> = emptyList(),
    val runMode: RunMode = RunMode.VpnService,
    val skipRuntimePatches: Boolean = false,
    val rootTunConfig: TunConfig? = null,
    val staticPlanFingerprint: String = "",
    val transportFingerprint: String = "",
    val effectiveFingerprint: String = "",
    val profileFingerprint: String = "",
) {
    // B-53: data-class toString would print ageSecretKey (and local paths)
    // into any log/crash report that interpolates a spec. Redact secrets;
    // keep only non-sensitive identity/fingerprint fields.
    override fun toString(): String =
        "RuntimeSpec(owner=$owner, profileUuid=$profileUuid, profileName=$profileName, " +
            "profileDir=<redacted>, runtimeConfigPath=<redacted>, " +
            "ageSecretKey=${if (ageSecretKey.isNullOrBlank()) "null" else "<redacted>"}, " +
            "overrideSpecs=${overrideSpecs.size}, runMode=$runMode, " +
            "skipRuntimePatches=$skipRuntimePatches, rootTunConfig=${rootTunConfig != null}, " +
            "staticPlanFingerprint=$staticPlanFingerprint, " +
            "transportFingerprint=$transportFingerprint, " +
            "effectiveFingerprint=$effectiveFingerprint, " +
            "profileFingerprint=$profileFingerprint)"
}

// ── SpecMode ────────────────────────────────────────────────────────────

enum class SpecMode {
    Tun,
    RootTun,
}

// ── LocalRuntimeSessionHelpers ──────────────────────────────────────────

/**
 * Delegates the local (non-remote, non-root) runtime session helpers that
 * ClashGateway uses for in-process proxy-group resolution and config preview.
 *
 * Implementations live in runtime:service; ClashGateway in runtime:client
 * consumes this interface via [com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry].
 */
interface LocalRuntimeSessionHelpers {
    val serviceRunning: Boolean
    val activeProfileUuid: String?
    fun resolveOverrideSpecs(profileUuid: String): List<OverrideSpec>
    suspend fun previewTunRouteExcludeAddress(profileUuid: String): List<String>
    suspend fun previewGroups(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<ProxyGroup>
    suspend fun resolvedGroups(spec: RuntimeSpec, excludeNotSelectable: Boolean, enrichLive: Boolean = true): List<ProxyGroup>
    suspend fun resolvedGroupNames(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<String>
    fun createSpec(mode: SpecMode): RuntimeSpec?
    fun stopLocalServices(packageName: String)

    /**
     * 本地直调内核点选成功后落手动记忆（1.220）：本地路径此前只调
     * Bridge.nativePatchSelector、从不写 SelectionDao，切配置回来选择就被缓存盖掉。
     * 与 SessionRuntime.patchSelector 同口径：点上才记，点不上不删记忆。
     */
    fun persistManualSelection(group: String, name: String)
    fun persistForcePinnedSelection(group: String, name: String)
}
