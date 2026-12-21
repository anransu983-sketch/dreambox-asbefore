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
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.tunnel.TunConfig
import com.suanran.dreambox.core.model.tunnel.TunDnsMode
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.runtime.api.root.rootTunEncode
import com.suanran.dreambox.runtime.service.config.LEGACY_INCLUDE_ANDROID_USERS
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.records.ImportedDao
import com.suanran.dreambox.runtime.service.records.ProfileStore
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class RootTunConfigFactory(
    private val context: Context,
    private val store: ServiceStore = ServiceStore(),
) {
    private val packageResolver = RootTunPackageResolver(context, store)
    private val startupLogStore =
        RuntimeStartupLogStore(context, RuntimeStartupLogStore.Scope.ROOT_TUN)

    data class StaticRootTunPlan(
        val fingerprint: String,
        val ifName: String,
        val mtu: Int,
        val dnsHijack: List<String>,
        val autoRoute: Boolean,
        val strictRoute: Boolean,
        val autoRedirect: Boolean,
        val includeUid: List<Int>,
        val excludeUid: List<Int>,
        val includeAndroidUser: List<Int>,
        val routeAddress: List<String>,
        val routeExcludeAddress: List<String>,
        val dnsMode: TunDnsMode,
        val fakeIpRange: String?,
        val fakeIpRange6: String?,
        val allowIpv6: Boolean,
        val missingPackages: Set<String>,
        /** Isolation-bound apps present (or binding store corrupt): safe geometry forced. */
        val isolationActive: Boolean = false,
        val missingBoundPackages: Set<String> = emptySet(),
        /** Non-silent leak tradeoffs kept from user settings (D-30), for the startup log. */
        val warnings: List<String> = emptyList(),
    )

    data class DynamicRootTunOverrides(
        val transportFingerprint: String,
        val profileFingerprint: String,
    )

    data class Result(
        val profileUuid: UUID,
        val profileName: String,
        val profileDir: File,
        val staticPlan: StaticRootTunPlan,
        val dynamicOverrides: DynamicRootTunOverrides,
        val config: TunConfig,
    )

    /**
     * Builds the RootTun spec. [log] receives the startup trace; callers in the root process pass
     * the ROOT_TUN store's append (single writer), while main-process query paths pass a no-op so
     * they never write to / truncate `root_tun_startup.log`.
     */
    fun create(log: (String) -> Unit = {}): Result {
        val startedAt = System.currentTimeMillis()
        log(formatProfilesStoreLine())

        log("ROOT_TUN factory: resolve active profile")
        val activeProfile = store.activeProfile ?: error("No active profile selected")
        val imported =
            ImportedDao.queryByUUID(activeProfile)
                ?: error("Active profile metadata not found: $activeProfile")
        val profileDir = context.importedDir.resolve(imported.uuid.toString())
        log("ROOT_TUN factory: activeProfile=${imported.uuid} name=${imported.name}")

        val staticPlanResolveAt = System.currentTimeMillis()
        log("ROOT_TUN factory: resolve static transport plan")
        val staticPlan = resolveStaticPlan()
        val staticPlanResolveCost = System.currentTimeMillis() - staticPlanResolveAt
        log("ROOT_TUN factory: static transport plan done ${staticPlanResolveCost}ms")

        val stack = firstNonBlank(store.tunStackMode) ?: "system"
        val allowIpv6 = staticPlan.allowIpv6
        // C-10: normalize once here so every consumer of this config — the
        // TunOverride YAML (via overrideDocument, which re-normalizes
        // idempotently), RootTunTransport, the transport fingerprint — sees
        // the same clamped/cleaned geometry instead of the raw settings.
        val config =
            TunConfig(
                ifName = staticPlan.ifName,
                mtu = staticPlan.mtu,
                stack = stack,
                inet4Address = listOf(INET4),
                inet6Address = if (allowIpv6) listOf(INET6) else emptyList(),
                dnsHijack = staticPlan.dnsHijack,
                autoRoute = staticPlan.autoRoute,
                strictRoute = staticPlan.strictRoute,
                autoRedirect = staticPlan.autoRedirect,
                includeUid = staticPlan.includeUid,
                excludeUid = staticPlan.excludeUid,
                includeAndroidUser = staticPlan.includeAndroidUser,
                routeAddress = staticPlan.routeAddress,
                routeExcludeAddress = staticPlan.routeExcludeAddress,
                dnsMode = staticPlan.dnsMode,
                fakeIpRange = staticPlan.fakeIpRange,
                fakeIpRange6 = staticPlan.fakeIpRange6,
                allowIpv6 = allowIpv6,
                debugLogPath = startupLogStore.path(),
            ).normalized()
        val transportFingerprint = buildTransportFingerprint(config)
        val dynamicOverrides =
            DynamicRootTunOverrides(
                transportFingerprint = transportFingerprint,
                profileFingerprint = buildProfileFingerprint(imported.uuid, profileDir),
            )
        log("ROOT_TUN factory: derived TunConfig transportFingerprint=$transportFingerprint")

        log(
            "ROOT_TUN factory: timings staticPlan=${staticPlanResolveCost}ms total=${System.currentTimeMillis() - startedAt}ms"
        )

        val summary = buildString {
            append("ROOT_TUN factory: includeUid=")
            append(config.includeUid.size)
            append(", excludeUid=")
            append(config.excludeUid)
            append(", dnsHijack=")
            append(config.dnsHijack)
            append(", routeAddress=")
            append(config.routeAddress.size)
            if (staticPlan.missingPackages.isNotEmpty()) {
                append(", missingPackages=")
                append(staticPlan.missingPackages)
            }
            if (staticPlan.missingBoundPackages.isNotEmpty()) {
                append(", missingBoundPackages=")
                append(staticPlan.missingBoundPackages)
            }
            append(", isolationActive=")
            append(staticPlan.isolationActive)
            append(", allowIpv6=")
            append(staticPlan.allowIpv6)
            append(", autoRoute=")
            append(staticPlan.autoRoute)
            append(", strictRoute=")
            append(staticPlan.strictRoute)
        }
        log(summary)
        staticPlan.warnings.forEach { warning -> log("ROOT_TUN factory: WARNING $warning") }
        log("ROOT_TUN factory: config=" + rootTunEncode(config))

        return Result(
            profileUuid = imported.uuid,
            profileName = imported.name,
            profileDir = profileDir,
            staticPlan = staticPlan,
            dynamicOverrides = dynamicOverrides,
            config = config,
        )
    }

    private fun resolveStaticPlan(): StaticRootTunPlan {
        // D-28: the UID plan is resolved on every create() and folded into the
        // fingerprint. The old cache key contained only package names/switches,
        // so an app reinstall (new UID), a newly installed selected/bound app,
        // or a changed binding set kept serving the stale includeUid until some
        // unrelated setting changed. Resolving first costs a package query per
        // spec creation (RootPackageShell caches its own shell query); the
        // process cache below now only dedupes identical plans.
        val uidPlan = packageResolver.resolve()
        val bindings = AppBindingStore.load(context.filesDir).filter { it.enabled }
        // Corrupt binding store reads as "no bindings"; never let that disable
        // the isolation geometry below (resolver already captures all apps).
        val isolationActive = bindings.isNotEmpty() || uidPlan.corruptBindings
        val dnsMode = store.tunDnsMode
        val warnings = mutableListOf<String>()

        // D-30: user-visible defaults keep their product semantics when no
        // isolation binding is active (allowIpv6=false, bypassPrivate=true,
        // strictRoute=false stay as the user set them), but each leak tradeoff
        // is surfaced as a warning instead of passing silently. While
        // isolation is active the safe value is forced: a bound app must not
        // be able to leave except through the tun, whatever the toggles say.
        val captureIpv6 = store.allowIpv6 || isolationActive
        if (!captureIpv6) {
            warnings +=
                "allowIpv6=false: IPv6 is not captured by RootTun and may bypass " +
                    "the tun (dns.ipv6 is off, direct IPv6 destinations still leak)"
        }
        val bypassPrivate = store.bypassPrivateNetwork && !isolationActive
        if (isolationActive && store.bypassPrivateNetwork) {
            warnings +=
                "isolation active: bypassPrivateNetwork forced off so bound apps " +
                    "cannot reach LAN/private DNS directly"
        } else if (bypassPrivate) {
            warnings +=
                "bypassPrivateNetwork=true: private/LAN destinations (incl. LAN DNS) " +
                    "bypass the tun by design"
        }
        val dnsHijack =
            if (store.dnsHijacking || isolationActive) {
                if (isolationActive && !store.dnsHijacking) {
                    warnings +=
                        "isolation active: dnsHijacking forced on so bound apps " +
                            "cannot resolve outside the tun"
                }
                defaultDnsHijack
            } else {
                warnings +=
                    "dnsHijacking=false: DNS follows ordinary UDP rules; a DIRECT " +
                        "rule or private-DNS bypass can leak queries"
                emptyList()
            }
        val autoRoute = store.rootTunAutoRoute || isolationActive
        if (isolationActive && !store.rootTunAutoRoute) {
            warnings += "isolation active: autoRoute forced on so bound apps are routed into the tun"
        } else if (!autoRoute) {
            warnings +=
                "autoRoute=false: RootTun installs no routes; capture depends on " +
                    "external routing and may not happen at all"
        }
        val strictRoute = store.rootTunStrictRoute || isolationActive
        if (isolationActive && !store.rootTunStrictRoute) {
            warnings +=
                "isolation active: strictRoute forced on (unreachable fallback " +
                    "instead of direct leak when the tun route is absent)"
        }
        if (isolationActive && !store.rootTunAutoRedirect) {
            // Not forced: auto-redirect needs iptables REDIRECT support and
            // forcing it can fail startup on devices without it; routed
            // capture still applies, but the tradeoff must not be silent.
            warnings +=
                "isolation active but autoRedirect=false: TCP capture relies on " +
                    "routing only, without the iptables redirect"
        }
        val userRouteExcludeAddress =
            store.rootTunRouteExcludeAddress.map(String::trim).filter(String::isNotEmpty)
        val routeExcludeAddress =
            if (isolationActive && userRouteExcludeAddress.isNotEmpty()) {
                warnings +=
                    "isolation active: routeExcludeAddress $userRouteExcludeAddress " +
                        "ignored so bound apps cannot bypass capture by destination"
                emptyList()
            } else {
                userRouteExcludeAddress
            }
        // A restrictive include-android-user list must not drop the Android
        // user a bound app lives in.
        val includeAndroidUser =
            resolveIncludeAndroidUser(store.rootTunIncludeAndroidUser).let { users ->
                if (!isolationActive || users.isEmpty()) {
                    users
                } else {
                    val boundUsers =
                        bindings
                            .flatMap { binding ->
                                binding.userIds.ifEmpty {
                                    listOf(context.applicationInfo.uid / ANDROID_USER_ID_DIVISOR)
                                }
                            }
                            .filter { it >= 0 }
                    (users + boundUsers).distinct().sorted()
                }
            }
        if (uidPlan.missingBoundPackages.isNotEmpty()) {
            warnings +=
                "isolation-bound packages unresolved and NOT captured: " +
                    uidPlan.missingBoundPackages
        }
        if (uidPlan.corruptBindings) {
            warnings +=
                "app-binding store corrupt: capturing all apps with isolation " +
                    "geometry until the binding file is repaired"
        }

        val planWithoutFingerprint =
            StaticRootTunPlan(
                fingerprint = "",
                ifName = firstNonBlank(store.rootTunIfName) ?: IF_NAME,
                mtu = store.rootTunMtu.coerceAtLeast(1),
                dnsHijack = dnsHijack,
                autoRoute = autoRoute,
                strictRoute = strictRoute,
                autoRedirect = store.rootTunAutoRedirect,
                includeUid = uidPlan.includeUid,
                excludeUid = uidPlan.excludeUid,
                includeAndroidUser = includeAndroidUser,
                routeAddress = if (bypassPrivate) resolveRouteAddress(captureIpv6) else emptyList(),
                routeExcludeAddress = routeExcludeAddress,
                dnsMode = dnsMode,
                fakeIpRange =
                    resolveFakeIpRange(
                        dnsMode,
                        store.rootTunFakeIpRange,
                        FAKE_IP_RANGE,
                    ),
                fakeIpRange6 =
                    resolveFakeIpRange(
                        dnsMode,
                        store.rootTunFakeIpRange6,
                        FAKE_IP_RANGE6,
                    ),
                allowIpv6 = captureIpv6,
                missingPackages = uidPlan.missingPackages,
                isolationActive = isolationActive,
                missingBoundPackages = uidPlan.missingBoundPackages,
                warnings = warnings,
            )
        val fingerprint =
            buildStaticPlanFingerprint(planWithoutFingerprint, uidPlan, bindings.map {
                it.packageName to it.userIds
            })
        val cached = cachedStaticPlan
        if (cached != null && cached.fingerprint == fingerprint) {
            return cached
        }
        val plan = planWithoutFingerprint.copy(fingerprint = fingerprint)
        cachedStaticPlan = plan
        return plan
    }

    /**
     * D-28: SHA-256 (was a 32-bit hashCode, where a collision silently reused
     * the wrong plan) over every plan field plus the inputs that produced it:
     * access-control mode/packages, the resolved package -> UID mapping, the
     * bound package set with its Android users, and the raw toggles. Any UID
     * remapping therefore changes the fingerprint.
     */
    private fun buildStaticPlanFingerprint(
        plan: StaticRootTunPlan,
        uidPlan: RootTunPackageResolver.Result,
        boundBindings: List<Pair<String, List<Int>>>,
    ): String =
        sha256Hex(
            buildList {
                add("mode=" + store.accessControlMode.name)
                add("selected=" + store.accessControlPackages.sorted().joinToString(","))
                add(
                    "packageUid=" +
                        uidPlan.packageUidMap.entries
                            .sortedBy { it.key }
                            .joinToString(",") { "${it.key}=${it.value}" },
                )
                add(
                    "bound=" +
                        boundBindings
                            .sortedBy { it.first }
                            .joinToString(",") { (pkg, users) ->
                                pkg + "@" + users.sorted().joinToString("/")
                            },
                )
                add("corruptBindings=" + uidPlan.corruptBindings)
                add("allowIpv6Setting=" + store.allowIpv6)
                add("bypassPrivateSetting=" + store.bypassPrivateNetwork)
                add("dnsHijackingSetting=" + store.dnsHijacking)
                add("stack=" + store.tunStackMode)
                add("ifName=" + plan.ifName)
                add("mtu=" + plan.mtu)
                add("dnsHijack=" + plan.dnsHijack.joinToString(","))
                add("autoRoute=" + plan.autoRoute)
                add("strictRoute=" + plan.strictRoute)
                add("autoRedirect=" + plan.autoRedirect)
                add("includeUid=" + plan.includeUid.joinToString(","))
                add("excludeUid=" + plan.excludeUid.joinToString(","))
                add("includeAndroidUser=" + plan.includeAndroidUser.joinToString(","))
                add("routeAddress=" + plan.routeAddress.joinToString(","))
                add("routeExcludeAddress=" + plan.routeExcludeAddress.joinToString(","))
                add("dnsMode=" + plan.dnsMode.name)
                add("fakeIpRange=" + plan.fakeIpRange.orEmpty())
                add("fakeIpRange6=" + plan.fakeIpRange6.orEmpty())
                add("allowIpv6=" + plan.allowIpv6)
                add("isolationActive=" + plan.isolationActive)
                add("missing=" + plan.missingPackages.sorted().joinToString(","))
                add("missingBound=" + plan.missingBoundPackages.sorted().joinToString(","))
            },
        )

    private fun buildTransportFingerprint(config: TunConfig): String =
        sha256Hex(
            listOf(
                config.ifName,
                config.mtu.toString(),
                config.stack,
                config.inet4Address.joinToString(","),
                config.inet6Address.joinToString(","),
                config.dnsMode.name,
                config.fakeIpRange.orEmpty(),
                config.fakeIpRange6.orEmpty(),
                config.allowIpv6.toString(),
                config.dnsHijack.joinToString(","),
                config.routeAddress.joinToString(","),
                config.routeExcludeAddress.joinToString(","),
                config.includeUid.joinToString(","),
                config.excludeUid.joinToString(","),
                config.excludeUidRange.joinToString(","),
                config.includeAndroidUser.joinToString(","),
                config.autoRoute.toString(),
                config.strictRoute.toString(),
                config.autoRedirect.toString(),
            ),
        )

    /**
     * D-28: content-based profile fingerprint. The old value was only the
     * newest mtime in the directory, so an in-place config edit that kept
     * mtimes (restore, touch -r, coarse timestamp granularity) was invisible.
     * Now: SHA-256 over the uuid, the sorted file inventory (relative path +
     * size) and file contents (config.yaml always; other files up to
     * [PROFILE_HASH_MAX_FILE_BYTES], larger ones contribute path+size+mtime).
     * Generated override files and runtime.yaml are excluded: they are
     * rewritten by materialize after this fingerprint is taken, so including
     * them would lag one generation and churn on every spec creation.
     */
    private fun buildProfileFingerprint(profileUuid: UUID, profileDir: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(text: String) {
            digest.update(text.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        update(profileUuid.toString())
        val files =
            if (profileDir.isDirectory) {
                profileDir
                    .walkTopDown()
                    .filter { it.isFile }
                    .filterNot { file ->
                        val name = file.name
                        name == "runtime.yaml" ||
                            name.contains(".tmp-") ||
                            (file.parentFile == profileDir &&
                                name.startsWith("__") &&
                                (name.endsWith(".yaml") || name.endsWith(".js")))
                    }
                    .sortedBy { it.relativeTo(profileDir).path }
                    .toList()
            } else {
                emptyList()
            }
        if (files.isEmpty()) {
            update("missing-profile-dir")
        }
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for (file in files) {
            val relative = file.relativeTo(profileDir).path
            update(relative)
            update(file.length().toString())
            val hashContent =
                relative == "config.yaml" || file.length() <= PROFILE_HASH_MAX_FILE_BYTES
            if (!hashContent) {
                update("mtime=" + file.lastModified())
                continue
            }
            val readOk =
                runCatching {
                        file.inputStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                digest.update(buffer, 0, read)
                            }
                        }
                    }
                    .isSuccess
            if (!readOk) {
                // Unreadable profile content must not fingerprint as if it
                // were the empty/known content: mark it distinctly.
                update("unreadable")
            }
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(parts: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { part ->
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun formatProfilesStoreLine(): String {
        val keyCount = runCatching { ProfileStore.countStoredKeys() }.getOrDefault(0)
        return "<MMKV_IO.cpp:133::loadFromFile> loaded [profiles] with $keyCount key-values"
    }

    /**
     * Maps the stored include-android-user list to the TunConfig field.
     * Legacy value [0, 10] is migrated to empty list (= all Android users), matching upstream semantics where empty means "all users".
     */
    private fun resolveIncludeAndroidUser(stored: List<Int>): List<Int> {
        val filtered = stored.filter { it >= 0 }.distinct().sorted()
        if (filtered == LEGACY_INCLUDE_ANDROID_USERS) {
            // Legacy migration: [0, 10] → empty (= all Android users)
            return emptyList()
        }
        return filtered // empty = all users; non-empty = specific users
    }

    /** Complement-of-private route set; caller decides whether bypass applies (D-30). */
    private fun resolveRouteAddress(allowIpv6: Boolean): List<String> {

        val values = buildList {
            addAll(
                context.resources.getStringArray(
                    com.suanran.dreambox.runtime.service.R.array.bypass_private_route
                )
            )
            if (allowIpv6) {
                addAll(
                    context.resources.getStringArray(
                        com.suanran.dreambox.runtime.service.R.array.bypass_private_route6
                    )
                )
            }
        }

        return values.map(String::trim).filter(String::isNotEmpty)
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun resolveFakeIpRange(
        dnsMode: TunDnsMode,
        value: String,
        fallback: String,
    ): String? {
        if (dnsMode != TunDnsMode.FakeIp) return null
        return firstNonBlank(value, fallback)
    }

    companion object {
        private const val IF_NAME = "FlyCat"
        private const val MTU = 1500
        private const val INET4 = "172.19.0.1/30"
        private const val INET6 = "fdfe:dcba:9876::1/126"
        private const val FAKE_IP_RANGE = "198.18.0.1/16"
        private const val FAKE_IP_RANGE6 = "fc00::/18"
        private val defaultDnsHijack = listOf("any:53", "tcp://any:53")
        private const val ANDROID_USER_ID_DIVISOR = 100_000
        private const val PROFILE_HASH_MAX_FILE_BYTES = 4L * 1024 * 1024

        @Volatile private var cachedStaticPlan: StaticRootTunPlan? = null
    }
}
