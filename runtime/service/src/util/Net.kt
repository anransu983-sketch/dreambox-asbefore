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

package com.suanran.dreambox.runtime.service.util

data class IPNet(
    val ip: String,
    val prefix: Int,
)

fun parseCIDR(cidr: String): IPNet {
    val s = cidr.split("/", limit = 2)

    if (s.size != 2) throw IllegalArgumentException("Invalid CIDR: $cidr")

    val address = s[0].trim()
    // D-44: literal IP only (no hostname/DNS via getByName downstream) and
    // prefix range checked against the address family.
    val parsed =
        parseIpLiteralOrNull(address)
            ?: throw IllegalArgumentException("Invalid CIDR address (not an IP literal): $cidr")
    val prefix =
        s[1].trim().toIntOrNull()
            ?: throw IllegalArgumentException("Invalid CIDR prefix: $cidr")
    val bitSize = parsed.address.size * 8
    if (prefix !in 0..bitSize) {
        throw IllegalArgumentException("CIDR prefix out of range 0..$bitSize: $cidr")
    }

    return IPNet(address, prefix)
}
