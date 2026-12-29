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

package com.suanran.dreambox.core.util

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 单节点链接解析器：把 vless://、vmess://、trojan://、ss://、hysteria2:// 等
 * 分享链接解析为 Mihomo/Clash 格式的 proxy Map，可直接拼成 YAML 的 proxies 列表。
 *
 * 用法：NodeLinkParser.parse("vless://...") 返回 Map，失败返回 null。
 * NodeLinkParser.parseAll(text) 按行解析，返回 (成功列表, 失败行数)。
 *
 * 注意：本 API 没有 warning 通道。凡是「链接里明确要求、但无法映射到 mihomo
 * 的关键字段」（未知传输类型如 kcp/quic/httpupgrade、未知 security、未知 ss
 * plugin、未知 hy2 obfs、reality 缺 pbk、必填字段缺失/端口越界等），一律判
 * 解析失败返回 null，由 parseAll 计入失败行数，而不是静默丢弃字段后生成一
 * 个连不上的节点。非关键的未知 query 参数（如 utm_*、spx、pcs）忽略。
 */
object NodeLinkParser {

    /** 解析单行链接，失败返回 null。 */
    fun parse(link: String): Map<String, Any?>? {
        val trimmed = link.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            when {
                trimmed.startsWith("vless://", ignoreCase = true) -> parseVless(trimmed)
                trimmed.startsWith("vmess://", ignoreCase = true) -> parseVmess(trimmed)
                trimmed.startsWith("trojan://", ignoreCase = true) -> parseTrojan(trimmed)
                trimmed.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(trimmed)
                trimmed.startsWith("hysteria2://", ignoreCase = true) ||
                    trimmed.startsWith("hy2://", ignoreCase = true) -> parseHysteria2(trimmed)
                trimmed.startsWith("tuic://", ignoreCase = true) -> parseTuic(trimmed)
                trimmed.startsWith("tsubasa://", ignoreCase = true) -> parseTsubasa(trimmed)
                trimmed.startsWith("socks5://", ignoreCase = true) ||
                    trimmed.startsWith("socks://", ignoreCase = true) -> parseSocks(trimmed)
                trimmed.startsWith("http://", ignoreCase = true) &&
                    looksLikeProxyLink(trimmed) -> parseHttp(trimmed)
                else -> null
            }
        }.getOrNull()
    }

    /**
     * 按行解析多行文本。重名节点自动加 -2/-3 后缀（mihomo 不允许重名）。
     * @return Pair(成功解析的 proxy 列表, 解析失败的行数)
     */
    fun parseAll(text: String): Pair<List<Map<String, Any?>>, Int> {
        val ok = mutableListOf<Map<String, Any?>>()
        val usedNames = mutableSetOf<String>()
        var failed = 0
        text.lines().forEach { line ->
            val t = line.trim()
            if (t.isEmpty()) return@forEach
            val parsed = parse(t)
            if (parsed == null) {
                failed++
            } else {
                val baseName = (parsed["name"] as? String).orEmpty().ifBlank { "node-${ok.size + 1}" }
                var name = baseName
                var dup = 2
                while (!usedNames.add(name)) name = "$baseName-${dup++}"
                ok.add(if (name == parsed["name"]) parsed else parsed + ("name" to name))
            }
        }
        return ok to failed
    }

    // ---------- vless ----------

    private fun parseVless(link: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        // uuid 不应含 ':' 或空白；含则视为残缺链接，计失败而不是生成坏节点。
        val uuid = uri.userInfo?.takeIf { it.isNotBlank() && ':' !in it && it.none(Char::isWhitespace) }
            ?: return null
        val port = validPort(uri.port) ?: return null
        val q = uri.query
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to "vless",
            "server" to uri.host,
            "port" to port,
            "uuid" to uuid,
        )
        q["encryption"]?.takeIf { it.isNotBlank() && it != "none" }?.let { m["encryption"] = it }
        q["flow"]?.takeIf { it.isNotBlank() }?.let { m["flow"] = it }
        when (val security = q["security"]?.lowercase()) {
            null, "", "none" -> Unit
            "tls", "reality" -> {
                m["tls"] = true
                (q["sni"] ?: q["peer"])?.takeIf { it.isNotBlank() }?.let { m["servername"] = it }
                parseAlpn(q["alpn"])?.let { m["alpn"] = it }
                q["fp"]?.takeIf { it.isNotBlank() }?.let { m["client-fingerprint"] = it }
                if (isTruthy(q["insecure"]) || isTruthy(q["allowInsecure"])) m["skip-cert-verify"] = true
                if (security == "reality") {
                    // reality 缺 pbk 时 mihomo 会拒载整份配置，必须判失败。
                    val pbk = q["pbk"]?.takeIf { it.isNotBlank() } ?: return null
                    val opts = linkedMapOf<String, Any?>("public-key" to pbk)
                    q["sid"]?.takeIf { it.isNotBlank() }?.let { opts["short-id"] = it }
                    m["reality-opts"] = opts
                }
            }
            // xtls 等未知 security 无法映射，计失败。
            else -> return null
        }
        (q["packetEncoding"] ?: q["packet-encoding"])?.takeIf { it.isNotBlank() }?.let { pe ->
            when (pe.lowercase()) {
                "xudp", "packetaddr" -> m["packet-encoding"] = pe.lowercase()
                "none" -> Unit
                else -> return null
            }
        }
        if (!applyTransport(m, q)) return null
        return m
    }

    // ---------- vmess ----------

    private fun parseVmess(link: String): Map<String, Any?>? {
        val afterScheme = link.substringAfter("://")
        val fragment = percentDecode(afterScheme.substringAfter("#", ""))
        val b64 = afterScheme.substringBefore("#").trim()
        if (b64.isEmpty()) return null
        val decoded = decodeBase64(b64) ?: return null
        val o = JSONObject(decoded)
        val host = o.optString("add").trim().takeIf { it.isNotBlank() } ?: return null
        val port = validPort(o.optString("port").trim().toIntOrNull()) ?: return null
        val uuid = o.optString("id").trim().takeIf { it.isNotBlank() } ?: return null
        val alterId = if (o.has("aid") && o.optString("aid").isNotBlank()) {
            o.optString("aid").trim().toIntOrNull()?.takeIf { it >= 0 } ?: return null
        } else {
            0
        }
        val m = linkedMapOf<String, Any?>(
            "name" to sanitizeName(o.optString("ps")).ifBlank {
                sanitizeName(fragment).ifBlank { displayHostPort(host, port) }
            },
            "type" to "vmess",
            "server" to host,
            "port" to port,
            "uuid" to uuid,
            "alterId" to alterId,
            "cipher" to o.optString("scy").trim().ifBlank { "auto" },
        )
        val net = o.optString("net").trim().lowercase().ifBlank { "tcp" }
        val path = o.optString("path").takeIf { it.isNotBlank() }
        val hostHeader = o.optString("host").takeIf { it.isNotBlank() }
        when (net) {
            "tcp" -> {
                // vmess tcp + type=http 为 HTTP 伪装头，mihomo 对应 network: http。
                if (o.optString("type").trim().lowercase() == "http") {
                    m["network"] = "http"
                    val opts = linkedMapOf<String, Any?>("method" to "GET")
                    opts["path"] = listOf(path ?: "/")
                    if (hostHeader != null) {
                        opts["headers"] = mapOf("Host" to hostHeader.split(",").map { it.trim() })
                    }
                    m["http-opts"] = opts
                }
            }
            "ws" -> {
                m["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>()
                if (path != null) applyWsPath(wsOpts, path)
                if (hostHeader != null) wsOpts["headers"] = mapOf("Host" to hostHeader)
                if (wsOpts.isNotEmpty()) m["ws-opts"] = wsOpts
            }
            "grpc" -> {
                m["network"] = "grpc"
                // vmess 的 path 字段在 grpc 时即 serviceName。
                if (path != null) m["grpc-opts"] = linkedMapOf("grpc-service-name" to path)
            }
            "h2", "http" -> {
                m["network"] = "h2"
                val h2Opts = linkedMapOf<String, Any?>()
                if (path != null) h2Opts["path"] = path
                if (hostHeader != null) {
                    h2Opts["host"] = hostHeader.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (h2Opts.isNotEmpty()) m["h2-opts"] = h2Opts
            }
            // kcp/quic 等 mihomo 无对应传输，计失败而非写个空 network。
            else -> return null
        }
        if (o.optString("tls").trim().lowercase() == "tls") {
            m["tls"] = true
            o.optString("sni").takeIf { it.isNotBlank() }?.let { m["servername"] = it }
            parseAlpn(o.optString("alpn"))?.let { m["alpn"] = it }
            o.optString("fp").takeIf { it.isNotBlank() }?.let { m["client-fingerprint"] = it }
            if (isTruthy(o.optString("allowInsecure")) || isTruthy(o.optString("insecure"))) {
                m["skip-cert-verify"] = true
            }
        }
        return m
    }

    // ---------- trojan ----------

    private fun parseTrojan(link: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        // 密码取完整 userInfo（含 ':'，%3A 已解码），不能在冒号处截断。
        val password = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        val port = validPort(uri.port) ?: return null
        val q = uri.query
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to "trojan",
            "server" to uri.host,
            "port" to port,
            "password" to password,
        )
        (q["sni"] ?: q["peer"])?.takeIf { it.isNotBlank() }?.let { m["sni"] = it }
        parseAlpn(q["alpn"])?.let { m["alpn"] = it }
        q["fp"]?.takeIf { it.isNotBlank() }?.let { m["client-fingerprint"] = it }
        if (isTruthy(q["insecure"]) || isTruthy(q["allowInsecure"])) m["skip-cert-verify"] = true
        if (!applyTransport(m, q)) return null
        return m
    }

    // ---------- shadowsocks ----------

    private fun parseShadowsocks(link: String): Map<String, Any?>? {
        var rest = link.substringAfter("://")
        val name = sanitizeName(percentDecode(rest.substringAfter("#", "")))
        rest = rest.substringBefore("#")
        // query 里可能有 plugin=...，必须解析，不能整段丢弃。
        val query = parseQuery(rest.substringAfter("?", ""))
        rest = rest.substringBefore("?")

        val method: String
        val password: String
        val host: String
        val port: Int?
        if (rest.contains("@")) {
            // SIP002：userinfo@host:port。取最后一个 '@' 作分隔，
            // 这样明文密码里未编码的 '@' 也不会错位（base64 userinfo 不含 '@'）。
            val at = rest.lastIndexOf('@')
            val userPart = rest.substring(0, at)
            val hostPart = rest.substring(at + 1).substringBefore("/")
            val decoded = if (userPart.contains(":")) {
                // 明文 method:password，各段 percent-decode（'+' 保持字面）。
                percentDecode(userPart.substringBefore(":")) to
                    percentDecode(userPart.substringAfter(":"))
            } else {
                val raw = decodeBase64(percentDecode(userPart)) ?: return null
                if (!raw.contains(":")) return null
                raw.substringBefore(":") to raw.substringAfter(":")
            }
            method = decoded.first
            password = decoded.second
            val hp = parseHostPort(hostPart) ?: return null
            host = hp.first
            port = hp.second
        } else {
            // 旧式整体 base64：base64(method:password@host:port)
            val raw = decodeBase64(rest.trimEnd('/')) ?: return null
            val at = raw.lastIndexOf("@")
            if (at < 0) return null
            val userPart = raw.substring(0, at)
            val hostPart = raw.substring(at + 1).substringBefore("/")
            if (!userPart.contains(":")) return null
            method = userPart.substringBefore(":")
            password = userPart.substringAfter(":")
            val hp = parseHostPort(hostPart) ?: return null
            host = hp.first
            port = hp.second
        }
        val validPort = validPort(port) ?: return null
        if (method.isBlank() || password.isBlank() || host.isBlank()) return null
        val m = linkedMapOf<String, Any?>(
            "name" to name.ifBlank { displayHostPort(host, validPort) },
            "type" to "ss",
            "server" to host,
            "port" to validPort,
            "cipher" to method,
            "password" to password,
        )
        query["plugin"]?.takeIf { it.isNotBlank() }?.let { plugin ->
            // 未知 plugin 无法映射时计失败，避免生成缺握手方式的坏节点。
            if (!applySsPlugin(m, plugin)) return null
        }
        return m
    }

    /**
     * 解析 ss plugin 字符串（如 `obfs-local;obfs=http;obfs-host=x`、
     * `v2ray-plugin;mode=websocket;host=x;path=/;tls`）并写入 mihomo 的
     * plugin / plugin-opts。未知 plugin 返回 false。
     */
    internal fun applySsPlugin(m: MutableMap<String, Any?>, plugin: String): Boolean {
        val parts = plugin.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return false
        val opts = linkedMapOf<String, String>()
        parts.drop(1).forEach { part ->
            val eq = part.indexOf('=')
            if (eq >= 0) opts[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            else opts[part] = "true"
        }
        return when (parts[0].lowercase()) {
            "obfs-local", "simple-obfs", "obfs" -> {
                val mode = (opts["obfs"] ?: "http").lowercase()
                if (mode != "http" && mode != "tls") return false
                m["plugin"] = "obfs"
                val pluginOpts = linkedMapOf<String, Any?>("mode" to mode)
                opts["obfs-host"]?.takeIf { it.isNotBlank() }?.let { pluginOpts["host"] = it }
                m["plugin-opts"] = pluginOpts
                true
            }
            "v2ray-plugin" -> {
                val mode = (opts["mode"] ?: "websocket").lowercase()
                if (mode != "websocket" && mode != "quic") return false
                m["plugin"] = "v2ray-plugin"
                val pluginOpts = linkedMapOf<String, Any?>("mode" to mode)
                opts["host"]?.takeIf { it.isNotBlank() }?.let { pluginOpts["host"] = it }
                opts["path"]?.takeIf { it.isNotBlank() }?.let { pluginOpts["path"] = it }
                if (opts.containsKey("tls")) pluginOpts["tls"] = true
                if (opts.containsKey("skip-cert-verify")) pluginOpts["skip-cert-verify"] = true
                opts["mux"]?.let { pluginOpts["mux"] = isTruthy(it) }
                m["plugin-opts"] = pluginOpts
                true
            }
            else -> false
        }
    }

    // ---------- hysteria2 ----------

    private fun parseHysteria2(link: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        // auth 取完整 userInfo（含 ':'），不能截断。
        val password = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        // hysteria2 URI 规范：端口可省略，默认 443。
        val port = validPort(uri.port, default = 443) ?: return null
        val q = uri.query
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to "hysteria2",
            "server" to uri.host,
            "port" to port,
            "password" to password,
        )
        q["sni"]?.takeIf { it.isNotBlank() }?.let { m["sni"] = it }
        parseAlpn(q["alpn"])?.let { m["alpn"] = it }
        if (isTruthy(q["insecure"])) m["skip-cert-verify"] = true
        q["obfs"]?.takeIf { it.isNotBlank() && it.lowercase() != "none" }?.let { obfs ->
            val obfsType = obfs.lowercase()
            // mihomo hy2 obfs 目前为 salamander（新内核另有 gecko）；未知类型计失败。
            if (obfsType != "salamander" && obfsType != "gecko") return null
            val obfsPassword = q["obfs-password"]?.takeIf { it.isNotBlank() } ?: return null
            m["obfs"] = obfsType
            m["obfs-password"] = obfsPassword
        }
        // 端口跳跃：mport/ports=20000-30000（可逗号分隔多段），
        // 也可能直接写在 authority 端口段（host:443,20000-30000）。
        (q["mport"] ?: q["ports"] ?: uri.portRange)?.takeIf { it.isNotBlank() }?.let { ports ->
            val normalized = ports.replace(":", "-").replace(" ", "")
            if (!normalized.matches(Regex("""\d+(-\d+)?(,\d+(-\d+)?)*"""))) return null
            m["ports"] = normalized
        }
        (q["hopInterval"] ?: q["hop-interval"])?.toIntOrNull()?.takeIf { it > 0 }
            ?.let { m["hop-interval"] = it }
        return m
    }

    // ---------- tuic ----------

    private fun parseTuic(link: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        val userInfo = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        // uuid:password 只切第一个 ':'，密码可含 ':'。
        val uuid = userInfo.substringBefore(":").takeIf { it.isNotBlank() } ?: return null
        val password = userInfo.substringAfter(":", "")
        val port = validPort(uri.port) ?: return null
        val q = uri.query
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to "tuic",
            "server" to uri.host,
            "port" to port,
            "uuid" to uuid,
        )
        if (password.isNotBlank()) m["password"] = password
        q["sni"]?.takeIf { it.isNotBlank() }?.let { m["sni"] = it }
        parseAlpn(q["alpn"])?.let { m["alpn"] = it }
        if (isTruthy(q["insecure"]) || isTruthy(q["allow_insecure"])) m["skip-cert-verify"] = true
        (q["congestion_control"] ?: q["congestion-controller"])
            ?.takeIf { it.isNotBlank() }?.let { cc ->
                val normalized = cc.lowercase().replace("-", "_")
                if (normalized !in setOf("bbr", "cubic", "new_reno")) return null
                m["congestion-controller"] = normalized
            }
        (q["udp_relay_mode"] ?: q["udp-relay-mode"])?.takeIf { it.isNotBlank() }?.let { mode ->
            val normalized = mode.lowercase()
            if (normalized !in setOf("native", "quic")) return null
            m["udp-relay-mode"] = normalized
        }
        return m
    }

    // ---------- tsubasa ----------

    private fun parseTsubasa(link: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        val password = uri.userInfo?.takeIf { it.isNotBlank() } ?: return null
        val port = validPort(uri.port) ?: return null
        val q = uri.query
        // mihomo Tsubasa outbound 暂不支持中转链 via / QUIC 外观 look / 非 UDP 传输，显式拒收。
        if (q.containsKey("via") || q.containsKey("look")) return null
        q["transport"]?.takeIf { it.isNotBlank() }?.let { tr ->
            if (!tr.equals("udp", ignoreCase = true)) return null
        }
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to "tsubasa",
            "server" to uri.host,
            "port" to port,
            "password" to password,
            "udp" to true,
        )
        q["obfs"]?.takeIf { it.isNotBlank() }?.let { obfs ->
            when (obfs.lowercase()) {
                "none", "0", "false" -> {
                    m["obfs"] = false
                    m["obfs-prefix"] = "none"
                }
                "tls" -> {
                    m["obfs"] = true
                    m["obfs-prefix"] = "tls"
                }
                "1", "true" -> {
                    m["obfs"] = true
                    m["obfs-prefix"] = "none"
                }
                else -> return null
            }
        }
        q["fec"]?.takeIf { it.isNotBlank() }?.let { fec ->
            when (fec.lowercase()) {
                "1", "true" -> m["fec"] = true
                "0", "false" -> m["fec"] = false
                else -> return null
            }
        }
        q["paths"]?.takeIf { it.isNotBlank() }?.let { raw ->
            val paths = raw.toIntOrNull()?.takeIf { it in 1..16 } ?: return null
            m["paths"] = paths
        }
        q["mtu"]?.takeIf { it.isNotBlank() }?.let { raw ->
            val mtu = raw.toIntOrNull()?.takeIf { it in 1200..65507 } ?: return null
            m["mtu"] = mtu
        }
        return m
    }

    // ---------- socks / http ----------

    private fun parseSocks(link: String): Map<String, Any?>? = parseUserPassProxy(link, "socks5")

    private fun parseHttp(link: String): Map<String, Any?>? = parseUserPassProxy(link, "http")

    private fun parseUserPassProxy(link: String, type: String): Map<String, Any?>? {
        val uri = parseUri(link) ?: return null
        val port = validPort(uri.port) ?: return null
        val m = linkedMapOf<String, Any?>(
            "name" to nameOrFallback(uri.fragment, uri.host, port),
            "type" to type,
            "server" to uri.host,
            "port" to port,
        )
        val userInfo = uri.userInfo.orEmpty()
        val username = userInfo.substringBefore(":").takeIf { it.isNotBlank() }
        val password = userInfo.substringAfter(":", "").takeIf { it.isNotBlank() }
        if (username != null) {
            m["username"] = username
            if (password != null) m["password"] = password
        }
        return m
    }

    // ---------- transport ----------

    /**
     * 把 type= 传输参数映射为 mihomo network + *-opts。
     * query 值已由 parseQuery 解码一次，这里绝不能再解码（双重解码会把
     * %252F 变 /、把 + 变空格）。
     * @return false 表示传输类型无法映射，调用方应判整条链接失败。
     */
    private fun applyTransport(m: MutableMap<String, Any?>, q: Map<String, String>): Boolean {
        when (q["type"]?.lowercase()) {
            null, "", "tcp", "raw", "none" -> {
                if (q["headerType"]?.lowercase() == "http") {
                    m["network"] = "http"
                    val opts = linkedMapOf<String, Any?>("method" to "GET")
                    opts["path"] = listOf(q["path"]?.takeIf { it.isNotBlank() } ?: "/")
                    q["host"]?.takeIf { it.isNotBlank() }?.let { host ->
                        opts["headers"] = mapOf("Host" to host.split(",").map { it.trim() })
                    }
                    m["http-opts"] = opts
                }
            }
            "ws" -> {
                m["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>()
                q["path"]?.takeIf { it.isNotBlank() }?.let { applyWsPath(wsOpts, it) }
                q["host"]?.takeIf { it.isNotBlank() }?.let { wsOpts["headers"] = mapOf("Host" to it) }
                if (wsOpts.isNotEmpty()) m["ws-opts"] = wsOpts
            }
            "grpc" -> {
                m["network"] = "grpc"
                val serviceName = (q["serviceName"] ?: q["service-name"])
                    ?.takeIf { it.isNotBlank() }
                if (serviceName != null) {
                    m["grpc-opts"] = linkedMapOf("grpc-service-name" to serviceName)
                }
            }
            // 分享链接（xray 口径）type=http 即 HTTP/2 传输，对应 mihomo h2。
            "h2", "http" -> {
                m["network"] = "h2"
                val h2Opts = linkedMapOf<String, Any?>()
                q["path"]?.takeIf { it.isNotBlank() }?.let { h2Opts["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { host ->
                    h2Opts["host"] = host.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (h2Opts.isNotEmpty()) m["h2-opts"] = h2Opts
            }
            "xhttp", "splithttp" -> {
                m["network"] = "xhttp"
                val opts = linkedMapOf<String, Any?>()
                q["path"]?.takeIf { it.isNotBlank() }?.let { opts["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { opts["host"] = it }
                q["mode"]?.takeIf { it.isNotBlank() }?.let { opts["mode"] = it }
                if (opts.isNotEmpty()) m["xhttp-opts"] = opts
            }
            // kcp / quic / httpupgrade 等 mihomo 无对应传输：计失败，不静默降级 tcp。
            else -> return false
        }
        return true
    }

    /** ws path 里常见的 ?ed=2048 是 early data 大小，拆到 max-early-data。 */
    private fun applyWsPath(wsOpts: MutableMap<String, Any?>, rawPath: String) {
        val qIndex = rawPath.indexOf('?')
        if (qIndex < 0) {
            wsOpts["path"] = rawPath
            return
        }
        val base = rawPath.substring(0, qIndex)
        val params = rawPath.substring(qIndex + 1).split("&").filter { it.isNotEmpty() }
        val kept = mutableListOf<String>()
        var earlyData: Int? = null
        params.forEach { param ->
            if (param.startsWith("ed=")) {
                earlyData = param.substring(3).toIntOrNull()?.takeIf { it > 0 }
                if (earlyData == null) kept += param
            } else {
                kept += param
            }
        }
        wsOpts["path"] = if (kept.isEmpty()) base else base + "?" + kept.joinToString("&")
        earlyData?.let {
            wsOpts["max-early-data"] = it
            wsOpts["early-data-header-name"] = "Sec-WebSocket-Protocol"
        }
    }

    // ---------- URI helpers (manual, single-decode) ----------

    private data class ParsedUri(
        val userInfo: String?,
        val host: String,
        val port: Int?,
        val query: Map<String, String>,
        val fragment: String,
        /** authority 端口段里的端口跳跃范围（hy2），如 "20000-30000"。 */
        val portRange: String? = null,
    )

    /**
     * 手动解析 scheme://[userinfo@]host[:port][/path][?query][#fragment]。
     * 不用 android.net.Uri：其 userInfo/fragment/query 已解码，旧代码再解码
     * 一次造成双重解码与 '+' 变空格；且对密码含 '@'、下划线主机等不友好。
     * 这里所有成分只 percent-decode 一次，'+' 始终保持字面。
     * userinfo 取 authority 中最后一个 '@' 之前部分，密码可含未编码 '@'。
     */
    private fun parseUri(link: String): ParsedUri? {
        val schemeEnd = link.indexOf("://")
        if (schemeEnd < 0) return null
        var rest = link.substring(schemeEnd + 3)
        val fragment = percentDecode(rest.substringAfter("#", ""))
        rest = rest.substringBefore("#")
        val query = parseQuery(rest.substringAfter("?", ""))
        rest = rest.substringBefore("?")
        val authority = rest.substringBefore("/")
        if (authority.isBlank()) return null
        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) percentDecode(authority.substring(0, at)) else null
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val (host, port, portRange) = parseHostPort(hostPort) ?: return null
        if (host.isBlank()) return null
        return ParsedUri(userInfo, host, port, query, fragment, portRange)
    }

    /**
     * 解析 host[:port]，支持 IPv6 字面 [::1]:8388 与 hy2 端口跳跃段
     * host:443,20000-30000 / host:20000-30000。
     * 返回 (host 不带括号, port?, portRange?)。
     */
    private fun parseHostPort(s: String): Triple<String, Int?, String?>? {
        val trimmed = s.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close < 0) return null
            val host = trimmed.substring(1, close)
            val tail = trimmed.substring(close + 1)
            if (tail.isEmpty()) return Triple(host, null, null)
            if (!tail.startsWith(":")) return null
            val (port, portRange) = parsePortPart(tail.substring(1)) ?: return null
            return Triple(host, port, portRange)
        }
        val colon = trimmed.lastIndexOf(':')
        if (colon < 0) return Triple(percentDecode(trimmed), null, null)
        val host = percentDecode(trimmed.substring(0, colon))
        val parsed = parsePortPart(trimmed.substring(colon + 1))
            ?: return Triple(trimmed, null, null) // 裸 IPv6（无端口）
        return Triple(host, parsed.first, parsed.second)
    }

    /** 端口段：443 / 443,20000-30000（主端口+跳跃）/ 20000-30000（仅跳跃）。 */
    private fun parsePortPart(portPart: String): Pair<Int?, String?>? = when {
        portPart.isEmpty() -> null
        portPart.all { it.isDigit() } -> portPart.toIntOrNull() to null
        portPart.matches(Regex("""\d+,\d+(-\d+)?(,\d+(-\d+)?)*""")) ->
            portPart.substringBefore(",").toIntOrNull() to portPart.substringAfter(",")
        portPart.matches(Regex("""\d+-\d+(,\d+(-\d+)?)*""")) ->
            portPart.substringBefore("-").toIntOrNull() to portPart
        else -> null
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = linkedMapOf<String, String>()
        raw.split("&").forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                map[percentDecode(pair.substring(0, eq))] = percentDecode(pair.substring(eq + 1))
            } else {
                map[percentDecode(pair)] = ""
            }
        }
        return map
    }

    /** 只做 %XX 解码（UTF-8），'+' 保持字面——fragment/path 不是表单编码。 */
    private fun percentDecode(s: String): String {
        if (!s.contains('%')) return s
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) {
                    bytes.write(v)
                    i += 3
                    continue
                }
            }
            val cp = Character.codePointAt(s, i)
            bytes.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
            i += Character.charCount(cp)
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun validPort(port: Int?, default: Int? = null): Int? =
        (port ?: default)?.takeIf { it in 1..65535 }

    private fun displayHostPort(host: String, port: Int): String =
        if (':' in host && !host.startsWith("[")) "[$host]:$port" else "$host:$port"

    private fun nameOrFallback(fragment: String, host: String, port: Int): String =
        sanitizeName(fragment).ifBlank { displayHostPort(host, port) }

    /** 名字去掉控制字符/换行，避免污染 YAML 与日志；其余原样保留（含 '+'）。 */
    private fun sanitizeName(raw: String): String =
        raw.replace(Regex("""[\u0000-\u001F\u007F]+"""), " ").trim()

    private fun parseAlpn(raw: String?): List<String>? =
        raw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

    private fun isTruthy(raw: String?): Boolean =
        raw != null && (raw == "1" || raw.equals("true", ignoreCase = true))

    private fun decodeBase64(s: String): String? {
        return runCatching {
            var clean = s.trim().replace("-", "+").replace("_", "/")
                .replace(Regex("""\s+"""), "")
            val pad = (4 - clean.length % 4) % 4
            clean += "=".repeat(pad)
            String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }

    /** 避免把普通 http(s) 订阅链接误判为 http 代理。 */
    private fun looksLikeProxyLink(link: String): Boolean {
        val uri = parseUri(link) ?: return false
        // 订阅链接通常带复杂路径/查询；只有形如 http://user:pass@host:port
        // 或 http://host:port 且无路径无查询时才认为是代理。
        val afterScheme = link.substringAfter("://").substringBefore("#")
        val path = afterScheme.substringAfter("/", "")
        return (path.isEmpty() || path.startsWith("?")) && uri.query.isEmpty() && uri.host.isNotBlank()
    }
}
