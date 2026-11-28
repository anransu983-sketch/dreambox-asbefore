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
 * Copyright (c) YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.core.util

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Environment fingerprint probes for app isolation bindings: resolve a node endpoint host to an
 * IP and look up that IP's ASN (its network operator). Both calls are blocking network IO and
 * must run off the main thread; both fail soft (null / empty) so a probe failure never trips or
 * clears a guard by itself.
 */
object EnvironmentProbe {

    /** First IPv4 address for [host] (or the first address when no IPv4 exists); null on failure. */
    fun resolveHostIp(host: String): String? {
        val target = host.trim().trim('[', ']')
        if (target.isEmpty()) return null
        return runCatching {
                val addresses = InetAddress.getAllByName(target)
                val ipv4 = addresses.firstOrNull { it.hostAddress?.contains(':') == false }
                (ipv4 ?: addresses.firstOrNull())?.hostAddress
            }
            .getOrNull()
    }

    /** ASN (e.g. `AS7018`) owning [ip]; empty string when the lookup fails or has no answer. */
    fun lookupAsn(ip: String): String {
        val target = ip.trim()
        if (target.isEmpty()) return ""
        return runCatching {
                val connection =
                    (URL("https://ipapi.co/$target/json/").openConnection() as HttpURLConnection)
                        .apply {
                            connectTimeout = 5_000
                            readTimeout = 5_000
                            requestMethod = "GET"
                            setRequestProperty("Accept", "application/json")
                        }
                try {
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) return ""
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    Json.parseToJsonElement(body)
                        .jsonObject["asn"]
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.trim()
                        .orEmpty()
                } finally {
                    connection.disconnect()
                }
            }
            .getOrDefault("")
    }
}
