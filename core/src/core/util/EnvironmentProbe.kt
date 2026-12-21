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
import java.io.File
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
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
        val addresses = resolveWithTimeout(target) ?: return null
        val ipv4 = addresses.firstOrNull { it.hostAddress?.contains(':') == false }
        return (ipv4 ?: addresses.firstOrNull())?.hostAddress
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
                        byteArrayOf(0x01, 0xBB.toByte())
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
                // TB-C10：echo 请求走 TLS（443）并校验证书主机名，明文 HTTP 可被
                // 被测节点劫持伪造出口 IP 骗过隔离守卫。
                val ssl =
                    (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(socket, echoHost, 443, true) as SSLSocket
                ssl.use {
                    ssl.soTimeout = TIMEOUT_MS
                    ssl.sslParameters =
                        ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    ssl.startHandshake()
                    val sslOut = ssl.getOutputStream()
                    sslOut.write(
                        "GET / HTTP/1.0\r\nHost: $echoHost\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    sslOut.flush()
                    val response =
                        BufferedReader(InputStreamReader(ssl.getInputStream(), Charsets.US_ASCII))
                            .readText()
                    val statusLine = response.substringBefore("\r\n", "")
                    if (!statusLine.startsWith("HTTP/") || !statusLine.contains(" 200")) {
                        return null
                    }
                    val ip = response.substringAfter("\r\n\r\n", "").trim()
                    ip.takeIf { isIpLiteral(it) }
                }
            }
        } catch (error: Exception) {
            null
        }
    }

    /** 探针 SOCKS 监听端口基数，须与 AppBindingOverride 的 PROBE_PORT_BASE 一致。 */
    const val PROBE_PORT_BASE = 28190

    fun probePort(index: Int): Int = PROBE_PORT_BASE + index

    /** 读探针 SOCKS 凭据（AppBindingOverride 落盘的 appbind_probe_auth.txt）；读不到返回空凭据。 */
    fun readProbeCredentials(filesDir: File): Pair<String, String> {
        val text =
            runCatching { File(filesDir, "appbind_probe_auth.txt").readText().trim() }
                .getOrNull()
                .orEmpty()
        val parts = text.split(":", limit = 2)
        return if (parts.size == 2 && parts.all { it.isNotEmpty() }) {
            parts[0] to parts[1]
        } else {
            "" to ""
        }
    }

    /** STUN 探针结果：回显 IP 与逐端点失败子原因（解析失败/超时/应答解析失败/发送失败）。 */
    data class StunProbeResult(val srflx: String?, val failures: List<String>)

    /**
     * STUN 回显：经绑定探针 SOCKS 的 UDP 通道发 STUN binding 请求，返回服务端看到的
     * 出口 IP（XOR-MAPPED-ADDRESS）。逐个试多个回显服务，任一有应答即返回；
     * 全部失败时带子原因返回，调用方报「未核」（未查到回显不等于查到不一致）。
     */
    fun probeStunSrflxViaSocks(port: Int, username: String, password: String): StunProbeResult {
        return try {
            val associate =
                socksUdpAssociate(port, username, password)
                    ?: return StunProbeResult(null, listOf("探针通道建立失败"))
            val relay = associate.second
            val failures = mutableListOf<String>()
            associate.first.use {
                DatagramSocket().use { udp ->
                    for ((host, stunPort) in STUN_ENDPOINTS) {
                        val (srflx, failure) = probeStunOnce(udp, relay, host, stunPort)
                        if (srflx != null) return StunProbeResult(srflx, failures)
                        failures += "$host:$stunPort $failure"
                    }
                }
            }
            StunProbeResult(null, failures)
        } catch (error: Exception) {
            StunProbeResult(null, listOf("探针异常"))
        }
    }

    private fun probeStunOnce(
        udp: DatagramSocket,
        relay: InetSocketAddress,
        host: String,
        stunPort: Int,
    ): Pair<String?, String> {
        val ipv4 =
            resolveWithTimeout(host)?.firstOrNull { it.address.size == 4 }
                ?: return null to "解析失败"
        val hostIp = ipv4.hostAddress ?: return null to "解析失败"
        return try {
            udp.soTimeout = TIMEOUT_MS
            val transactionId = ByteArray(12).also(java.security.SecureRandom()::nextBytes)
            val request =
                byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x21, 0x12, 0xA4.toByte(), 0x42) +
                    transactionId
            val packet = socksUdpPacketIp(hostIp, stunPort, request)
            udp.send(DatagramPacket(packet, packet.size, relay))
            val buffer = ByteArray(2048)
            val received = DatagramPacket(buffer, buffer.size)
            udp.receive(received)
            val payload = socksUdpPayload(received.data, received.length)
                ?: return null to "应答解析失败"
            val srflx = parseStunSrflx(payload, transactionId)
            if (srflx != null) srflx to "" else null to "应答解析失败"
        } catch (error: java.net.SocketTimeoutException) {
            null to "超时"
        } catch (error: Exception) {
            null to "发送失败"
        }
    }

    /**
     * DNS 经绑定通道：经探针 SOCKS 的 UDP 通道向公共解析器发 A 查询，拿到无错误应答
     * 才算真。只证明 DNS 能经绑定节点往返；直连旁路是否被拦由常驻链核对另行判定。
     */
    fun probeDnsViaSocks(port: Int, username: String, password: String): Boolean {
        return try {
            val associate = socksUdpAssociate(port, username, password) ?: return false
            val relay = associate.second
            associate.first.use {
                DatagramSocket().use { udp ->
                    udp.soTimeout = TIMEOUT_MS
                    val (queryId, query) = buildDnsQuery("api.ipify.org")
                    val packet = socksUdpPacketIp("8.8.8.8", 53, query)
                    udp.send(DatagramPacket(packet, packet.size, relay))
                    val buffer = ByteArray(2048)
                    val received = DatagramPacket(buffer, buffer.size)
                    udp.receive(received)
                    val payload = socksUdpPayload(received.data, received.length) ?: return false
                    // TB-F2：验事务 ID、QR=1、问题段与查询一致，防伪造/串话应答。
                    if (!isValidDnsResponse(payload, queryId, "api.ipify.org")) return false
                    val rcode = payload[3].toInt() and 0x0F
                    val answers =
                        ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
                    rcode == 0 && answers > 0
                }
            }
        } catch (error: Exception) {
            false
        }
    }

    private fun socksUdpAssociate(
        port: Int,
        username: String,
        password: String,
    ): Pair<Socket, InetSocketAddress>? {
        val socket = Socket()
        // TB-E5：所有失败出口先关 socket，旧实现 return null 泄漏连接。
        fun fail(): Pair<Socket, InetSocketAddress>? {
            runCatching { socket.close() }
            return null
        }
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), TIMEOUT_MS)
            socket.soTimeout = TIMEOUT_MS
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            val useAuth = username.isNotEmpty()
            out.write(if (useAuth) byteArrayOf(0x05, 0x01, 0x02) else byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = ByteArray(2)
            if (readFully(input, greeting) != 2 || greeting[0] != 0x05.toByte()) return fail()
            if (useAuth) {
                if (greeting[1] != 0x02.toByte()) return fail()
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
                    return fail()
                }
            }
            // UDP ASSOCIATE，绑定地址给 0.0.0.0:0。
            out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            out.flush()
            val header = ByteArray(4)
            if (readFully(input, header) != 4) return fail()
            if (header[0] != 0x05.toByte() || header[1] != 0x00.toByte()) return fail()
            val relayHost: String =
                when (header[3].toInt()) {
                    0x01 -> {
                        val addr = ByteArray(4)
                        if (readFully(input, addr) != 4) return fail()
                        InetAddress.getByAddress(addr).hostAddress ?: return fail()
                    }
                    0x03 -> {
                        val lenByte = ByteArray(1)
                        if (readFully(input, lenByte) != 1) return fail()
                        val addr = ByteArray(lenByte[0].toInt() and 0xFF)
                        if (readFully(input, addr) != addr.size) return fail()
                        String(addr, Charsets.US_ASCII)
                    }
                    0x04 -> {
                        val addr = ByteArray(16)
                        if (readFully(input, addr) != 16) return fail()
                        InetAddress.getByAddress(addr).hostAddress ?: return fail()
                    }
                    else -> return fail()
                }
            val portBytes = ByteArray(2)
            if (readFully(input, portBytes) != 2) return fail()
            val relayPort =
                ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            val host = if (relayHost == "0.0.0.0" || relayHost == "::") "127.0.0.1" else relayHost
            return socket to InetSocketAddress(host, relayPort)
        } catch (error: Exception) {
            runCatching { socket.close() }
            return fail()
        }
    }

    private fun socksUdpPacket(host: String, port: Int, payload: ByteArray): ByteArray {
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        return byteArrayOf(0x00, 0x00, 0x00, 0x03, hostBytes.size.toByte()) + hostBytes +
            byteArrayOf((port shr 8).toByte(), port.toByte()) + payload
    }

    private fun socksUdpPacketIp(ip: String, port: Int, payload: ByteArray): ByteArray {
        val addr = InetAddress.getByName(ip).address
        return byteArrayOf(0x00, 0x00, 0x00, 0x01) + addr +
            byteArrayOf((port shr 8).toByte(), port.toByte()) + payload
    }

    private fun socksUdpPayload(data: ByteArray, length: Int): ByteArray? {
        if (length < 4) return null
        val headerLength =
            when (data[3].toInt()) {
                0x01 -> 4 + 4 + 2
                0x03 -> {
                    if (length < 5) return null
                    4 + 1 + (data[4].toInt() and 0xFF) + 2
                }
                0x04 -> 4 + 16 + 2
                else -> return null
            }
        if (length <= headerLength) return null
        return data.copyOfRange(headerLength, length)
    }

    private fun parseStunSrflx(payload: ByteArray, transactionId: ByteArray): String? {
        if (payload.size < 20) return null
        val type = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (type != 0x0101) return null
        val magic =
            ((payload[4].toInt() and 0xFF) shl 24) or ((payload[5].toInt() and 0xFF) shl 16) or
                ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
        if (magic != 0x2112A442) return null
        if (!payload.copyOfRange(8, 20).contentEquals(transactionId)) return null
        var offset = 20
        var mapped: String? = null
        while (offset + 4 <= payload.size) {
            val attrType =
                ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
            val attrLength =
                ((payload[offset + 2].toInt() and 0xFF) shl 8) or
                    (payload[offset + 3].toInt() and 0xFF)
            val valueStart = offset + 4
            if (valueStart + attrLength > payload.size) return mapped
            if ((attrType == 0x0020 || attrType == 0x0001) && attrLength >= 8) {
                val family = payload[valueStart + 1].toInt() and 0xFF
                if (family == 0x01) {
                    val raw = payload.copyOfRange(valueStart + 4, valueStart + 8)
                    val address =
                        if (attrType == 0x0020) {
                            ByteArray(4) { i ->
                                (raw[i].toInt() xor ((magic shr (24 - 8 * i)) and 0xFF)).toByte()
                            }
                        } else {
                            raw
                        }
                    val ip = InetAddress.getByAddress(address).hostAddress
                    if (attrType == 0x0020) return ip
                    mapped = ip
                }
            }
            offset = valueStart + attrLength + ((4 - attrLength % 4) % 4)
        }
        return mapped
    }

    private fun buildDnsQuery(host: String): Pair<Int, ByteArray> {
        val id = java.security.SecureRandom().nextInt(0x10000)
        val header =
            byteArrayOf(
                (id shr 8).toByte(),
                id.toByte(),
                0x01,
                0x00,
                0x00,
                0x01,
                0x00,
                0x00,
                0x00,
                0x00,
                0x00,
                0x00,
            )
        var qname = byteArrayOf()
        for (label in host.split(".")) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            qname += byteArrayOf(bytes.size.toByte()) + bytes
        }
        return id to (header + qname + byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x01))
    }

    private val STUN_ENDPOINTS =
        listOf(
            "stun.l.google.com" to 19302,
            "stun.cloudflare.com" to 3478,
            "stun1.l.google.com" to 19302,
        )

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

    /** TB-E2：getAllByName 无超时参数，放守护线程里限时等，解析器黑洞不永久卡住。 */
    private fun resolveWithTimeout(host: String): Array<InetAddress>? {
        val executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "env-probe-dns").apply { isDaemon = true }
            }
        return try {
            executor.submit<Array<InetAddress>> { InetAddress.getAllByName(host) }
                .get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            null
        } catch (error: Exception) {
            null
        } finally {
            executor.shutdownNow()
        }
    }

    /** 严格 IP 字面量校验（不触发 DNS）：IPv4 四段 0-255 或可解析的 IPv6 字面量。 */
    internal fun isIpLiteral(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty() || v.length > 45) return false
        if (v.contains(':')) {
            if (!v.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                return false
            }
            return runCatching { InetAddress.getByName(v).hostAddress != null }.getOrDefault(false)
        }
        val parts = v.split(".")
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) &&
                (part == "0" || !part.startsWith("0")) && part.toInt() in 0..255
        }
    }

    /** TB-F2：DNS 应答校验——ID 匹配、QR=1、QDCOUNT=1、问题段域名/QTYPE/QCLASS 与查询一致。 */
    private fun isValidDnsResponse(payload: ByteArray, queryId: Int, host: String): Boolean {
        if (payload.size < 12) return false
        val id = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (id != queryId) return false
        if (payload[2].toInt() and 0x80 == 0) return false // QR 必须为应答
        val qdCount = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        if (qdCount != 1) return false
        var offset = 12
        val labels = mutableListOf<String>()
        while (true) {
            if (offset >= payload.size) return false
            val len = payload[offset].toInt() and 0xFF
            if (len == 0) {
                offset++
                break
            }
            if (len and 0xC0 != 0 || offset + 1 + len > payload.size) return false
            labels += String(payload, offset + 1, len, Charsets.US_ASCII)
            offset += 1 + len
        }
        if (!labels.joinToString(".").equals(host, ignoreCase = true)) return false
        if (offset + 4 > payload.size) return false
        val qType = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
        val qClass =
            ((payload[offset + 2].toInt() and 0xFF) shl 8) or (payload[offset + 3].toInt() and 0xFF)
        return qType == 1 && qClass == 1
    }

    /** ASN (e.g. `AS7018`) owning [ip]; empty string when the lookup fails or has no answer. */
    fun lookupAsn(ip: String): String {
        val target = ip.trim()
        if (!isIpLiteral(target)) return ""
        val encoded = URLEncoder.encode(target, Charsets.UTF_8.name())
        return runCatching {
                val connection =
                    (URL("https://ipapi.co/$encoded/json/").openConnection() as HttpURLConnection)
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
