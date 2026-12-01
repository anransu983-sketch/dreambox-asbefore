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

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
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

    /**
     * Real exit IP seen through a bound node: SOCKS5 CONNECT via the core's probe listener
     * (bound to the binding's group) to an IP echo service. Tries each echo host in turn so a
     * single echo service outage does not blind the guard. Returns null on any failure;
     * callers must treat null as "unknown", never as a change.
     */
    fun probeExitIpViaSocks(
        port: Int,
        username: String = "",
        password: String = "",
    ): String? {
        for (echoHost in ECHO_HOSTS) {
            probeExitIpViaSocks(port, echoHost, username, password)?.let { return it }
        }
        return null
    }

    private fun probeExitIpViaSocks(
        port: Int,
        echoHost: String,
        username: String,
        password: String,
    ): String? {
        return try {
            Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), TIMEOUT_MS)
                socket.soTimeout = TIMEOUT_MS
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                val useAuth = username.isNotEmpty()
                out.write(
                    if (useAuth) byteArrayOf(0x05, 0x01, 0x02) else byteArrayOf(0x05, 0x01, 0x00)
                )
                out.flush()
                val greeting = ByteArray(2)
                if (readFully(input, greeting) != 2 || greeting[0] != 0x05.toByte()) return null
                if (useAuth) {
                    if (greeting[1] != 0x02.toByte()) return null
                    val user = username.toByteArray(Charsets.US_ASCII)
                    val pass = password.toByteArray(Charsets.US_ASCII)
                    out.write(
                        byteArrayOf(0x01, user.size.toByte()) + user +
                            byteArrayOf(pass.size.toByte()) + pass
                    )
                    out.flush()
                    val authReply = ByteArray(2)
                    if (
                        readFully(input, authReply) != 2 ||
                            authReply[0] != 0x01.toByte() ||
                            authReply[1] != 0x00.toByte()
                    ) {
                        return null
                    }
                }
                val host = echoHost.toByteArray(Charsets.US_ASCII)
                val request =
                    byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()) + host +
                        byteArrayOf(0x00, 0x50)
                out.write(request)
                out.flush()
                val header = ByteArray(4)
                if (readFully(input, header) != 4) return null
                if (header[0] != 0x05.toByte() || header[1] != 0x00.toByte()) return null
                val boundLength =
                    when (header[3].toInt()) {
                        0x01 -> 4
                        0x03 -> {
                            val lenByte = ByteArray(1)
                            if (readFully(input, lenByte) != 1) return null
                            lenByte[0].toInt() and 0xFF
                        }
                        0x04 -> 16
                        else -> return null
                    }
                if (readFully(input, ByteArray(boundLength + 2)) != boundLength + 2) return null
                out.write(
                    "GET / HTTP/1.0\r\nHost: $echoHost\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                val body = BufferedReader(InputStreamReader(input, Charsets.US_ASCII)).readText()
                val ip = body.substringAfter("\r\n\r\n", "").trim()
                ip.takeIf { it.isNotEmpty() && it.length <= 45 && it.none(Char::isWhitespace) }
            }
        } catch (error: Exception) {
            null
        }
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) return total
            total += read
        }
        return total
    }

    private const val TIMEOUT_MS = 4_000

    private val ECHO_HOSTS = listOf("api.ipify.org", "icanhazip.com", "ifconfig.me")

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
