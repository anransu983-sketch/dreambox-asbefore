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
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.runtime.service.config.AccessControlMode
import com.suanran.dreambox.runtime.service.config.ServiceStore
import timber.log.Timber

internal class RootTunPackageResolver(
    private val context: Context,
    private val store: ServiceStore = ServiceStore(),
) {
    data class Result(
        val includeUid: List<Int>,
        val excludeUid: List<Int>,
        /** Selected + bound packages that could not be resolved to a UID. */
        val missingPackages: Set<String>,
        /** Subset of [missingPackages] that are isolation-bound (D-29: was silent). */
        val missingBoundPackages: Set<String> = emptySet(),
        /** Resolved package -> UID for selected/bound packages (D-28 fingerprint input). */
        val packageUidMap: Map<String, Int> = emptyMap(),
        /** Enabled isolation-bound packages considered by this resolution. */
        val boundPackages: Set<String> = emptySet(),
        /** Binding store unreadable: bound set unknown, capture-all fail-closed. */
        val corruptBindings: Boolean = false,
    )

    private data class PackageUidLookup(
        val packageUidMap: Map<String, Int>,
        val hasFullPackageAccess: Boolean,
    )

    fun resolve(): Result {
        val selfUid = context.applicationInfo.uid
        val selectedPackages =
            store.accessControlPackages.map(String::trim).filter(String::isNotEmpty).toSet()
        // Corrupt binding store: load() returns empty, which must not be read as
        // "no bindings" (AppBindingStore contract). The bound set is unknown, so
        // capture everything and let AppBindingOverride's all-REJECT script block
        // it, instead of letting bound apps bypass the tun entirely.
        val corruptBindings = AppBindingStore.hasCorruptPayload(context.filesDir)
        val bindings = AppBindingStore.load(context.filesDir).filter { it.enabled }
        // Isolation-bound apps are always captured, mirroring the VpnService path.
        val boundPackages = bindings.map { it.packageName }.toSet()
        val packageUidLookup =
            if (corruptBindings) {
                resolveFullPackageUidLookup(selectedPackages + boundPackages)
            } else {
                resolvePackageUidLookup(selectedPackages + boundPackages)
            }
        val packageUidMap = packageUidLookup.packageUidMap
        val allAppUid =
            packageUidMap.values
                .asSequence()
                .filter { it >= APP_UID_MIN }
                .filterNot { it == context.applicationInfo.uid }
                .toSortedSet()

        val selectedUid =
            selectedPackages
                .asSequence()
                .mapNotNull(packageUidMap::get)
                .filter { it >= APP_UID_MIN }
                .filterNot { it == context.applicationInfo.uid }
                .toSortedSet()

        // Per-binding resolution so a bound package that resolves through
        // AppBindingUids (other Android user / last-known appId) is not
        // reported missing, and one that resolves through neither source is.
        val boundUidByPackage: Map<String, List<Int>> =
            bindings
                .groupBy { it.packageName }
                .mapValues { (packageName, packageBindings) ->
                    (
                        listOfNotNull(packageUidMap[packageName]) +
                            packageBindings.flatMap { binding ->
                                com.suanran.dreambox.runtime.service.session.AppBindingUids
                                    .resolveUids(context, binding)
                            }
                        )
                        .filter { it >= APP_UID_MIN }
                        .filterNot { it == selfUid }
                        .distinct()
                        .sorted()
                }
        val boundUid = boundUidByPackage.values.flatten().toSortedSet()

        // D-29: bound packages that resolve to no UID were silently dropped
        // from capture. Surface them (log + Result -> factory summary). They
        // are not fatal here: root-shell/PM resolution failing for every user
        // normally means the package is uninstalled and cannot leak; if it is
        // installed but unresolvable the warning is the visible signal.
        val missingBoundPackages =
            boundPackages.filter { boundUidByPackage[it].isNullOrEmpty() }.toSortedSet()
        val missingSelectedPackages =
            selectedPackages.filterNot(packageUidMap::containsKey).toSortedSet()
        if (missingBoundPackages.isNotEmpty()) {
            Timber.w(
                "RootTunPackageResolver: isolation-bound packages unresolved, " +
                    "not captured: %s",
                missingBoundPackages,
            )
        }
        if (missingSelectedPackages.isNotEmpty()) {
            Timber.w(
                "RootTunPackageResolver: selected packages unresolved, " +
                    "not captured: %s",
                missingSelectedPackages,
            )
        }
        if (corruptBindings) {
            Timber.e(
                "RootTunPackageResolver: app-binding store corrupt; " +
                    "capturing all apps fail-closed until it is repaired",
            )
        }

        val mode = store.accessControlMode
        if (mode == AccessControlMode.AcceptAll || mode == AccessControlMode.RejectSelected) {
            check(packageUidLookup.hasFullPackageAccess) {
                "App list permission is required to compute all application UIDs"
            }
        }

        val intendedIncludeUid: List<Int> =
            when {
                // Unknown bound set: capture all apps. With full package
                // access that is the explicit all-app UID list; without it a
                // partial list would miss the unknown bound apps, so emit the
                // empty list, which mihomo treats as unlimited (capture-all,
                // never capture-none), with self still excluded below.
                corruptBindings ->
                    if (packageUidLookup.hasFullPackageAccess) {
                        allAppUid.toList()
                    } else {
                        emptyList()
                    }
                mode == AccessControlMode.AcceptAll -> allAppUid.toList()
                mode == AccessControlMode.AcceptSelected -> (selectedUid + boundUid).toList()
                mode == AccessControlMode.RejectSelected ->
                    (allAppUid - (selectedUid - boundUid)).toList()
                // Whitelist ourselves plus isolation-bound apps; nothing else
                // enters the tun. Self is the anchor that keeps include-uid
                // non-empty (see below), mirroring the VpnService allowlist.
                else -> (listOf(selfUid) + boundUid).distinct().sorted()
            }

        // D-29: an empty include-uid means "unlimited" to mihomo, the exact
        // opposite of AcceptSelected-with-nothing-selected or
        // RejectSelected-rejecting-everything. Anchor such plans on our own
        // UID (only we are captured, as in the VpnService path) instead of
        // silently capturing every app. AcceptAll/corrupt-bindings are the
        // only modes where empty really does mean capture-all.
        val includeUid =
            if (
                intendedIncludeUid.isEmpty() &&
                    !corruptBindings &&
                    mode != AccessControlMode.AcceptAll
            ) {
                Timber.w(
                    "RootTunPackageResolver: mode=%s resolved to no capturable " +
                        "UIDs; anchoring include-uid on self instead of capturing all apps",
                    mode,
                )
                listOf(selfUid)
            } else {
                intendedIncludeUid
            }

        // D-29: excludeUid always contained self while RejectAll (and the
        // empty-selection anchor above) also put self in includeUid, leaving
        // the outcome to unverified core include/exclude priority. Never emit
        // self on both sides: when self is an intended capture target it is
        // not excluded; otherwise it stays excluded so our own traffic does
        // not loop into the tun.
        val excludeUid = if (selfUid in includeUid) emptyList() else listOf(selfUid)

        return Result(
            includeUid = includeUid,
            excludeUid = excludeUid,
            missingPackages = (missingSelectedPackages + missingBoundPackages).toSortedSet(),
            missingBoundPackages = missingBoundPackages,
            packageUidMap =
                packageUidMap.filterKeys { it in selectedPackages || it in boundPackages },
            boundPackages = boundPackages,
            corruptBindings = corruptBindings,
        )
    }

    private fun resolvePackageUidLookup(selectedPackages: Set<String>): PackageUidLookup =
        when (store.accessControlMode) {
            AccessControlMode.AcceptAll,
            AccessControlMode.RejectSelected -> resolveFullPackageUidLookup(selectedPackages)
            AccessControlMode.AcceptSelected ->
                PackageUidLookup(
                    packageUidMap = resolveSelectedPackageUidMap(selectedPackages),
                    hasFullPackageAccess = false,
                )
            // RejectAll needs our own UID plus any isolation-bound UIDs; no full scan required.
            AccessControlMode.RejectAll ->
                PackageUidLookup(
                    packageUidMap =
                        resolveSelectedPackageUidMap(selectedPackages + context.packageName),
                    hasFullPackageAccess = false,
                )
        }

    private fun resolveFullPackageUidLookup(selectedPackages: Set<String>): PackageUidLookup {
        RootPackageShell.queryPackageUidMap()
            ?.takeIf { it.isNotEmpty() }
            ?.let { packageUidMap ->
                return PackageUidLookup(packageUidMap = packageUidMap, hasFullPackageAccess = true)
            }

        val fallback =
            PackageUidLookup(
                packageUidMap = resolveSelectedPackageUidMap(selectedPackages),
                hasFullPackageAccess = false,
            )

        if (!hasInstalledAppsPermission()) {
            return fallback
        }

        return runCatching {
                PackageUidLookup(
                    packageUidMap = installedPackageUidMap(),
                    hasFullPackageAccess = true,
                )
            }
            .getOrElse { error ->
                if (error is SecurityException) {
                    fallback
                } else {
                    throw error
                }
            }
    }

    private fun resolveSelectedPackageUidMap(packages: Set<String>): Map<String, Int> {
        if (packages.isEmpty()) return emptyMap()

        val resolved = linkedMapOf<String, Int>()
        packages.forEach { packageName ->
            resolvePackageUid(packageName)?.let { uid -> resolved[packageName] = uid }
        }

        val unresolved = packages - resolved.keys
        if (unresolved.isNotEmpty()) {
            RootPackageShell.queryPackageUidMap(unresolved)?.forEach { (packageName, uid) ->
                resolved[packageName] = uid
            }
        }

        return resolved
    }

    private fun resolvePackageUid(packageName: String): Int? {
        val packageInfo = runCatching { queryPackageInfo(packageName) }.getOrNull() ?: return null
        return packageInfo.applicationInfo?.uid
    }

    private fun queryPackageInfo(packageName: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(packageName, 0)
        }

    private fun installedPackageUidMap(): Map<String, Int> =
        installedPackages()
            .asSequence()
            .mapNotNull { packageInfo ->
                packageInfo.applicationInfo?.uid?.let { uid -> packageInfo.packageName to uid }
            }
            .toMap()

    private fun hasInstalledAppsPermission(): Boolean {
        val permission = MIUI_GET_INSTALLED_APPS_PERMISSION
        val permissionExists =
            runCatching {
                    context.packageManager.getPermissionInfo(permission, 0)
                    true
                }
                .getOrDefault(false)

        if (!permissionExists) {
            return true
        }

        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun installedPackages(): List<PackageInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") context.packageManager.getInstalledPackages(0)
        }

    private companion object {
        const val APP_UID_MIN = 10_000
        const val MIUI_GET_INSTALLED_APPS_PERMISSION = "com.android.permission.GET_INSTALLED_APPS"
    }
}
