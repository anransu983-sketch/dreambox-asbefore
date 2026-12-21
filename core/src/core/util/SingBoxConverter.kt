/*
 * This file is part of DreamBox.
 *
 * DreamBox is a rebranded fork of FlyCat/YumeBox by YumeYucca (lm-firefly).
 * Original: https://github.com/lm-firefly/yumebox
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * Modified for DreamBox: adds best-effort sing-box JSON -> Mihomo proxy
 * config conversion.
 */

package com.suanran.dreambox.core.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import timber.log.Timber

/**
 * Best-effort converter: sing-box JSON config -> Mihomo YAML.
 *
 * 映射范围：outbounds（代理节点、selector/urltest -> proxy-groups、detour ->
 * dialer-proxy、direct/block -> DIRECT/REJECT）、route（rules/final/rule_set
 * -> rules/rule-providers）、dns（servers/final/rules -> dns/nameserver-policy）。
 * 无法映射的字段/规则一律写入 [ConvertResult.warnings] 明示，绝不静默丢弃；
 * 字段缺失/非法的坏节点计入 skipped 而不是 converted，避免一颗坏节点拖垮
 * 整份配置被 mihomo 拒载。detour 目标不可用时节点直接跳过（计 skipped），
 * 避免链式出口静默变直连。
 *
 * 字段名按 mihomo 文档口径：tuic 用 uuid+password；trojan/hysteria2/tuic 的
 * SNI 用 `sni`，vless/vmess 用 `servername`；uTLS 指纹用 `client-fingerprint`；
 * 传输层必须同时写 `network` 与对应 `*-opts` 才生效。
 */
object SingBoxConverter {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class ConvertResult(
        val yaml: String,
        val converted: Int,
        val skipped: Int,
        val warnings: List<String>,
    )

    /** True when [text] looks like a sing-box JSON config (has an `outbounds` array). */
    fun isSingBoxConfig(text: String): Boolean =
        try {
            val trimmed = text.trimStart()
            if (!trimmed.startsWith("{")) return false
            val root = json.parseToJsonElement(trimmed).jsonObject
            root["outbounds"] is JsonArray
        } catch (_: Exception) {
            false
        }

    /** Convert sing-box JSON text to a Mihomo YAML document, or null if not convertible. */
    fun convert(text: String): ConvertResult? =
        try {
            val root = json.parseToJsonElement(text.trim()).jsonObject
            val outbounds = root["outbounds"] as? JsonArray ?: return null
            convertConfig(root, outbounds)
        } catch (e: Exception) {
            Timber.w(e, "SingBoxConverter: failed to parse input")
            null
        }

    // ---------- internal model ----------

    private class ConvertedProxy(
        val map: MutableMap<String, Any?>,
        val tag: String,
        var name: String,
        val detourTag: String?,
    )

    private class GroupDef(
        val tag: String,
        var name: String,
        val type: String, // selector / urltest
        val memberTags: List<String>,
        val defaultTag: String?,
        val url: String?,
        val intervalSeconds: Int?,
        val tolerance: Int?,
        var resolvedMembers: List<String> = emptyList(),
    )

    private val proxyTypes = setOf(
        "vless", "vmess", "trojan", "shadowsocks", "hysteria2", "hysteria",
        "tuic", "wireguard", "socks", "http",
    )

    private fun convertConfig(root: JsonObject, outbounds: JsonArray): ConvertResult? {
        val warnings = mutableListOf<String>()
        var skipped = 0

        val unmappedTop = root.keys.filter { it !in setOf("outbounds", "route", "dns") }
        if (unmappedTop.isNotEmpty()) {
            warn(
                warnings,
                "top-level sections not mapped (app defaults apply): ${unmappedTop.joinToString(", ")}",
            )
        }

        val proxies = mutableListOf<ConvertedProxy>()
        val groups = mutableListOf<GroupDef>()
        val directTags = mutableSetOf<String>()
        val blockTags = mutableSetOf<String>()
        val dnsTags = mutableSetOf<String>()
        val seenTags = mutableSetOf<String>()
        val usedNames = mutableSetOf("DIRECT", "REJECT", "GLOBAL", "PASS", "COMPATIBLE")

        fun allocateName(rawTag: String, fallback: String): String {
            val base = sanitizeName(rawTag).ifBlank { fallback }
            var name = base
            var dup = 2
            while (!usedNames.add(name)) name = "$base-${dup++}"
            if (name != base) {
                warn(warnings, "name '$base' is reserved or duplicated, renamed to '$name'")
            }
            return name
        }

        // 第一遍：转换节点、登记组与特殊出站。名字按出现顺序分配，节点与组共用命名空间。
        outbounds.forEachIndexed { index, element ->
            val ob = element as? JsonObject ?: run {
                skipped++
                warn(warnings, "outbound #$index is not an object, skipped")
                return@forEachIndexed
            }
            val type = ob.str("type").orEmpty()
            val tag = ob.str("tag").orEmpty()
            if (tag.isNotBlank() && !seenTags.add(tag)) {
                warn(warnings, "duplicate outbound tag '$tag'; references resolve to the first one")
            }
            when (type) {
                in proxyTypes -> {
                    val proxy = try {
                        convertOutbound(ob, warnings)
                    } catch (e: Exception) {
                        warn(warnings, "outbound #$index (${tag.ifBlank { type }}): ${e.message}, skipped")
                        Timber.w(e, "SingBoxConverter: failed to convert outbound #$index")
                        null
                    }
                    if (proxy == null) {
                        skipped++
                    } else {
                        proxy.name = allocateName(tag, "sb-$type-$index")
                        proxy.map["name"] = proxy.name
                        proxies += proxy
                    }
                }
                "selector", "urltest" -> {
                    val members = ob.strList("outbounds")
                    if (members.isEmpty()) {
                        skipped++
                        warn(warnings, "[${tag.ifBlank { type }}] $type group has no outbounds, skipped")
                    } else {
                        if (ob.str("detour") != null) {
                            warn(warnings, "[$tag] group detour not mapped")
                        }
                        if (ob.bool("interrupt_exist_connections") == true) {
                            warn(warnings, "[$tag] interrupt_exist_connections not mapped")
                        }
                        groups += GroupDef(
                            tag = tag,
                            name = allocateName(tag, "sb-$type-$index"),
                            type = type,
                            memberTags = members,
                            defaultTag = ob.str("default"),
                            url = ob.str("url"),
                            intervalSeconds = durationSeconds(ob["interval"]),
                            tolerance = ob.int("tolerance"),
                        )
                    }
                }
                "direct" -> directTags += tag
                "block" -> blockTags += tag
                "dns" -> dnsTags += tag
                "anytls" -> {
                    skipped++
                    warn(warnings, "[$tag] anytls not mapped (kernel support unconfirmed), skipped")
                }
                else -> {
                    skipped++
                    warn(warnings, "[$tag] unsupported outbound type '$type', skipped")
                }
            }
        }

        // 名字解析：tag -> 最终名字 / DIRECT / REJECT；不可用返回 null。
        fun resolveName(tag: String): String? = when (tag) {
            in directTags -> "DIRECT"
            in blockTags -> "REJECT"
            else -> proxies.firstOrNull { it.tag == tag }?.name
                ?: groups.firstOrNull { it.tag == tag }?.name
        }

        // 第二遍：detour 与组成员的级联校验。detour 目标不可用/成环的节点跳过，
        // 空组移除；任一移除都可能引发新的不可用，循环到稳定。警告去重防刷屏。
        val warnedKeys = mutableSetOf<String>()
        fun warnOnce(key: String, message: String) {
            if (warnedKeys.add(key)) warn(warnings, message)
        }
        var changed = true
        while (changed) {
            changed = false
            proxies.toList().forEach { proxy ->
                val detour = proxy.detourTag ?: return@forEach
                when {
                    detour == proxy.tag -> {
                        proxies.remove(proxy); skipped++; changed = true
                        warnOnce(
                            "detour-self-${proxy.tag}",
                            "[${proxy.tag}] detour points to itself, node skipped",
                        )
                    }
                    detour in directTags -> Unit // 直连 detour 等价无 dialer-proxy，下方统一提示
                    resolveName(detour) == null || detour in blockTags || detour in dnsTags -> {
                        proxies.remove(proxy); skipped++; changed = true
                        warnOnce(
                            "detour-missing-${proxy.tag}",
                            "[${proxy.tag}] detour '$detour' unavailable; node skipped " +
                                "instead of silently dialing directly",
                        )
                    }
                }
            }
            val cycleTags = findDetourCycleTags(proxies)
            if (cycleTags.isNotEmpty()) {
                proxies.removeAll { it.tag in cycleTags }
                skipped += cycleTags.size
                changed = true
                warnOnce(
                    "detour-cycle-${cycleTags.sorted().joinToString()}",
                    "detour cycle among ${cycleTags.sorted().joinToString(", ")}, those nodes skipped",
                )
            }
            val groupCycleTags = findGroupCycleTags(groups)
            if (groupCycleTags.isNotEmpty()) {
                val removed = groups.count { it.tag in groupCycleTags }
                groups.removeAll { it.tag in groupCycleTags }
                skipped += removed
                changed = true
                warnOnce(
                    "group-cycle-${groupCycleTags.sorted().joinToString()}",
                    "proxy-group cycle among ${groupCycleTags.sorted().joinToString(", ")}, those groups skipped",
                )
            }
            groups.toList().forEach { group ->
                val members = mutableListOf<String>()
                group.memberTags.forEach { memberTag ->
                    if (memberTag == group.tag) {
                        warnOnce(
                            "group-self-${group.tag}",
                            "[${group.tag}] group contains itself, self-reference dropped",
                        )
                        return@forEach
                    }
                    val resolved = resolveName(memberTag)
                    when {
                        resolved != null -> if (resolved !in members) members += resolved
                        memberTag in dnsTags -> warnOnce(
                            "group-dns-${group.tag}-$memberTag",
                            "[${group.tag}] member '$memberTag' is a dns outbound, dropped from group",
                        )
                        else -> warnOnce(
                            "group-missing-${group.tag}-$memberTag",
                            "[${group.tag}] member '$memberTag' unavailable, dropped from group",
                        )
                    }
                }
                group.resolvedMembers = members
                if (members.isEmpty()) {
                    groups.remove(group); skipped++; changed = true
                    warnOnce("group-empty-${group.tag}", "[${group.tag}] group has no usable members, skipped")
                }
            }
            // detour 指向包含自身的组会形成拨号环，跳过该节点。
            proxies.toList().forEach { proxy ->
                val detourGroup = groups.firstOrNull { it.tag == proxy.detourTag }
                if (detourGroup != null && proxy.name in detourGroup.resolvedMembers) {
                    proxies.remove(proxy); skipped++; changed = true
                    warnOnce(
                        "detour-group-self-${proxy.tag}",
                        "[${proxy.tag}] detour group '${proxy.detourTag}' contains itself, node skipped",
                    )
                }
            }
        }

        if (proxies.isEmpty()) return null

        // detour -> dialer-proxy（此时目标必然可用）。
        proxies.forEach { proxy ->
            val detour = proxy.detourTag ?: return@forEach
            if (detour in directTags) {
                warn(warnings, "[${proxy.tag}] detour is a direct outbound, dialer-proxy omitted")
            } else {
                resolveName(detour)?.let { proxy.map["dialer-proxy"] = it }
            }
        }

        val proxyGroups = groups.map { group ->
            val m = linkedMapOf<String, Any?>("name" to group.name)
            if (group.type == "selector") {
                m["type"] = "select"
                var members = group.resolvedMembers
                // mihomo select 组无 default 字段，默认选中第一个：把 default 提到首位。
                val defaultName = group.defaultTag?.let { resolveName(it) }
                if (defaultName != null && defaultName in members) {
                    members = listOf(defaultName) + members.filter { it != defaultName }
                } else if (group.defaultTag != null) {
                    warn(warnings, "[${group.tag}] default '${group.defaultTag}' unavailable, ignored")
                }
                m["proxies"] = members
            } else {
                m["type"] = "url-test"
                m["proxies"] = group.resolvedMembers
                m["url"] = group.url?.takeIf { it.isNotBlank() }
                    ?: "http://www.gstatic.com/generate_204".also {
                        warn(warnings, "[${group.tag}] urltest url missing, using generate_204 default")
                    }
                m["interval"] = group.intervalSeconds?.takeIf { it > 0 }
                    ?: 300.also {
                        warn(warnings, "[${group.tag}] urltest interval missing, using 300s default")
                    }
                group.tolerance?.takeIf { it > 0 }?.let { m["tolerance"] = it }
            }
            m
        }

        // route / dns 映射（需要已解析的名字）。
        val route = root.obj("route")
        val ruleProviders = linkedMapOf<String, Any?>()
        val rules = mutableListOf<String>()
        if (route != null) {
            mapRuleProviders(route, warnings, ruleProviders)
            mapRoute(route, warnings, ::resolveName, ruleProviders.keys, rules)
            if (rules.none { it.startsWith("MATCH,") }) {
                // sing-box 未匹配流量走 final/第一个出站，mihomo 无 MATCH 则直连；
                // 合成兜底 MATCH 并明示，避免静默直连。
                val target = groups.firstOrNull()?.name ?: proxies.first().name
                rules += "MATCH,$target"
                warn(warnings, "route has no usable final; synthesized MATCH,$target (verify routing)")
            }
        } else if (groups.isNotEmpty() || proxies.isNotEmpty()) {
            // 无 route 时 sing-box 默认走第一个出站；合成 MATCH 明示，避免静默直连。
            val target = groups.firstOrNull()?.name ?: proxies.first().name
            rules += "MATCH,$target"
            warn(warnings, "no route section; synthesized MATCH,$target (verify routing after import)")
        }

        val dns = root.obj("dns")?.let {
            mapDns(it, warnings, ::resolveName, directTags, ruleProviders.keys)
        }

        val doc = linkedMapOf<String, Any?>(
            "proxies" to proxies.map { deepClean(it.map) },
        )
        if (proxyGroups.isNotEmpty()) doc["proxy-groups"] = proxyGroups.map { deepClean(it) }
        if (ruleProviders.isNotEmpty()) doc["rule-providers"] = ruleProviders
        if (rules.isNotEmpty()) doc["rules"] = rules
        if (!dns.isNullOrEmpty()) doc["dns"] = dns

        val safeWarnings = warnings.map { sanitizeLine(it) }
        val yaml = buildString {
            appendLine("# Converted from sing-box JSON by DreamBox (best-effort).")
            appendLine(
                "# ${proxies.size} proxies, ${proxyGroups.size} proxy-groups converted, $skipped skipped.",
            )
            if (safeWarnings.isNotEmpty()) {
                appendLine("# Warnings:")
                safeWarnings.take(30).forEach { appendLine("# - ${it.take(200)}") }
                if (safeWarnings.size > 30) {
                    appendLine("# - ... and ${safeWarnings.size - 30} more warnings (see app log)")
                }
            }
            append(YamlCodec.dumpMap(doc))
        }
        return ConvertResult(yaml, proxies.size, skipped, safeWarnings)
    }

    /** 在 proxy->proxy 的 detour 图中找环成员（tag 集合）。 */
    private fun findDetourCycleTags(proxies: List<ConvertedProxy>): Set<String> {
        val byTag = proxies.associateBy { it.tag }
        val state = mutableMapOf<String, Int>() // 0=未访 1=栈中 2=完成
        val cycle = mutableSetOf<String>()
        fun visit(tag: String, stack: MutableList<String>) {
            state[tag] = 1
            stack += tag
            val next = byTag[tag]?.detourTag
            if (next != null && byTag.containsKey(next)) {
                when (state[next] ?: 0) {
                    1 -> cycle += stack.subList(stack.indexOf(next), stack.size)
                    0 -> visit(next, stack)
                }
            }
            stack.removeAt(stack.lastIndex)
            state[tag] = 2
        }
        proxies.forEach { if ((state[it.tag] ?: 0) == 0) visit(it.tag, mutableListOf()) }
        return cycle
    }

    /** 在 group->group 的成员引用图中找环成员（tag 集合）。 */
    private fun findGroupCycleTags(groups: List<GroupDef>): Set<String> {
        val groupTags = groups.map { it.tag }.toSet()
        val edges = groups.associate { group ->
            group.tag to group.memberTags.filter { it in groupTags && it != group.tag }
        }
        val state = mutableMapOf<String, Int>()
        val cycle = mutableSetOf<String>()
        fun visit(tag: String, stack: MutableList<String>) {
            state[tag] = 1
            stack += tag
            edges[tag].orEmpty().forEach { next ->
                when (state[next] ?: 0) {
                    1 -> cycle += stack.subList(stack.indexOf(next), stack.size)
                    0 -> visit(next, stack)
                }
            }
            stack.removeAt(stack.lastIndex)
            state[tag] = 2
        }
        groups.forEach { if ((state[it.tag] ?: 0) == 0) visit(it.tag, mutableListOf()) }
        return cycle
    }

    // ---------- outbound conversion ----------

    /**
     * 转换单个代理出站。必填字段缺失/非法、传输或 obfs 无法映射时返回 null
     * 并写 warning（计入 skipped），不生成坏节点。
     */
    private fun convertOutbound(ob: JsonObject, warnings: MutableList<String>): ConvertedProxy? {
        val type = ob.str("type").orEmpty()
        val tag = ob.str("tag").orEmpty()
        val m = linkedMapOf<String, Any?>("name" to tag)
        val detour = ob.str("detour")?.takeIf { it.isNotBlank() }

        fun fail(reason: String): ConvertedProxy? {
            warn(warnings, "[$tag] $reason, skipped")
            return null
        }
        fun done(): ConvertedProxy {
            if (ob.bool("tcp_fast_open") == true &&
                type in setOf("vless", "vmess", "trojan", "shadowsocks", "socks", "http")
            ) {
                m["tfo"] = true
            }
            warnUnmappedCommon(ob, warnings, tag)
            warnUnknownKeys(ob, type, warnings, tag)
            return ConvertedProxy(m, tag, tag, detour)
        }
        // server/port 校验（wireguard 多 peer 形态除外，单独处理）。
        fun requireServerPort(): Boolean {
            val server = ob.str("server")?.trim()?.takeIf { it.isNotBlank() }
            val port = ob.int("server_port")?.takeIf { it in 1..65535 }
            if (server == null || port == null) {
                warn(warnings, "[$tag] missing/invalid server or server_port, skipped")
                return false
            }
            m["server"] = server
            m["port"] = port
            return true
        }
        fun noTransport(): Boolean {
            val t = ob.obj("transport")?.str("type")
            if (t != null && t != "tcp") {
                warn(warnings, "[$tag] transport '$t' not supported for $type in mihomo, skipped")
                return false
            }
            return true
        }

        when (type) {
            "vless" -> {
                if (!requireServerPort()) return null
                m["type"] = "vless"
                m["uuid"] = ob.str("uuid")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing uuid")
                ob.str("flow")?.takeIf { it.isNotBlank() }?.let { m["flow"] = it }
                ob.str("packet_encoding")?.takeIf { it.isNotBlank() }
                    ?.let { m["packet-encoding"] = it }
                ob.str("encryption")?.takeIf { it.isNotBlank() && it != "none" }
                    ?.let { m["encryption"] = it }
                applyUdp(m, ob, defaultUdp = true)
                if (!applyTls(ob, m, warnings, tag, type)) return null
                if (!applyTransport(ob, m, warnings, tag)) return null
                applyMultiplex(ob, m, warnings, tag)
                applyUdpOverTcp(ob, m)
            }
            "vmess" -> {
                if (!requireServerPort()) return null
                m["type"] = "vmess"
                m["uuid"] = ob.str("uuid")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing uuid")
                val alterId = ob.int("alter_id") ?: 0
                if (alterId < 0) return fail("negative alter_id")
                m["alterId"] = alterId
                ob.str("security")?.takeIf { it.isNotBlank() }?.let { m["cipher"] = it }
                if (ob.bool("global_padding") == true) m["global-padding"] = true
                if (ob.bool("authenticated_length") == true) m["authenticated-length"] = true
                applyUdp(m, ob, defaultUdp = true)
                if (!applyTls(ob, m, warnings, tag, type)) return null
                if (!applyTransport(ob, m, warnings, tag)) return null
                applyMultiplex(ob, m, warnings, tag)
                applyUdpOverTcp(ob, m)
            }
            "trojan" -> {
                if (!requireServerPort()) return null
                m["type"] = "trojan"
                m["password"] = ob.str("password")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing password")
                applyUdp(m, ob, defaultUdp = true)
                if (!applyTls(ob, m, warnings, tag, type)) return null
                if (!applyTransport(ob, m, warnings, tag)) return null
                applyMultiplex(ob, m, warnings, tag)
                applyUdpOverTcp(ob, m)
            }
            "shadowsocks" -> {
                if (!requireServerPort()) return null
                m["type"] = "ss"
                m["cipher"] = ob.str("method")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing method")
                m["password"] = ob.str("password")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing password")
                // sing-box 的 plugin 是字符串、plugin_opts 也是字符串（非对象）。
                val plugin = ob.str("plugin")?.takeIf { it.isNotBlank() }
                if (plugin != null) {
                    val pluginOpts = ob.str("plugin_opts")?.takeIf { it.isNotBlank() }
                    val pluginString = if (pluginOpts != null) "$plugin;$pluginOpts" else plugin
                    if (!NodeLinkParser.applySsPlugin(m, pluginString)) {
                        return fail("shadowsocks plugin '$plugin' has no mihomo equivalent")
                    }
                } else if (ob["plugin"] != null) {
                    return fail("shadowsocks plugin is not a string")
                }
                applyUdp(m, ob, defaultUdp = true)
                if (!noTransport()) return null
                applyMultiplex(ob, m, warnings, tag)
                applyUdpOverTcp(ob, m)
            }
            "hysteria2" -> {
                if (!requireServerPort()) return null
                m["type"] = "hysteria2"
                m["password"] = (ob.str("password") ?: ob.str("auth"))
                    ?.takeIf { it.isNotBlank() } ?: return fail("missing password")
                ob.obj("obfs")?.let { obfs ->
                    val obfsType = obfs.str("type")?.lowercase()
                    if (obfsType != "salamander" && obfsType != "gecko") {
                        return fail("hysteria2 obfs type '$obfsType' has no mihomo equivalent")
                    }
                    val obfsPassword = obfs.str("password")?.takeIf { it.isNotBlank() }
                        ?: return fail("hysteria2 obfs missing password")
                    m["obfs"] = obfsType
                    m["obfs-password"] = obfsPassword
                }
                applyUpDown(ob, m)
                // 端口跳跃：server_ports ["20000:30000", ...] -> ports "20000-30000,..."
                val serverPorts = ob.strList("server_ports")
                if (serverPorts.isNotEmpty()) {
                    m["ports"] = serverPorts.joinToString(",") { it.replace(":", "-").trim() }
                }
                durationSeconds(ob["hop_interval"])?.takeIf { it > 0 }
                    ?.let { m["hop-interval"] = it }
                if (!noTransport()) return null
                if (!applyTls(ob, m, warnings, tag, type)) return null
            }
            "hysteria" -> {
                if (!requireServerPort()) return null
                m["type"] = "hysteria"
                val auth = ob.obj("auth")
                (ob.str("auth_str") ?: auth?.str("value") ?: auth?.str("password"))
                    ?.takeIf { it.isNotBlank() }?.let { m["auth-str"] = it }
                // sing-box v1 obfs 是字符串（obfs 密码），mihomo hysteria 同名字段。
                ob.str("obfs")?.takeIf { it.isNotBlank() }?.let { m["obfs"] = it }
                applyUpDown(ob, m)
                if (!noTransport()) return null
                if (!applyTls(ob, m, warnings, tag, type)) return null
            }
            "tuic" -> {
                if (!requireServerPort()) return null
                m["type"] = "tuic"
                // mihomo tuic 用 uuid+password（token 是旧版字段，写了认证必失败）。
                m["uuid"] = ob.str("uuid")?.takeIf { it.isNotBlank() }
                    ?: return fail("missing uuid")
                ob.str("password")?.takeIf { it.isNotBlank() }?.let { m["password"] = it }
                ob.str("congestion_control")?.takeIf { it.isNotBlank() }
                    ?.let { m["congestion-controller"] = it }
                ob.str("udp_relay_mode")?.takeIf { it.isNotBlank() }
                    ?.let { m["udp-relay-mode"] = it }
                if (ob.bool("udp_over_stream") == true && m["udp-relay-mode"] == null) {
                    m["udp-relay-mode"] = "quic"
                    warn(warnings, "[$tag] tuic udp_over_stream mapped to udp-relay-mode: quic (verify)")
                }
                if (ob.bool("zero_rtt_handshake") == true) m["reduce-rtt"] = true
                durationMillis(ob["heartbeat"])?.takeIf { it > 0 }
                    ?.let { m["heartbeat-interval"] = it }
                if (!noTransport()) return null
                if (!applyTls(ob, m, warnings, tag, type)) return null
            }
            "wireguard" -> {
                if (!convertWireGuard(ob, m, warnings, tag)) return null
            }
            "socks" -> {
                if (!requireServerPort()) return null
                val version = ob.str("version") ?: ob.int("version")?.toString()
                if (version != null && version != "5") {
                    return fail("socks version $version has no mihomo equivalent (only socks5)")
                }
                m["type"] = "socks5"
                ob.str("username")?.takeIf { it.isNotBlank() }?.let { m["username"] = it }
                ob.str("password")?.takeIf { it.isNotBlank() }?.let { m["password"] = it }
                applyUdp(m, ob, defaultUdp = true)
                if (ob.obj("tls")?.bool("enabled") == true) {
                    warn(warnings, "[$tag] socks over TLS not mapped")
                }
            }
            "http" -> {
                if (!requireServerPort()) return null
                m["type"] = "http"
                ob.str("username")?.takeIf { it.isNotBlank() }?.let { m["username"] = it }
                ob.str("password")?.takeIf { it.isNotBlank() }?.let { m["password"] = it }
                ob.str("path")?.takeIf { it.isNotBlank() }?.let {
                    warn(warnings, "[$tag] http proxy path not mapped")
                }
                ob.obj("headers")?.let { headers ->
                    val mapped = linkedMapOf<String, Any?>()
                    headers.entries.forEach { (k, v) -> v.str()?.let { mapped[k] = it } }
                    if (mapped.isNotEmpty()) m["headers"] = mapped
                }
                if (!applyTls(ob, m, warnings, tag, type)) return null
            }
            else -> return null
        }
        return done()
    }

    private fun convertWireGuard(
        ob: JsonObject,
        m: MutableMap<String, Any?>,
        warnings: MutableList<String>,
        tag: String,
    ): Boolean {
        fun fail(reason: String): Boolean {
            warn(warnings, "[$tag] $reason, skipped")
            return false
        }
        m["type"] = "wireguard"
        m["private-key"] = ob.str("private_key")?.takeIf { it.isNotBlank() }
            ?: return fail("missing private_key")
        // local_address 列表按 v4/v6 拆到 mihomo 的 ip / ipv6。
        val localAddresses = ob.strList("local_address")
        val v4 = localAddresses.filter { ':' !in it }
        val v6 = localAddresses.filter { ':' in it }
        if (v4.isNotEmpty()) m["ip"] = if (v4.size == 1) v4[0] else v4
        if (v6.isNotEmpty()) m["ipv6"] = if (v6.size == 1) v6[0] else v6
        if (localAddresses.isEmpty()) {
            warn(warnings, "[$tag] wireguard local_address missing; set ip after import")
        }
        ob.int("mtu")?.takeIf { it > 0 }?.let { m["mtu"] = it }

        val peers = ob.arr("peers")
        if (!peers.isNullOrEmpty()) {
            val mappedPeers = mutableListOf<Map<String, Any?>>()
            peers.forEach { element ->
                val p = element as? JsonObject ?: return fail("wireguard peer is not an object")
                val server = p.str("server")?.trim()?.takeIf { it.isNotBlank() }
                    ?: return fail("wireguard peer missing server")
                val port = p.int("server_port")?.takeIf { it in 1..65535 }
                    ?: return fail("wireguard peer missing/invalid server_port")
                val publicKey = p.str("public_key")?.takeIf { it.isNotBlank() }
                    ?: return fail("wireguard peer missing public_key")
                val peer = linkedMapOf<String, Any?>(
                    "public-key" to publicKey,
                    // IPv6 endpoint 必须加括号，否则 host:port 无法拆分。
                    "endpoint" to formatHostPort(server, port),
                )
                p.str("pre_shared_key")?.takeIf { it.isNotBlank() }
                    ?.let { peer["pre-shared-key"] = it }
                p.strList("allowed_ips").takeIf { it.isNotEmpty() }
                    ?.let { peer["allowed-ips"] = it }
                parseReserved(p["reserved"])?.let { peer["reserved"] = it }
                mappedPeers += peer
            }
            m["peers"] = mappedPeers
        } else {
            // 旧式单 peer 形态：server/server_port + peer_public_key 在顶层。
            val server = ob.str("server")?.trim()?.takeIf { it.isNotBlank() }
                ?: return fail("missing server")
            val port = ob.int("server_port")?.takeIf { it in 1..65535 }
                ?: return fail("missing/invalid server_port")
            m["server"] = server
            m["port"] = port
            m["public-key"] = ob.str("peer_public_key")?.takeIf { it.isNotBlank() }
                ?: return fail("missing peer_public_key")
            ob.str("pre_shared_key")?.takeIf { it.isNotBlank() }
                ?.let { m["pre-shared-key"] = it }
            parseReserved(ob["reserved"])?.let { m["reserved"] = it }
        }
        warn(warnings, "[$tag] wireguard: verify endpoint/allowed-ips after import")
        return true
    }

    /** reserved 可能是 [0,0,0] 数组或 base64 字符串；mihomo 用整数数组。 */
    private fun parseReserved(element: JsonElement?): List<Int>? = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            .takeIf { it.isNotEmpty() }
        is JsonPrimitive -> element.takeIf { it.isString }?.content?.let { b64 ->
            runCatching {
                android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    .map { it.toInt() and 0xFF }
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        else -> null
    }

    /**
     * udp 不无条件写 true：sing-box 的 network 字段限制 tcp/udp 时如实映射；
     * 未限制时仅对 UDP 中继有意义的协议（ss/vmess/vless/trojan/socks5）写
     * udp: true（与 sing-box 默认启用 UDP 一致）。hy2/tuic/wireguard 本身即
     * UDP/隧道协议，不写 udp 字段。
     */
    private fun applyUdp(m: MutableMap<String, Any?>, ob: JsonObject, defaultUdp: Boolean) {
        when (ob.str("network")?.lowercase()) {
            "tcp" -> m["udp"] = false
            "udp" -> m["udp"] = true
            else -> if (defaultUdp) m["udp"] = true
        }
    }

    private fun applyUpDown(ob: JsonObject, m: MutableMap<String, Any?>) {
        (ob.str("up")?.takeIf { it.isNotBlank() }
            ?: ob.int("up_mbps")?.takeIf { it > 0 }?.let { "$it Mbps" })
            ?.let { m["up"] = it }
        (ob.str("down")?.takeIf { it.isNotBlank() }
            ?: ob.int("down_mbps")?.takeIf { it > 0 }?.let { "$it Mbps" })
            ?.let { m["down"] = it }
    }

    private fun applyUdpOverTcp(ob: JsonObject, m: MutableMap<String, Any?>) {
        when (val uot = ob["udp_over_tcp"]) {
            is JsonPrimitive -> if (uot.booleanOrNull == true) m["udp-over-tcp"] = true
            is JsonObject -> if (uot.bool("enabled") == true) {
                m["udp-over-tcp"] = true
                uot.int("version")?.takeIf { it > 0 }?.let { m["udp-over-tcp-version"] = it }
            }
            else -> Unit
        }
    }

    private fun applyMultiplex(
        ob: JsonObject,
        m: MutableMap<String, Any?>,
        warnings: MutableList<String>,
        tag: String,
    ) {
        val mux = ob.obj("multiplex") ?: return
        if (mux.bool("enabled") != true) return
        val smux = linkedMapOf<String, Any?>("enabled" to true)
        mux.str("protocol")?.lowercase()?.let { protocol ->
            if (protocol in setOf("smux", "yamux", "h2mux")) {
                smux["protocol"] = protocol
            } else {
                warn(warnings, "[$tag] multiplex protocol '$protocol' not mapped")
            }
        }
        mux.int("max_connections")?.takeIf { it > 0 }?.let { smux["max-connections"] = it }
        mux.int("min_streams")?.takeIf { it > 0 }?.let { smux["min-streams"] = it }
        mux.int("max_streams")?.takeIf { it > 0 }?.let { smux["max-streams"] = it }
        if (mux.bool("padding") == true) smux["padding"] = true
        mux.obj("brutal")?.takeIf { it.bool("enabled") == true }?.let { brutal ->
            val opts = linkedMapOf<String, Any?>("enabled" to true)
            brutal.int("up_mbps")?.takeIf { it > 0 }?.let { opts["up"] = it }
            brutal.int("down_mbps")?.takeIf { it > 0 }?.let { opts["down"] = it }
            smux["brutal-opts"] = opts
        }
        m["smux"] = smux
    }

    /** sing-box 通用拨号字段中 mihomo 无对应项的，聚合一条 warning 明示。 */
    private fun warnUnmappedCommon(ob: JsonObject, warnings: MutableList<String>, tag: String) {
        val unmappedDial = listOf(
            "bind_interface", "inet4_bind_address", "inet6_bind_address", "routing_mark",
            "reuse_addr", "connect_timeout", "domain_strategy", "fallback_delay",
            "tcp_multi_path", "udp_fragment", "domain_resolver",
        ).filter { ob[it] != null }
        if (unmappedDial.isNotEmpty()) {
            warn(warnings, "[$tag] dial fields not mapped: ${unmappedDial.joinToString(", ")}")
        }
    }

    private val commonKnownKeys = setOf(
        "type", "tag", "server", "server_port", "detour", "network", "tls", "transport",
        "multiplex", "udp_over_tcp", "tcp_fast_open",
        "bind_interface", "inet4_bind_address", "inet6_bind_address", "routing_mark",
        "reuse_addr", "connect_timeout", "domain_strategy", "fallback_delay",
        "tcp_multi_path", "udp_fragment", "domain_resolver",
    )

    private val typeKnownKeys: Map<String, Set<String>> = mapOf(
        "vless" to setOf("uuid", "flow", "packet_encoding", "encryption"),
        "vmess" to setOf(
            "uuid", "alter_id", "security", "global_padding", "authenticated_length",
        ),
        "trojan" to setOf("password"),
        "shadowsocks" to setOf("method", "password", "plugin", "plugin_opts"),
        "hysteria2" to setOf(
            "password", "auth", "obfs", "up", "down", "up_mbps", "down_mbps",
            "server_ports", "hop_interval",
        ),
        "hysteria" to setOf("auth_str", "auth", "obfs", "up", "down", "up_mbps", "down_mbps"),
        "tuic" to setOf(
            "uuid", "password", "congestion_control", "udp_relay_mode",
            "udp_over_stream", "zero_rtt_handshake", "heartbeat",
        ),
        "wireguard" to setOf(
            "private_key", "peer_public_key", "pre_shared_key", "local_address",
            "mtu", "peers", "reserved",
        ),
        "socks" to setOf("version", "username", "password"),
        "http" to setOf("username", "password", "path", "headers"),
    )

    /** 未识别的出站字段聚合 warning，避免静默丢弃。 */
    private fun warnUnknownKeys(
        ob: JsonObject,
        type: String,
        warnings: MutableList<String>,
        tag: String,
    ) {
        val known = commonKnownKeys + (typeKnownKeys[type] ?: emptySet())
        val unknown = ob.keys.filter { it !in known }
        if (unknown.isNotEmpty()) {
            warn(warnings, "[$tag] fields not mapped: ${unknown.joinToString(", ")}")
        }
    }

    // ---------- TLS ----------

    /**
     * 映射 tls 块。@return false 表示节点应跳过（强制 TLS 协议却禁用 TLS、
     * reality 缺 public_key）。
     * SNI 字段名按协议区分：vless/vmess 用 servername，
     * trojan/hysteria/hysteria2/tuic/http 用 sni；uTLS 指纹用 client-fingerprint。
     */
    private fun applyTls(
        ob: JsonObject,
        m: MutableMap<String, Any?>,
        warnings: MutableList<String>,
        tag: String,
        protocol: String,
    ): Boolean {
        val tlsMandatory = protocol in setOf("trojan", "hysteria", "hysteria2", "tuic")
        val tls = ob.obj("tls")
        if (tls == null) {
            // trojan/hy2/tuic 在 mihomo 中 TLS 为协议内含，无需 tls 字段；
            // sing-box 配置省略 tls 块时按默认 SNI=server 转换。
            return true
        }
        if (tls.bool("enabled") == false) {
            if (tlsMandatory) {
                warn(warnings, "[$tag] $protocol requires TLS but tls.enabled=false, skipped")
                return false
            }
            return true
        }
        if (protocol in setOf("vless", "vmess", "http")) m["tls"] = true
        val sniField = if (protocol in setOf("vless", "vmess")) "servername" else "sni"
        tls.str("server_name")?.takeIf { it.isNotBlank() }?.let { m[sniField] = it }
        if (tls.bool("insecure") == true) m["skip-cert-verify"] = true
        tls.strList("alpn").takeIf { it.isNotEmpty() }?.let { m["alpn"] = it }
        tls.obj("utls")?.takeIf { it.bool("enabled") != false }
            ?.str("fingerprint")?.takeIf { it.isNotBlank() }
            ?.let { m["client-fingerprint"] = it }
        tls.obj("reality")?.takeIf { it.bool("enabled") != false }?.let { reality ->
            if (protocol != "vless") {
                warn(warnings, "[$tag] reality on $protocol not mapped")
            } else {
                val publicKey = reality.str("public_key")?.takeIf { it.isNotBlank() }
                if (publicKey == null) {
                    warn(warnings, "[$tag] reality missing public_key, skipped")
                    return false
                }
                val opts = linkedMapOf<String, Any?>("public-key" to publicKey)
                reality.str("short_id")?.takeIf { it.isNotBlank() }
                    ?.let { opts["short-id"] = it }
                m["reality-opts"] = opts
            }
        }
        val unmappedTls = mutableListOf<String>()
        if (tls.bool("disable_sni") == true) unmappedTls += "disable_sni"
        listOf(
            "certificate", "certificate_path", "certificate_public_key_sha256",
            "min_version", "max_version", "cipher_suites", "curve_preferences",
            "fragment", "record_fragment", "kernel_tx", "kernel_rx",
        ).filter { tls[it] != null }.forEach { unmappedTls += it }
        if (tls.obj("ech")?.bool("enabled") == true) unmappedTls += "ech"
        if (unmappedTls.isNotEmpty()) {
            warn(warnings, "[$tag] tls fields not mapped: ${unmappedTls.joinToString(", ")}")
        }
        return true
    }

    // ---------- transport ----------

    /**
     * 映射 transport 块。必须同时写 network 与对应 *-opts，mihomo 才启用
     * 该传输；只写 opts 会按裸 tcp 拨号。
     * @return false 表示传输无法映射（httpupgrade/quic/未知），节点应跳过。
     */
    private fun applyTransport(
        ob: JsonObject,
        m: MutableMap<String, Any?>,
        warnings: MutableList<String>,
        tag: String,
    ): Boolean {
        val transport = ob.obj("transport") ?: return true
        when (transport.str("type")?.lowercase()) {
            "ws" -> {
                m["network"] = "ws"
                val opts = linkedMapOf<String, Any?>()
                transport.str("path")?.takeIf { it.isNotBlank() }?.let { opts["path"] = it }
                transport.obj("headers")?.let { headers ->
                    val mapped = linkedMapOf<String, Any?>()
                    headers.entries.forEach { (k, v) ->
                        headerValue(v)?.let { mapped[k] = it }
                    }
                    if (mapped.isNotEmpty()) opts["headers"] = mapped
                }
                transport.int("max_early_data")?.takeIf { it > 0 }
                    ?.let { opts["max-early-data"] = it }
                transport.str("early_data_header_name")?.takeIf { it.isNotBlank() }
                    ?.let { opts["early-data-header-name"] = it }
                if (opts.isNotEmpty()) m["ws-opts"] = opts
            }
            "grpc" -> {
                m["network"] = "grpc"
                val opts = linkedMapOf<String, Any?>()
                transport.str("service_name")?.takeIf { it.isNotBlank() }
                    ?.let { opts["grpc-service-name"] = it }
                if (opts.isNotEmpty()) m["grpc-opts"] = opts
                val unmapped = listOf("idle_timeout", "ping_timeout", "permit_without_stream")
                    .filter { transport[it] != null }
                if (unmapped.isNotEmpty()) {
                    warn(warnings, "[$tag] grpc transport fields not mapped: ${unmapped.joinToString(", ")}")
                }
            }
            "http" -> {
                // sing-box http transport 是 HTTP/2 传输，对应 mihomo network: h2。
                m["network"] = "h2"
                val opts = linkedMapOf<String, Any?>()
                val paths = transport.strList("path")
                if (paths.isNotEmpty()) {
                    opts["path"] = paths.first()
                    if (paths.size > 1) {
                        warn(warnings, "[$tag] http transport has ${paths.size} paths, only first mapped")
                    }
                }
                val hosts = transport.strList("host").toMutableList()
                val droppedHeaders = mutableListOf<String>()
                transport.obj("headers")?.entries?.forEach { (k, v) ->
                    if (k.equals("Host", ignoreCase = true)) {
                        headerValue(v)?.let { if (it !in hosts) hosts += it }
                    } else {
                        droppedHeaders += k
                    }
                }
                if (hosts.isNotEmpty()) opts["host"] = hosts
                if (opts.isNotEmpty()) m["h2-opts"] = opts
                val method = transport.str("method")
                if (method != null && !method.equals("GET", ignoreCase = true)) {
                    warn(warnings, "[$tag] http transport method '$method' not mapped to h2")
                }
                if (droppedHeaders.isNotEmpty()) {
                    warn(
                        warnings,
                        "[$tag] http transport headers not mapped to h2: ${droppedHeaders.joinToString(", ")}",
                    )
                }
            }
            "tcp" -> {
                val header = transport.obj("header") ?: return true
                when (header.str("type")?.lowercase()) {
                    null, "none" -> Unit
                    "http" -> {
                        // TCP + HTTP 伪装头对应 mihomo network: http + http-opts。
                        val request = header.obj("request")
                        m["network"] = "http"
                        val opts = linkedMapOf<String, Any?>()
                        opts["method"] = request?.str("method")?.takeIf { it.isNotBlank() } ?: "GET"
                        val paths = request?.strList("path").orEmpty()
                        opts["path"] = if (paths.isEmpty()) listOf("/") else paths
                        request?.obj("headers")?.let { headers ->
                            val mapped = linkedMapOf<String, Any?>()
                            headers.entries.forEach { (k, v) ->
                                val values = when (v) {
                                    is JsonArray -> v.mapNotNull { it.str() }
                                    else -> listOfNotNull(v.str())
                                }
                                if (values.isNotEmpty()) mapped[k] = values
                            }
                            if (mapped.isNotEmpty()) opts["headers"] = mapped
                        }
                        m["http-opts"] = opts
                    }
                    else -> {
                        warn(warnings, "[$tag] tcp header type '${header.str("type")}' not mapped, skipped")
                        return false
                    }
                }
            }
            else -> {
                warn(
                    warnings,
                    "[$tag] transport '${transport.str("type")}' has no mihomo equivalent, skipped",
                )
                return false
            }
        }
        return true
    }

    /** header 值可能是字符串或字符串数组；数组合并为逗号分隔。 */
    private fun headerValue(element: JsonElement): String? = when (element) {
        is JsonArray -> element.mapNotNull { it.str() }.takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
        else -> element.str()
    }

    // ---------- route ----------

    private fun mapRuleProviders(
        route: JsonObject,
        warnings: MutableList<String>,
        providers: MutableMap<String, Any?>,
    ) {
        route.arr("rule_set")?.forEach { element ->
            val rs = element as? JsonObject ?: return@forEach
            val name = rs.str("tag")?.takeIf { it.isNotBlank() } ?: return@forEach
            val format = rs.str("format")?.lowercase()
            if (format == "binary") {
                warn(
                    warnings,
                    "rule_set '$name' is binary (.srs) and cannot be mapped to a mihomo rule-provider; " +
                        "rules referencing it are dropped",
                )
                return@forEach
            }
            val url = rs.str("url")?.takeIf { it.isNotBlank() }
            val path = rs.str("path")?.takeIf { it.isNotBlank() }
            val provider = linkedMapOf<String, Any?>()
            when {
                url != null -> {
                    provider["type"] = "http"
                    provider["url"] = url
                    provider["path"] = "./ruleset/${sanitizeName(name)}.yaml"
                    durationSeconds(rs["update_interval"])?.takeIf { it > 0 }
                        ?.let { provider["interval"] = it }
                }
                path != null -> {
                    provider["type"] = "file"
                    provider["path"] = path
                }
                else -> {
                    warn(warnings, "rule_set '$name' has no url/path, not mapped")
                    return@forEach
                }
            }
            // sing-box rule-set 内容格式与 mihomo classical 并不等价，behavior 需人工核对。
            provider["behavior"] = "classical"
            providers[name] = provider
            warn(
                warnings,
                "rule_set '$name' mapped to rule-provider with behavior=classical; " +
                    "verify behavior/format after import",
            )
            if (rs.str("download_detour") != null) {
                warn(warnings, "rule_set '$name' download_detour not mapped")
            }
        }
    }

    private fun mapRoute(
        route: JsonObject,
        warnings: MutableList<String>,
        resolveName: (String) -> String?,
        providerNames: Set<String>,
        rules: MutableList<String>,
    ) {
        val unmappedRoute = listOf(
            "auto_detect_interface", "override_android_vpn", "default_interface",
            "default_mark", "default_domain_resolver", "find_process",
        ).filter { route[it] != null }
        if (unmappedRoute.isNotEmpty()) {
            warn(warnings, "route fields not mapped: ${unmappedRoute.joinToString(", ")}")
        }
        route.arr("rules")?.forEachIndexed { index, element ->
            val rule = element as? JsonObject ?: run {
                warn(warnings, "route rule #$index is not an object, dropped")
                return@forEachIndexed
            }
            mapRouteRule(rule, index, warnings, resolveName, providerNames, rules)
        }
        val finalTag = route.str("final")
        if (finalTag != null) {
            val target = resolveName(finalTag)
            if (target != null) {
                rules += "MATCH,$target"
            } else {
                warn(warnings, "route final '$finalTag' unavailable, MATCH rule dropped")
            }
        }
        // 无 MATCH 时由调用方合成兜底并 warning。
    }

    private fun mapRouteRule(
        rule: JsonObject,
        index: Int,
        warnings: MutableList<String>,
        resolveName: (String) -> String?,
        providerNames: Set<String>,
        rules: MutableList<String>,
    ) {
        val outbound = rule.str("outbound")
        val action = rule.str("action")?.lowercase()
        if (action != null && action != "route" && action != "reject") {
            warn(warnings, "route rule #$index action '$action' not mapped, dropped")
            return
        }
        val target = when {
            outbound != null -> resolveName(outbound)
            action == "reject" -> "REJECT"
            else -> null
        }
        if (target == null) {
            warn(warnings, "route rule #$index outbound '$outbound' unavailable, dropped")
            return
        }
        val where = "route rule #$index"
        if (rule.str("type") != "logical" && rule.bool("invert") != true) {
            val groups = ruleConditions(rule, warnings, providerNames, where) ?: return
            if (groups.size == 1) {
                // 单条件类型多值 = OR，逐行写普通规则（语法最确定）。
                groups[0].forEach { cond ->
                    rules += cond.text + "," + target + (if (cond.noResolve) ",no-resolve" else "")
                }
            } else {
                // 多条件类型 = AND，用逻辑规则表达，避免笛卡尔展开。
                rules += plainRuleExpression(groups) + "," + target
            }
            return
        }
        val expression = ruleExpression(rule, warnings, providerNames, where) ?: return
        rules += "$expression,$target"
    }

    /** mihomo 单个条件；noResolve 在普通规则里位于 target 之后，逻辑子规则里位于括号内。 */
    private data class Cond(val text: String, val noResolve: Boolean = false) {
        fun inLogic(): String = "($text${if (noResolve) ",no-resolve" else ""})"
        fun expression(): String = text + if (noResolve) ",no-resolve" else ""
    }

    /** 同类型多值 = OR。 */
    private fun groupExpression(group: List<Cond>): String =
        if (group.size == 1) group[0].expression()
        else "OR,(${group.joinToString(",") { it.inLogic() }})"

    /** 不同条件类型之间 = AND。 */
    private fun plainRuleExpression(groups: List<List<Cond>>): String =
        if (groups.size == 1) groupExpression(groups[0])
        else "AND,(${groups.joinToString(",") { "(${groupExpression(it)})" }})"

    /**
     * 任意 sing-box 规则（普通/逻辑/invert）-> mihomo 逻辑表达式
     * （不含末尾 target）。无法映射返回 null 并 warning。
     */
    private fun ruleExpression(
        rule: JsonObject,
        warnings: MutableList<String>,
        providerNames: Set<String>,
        where: String,
    ): String? {
        val base: String = if (rule.str("type") == "logical") {
            val mode = rule.str("mode")?.lowercase()
            if (mode != "and" && mode != "or") {
                warn(warnings, "$where logical mode '$mode' not mapped, rule dropped")
                return null
            }
            val subRules = rule.arr("rules")
            if (subRules.isNullOrEmpty()) {
                warn(warnings, "$where logical rule has no sub-rules, dropped")
                return null
            }
            val subs = mutableListOf<String>()
            subRules.forEachIndexed { subIndex, element ->
                val sub = element as? JsonObject ?: run {
                    warn(warnings, "$where sub-rule #$subIndex is not an object, rule dropped")
                    return null
                }
                subs += ruleExpression(sub, warnings, providerNames, "$where sub-rule #$subIndex")
                    ?: return null
            }
            "${mode.uppercase()},(${subs.joinToString(",") { "($it)" }})"
        } else {
            val groups = ruleConditions(rule, warnings, providerNames, where) ?: return null
            plainRuleExpression(groups)
        }
        return if (rule.bool("invert") == true) "NOT,(($base))" else base
    }

    /**
     * 把一条 sing-box 普通规则的条件字段转成 mihomo 条件组：
     * 返回「条件类型 -> 条件列表」（同类型多值是 OR，不同类型是 AND）。
     * 含无法映射的条件时返回 null（整条规则丢弃并 warning），
     * 避免丢掉条件后匹配范围被放大。
     */
    private fun ruleConditions(
        rule: JsonObject,
        warnings: MutableList<String>,
        providerNames: Set<String>,
        where: String,
    ): List<List<Cond>>? {
        val groups = mutableListOf<List<Cond>>()
        var unmapped = false
        fun add(values: List<String>, noResolve: Boolean = false, format: (String) -> String) {
            if (values.isEmpty()) return
            if (values.any { v -> v.any { it == ',' || it == '(' || it == ')' } }) {
                // 值本身含逗号/括号会破坏 mihomo 规则的分隔语法。
                unmapped = true
                warn(warnings, "$where condition value contains ',' or parentheses, rule dropped")
                return
            }
            groups += values.map { Cond(format(it), noResolve) }
        }
        add(rule.strList("domain")) { "DOMAIN,$it" }
        add(rule.strList("domain_suffix")) { "DOMAIN-SUFFIX,$it" }
        add(rule.strList("domain_keyword")) { "DOMAIN-KEYWORD,$it" }
        add(rule.strList("domain_regex")) { "DOMAIN-REGEX,$it" }
        add(rule.strList("geosite")) { "GEOSITE,$it" }
        add(rule.strList("geoip"), noResolve = true) { "GEOIP,${it.uppercase()}" }
        add(rule.strList("ip_cidr"), noResolve = true) { cidr ->
            if (':' in cidr) "IP-CIDR6,$cidr" else "IP-CIDR,$cidr"
        }
        add(rule.strList("source_ip_cidr")) { "SRC-IP-CIDR,$it" }
        if (rule.bool("ip_is_private") == true) {
            groups += listOf(Cond("GEOIP,PRIVATE", noResolve = true))
        } else if (rule.bool("ip_is_private") == false) {
            unmapped = true
            warn(warnings, "$where ip_is_private=false not mapped, rule dropped")
        }
        add(rule.intList("port").map { it.toString() }) { "DST-PORT,$it" }
        add(rule.strList("port_range")) { "DST-PORT,${it.replace(":", "-")}" }
        add(rule.intList("source_port").map { it.toString() }) { "SRC-PORT,$it" }
        add(rule.strList("source_port_range")) { "SRC-PORT,${it.replace(":", "-")}" }
        add(rule.strList("network")) { "NETWORK,${it.lowercase()}" }
        add(rule.strList("process_name")) { "PROCESS-NAME,$it" }
        add(rule.strList("process_path")) { "PROCESS-PATH,$it" }
        val ruleSets = rule.strList("rule_set")
        if (ruleSets.isNotEmpty()) {
            val usable = ruleSets.filter { it in providerNames }
            if (usable.size != ruleSets.size) {
                warn(
                    warnings,
                    "$where references unmapped rule_set " +
                        "${ruleSets.filter { it !in providerNames }.joinToString(", ")}, rule dropped",
                )
                return null
            }
            groups += usable.map { Cond("RULE-SET,$it") }
        }
        val unsupported = listOf(
            "inbound", "protocol", "clash_mode", "user", "auth_user", "wifi_ssid",
            "wifi_bssid", "package_name", "query_type", "ip_version", "source_geoip",
            "source_ip_is_private", "process_path_regex", "package_name_regex",
        ).filter { rule[it] != null }
        if (unsupported.isNotEmpty()) {
            warn(
                warnings,
                "$where conditions not mapped (${unsupported.joinToString(", ")}), rule dropped",
            )
            return null
        }
        if (unmapped) return null
        if (groups.isEmpty()) {
            warn(warnings, "$where has no mappable conditions, dropped")
            return null
        }
        return groups
    }

    // ---------- dns ----------

    /**
     * 映射 dns 块：servers -> nameserver URL（detour 用 #proxy 后缀）、
     * final -> nameserver、rules -> nameserver-policy、fakeip -> enhanced-mode。
     * 无法映射的部分 warning 明示。返回 null 表示无可映射内容。
     */
    private fun mapDns(
        dns: JsonObject,
        warnings: MutableList<String>,
        resolveName: (String) -> String?,
        directTags: Set<String>,
        providerNames: Set<String>,
    ): Map<String, Any?>? {
        val serverUrls = linkedMapOf<String, String>() // tag -> mihomo nameserver URL
        var fakeIpEnabled = false
        var fakeIpRange: String? = null
        var fakeIpRange6: String? = null

        dns.arr("servers")?.forEach { element ->
            val server = element as? JsonObject ?: return@forEach
            val tag = server.str("tag").orEmpty()
            val type = server.str("type")?.lowercase()
            val address = server.str("address")?.trim()?.takeIf { it.isNotBlank() }
            val port = server.int("server_port")?.takeIf { it in 1..65535 }
            fun hostPort(addr: String): String =
                if (port != null) formatHostPort(addr, port) else bracketIpv6(addr)
            val url: String? = when {
                type == "fakeip" || address == "fakeip" -> {
                    fakeIpEnabled = true
                    fakeIpRange = server.str("inet4_range") ?: fakeIpRange
                    fakeIpRange6 = server.str("inet6_range") ?: fakeIpRange6
                    null
                }
                type == "local" || address == "local" -> "system"
                type == "dhcp" || address?.startsWith("dhcp://") == true ->
                    "dhcp://${server.str("interface") ?: address?.removePrefix("dhcp://") ?: "auto"}"
                type == "udp" && address != null -> hostPort(address)
                type == "tcp" && address != null -> "tcp://${hostPort(address)}"
                type == "tls" && address != null -> "tls://${hostPort(address)}"
                type == "quic" && address != null -> "quic://${hostPort(address)}"
                type == "h3" && address != null -> "h3://${hostPort(address)}"
                type == "https" && address != null -> {
                    val path = server.str("path")?.takeIf { it.isNotBlank() } ?: "/dns-query"
                    "https://${hostPort(address)}$path"
                }
                type == null && address != null -> when {
                    // 旧式 address 形态：IP 或带 scheme 的 URL。
                    address.startsWith("rcode://") -> {
                        warn(warnings, "dns server '$tag' rcode address not mapped")
                        null
                    }
                    "://" in address -> address
                    else -> hostPort(address)
                }
                else -> {
                    warn(warnings, "dns server '$tag' type '$type' not mapped")
                    null
                }
            }
            if (url == null) return@forEach
            val detour = server.str("detour")?.takeIf { it.isNotBlank() }
            val withDetour = when {
                detour == null || detour in directTags -> url
                else -> resolveName(detour)?.let { "$url#$it" } ?: url.also {
                    warn(warnings, "dns server '$tag' detour '$detour' unavailable, dropped")
                }
            }
            serverUrls[tag.ifBlank { "server-${serverUrls.size}" }] = withDetour
            val unmappedServer = listOf("domain_resolver", "strategy", "client_subnet")
                .filter { server[it] != null }
            if (unmappedServer.isNotEmpty()) {
                warn(warnings, "dns server '$tag' fields not mapped: ${unmappedServer.joinToString(", ")}")
            }
        }

        // 旧式 dns.fakeip 块。
        dns.obj("fakeip")?.takeIf { it.bool("enabled") == true }?.let { fakeip ->
            fakeIpEnabled = true
            fakeIpRange = fakeip.str("inet4_range") ?: fakeIpRange
            fakeIpRange6 = fakeip.str("inet6_range") ?: fakeIpRange6
        }

        val result = linkedMapOf<String, Any?>()
        if (serverUrls.isNotEmpty() || fakeIpEnabled) result["enable"] = true

        val finalTag = dns.str("final")
        val nameserver: List<String> = when {
            finalTag != null && serverUrls.containsKey(finalTag) -> listOf(serverUrls.getValue(finalTag))
            finalTag != null -> {
                warn(warnings, "dns final '$finalTag' unavailable; using first mapped server")
                listOfNotNull(serverUrls.values.firstOrNull())
            }
            else -> listOfNotNull(serverUrls.values.firstOrNull())
        }
        if (nameserver.isNotEmpty()) result["nameserver"] = nameserver
        val unusedServers = serverUrls.keys.filter { serverUrls[it] !in nameserver }
        if (unusedServers.isNotEmpty()) {
            warn(
                warnings,
                "dns servers ${unusedServers.joinToString(", ")} not in nameserver " +
                    "(only referenced by nameserver-policy if at all; nameserver holds the final server)",
            )
        }
        if (nameserver.any { it.startsWith("https://") || it.startsWith("tls://") }) {
            warn(warnings, "dns default-nameserver not set; verify DoH/DoT bootstrap after import")
        }

        // dns.rules -> nameserver-policy
        val policy = linkedMapOf<String, Any?>()
        dns.arr("rules")?.forEachIndexed { index, element ->
            val rule = element as? JsonObject ?: return@forEachIndexed
            val serverTag = rule.str("server")
            val serverUrl = serverTag?.let { serverUrls[it] }
            if (serverUrl == null) {
                warn(warnings, "dns rule #$index server '$serverTag' unavailable, dropped")
                return@forEachIndexed
            }
            if (rule.str("type") == "logical" || rule.bool("invert") == true) {
                warn(warnings, "dns rule #$index logical/invert not mapped to nameserver-policy, dropped")
                return@forEachIndexed
            }
            val unsupported = listOf(
                "domain_keyword", "domain_regex", "geoip", "ip_cidr", "inbound",
                "protocol", "clash_mode", "query_type", "outbound", "ip_is_private",
            ).filter { rule[it] != null }
            if (unsupported.isNotEmpty()) {
                warn(
                    warnings,
                    "dns rule #$index conditions not mapped (${unsupported.joinToString(", ")}), dropped",
                )
                return@forEachIndexed
            }
            var mappedAny = false
            rule.strList("domain").forEach { policy[it] = listOf(serverUrl); mappedAny = true }
            rule.strList("domain_suffix").forEach { policy["+.$it"] = listOf(serverUrl); mappedAny = true }
            rule.strList("geosite").forEach { policy["geosite:$it"] = listOf(serverUrl); mappedAny = true }
            rule.strList("rule_set").forEach { name ->
                if (name in providerNames) {
                    policy["rule-set:$name"] = listOf(serverUrl); mappedAny = true
                } else {
                    warn(warnings, "dns rule #$index references unmapped rule_set '$name', dropped")
                }
            }
            if (!mappedAny) warn(warnings, "dns rule #$index has no mappable conditions, dropped")
        }
        if (policy.isNotEmpty()) result["nameserver-policy"] = policy

        if (fakeIpEnabled) {
            result["enhanced-mode"] = "fake-ip"
            result["fake-ip-range"] = fakeIpRange ?: "198.18.0.0/15".also {
                warn(warnings, "dns fakeip inet4_range missing, using default 198.18.0.0/15")
            }
            fakeIpRange6?.let { result["fake-ip-range6"] = it }
        }
        when (dns.str("strategy")?.lowercase()) {
            "ipv4_only", "prefer_ipv4" -> {
                result["ipv6"] = false
                warn(warnings, "dns strategy mapped approximately to ipv6: false")
            }
            "ipv6_only", "prefer_ipv6" -> {
                result["ipv6"] = true
                warn(warnings, "dns strategy mapped approximately to ipv6: true")
            }
        }
        val unmappedDns = listOf(
            "disable_cache", "disable_expire", "independent_cache", "cache_capacity",
            "client_subnet", "reverse_mapping",
        ).filter { dns[it] != null }
        if (unmappedDns.isNotEmpty()) {
            warn(warnings, "dns fields not mapped: ${unmappedDns.joinToString(", ")}")
        }
        return result.takeIf { it.isNotEmpty() }
    }

    // ---------- helpers ----------

    /** 递归删除 null/空集合，避免 YAML 里出现空 opts。 */
    private fun deepClean(value: Any?): Any? =
        when (value) {
            is Map<*, *> ->
                LinkedHashMap<String, Any?>().apply {
                    value.forEach { (k, v) ->
                        val cleaned = deepClean(v)
                        if (cleaned != null && !(cleaned is Collection<*> && cleaned.isEmpty()) &&
                            !(cleaned is Map<*, *> && cleaned.isEmpty())
                        ) {
                            put(k.toString(), cleaned)
                        }
                    }
                }
            is Iterable<*> -> value.mapNotNull(::deepClean)
            else -> value
        }

    /** warning 净化：去掉换行/控制字符，保证拼进 YAML 注释时一行一条，杜绝注入。 */
    private fun sanitizeLine(raw: String): String =
        raw.replace(Regex("""[\u0000-\u001F\u007F]+"""), " ").trim()

    private fun warn(warnings: MutableList<String>, message: String) {
        warnings += sanitizeLine(message)
    }

    /** 节点/组名净化：控制字符与逗号（会破坏 rules 目标解析）替换为空格。 */
    private fun sanitizeName(raw: String): String =
        raw.replace(Regex("""[\u0000-\u001F\u007F,]+"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    private fun bracketIpv6(host: String): String =
        if (':' in host && !host.startsWith("[")) "[$host]" else host

    private fun formatHostPort(host: String, port: Int): String = "${bracketIpv6(host)}:$port"

    /** sing-box duration 字符串（"3m"、"1h30m"、"30s"、"500ms"）或数字秒 -> 秒。 */
    private fun durationSeconds(element: JsonElement?): Int? {
        val millis = durationMillis(element) ?: return null
        return ((millis + 999) / 1000).toInt().takeIf { it > 0 }
    }

    private fun durationMillis(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) {
            // 数字按秒计（部分生成器直接写秒数）。
            return primitive.longOrNull?.let { it * 1000 }
        }
        val text = primitive.content.trim()
        if (text.isEmpty()) return null
        text.toLongOrNull()?.let { return it * 1000 }
        var total = 0L
        var matched = false
        Regex("""(\d+(?:\.\d+)?)(ms|s|m|h)""").findAll(text).forEach { match ->
            matched = true
            val value = match.groupValues[1].toDouble()
            val factor = when (match.groupValues[2]) {
                "ms" -> 1.0
                "s" -> 1_000.0
                "m" -> 60_000.0
                else -> 3_600_000.0
            }
            total += (value * factor).toLong()
        }
        return if (matched && total > 0) total else null
    }

    // ---- tiny JsonObject helpers (null-safe, never throw) ----
    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * 严格整数：只接受 JSON 整数。443.9 不截断成 443、"443" 字符串不接受，
     * 让上层校验把坏节点计入 skipped。
     */
    private fun JsonObject.int(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        primitive.intOrNull?.let { return it }
        val long = primitive.longOrNull ?: return null
        return long.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
    }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    /** 字符串或字符串数组 -> List<String>（sing-box 很多字段两种形态都出现）。 */
    private fun JsonObject.strList(key: String): List<String> =
        when (val element = this[key]) {
            is JsonArray -> element.mapNotNull { it.str() }
            is JsonPrimitive -> listOfNotNull(element.takeIf { it.isString }?.content)
            else -> emptyList()
        }

    private fun JsonObject.intList(key: String): List<Int> =
        when (val element = this[key]) {
            is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            is JsonPrimitive -> listOfNotNull(element.intOrNull)
            else -> emptyList()
        }

    private fun JsonElement.str(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
