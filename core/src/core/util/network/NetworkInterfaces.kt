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

package com.suanran.dreambox.core.util.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

object NetworkInterfaces {
    // VPN/TUN-style interfaces whose address is the tunnel gateway, not the
    // device's LAN address (e.g. mihomo TUN 172.19.0.1 on tun0).
    private val TUNNEL_PREFIXES = listOf("tun", "tap", "ppp", "utun", "wg", "ipsec", "vpn")

    /**
     * The device's LAN IPv4 address, or null when none is available.
     * Loopback, link-local (169.254/16), multicast and tunnel interfaces are
     * excluded; private (site-local) addresses on physical interfaces are
     * preferred over public ones.
     */
    suspend fun getLocalIpAddress(): String? =
        withContext(Dispatchers.IO) {
            try {
                val candidates = mutableListOf<Pair<Int, String>>()
                val interfaces = NetworkInterface.getNetworkInterfaces()
                for (networkInterface in interfaces) {
                    if (!networkInterface.isUp || networkInterface.isLoopback) continue
                    if (networkInterface.isVirtual) continue
                    val name = networkInterface.name.orEmpty().lowercase()
                    if (TUNNEL_PREFIXES.any { name.startsWith(it) }) continue
                    for (address in networkInterface.inetAddresses) {
                        if (address !is Inet4Address) continue
                        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
                            address.isAnyLocalAddress || address.isMulticastAddress
                        ) continue
                        val hostAddress = address.hostAddress ?: continue
                        // Prefer site-local (LAN) over public; wlan/eth over others.
                        var score = if (address.isSiteLocalAddress) 0 else 2
                        if (name.startsWith("wlan") || name.startsWith("eth") ||
                            name.startsWith("en") || name.startsWith("ap")
                        ) score -= 1
                        candidates += score to hostAddress
                    }
                }
                candidates.minByOrNull { it.first }?.second
            } catch (error: SocketException) {
                Timber.w(error, "Failed to get local IP address")
                null
            } catch (error: SecurityException) {
                Timber.w(error, "Failed to get local IP address")
                null
            }
        }
}
