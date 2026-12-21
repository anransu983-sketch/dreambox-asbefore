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

import android.app.PendingIntent
import android.content.Intent
import android.net.IpPrefix
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.suanran.dreambox.core.Clash.startHttp
import com.suanran.dreambox.core.Clash.startTun
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.core.Clash.stopHttp
import com.suanran.dreambox.core.Clash.stopTun
import com.suanran.dreambox.core.util.network.parseInetSocketAddress
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.R
import com.suanran.dreambox.runtime.service.config.AccessControlMode
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.config.SocketOwnerResolver
import com.suanran.dreambox.runtime.service.session.spec.CompiledTunPackages
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.util.buildIncludedRoutesFromExcludedCidrs
import com.suanran.dreambox.runtime.service.util.parseCIDR
import java.net.InetAddress
import java.security.SecureRandom
import timber.log.Timber

class VpnTunTransport(
    private val vpnService: VpnService,
    private val store: ServiceStore = ServiceStore(),
) : RuntimeTransport {
    private val random = SecureRandom()
    private val startupLogStore =
        RuntimeStartupLogStore(vpnService, RuntimeStartupLogStore.Scope.LOCAL_TUN)
    private val ownerResolver = SocketOwnerResolver(vpnService)

    override fun start(spec: RuntimeSpec) {
        startupLogStore.append("LOCAL_TUN transport start: begin")
        // 应用隔离启用时 TUN 仍捕获 IPv6 且不允许绕过 VPN：否则绑定应用的 v6 流量会直连泄漏。
        // 非绑定应用不因此改变 IPv6 策略：用户关 IPv6 时，AppBindingOverride 在绑定规则后
        // 放 IP-CIDR6 REJECT，让非绑定 v6 立即回落 IPv4，不再卡在捕获的 v6 路径上。
        val boundPackages =
            AppBindingStore.load(vpnService.filesDir)
                .filter { it.enabled }
                .map { it.packageName }
                .toSet()
        val isolationActive = boundPackages.isNotEmpty()
        val ipv6Enabled = store.allowIpv6 || isolationActive
        // A-32: configureHttpProxy starts the HTTP listener before establish(); if anything
        // after that fails (establish rejected, startTun native failure) the listener and a
        // detached TUN fd must be released here, not left for an upper-layer rollback that
        // may not run on every path.
        var detachedFd: Int? = null
        try {
            val device =
                with(vpnService.Builder()) {
                    val explicitRouteExcludes =
                        store.tunRouteExcludeAddress.map(String::trim).filter(String::isNotEmpty)
                    val hasExplicitRouteExcludes = explicitRouteExcludes.isNotEmpty()

                    addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)
                    if (ipv6Enabled) {
                        addAddress(TUN_GATEWAY6, TUN_SUBNET_PREFIX6)
                    }

                    configureRoutes(explicitRouteExcludes, ipv6Enabled)
                    configurePerAppRouting(boundPackages)

                    setBlocking(false)
                    setMtu(TUN_MTU)
                    setSession("FlyCat")
                    addDnsServer(TUN_DNS)
                    if (ipv6Enabled) {
                        addDnsServer(TUN_DNS6)
                    }
                    setConfigureIntent(
                        PendingIntent.getActivity(
                            vpnService,
                            R.id.nf_vpn_status,
                            Intent()
                                .setComponent(Components.PROXY_SHEET_ACTIVITY)
                                .addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                                ),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    )

                    if (Build.VERSION.SDK_INT >= 29) {
                        setMetered(false)
                    }

                    // 隔离启用时不设系统 HTTP 代理：代理入站的进程识别不可靠，绑定应用的流量
                    // 必须走 TUN 入站才能命中 PROCESS-NAME 规则。
                    if (!isolationActive) {
                        configureHttpProxy(hasExplicitRouteExcludes)
                    }

                    if (store.allowBypass && !isolationActive) {
                        allowBypass()
                    }

                    TunDevice(
                        fd =
                            (establish()?.detachFd() ?: error("Establish VPN rejected by system"))
                                .also { detachedFd = it },
                        stack = store.tunStackMode,
                        gateway =
                            "$TUN_GATEWAY/$TUN_SUBNET_PREFIX" +
                                if (ipv6Enabled) ",$TUN_GATEWAY6/$TUN_SUBNET_PREFIX6" else "",
                        portal = TUN_PORTAL + if (ipv6Enabled) ",$TUN_PORTAL6" else "",
                        dns =
                            if (store.dnsHijacking) {
                                NET_ANY
                            } else {
                                (TUN_DNS + if (ipv6Enabled) ",$TUN_DNS6" else "")
                            },
                    )
                }

            startTun(
                fd = device.fd,
                stack = device.stack,
                gateway = device.gateway,
                portal = device.portal,
                dns = device.dns,
                markSocket = vpnService::protect,
                querySocketOwner = ownerResolver::queryOwner,
            )
            // Native side owns the fd from here; a later failure must not close it under it.
            detachedFd = null
            startupLogStore.append("LOCAL_TUN transport start: done")
        } catch (error: Throwable) {
            detachedFd?.let { fd ->
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    .onFailure { Timber.w(it, "closing detached TUN fd after failed start") }
            }
            runCatching { stopHttp() }
                .onFailure { Timber.w(it, "stopHttp after failed transport start") }
            runCatching { stopTun() }
                .onFailure { Timber.w(it, "stopTun after failed transport start") }
            throw error
        }
    }

    /**
     * Route table: explicit config route excludes win (native excludeRoute on API 33+, computed
     * included routes below), then the private-network bypass list, otherwise route everything.
     */
    private fun VpnService.Builder.configureRoutes(
        explicitRouteExcludes: List<String>,
        ipv6Enabled: Boolean,
    ) {
        val hasExplicitRouteExcludes = explicitRouteExcludes.isNotEmpty()
        val canUseExcludeRoute = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val includedRoutes =
            if (hasExplicitRouteExcludes && !canUseExcludeRoute) {
                buildIncludedRoutesFromExcludedCidrs(
                    cidrs = explicitRouteExcludes,
                    includeIpv6 = ipv6Enabled,
                )
            } else {
                null
            }

        if (hasExplicitRouteExcludes && canUseExcludeRoute) {
            addRoute(NET_ANY, 0)
            if (ipv6Enabled) {
                addRoute(NET_ANY6, 0)
            }
            parseValidCidrs(explicitRouteExcludes, "tun route exclude").forEach {
                runCatching {
                    excludeRoute(IpPrefix(InetAddress.getByName(it.ip), it.prefix))
                }.onFailure { error ->
                    // A silently dropped exclude captures traffic the user asked to bypass.
                    Timber.w(error, "excludeRoute failed for %s/%d", it.ip, it.prefix)
                    startupLogStore.append(
                        "LOCAL_TUN excludeRoute failed: ${it.ip}/${it.prefix} ${error.message}"
                    )
                }
            }
            addRoute(TUN_DNS, 32)
            if (ipv6Enabled) {
                addRoute(TUN_DNS6, 128)
            }
        } else if (includedRoutes != null) {
            includedRoutes.ipv4.forEach { addRoute(it.ip, it.prefix) }
            if (ipv6Enabled) {
                includedRoutes.ipv6.forEach { addRoute(it.ip, it.prefix) }
            }
            addRoute(TUN_DNS, 32)
            if (ipv6Enabled) {
                addRoute(TUN_DNS6, 128)
            }
        } else if (store.bypassPrivateNetwork) {
            parseValidCidrs(
                    vpnService.resources.getStringArray(R.array.bypass_private_route).toList(),
                    "bypass_private_route",
                )
                .forEach { addRoute(it.ip, it.prefix) }
            if (ipv6Enabled) {
                parseValidCidrs(
                        vpnService.resources.getStringArray(R.array.bypass_private_route6).toList(),
                        "bypass_private_route6",
                    )
                    .forEach { addRoute(it.ip, it.prefix) }
            }
            addRoute(TUN_DNS, 32)
            if (ipv6Enabled) {
                addRoute(TUN_DNS6, 128)
            }
        } else {
            addRoute(NET_ANY, 0)
            if (ipv6Enabled) {
                addRoute(NET_ANY6, 0)
            }
        }
    }

    /**
     * A-33: one malformed CIDR must not abort the whole start with an error that does not name
     * the entry (parseCIDR throws bare), nor vanish silently like the runCatching paths did.
     * Invalid entries are skipped and logged by value; valid ones still apply.
     */
    private fun parseValidCidrs(cidrs: List<String>, label: String) =
        cidrs.mapNotNull { cidr ->
            val parsed = runCatching { parseCIDR(cidr.trim()) }.getOrNull()
            val valid =
                parsed != null &&
                    if (parsed.ip.contains(':')) {
                        parsed.prefix in 0..128 &&
                            parsed.ip.all {
                                it.isDigit() ||
                                    it in 'a'..'f' ||
                                    it in 'A'..'F' ||
                                    it == ':' ||
                                    it == '.'
                            }
                    } else {
                        parsed.prefix in 0..32 &&
                            parsed.ip.split('.').let { parts ->
                                parts.size == 4 &&
                                    parts.all {
                                        it.toIntOrNull()?.let { octet -> octet in 0..255 } == true
                                    }
                            }
                    }
            if (!valid) {
                Timber.w("Skipping invalid CIDR in %s: %s", label, cidr)
                startupLogStore.append("LOCAL_TUN invalid CIDR skipped ($label): $cidr")
                null
            } else {
                parsed
            }
        }

    /**
     * Per-app routing: UI access control merged with the compiled config's
     * `tun.include-package` / `tun.exclude-package` ([CompiledTunPackages], published by
     * compileAndLoad which runs before transport start), with one override: app-isolation
     * bound packages are always captured. A binding is an explicit "this app must never leave
     * except through its node" decision, so neither access control nor config package lists
     * may silently exclude the app from the VPN and turn the binding into a direct leak.
     *
     * Merge rules: a non-empty compiled include list is an allowlist restriction (intersected
     * with the UI selection, bound/self always added); compiled excludes are removed from any
     * allowlist / added to any denylist (bound/self exempt). RejectAll is the user's most
     * restrictive UI choice and is not widened by a compiled include list.
     */
    private fun VpnService.Builder.configurePerAppRouting(boundPackages: Set<String>) {
        val self = vpnService.packageName
        // A-31：include/exclude 必须取同一次 snapshot 成对读，分开读可能
        // 配到两次编译的列表。
        val compiledSnapshot = CompiledTunPackages.snapshot()
        val compiledInclude =
            compiledSnapshot.includePackages.map(String::trim).filter(String::isNotEmpty).toSet()
        val compiledExclude =
            compiledSnapshot.excludePackages.map(String::trim).filter(String::isNotEmpty).toSet()
        startupLogStore.append(
            "LOCAL_TUN per-app routing: ui mode=${store.accessControlMode}" +
                " packages=${store.accessControlPackages.size}" +
                " bound=${boundPackages.size}" +
                " compiledInclude=${compiledInclude.size}" +
                " compiledExclude=${compiledExclude.size}"
        )

        // null allowlist = capture everything except the denylist.
        var allowlist: Set<String>? = null
        var denylist: Set<String> = emptySet()
        when (store.accessControlMode) {
            AccessControlMode.AcceptSelected ->
                allowlist = store.accessControlPackages.toSet()
            AccessControlMode.RejectSelected ->
                denylist = store.accessControlPackages.toSet()
            AccessControlMode.AcceptAll -> Unit
            // RejectAll: only the VPN service itself and isolation-bound apps route through VPN.
            AccessControlMode.RejectAll -> allowlist = emptySet()
        }
        if (compiledInclude.isNotEmpty() && store.accessControlMode != AccessControlMode.RejectAll) {
            allowlist =
                (allowlist?.intersect(compiledInclude) ?: compiledInclude) - denylist
            denylist = emptySet()
        }
        if (allowlist != null) {
            allowlist = (allowlist - compiledExclude) + boundPackages + self
        } else {
            denylist = (denylist + compiledExclude) - boundPackages - self
        }

        if (allowlist != null) {
            var added = 0
            val failedBound = mutableListOf<String>()
            allowlist.forEach { pkg ->
                runCatching { addAllowedApplication(pkg) }
                    .onSuccess { added++ }
                    .onFailure { error ->
                        Timber.w(error, "addAllowedApplication failed for %s", pkg)
                        startupLogStore.append("LOCAL_TUN addAllowedApplication failed: $pkg")
                        // An uninstalled bound package cannot leak; an installed one that
                        // cannot be captured (e.g. other user profile) would.
                        if (
                            pkg in boundPackages &&
                                runCatching {
                                        vpnService.packageManager.getPackageUid(pkg, 0)
                                    }
                                    .isSuccess
                        ) {
                            failedBound += pkg
                        }
                    }
            }
            // A-33 fail-closed: an allowlist where nothing could be added would leave the
            // Builder with no allowed list, which Android treats as "capture every app" —
            // the exact opposite of the user's selection. A bound package that cannot be
            // captured would leak direct. Both must fail the start, not silently proceed.
            check(added > 0) {
                "Per-app routing: no allowed application could be added " +
                    "(intended=${allowlist.size}); refusing to capture all apps"
            }
            check(failedBound.isEmpty()) {
                "Per-app routing: isolation-bound packages could not be captured: $failedBound"
            }
        } else {
            denylist.forEach { pkg ->
                runCatching { addDisallowedApplication(pkg) }
                    .onFailure { error ->
                        Timber.w(error, "addDisallowedApplication failed for %s", pkg)
                        startupLogStore.append("LOCAL_TUN addDisallowedApplication failed: $pkg")
                    }
            }
        }
    }

    private fun VpnService.Builder.configureHttpProxy(hasExplicitRouteExcludes: Boolean) {
        if (Build.VERSION.SDK_INT >= 29 && store.systemProxy) {
            listenHttp()?.let {
                setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        it.address.hostAddress,
                        it.port,
                        httpProxyBlackList +
                            if (store.bypassPrivateNetwork || hasExplicitRouteExcludes) {
                                httpProxyLocalList
                            } else {
                                emptyList()
                            },
                    )
                )
            }
        }
    }

    override fun stop() {
        // Independent cleanups: stopHttp throwing must not skip stopTun (A-32).
        runCatching { stopHttp() }
            .onFailure { Timber.w(it, "stopHttp failed during transport stop") }
        runCatching { stopTun() }
            .onFailure { Timber.w(it, "stopTun failed during transport stop") }
    }

    override fun onNetworkChanged() {
        vpnService.setUnderlyingNetworks(null)
    }

    private fun listenHttp(): java.net.InetSocketAddress? {
        val r = { 1 + random.nextInt(199) }
        val listenAt = "127.${r()}.${r()}.${r()}:0"
        val address = startHttp(listenAt)
        return address?.let(::parseInetSocketAddress)
    }

    private data class TunDevice(
        val fd: Int,
        val stack: String,
        val gateway: String,
        val portal: String,
        val dns: String,
    )

    private companion object {
        private const val TUN_MTU = 9000
        private const val TUN_SUBNET_PREFIX = 30
        private const val TUN_GATEWAY = "172.19.0.1"
        private const val TUN_SUBNET_PREFIX6 = 126
        private const val TUN_GATEWAY6 = "fdfe:dcba:9876::1"
        private const val TUN_PORTAL = "172.19.0.2"
        private const val TUN_PORTAL6 = "fdfe:dcba:9876::2"
        private const val TUN_DNS = TUN_PORTAL
        private const val TUN_DNS6 = TUN_PORTAL6
        private const val NET_ANY = "0.0.0.0"
        private const val NET_ANY6 = "::"

        private val httpProxyLocalList =
            listOf(
                "localhost",
                "*.local",
                "127.*",
                "10.*",
                "172.16.*",
                "172.17.*",
                "172.18.*",
                "172.19.*",
                "172.2*",
                "172.30.*",
                "172.31.*",
                "192.168.*",
            )
        private val httpProxyBlackList =
            listOf(
                "*.linksys.com",
                "*.linksyssmartwifi.com",
                "*.mijia.tech",
            )
    }
}
