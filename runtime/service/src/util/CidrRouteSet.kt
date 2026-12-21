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

@file:Suppress("TYPE_MISMATCH_BASED_ON_JAVA_ANNOTATIONS")

package com.suanran.dreambox.runtime.service.util

import java.math.BigInteger
import java.net.InetAddress
import kotlin.math.max
import timber.log.Timber

data class IncludedRouteSet(
    val ipv4: List<IPNet>,
    val ipv6: List<IPNet>,
)

fun buildIncludedRoutesFromExcludedCidrs(
    cidrs: List<String>,
    includeIpv6: Boolean,
): IncludedRouteSet {
    val parsed = cidrs.mapNotNull(::parseIpCidrOrNull)
    if (cidrs.isNotEmpty() && parsed.isEmpty()) {
        // D-44: every exclude entry was invalid (each logged above). Falling
        // back to "route everything into the TUN" is the fail-closed choice
        // for isolation: returning no routes would send traffic direct.
        Timber.w("All %d excluded CIDRs invalid; routing everything via TUN", cidrs.size)
    }
    return IncludedRouteSet(
        ipv4 = buildIncludedRoutes(parsed, IPV4_BITS),
        ipv6 = if (includeIpv6) buildIncludedRoutes(parsed, IPV6_BITS) else emptyList(),
    )
}

private data class ParsedCidr(
    val address: InetAddress,
    val prefix: Int,
) {
    val bitSize: Int
        get() = address.address.size * 8
}

private data class AddressRange(
    val start: BigInteger,
    val endInclusive: BigInteger,
)

private fun parseIpCidrOrNull(raw: String): ParsedCidr? {
    val parts = raw.split("/", limit = 2)
    if (parts.size != 2) {
        Timber.w("Ignoring malformed excluded CIDR (no prefix): %s", raw)
        return null
    }

    // D-44: literal-only parsing. InetAddress.getByName on a hostname would
    // trigger DNS resolution (blocking, and the answer is not what the user
    // wrote); a non-literal entry is rejected and logged instead of being
    // silently dropped.
    val address = parseIpLiteralOrNull(parts[0].trim())
    if (address == null) {
        Timber.w("Ignoring excluded CIDR with non-literal address: %s", raw)
        return null
    }
    val prefix = parts[1].trim().toIntOrNull()
    val bitSize = address.address.size * 8
    if (prefix == null || prefix !in 0..bitSize) {
        Timber.w("Ignoring excluded CIDR with out-of-range prefix: %s", raw)
        return null
    }

    return ParsedCidr(address = address, prefix = prefix)
}

/**
 * Parses a dotted-quad IPv4 or RFC 4291 IPv6 literal without any name
 * resolution. Returns null for hostnames, zone ids, and malformed input.
 */
internal fun parseIpLiteralOrNull(raw: String): InetAddress? {
    val bytes =
        when {
            raw.contains(':') -> parseIpv6LiteralOrNull(raw)
            raw.contains('.') -> parseIpv4LiteralOrNull(raw)
            else -> null
        } ?: return null
    return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
}

private fun parseIpv4LiteralOrNull(raw: String): ByteArray? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        // Reject leading zeros: some parsers read them as octal.
        if (part.length > 1 && part[0] == '0') return null
        val value = part.toInt()
        if (value !in 0..255) return null
        bytes[index] = value.toByte()
    }
    return bytes
}

private fun parseIpv6LiteralOrNull(raw: String): ByteArray? {
    if (raw.contains('%')) return null // zone ids are not route literals
    val halves = raw.split("::")
    if (halves.size > 2) return null

    fun parseGroups(text: String): List<Int>? {
        if (text.isEmpty()) return emptyList()
        val groups = mutableListOf<Int>()
        val tokens = text.split(':')
        for ((index, token) in tokens.withIndex()) {
            if (token.contains('.')) {
                // Embedded IPv4 is only valid as the final 32 bits.
                if (index != tokens.lastIndex) return null
                val v4 = parseIpv4LiteralOrNull(token) ?: return null
                groups += ((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff)
                groups += ((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff)
            } else {
                if (token.isEmpty() || token.length > 4) return null
                if (!token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                groups += token.toInt(16)
            }
        }
        return groups
    }

    val head = parseGroups(halves[0]) ?: return null
    val groups: List<Int> =
        if (halves.size == 1) {
            if (head.size != 8) return null
            head
        } else {
            val tail = parseGroups(halves[1]) ?: return null
            val missing = 8 - head.size - tail.size
            // "::" must compress at least one group of zeros.
            if (missing < 1) return null
            head + List(missing) { 0 } + tail
        }
    val bytes = ByteArray(16)
    groups.forEachIndexed { index, group ->
        bytes[index * 2] = (group shr 8).toByte()
        bytes[index * 2 + 1] = group.toByte()
    }
    return bytes
}

private fun buildIncludedRoutes(cidrs: List<ParsedCidr>, bitSize: Int): List<IPNet> {
    val mergedExcluded =
        cidrs
            .asSequence()
            .filter { it.bitSize == bitSize }
            .map(::toRange)
            .sortedBy { it.start }
            .fold(mutableListOf<AddressRange>()) { acc, range ->
                val last = acc.lastOrNull()
                if (last == null) {
                    acc += range
                } else if (range.start <= last.endInclusive + BigInteger.ONE) {
                    acc[acc.lastIndex] =
                        AddressRange(
                            start = last.start,
                            endInclusive = maxOf(last.endInclusive, range.endInclusive),
                        )
                } else {
                    acc += range
                }
                acc
            }

    if (mergedExcluded.isEmpty()) {
        return listOf(IPNet(rootRouteAddress(bitSize), 0))
    }

    val included = mutableListOf<AddressRange>()
    var cursor = BigInteger.ZERO
    val maxAddress = BigInteger.ONE.shiftLeft(bitSize).subtract(BigInteger.ONE)

    mergedExcluded.forEach { range ->
        if (cursor < range.start) {
            included += AddressRange(cursor, range.start - BigInteger.ONE)
        }
        if (range.endInclusive >= maxAddress) {
            cursor = maxAddress + BigInteger.ONE
            return@forEach
        }
        cursor = range.endInclusive + BigInteger.ONE
    }

    if (cursor <= maxAddress) {
        included += AddressRange(cursor, maxAddress)
    }

    return included.flatMap { range -> rangeToCidrs(range, bitSize) }
}

private fun toRange(cidr: ParsedCidr): AddressRange {
    val bitSize = cidr.bitSize
    val hostBits = bitSize - cidr.prefix
    val addressValue = BigInteger(1, cidr.address.address)
    val networkValue =
        if (hostBits == 0) {
            addressValue
        } else {
            addressValue.shiftRight(hostBits).shiftLeft(hostBits)
        }
    val blockSize = BigInteger.ONE.shiftLeft(hostBits)
    return AddressRange(
        start = networkValue,
        endInclusive = networkValue + blockSize - BigInteger.ONE,
    )
}

private fun rangeToCidrs(range: AddressRange, bitSize: Int): List<IPNet> {
    val result = mutableListOf<IPNet>()
    var current = range.start
    while (current <= range.endInclusive) {
        val remaining = range.endInclusive - current + BigInteger.ONE
        val prefixFromAlignment = bitSize - trailingZeroBitCount(current, bitSize)
        val prefixFromRemaining = bitSize - (remaining.bitLength() - 1)
        val prefix = max(prefixFromAlignment, prefixFromRemaining)
        result += IPNet(bigIntegerToAddressString(current, bitSize), prefix)
        current += BigInteger.ONE.shiftLeft(bitSize - prefix)
    }
    return result
}

private fun trailingZeroBitCount(value: BigInteger, bitSize: Int): Int {
    if (value.signum() == 0) return bitSize
    return minOf(bitSize, value.lowestSetBit)
}

private fun bigIntegerToAddressString(value: BigInteger, bitSize: Int): String {
    val byteLength = bitSize / 8
    val raw = value.toByteArray()
    val normalized = ByteArray(byteLength)
    val sourceStart = max(0, raw.size - byteLength)
    val copyLength = raw.size - sourceStart
    System.arraycopy(raw, sourceStart, normalized, byteLength - copyLength, copyLength)
    return InetAddress.getByAddress(normalized).hostAddress
}

private fun rootRouteAddress(bitSize: Int): String =
    "0.0.0.0".takeIf { bitSize == IPV4_BITS } ?: "::"

private const val IPV4_BITS = 32
private const val IPV6_BITS = 128
