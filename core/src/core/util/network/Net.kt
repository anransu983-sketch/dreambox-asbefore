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

import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Parses `host:port`, `[ipv6]:port`, bare `ipv4` / `ipv6` (port defaults to 0),
 * and `hostname:port` into an [InetSocketAddress] **without any DNS lookup**.
 *
 * This runs on JNI callback threads (querySocketOwner), so it must never block
 * on name resolution: IP literals are decoded byte-by-byte, and a non-literal
 * hostname becomes an unresolved address (callers such as
 * ConnectivityManager.getConnectionOwnerUid will simply fail to match it).
 * An IPv6 zone id (`fe80::1%eth0`) is stripped, as the numeric address is what
 * owner lookup needs.
 *
 * @throws IllegalArgumentException on malformed input (empty host, bad port).
 *   Callers on the JNI boundary must catch this.
 */
fun parseInetSocketAddress(address: String): InetSocketAddress {
    val trimmed = address.trim()
    require(trimmed.isNotEmpty()) { "Empty socket address" }

    val host: String
    val port: Int
    when {
        trimmed.startsWith("[") -> {
            val close = trimmed.indexOf(']')
            require(close > 1) { "Malformed bracketed address: $address" }
            host = trimmed.substring(1, close)
            val rest = trimmed.substring(close + 1)
            port = when {
                rest.isEmpty() -> 0
                rest.startsWith(":") -> parsePort(rest.substring(1), address)
                else -> throw IllegalArgumentException("Malformed bracketed address: $address")
            }
        }
        // Bare IPv6 literal: several colons and no bracketed port part.
        trimmed.count { it == ':' } >= 2 -> {
            host = trimmed
            port = 0
        }
        else -> {
            val colon = trimmed.lastIndexOf(':')
            if (colon >= 0) {
                host = trimmed.substring(0, colon)
                port = parsePort(trimmed.substring(colon + 1), address)
            } else {
                host = trimmed
                port = 0
            }
        }
    }
    require(host.isNotEmpty()) { "Missing host in socket address: $address" }

    val literal = host.substringBefore('%')
    val bytes = parseIpv4(literal) ?: parseIpv6(literal)
    return if (bytes != null) {
        InetSocketAddress(InetAddress.getByAddress(bytes), port)
    } else {
        // Hostname (or otherwise non-literal): never resolve here.
        InetSocketAddress.createUnresolved(host, port)
    }
}

private fun parsePort(text: String, original: String): Int {
    val port = text.toIntOrNull()
        ?: throw IllegalArgumentException("Malformed port in socket address: $original")
    require(port in 0..65535) { "Port out of range in socket address: $original" }
    return port
}

/** Strict dotted-quad parser; returns null when [host] is not an IPv4 literal. */
private fun parseIpv4(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        // Reject leading zeros ("010.0.0.1") to avoid octal-style ambiguity.
        if (part.length > 1 && part[0] == '0') return null
        val value = part.toInt()
        if (value > 255) return null
        bytes[index] = value.toByte()
    }
    return bytes
}

/** IPv6 literal parser supporting `::` compression and a trailing IPv4 part. */
private fun parseIpv6(host: String): ByteArray? {
    if (':' !in host) return null
    val halves = host.split("::")
    if (halves.size > 2) return null

    fun parseGroups(text: String): List<Int>? {
        if (text.isEmpty()) return emptyList()
        val groups = mutableListOf<Int>()
        val parts = text.split(':')
        for ((index, part) in parts.withIndex()) {
            if (part.contains('.')) {
                // Embedded IPv4 is only valid as the final component.
                if (index != parts.lastIndex) return null
                val v4 = parseIpv4(part) ?: return null
                groups.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                groups.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
            } else {
                if (part.isEmpty() || part.length > 4) return null
                val value = part.toIntOrNull(16) ?: return null
                groups.add(value)
            }
        }
        return groups
    }

    val head = parseGroups(halves[0]) ?: return null
    val tail = if (halves.size == 2) parseGroups(halves[1]) ?: return null else emptyList()
    val groups: List<Int> = if (halves.size == 2) {
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        head + List(missing) { 0 } + tail
    } else {
        if (head.size != 8) return null
        head
    }
    val bytes = ByteArray(16)
    for ((index, group) in groups.withIndex()) {
        bytes[index * 2] = (group shr 8).toByte()
        bytes[index * 2 + 1] = group.toByte()
    }
    return bytes
}
