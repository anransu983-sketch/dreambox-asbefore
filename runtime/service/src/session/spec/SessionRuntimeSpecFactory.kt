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

package com.suanran.dreambox.runtime.service.session.spec

import android.content.Context
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.profile.Imported
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.model.tunnel.TunConfig
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.runtime.api.contract.RuntimeOwner
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.config.AccessControlMode
import com.suanran.dreambox.runtime.service.config.LEGACY_INCLUDE_ANDROID_USERS
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.records.ImportedDao
import com.suanran.dreambox.runtime.service.root.EbpfOverride
import com.suanran.dreambox.runtime.service.root.RootTunConfigFactory
import com.suanran.dreambox.runtime.service.session.AppBindingOverride
import com.suanran.dreambox.runtime.service.session.ChainGroupOverride
import com.suanran.dreambox.runtime.service.session.DelayTuningOverride
import com.suanran.dreambox.runtime.service.session.ExternalControllerOverride
import com.suanran.dreambox.runtime.service.session.GlobalUaOverride
import com.suanran.dreambox.runtime.service.session.NodeFilterOverride
import com.suanran.dreambox.runtime.service.session.TempRuleOverride
import com.suanran.dreambox.runtime.service.session.transport.TunOverride
import java.io.File
import java.security.MessageDigest

class SessionRuntimeSpecFactory(
    context: Context,
    private val store: ServiceStore = ServiceStore(),
) {
    private val context: Context = context.appContextOrSelf
    private val compiledConfigPipeline = CompiledConfigPipeline(this.context)

    fun createTunSpec(): RuntimeSpec = createLocalSpec()

    private fun createLocalSpec(): RuntimeSpec {
        val profile = requireActiveProfile()
        val profileDir = context.importedDir.resolve(profile.uuid.toString())
        val disableAllUserOverrides = store.disableAllOverride
        val runMode = RunMode.VpnService
        // Building a spec materializes the whole override file set as a side effect (A-17):
        // hold the materialize lock so a concurrent native compile never reads a
        // mixed-generation set and two spec creations never interleave their writes.
        return OverrideFileLock.withMaterializeLock {
            val userOverrides =
                if (disableAllUserOverrides) {
                    emptyList()
                } else {
                    compiledConfigPipeline.resolveOverrideSpecs(profile.uuid.toString())
                }
            val overrideSpecs =
                listOf(delayTuningOverrideSpec(profileDir)) + userOverrides + GlobalUaOverride.materialize(profileDir) +
                    listOfNotNull(
                        NodeFilterOverride.materialize(profileDir),
                        ChainGroupOverride.materialize(context.filesDir, profileDir),
                        AppBindingOverride.materialize(context.filesDir, profileDir, store.allowIpv6),
                        TempRuleOverride.materialize(context.filesDir, profileDir),
                        ExternalControllerOverride.materialize(profileDir),
                    )
            val ageSecretKey = normalizeAgeSecretKey(profile.ageSecretKey)
            RuntimeSpec(
                owner = RuntimeOwner.LocalTun,
                profileUuid = profile.uuid.toString(),
                profileName = profile.name,
                profileDir = profileDir.absolutePath,
                runtimeConfigPath = profileDir.resolve("runtime.yaml").absolutePath,
                ageSecretKey = ageSecretKey,
                overrideSpecs = overrideSpecs,
                runMode = runMode,
                skipRuntimePatches = disableAllUserOverrides,
                effectiveFingerprint =
                    buildEffectiveFingerprint(profile.uuid.toString(), overrideSpecs, ageSecretKey, disableAllUserOverrides),
                profileFingerprint = buildProfileFingerprint(profile.uuid.toString()),
            )
        }
    }

    fun createRootTunSpec(log: (String) -> Unit = {}): RuntimeSpec {
        val rootResult = RootTunConfigFactory(context).create(log)
        val profile =
            ImportedDao.queryByUUID(rootResult.profileUuid)
                ?: error("Root tun profile metadata not found: ${rootResult.profileUuid}")
        // A-51: materialize into exactly the directory the spec points at. They are the same
        // by construction today; if that ever changes, fail loudly instead of writing override
        // files the compile chain (and the isolation guard) never reads.
        val profileDir = requireConsistentProfileDir(rootResult)
        val disableAllUserOverrides = store.disableAllOverride
        val skipModePatches = disableAllUserOverrides
        return OverrideFileLock.withMaterializeLock {
            val userOverrides =
                if (disableAllUserOverrides) {
                    emptyList()
                } else {
                    compiledConfigPipeline.resolveOverrideSpecs(rootResult.profileUuid.toString())
                }
            val modeOverrides =
                if (!skipModePatches) {
                    userOverrides + TunOverride.materialize(rootResult.config, profileDir)
                } else {
                    userOverrides
                }
            val overrideSpecs =
                listOf(delayTuningOverrideSpec(profileDir)) + modeOverrides + GlobalUaOverride.materialize(profileDir) +
                    listOfNotNull(
                        NodeFilterOverride.materialize(profileDir),
                        ChainGroupOverride.materialize(context.filesDir, profileDir),
                        AppBindingOverride.materialize(context.filesDir, profileDir, store.allowIpv6),
                        TempRuleOverride.materialize(context.filesDir, profileDir),
                        ExternalControllerOverride.materialize(profileDir),
                    )
            val ageSecretKey = normalizeAgeSecretKey(profile.ageSecretKey)
            RuntimeSpec(
                owner = RuntimeOwner.RootTun,
                profileUuid = rootResult.profileUuid.toString(),
                profileName = rootResult.profileName,
                profileDir = profileDir.absolutePath,
                runtimeConfigPath = profileDir.resolve("runtime.yaml").absolutePath,
                ageSecretKey = ageSecretKey,
                overrideSpecs = overrideSpecs,
                runMode = RunMode.Tun,
                skipRuntimePatches = skipModePatches,
                rootTunConfig = rootResult.config,
                staticPlanFingerprint = rootResult.staticPlan.fingerprint,
                transportFingerprint = rootResult.dynamicOverrides.transportFingerprint,
                effectiveFingerprint =
                    buildEffectiveFingerprint(
                        rootResult.profileUuid.toString(),
                        overrideSpecs,
                        ageSecretKey,
                        skipModePatches,
                    ),
                profileFingerprint = rootResult.dynamicOverrides.profileFingerprint,
            )
        }
    }

    /** Creates a spec for eBPF mode. Uses the active profile with eBPF override (tun disabled, mixed-port 7890). */
    fun createEbpfSpec(log: (String) -> Unit = {}): RuntimeSpec {
        val rootResult = RootTunConfigFactory(context).create(log)
        val profile =
            ImportedDao.queryByUUID(rootResult.profileUuid)
                ?: error("eBPF profile metadata not found: ${rootResult.profileUuid}")
        val profileDir = requireConsistentProfileDir(rootResult)
        val disableAllUserOverrides = store.disableAllOverride
        // A-51: disable-all must take effect in eBPF mode too, as in local/root modes: user
        // overrides are dropped and broad runtime patches are skipped. The eBPF override itself
        // (tun disabled + cgroup listener) is transport, not a user override, and stays; the
        // built-in safety overrides stay as they do in the other modes.
        val skipRuntimePatches = disableAllUserOverrides
        // eBPF模式：始终注入本地 cgroup listener；可选 CN bypass 覆写
        val uidPolicy = resolveEbpfUidPolicy()
        return OverrideFileLock.withMaterializeLock {
            val userOverrides =
                if (disableAllUserOverrides) {
                    emptyList()
                } else {
                    compiledConfigPipeline.resolveOverrideSpecs(rootResult.profileUuid.toString())
                }
            val ebpfOverride =
                EbpfOverride.materialize(
                    EbpfOverride.Config(
                        bypassCn = store.ebpfBypassCn,
                        includeUid = if (uidPolicy.mode == 1) uidPolicy.uids else emptyList(),
                        excludeUid = if (uidPolicy.mode == 2) uidPolicy.uids else emptyList(),
                    ),
                    profileDir,
                    log,
                )
            val modeOverrides = userOverrides + ebpfOverride
            // eBPF keeps the profile authoritative — skip GlobalUaOverride.
            val overrideSpecs =
                listOf(delayTuningOverrideSpec(profileDir)) + modeOverrides +
                    listOfNotNull(
                        NodeFilterOverride.materialize(profileDir),
                        ChainGroupOverride.materialize(context.filesDir, profileDir),
                        AppBindingOverride.materialize(context.filesDir, profileDir, store.allowIpv6),
                        TempRuleOverride.materialize(context.filesDir, profileDir),
                        ExternalControllerOverride.materialize(profileDir),
                    )
            val ageSecretKey = normalizeAgeSecretKey(profile.ageSecretKey)
            RuntimeSpec(
                owner = RuntimeOwner.RootTun,
                profileUuid = rootResult.profileUuid.toString(),
                profileName = rootResult.profileName,
                profileDir = profileDir.absolutePath,
                runtimeConfigPath = profileDir.resolve("runtime.yaml").absolutePath,
                ageSecretKey = ageSecretKey,
                overrideSpecs = overrideSpecs,
                runMode = RunMode.Ebpf,
                skipRuntimePatches = skipRuntimePatches,
                rootTunConfig = rootResult.config, // eBPF reuses the profile config; transport applies EbpfOverride on top
                staticPlanFingerprint = rootResult.staticPlan.fingerprint,
                transportFingerprint = rootResult.dynamicOverrides.transportFingerprint,
                effectiveFingerprint =
                    buildEffectiveFingerprint(
                        rootResult.profileUuid.toString(),
                        overrideSpecs,
                        ageSecretKey,
                        skipRuntimePatches = skipRuntimePatches,
                    ),
                profileFingerprint = rootResult.dynamicOverrides.profileFingerprint,
            )
        }
    }

    /**
     * The single profile directory for root/eBPF specs: override files are materialized here and
     * the spec points here. ChainGroupOverride derives the active profile uuid from the directory
     * name, so the directory must be `importedDir/<uuid>`; anything else is a programming error
     * and must fail loudly rather than silently scoping chains/bindings to the wrong profile.
     */
    private fun requireConsistentProfileDir(rootResult: RootTunConfigFactory.Result): File {
        val expected = context.importedDir.resolve(rootResult.profileUuid.toString())
        check(rootResult.profileDir.canonicalFile == expected.canonicalFile) {
            "Root profile dir mismatch: spec dir=${rootResult.profileDir} expected=$expected"
        }
        return rootResult.profileDir
    }

    /** Native eBPF policy uses the same package-to-UID resolution as Root Tun. */
    fun resolveEbpfUidPolicy(): EbpfUidPolicy {
        val access = resolveTunAccessControl()
        // D-29 (eBPF side): an empty include-uid means "unlimited" to mihomo
        // (EbpfOverride omits the key), the exact opposite of
        // AcceptSelected-with-nothing-selected. Anchor include mode on our
        // own UID — always, mirroring the VpnService allowlist which adds
        // self unconditionally — so the list is never empty and our own
        // traffic keeps a path through the core instead of being cut off
        // when only selected apps are intercepted. AcceptAll (mode 0) and
        // RejectSelected (mode 2, self already exempt from the denylist in
        // resolveTunAccessControl) already intercept self; adding an
        // include list there would narrow them to self-only.
        val self = context.applicationInfo.uid
        val anchoredIncludeUid = (access.includeUid + self).distinct().sorted()
        return when (store.accessControlMode) {
            AccessControlMode.AcceptAll -> EbpfUidPolicy(mode = 0, uids = emptyList())
            AccessControlMode.AcceptSelected -> EbpfUidPolicy(mode = 1, uids = anchoredIncludeUid)
            AccessControlMode.RejectSelected -> EbpfUidPolicy(mode = 2, uids = access.excludeUid)
            AccessControlMode.RejectAll -> EbpfUidPolicy(mode = 1, uids = anchoredIncludeUid)
        }
    }

    data class EbpfUidPolicy(
        val mode: Int,
        val uids: List<Int>,
    )

    private fun buildTunConfig(): TunConfig {
        val access = resolveTunAccessControl()
        return TunConfig(
            ifName = store.rootTunIfName,
            mtu = store.rootTunMtu,
            stack = store.tunStackMode,
            autoRoute = store.rootTunAutoRoute,
            strictRoute = store.rootTunStrictRoute,
            autoRedirect = store.rootTunAutoRedirect,
            includeUid = access.includeUid,
            excludeUid = access.excludeUid,
            includeAndroidUser = access.includeAndroidUser,
            routeExcludeAddress = store.rootTunRouteExcludeAddress,
            dnsMode = store.tunDnsMode,
            fakeIpRange = store.rootTunFakeIpRange,
            fakeIpRange6 = store.rootTunFakeIpRange6,
            allowIpv6 = store.allowIpv6,
        ).normalized()
    }

    private fun resolveTunAccessControl(): TunAccessControl {
        val self = context.applicationInfo.uid
        val selectedPackages =
            store.accessControlPackages.map(String::trim).filter(String::isNotEmpty).toSet()
        val selectedUid =
            selectedPackages
                .mapNotNull { pkg -> resolvePackageUid(pkg) }
                .filter { it != self }
                .distinct()
                .sorted()
        // Isolation-bound apps are always captured: access control must not exclude a bound
        // app from the tun and silently turn its binding into a direct-connection leak.
        val boundUid =
            com.suanran.dreambox.runtime.service.session.AppBindingUids
                .resolveBoundUids(context, AppBindingStore.load(context.filesDir))
                .filter { it != self }
                .distinct()
                .sorted()
        val allUsers = resolveIncludeAndroidUsers()
        return when (store.accessControlMode) {
            AccessControlMode.AcceptAll -> TunAccessControl(includeAndroidUser = allUsers)
            AccessControlMode.AcceptSelected ->
                TunAccessControl(includeUid = (selectedUid + boundUid).distinct().sorted())
            AccessControlMode.RejectSelected ->
                TunAccessControl(
                    excludeUid = selectedUid.filterNot { it in boundUid },
                    includeAndroidUser = allUsers,
                )
            // Whitelist ourselves plus isolation-bound apps; no other app is routed into the tun.
            AccessControlMode.RejectAll ->
                TunAccessControl(includeUid = (listOf(self) + boundUid).distinct().sorted())
        }
    }

    /**
     * Empty list means "all Android users": TunOverride emits include-android-user as an explicit
     * empty list (C-10, clearing any subscription residual) and sing-tun does not install per-user
     * ExcludeUID ranges for it (mihomo-side `[]` semantics still to verify on device).
     * The old hard-coded default [0, 10] only kept owner + work-profile traffic and silently dropped every other multi-user profile.
     */
    private fun resolveIncludeAndroidUsers(): List<Int> {
        val users = store.rootTunIncludeAndroidUser
        if (users == LEGACY_INCLUDE_ANDROID_USERS) {
            store.rootTunIncludeAndroidUser = emptyList()
            return emptyList()
        }
        return users
    }

    private fun resolvePackageUid(pkg: String): Int? = runCatching {
        context.packageManager.getPackageInfo(pkg, 0).applicationInfo?.uid
    }.getOrNull()

    private data class TunAccessControl(
        val includeUid: List<Int> = emptyList(),
        val excludeUid: List<Int> = emptyList(),
        val includeAndroidUser: List<Int> = emptyList(),
    )

    private fun delayTuningOverrideSpec(profileDir: File) =
        DelayTuningOverride.materialize(profileDir, store.unifiedDelay, store.tcpConcurrent)

    private fun requireActiveProfile(): Imported {
        val profileId = store.activeProfile ?: error("No active profile selected")
        return ImportedDao.queryByUUID(profileId)
            ?: error("Active profile metadata not found: $profileId")
    }

    private fun buildProfileFingerprint(profileUuid: String): String {
        val dir = context.importedDir.resolve(profileUuid)
        return sha256 {
            update(profileUuid.toByteArray())
            // Content only (A-27): the directory mtime changes on every spec creation because
            // materialize rewrites override files into it, which would bust every cache keyed
            // on this fingerprint even when nothing actually changed.
            updateFile(dir.resolve("config.yaml"))
        }
    }

    private fun buildEffectiveFingerprint(
        profileUuid: String,
        overrideSpecs: List<OverrideSpec>,
        ageSecretKey: String?,
        skipRuntimePatches: Boolean,
    ): String {
        val profileDir = context.importedDir.resolve(profileUuid)
        val metadataFile = context.filesDir.resolve("overrides/metadata.yaml")
        return sha256 {
            update(profileUuid.toByteArray())
            updateAgeSecretKeyDigest(ageSecretKey)
            update("skip-runtime-patches:$skipRuntimePatches".toByteArray())
            updateFile(profileDir.resolve("config.yaml"))
            updateFile(metadataFile)
            overrideSpecs.forEach { overrideSpec ->
                update(overrideSpec.path.toByteArray())
                update(overrideSpec.ext.toByteArray())
                updateFile(File(overrideSpec.path))
            }
        }
    }

    private fun MessageDigest.updateAgeSecretKeyDigest(ageSecretKey: String?) {
        update("age-secret-key:".toByteArray())
        update((ageSecretKey?.let(::sha256String) ?: "none").toByteArray())
    }

    private inline fun sha256(block: MessageDigest.() -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.block()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun MessageDigest.updateFile(file: File) {
        if (!file.exists()) {
            update("missing:${file.absolutePath}".toByteArray())
            return
        }
        // Stream path + size + content without loading the whole file into a byte[]. No mtime
        // (A-27): materialize rewrites override files on every spec creation, so an mtime term
        // made the effective fingerprint change every time and the group caches never hit.
        // Identical content now yields an identical fingerprint.
        update(file.absolutePath.toByteArray())
        update(file.length().toString().toByteArray())
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                update(buffer, 0, read)
            }
        }
    }

    private fun normalizeAgeSecretKey(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private fun sha256String(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
