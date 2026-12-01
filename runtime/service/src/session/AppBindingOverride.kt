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

package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.AppBinding
import com.suanran.dreambox.core.util.AppBindingStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Built-in JS override that compiles app isolation bindings (see [AppBindingStore]) into the
 * profile: for every enabled binding it prepends a `PROCESS-NAME,<package>,<group>` rule (on
 * Android, mihomo matches PROCESS-NAME against package names) pointing at a dedicated
 * single-member select group holding exactly the bound node.
 *
 * Fail-closed by construction:
 * - The group has one member and no fallback, so when the bound node is unreachable the dial
 *   fails and the app gets no network instead of leaking through another node or DIRECT.
 * - When the bound node is absent from the compiled profile (profile switched, subscription
 *   renamed the node, node hidden/deleted), the group member becomes REJECT, so the app stays
 *   offline until the binding is fixed.
 * - The rule is prepended ahead of every profile rule and does not consult the user's selector
 *   choices, so switching the Proxy group never moves a bound app off its node.
 * - Environment guard: when the node's endpoint fingerprint (`server|port|type`) no longer
 *   matches the baseline captured at bind time, or the runtime monitor has tripped the guard
 *   (resolved IP / ASN drifted), the group member becomes REJECT until the user confirms the
 *   new environment in the app.
 * - Unknown-process fail-closed: a `PROCESS-NAME-REGEX,^$,REJECT` rule sits right behind the
 *   PROCESS-NAME rules. When socket-owner lookup fails (isolated processes, system-mediated
 *   traffic, lookup races) the process name is empty; without this rule such a connection
 *   would fall through to the profile rules and could leave DIRECT. Rejecting it keeps the
 *   failure closed for bound and non-bound apps alike.
 * - IPv6 scoping: the TUN captures IPv6 whenever a binding is enabled so bound apps cannot
 *   leak around it, but that capture must not change other apps' IPv6 policy. When the user
 *   has IPv6 disabled, `dns.ipv6` is forced off so AAAA answers are not issued, and an
 *   `IP-CIDR6,::/0,REJECT,no-resolve` rule sits right behind the PROCESS-NAME rules: bound
 *   apps match their PROCESS-NAME rule first (IPv4 and IPv6 alike), while non-bound apps'
 *   IPv6 destinations (literal or DoH-obtained) are rejected so they fall back to IPv4
 *   instead of stalling on the captured IPv6 path. When the user has IPv6 enabled, no such
 *   rule is added and non-bound apps keep normal IPv6 routing.
 *
 * Applied after [NodeFilterOverride] so a hidden/deleted bound node is already gone from
 * `profile.proxies` when this pass decides between the node and REJECT, and applied even when
 * user overrides are disabled: isolation is an app-level decision, not a user override.
 * Returns null when no binding is enabled, so the common case adds no JS pass.
 */
object AppBindingOverride {
    const val FILE_NAME = "__app_binding__.js"

    fun materialize(filesDir: File, profileDir: File, userAllowIpv6: Boolean): OverrideSpec? {
        val bindings = AppBindingStore.load(filesDir).filter { it.enabled }
        if (bindings.isEmpty()) return null
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(bindings, userAllowIpv6, probeCredentials(filesDir)))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    /** SOCKS probe listener port for the binding at [index] in the enabled, package-sorted list. */
    fun probePort(index: Int): Int = PROBE_PORT_BASE + index

    /** Random SOCKS credentials for the probe listeners, persisted app-private. */
    fun probeCredentials(filesDir: File): Pair<String, String> {
        val file = File(filesDir, PROBE_AUTH_FILE)
        val existing = runCatching { file.readText().trim() }.getOrNull()
        val parts = existing?.split(":").orEmpty()
        if (parts.size == 2 && parts.all { it.isNotEmpty() }) return parts[0] to parts[1]
        val random = java.security.SecureRandom()
        fun hex(bytes: Int): String =
            ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val credentials = "probe" + hex(4) to hex(16)
        runCatching { file.writeText("${credentials.first}:${credentials.second}") }
        return credentials
    }

    private const val PROBE_PORT_BASE = 28190
    private const val PROBE_AUTH_FILE = "appbind_probe_auth.txt"

    fun buildScript(
        bindings: List<AppBinding>,
        userAllowIpv6: Boolean,
        probeCredentials: Pair<String, String>,
    ): String {
        val bindingsJson =
            JsonArray(
                bindings.mapIndexed { index, binding ->
                    JsonObject(
                        mapOf(
                            "packageName" to JsonPrimitive(binding.packageName),
                            "nodeName" to JsonPrimitive(binding.nodeName),
                            "baselineEndpoint" to JsonPrimitive(binding.baselineEndpoint),
                            "guardTripped" to JsonPrimitive(binding.guardTripped),
                            "probePort" to JsonPrimitive(probePort(index)),
                            "probeUser" to JsonPrimitive(probeCredentials.first),
                            "probePassword" to JsonPrimitive(probeCredentials.second),
                        ),
                    )
                },
            ).toString()
        return """
            |function main(profile) {
            |  var bindings = $bindingsJson;
            |  var userAllowIpv6 = $userAllowIpv6;
            |  var ipv6RejectRule = "IP-CIDR6,::/0,REJECT,no-resolve";
            |  if (!bindings.length) return profile;
            |  profile["find-process-mode"] = "always";
            |  profile.mode = "rule";
            |  var proxyByName = {};
            |  if (Array.isArray(profile.proxies)) {
            |    for (var i = 0; i < profile.proxies.length; i++) {
            |      var p = profile.proxies[i];
            |      if (p && typeof p.name === "string") proxyByName[p.name] = p;
            |    }
            |  }
            |  function str(v) {
            |    return typeof v === "string" ? v.trim().toLowerCase() : "";
            |  }
            |  function endpointOf(proxy) {
            |    if (!proxy) return "";
            |    var server = str(proxy.server);
            |    var port = proxy.port === undefined || proxy.port === null ? "" : String(proxy.port).trim();
            |    var type = str(proxy.type);
            |    var dialer = str(proxy["dialer-proxy"]);
            |    var sni = str(proxy.sni) || str(proxy.servername);
            |    var network = str(proxy.network);
            |    var wsPath = proxy["ws-opts"] ? str(proxy["ws-opts"].path) : "";
            |    var realityKey = proxy["reality-opts"] ? str(proxy["reality-opts"]["public-key"]) : "";
            |    var iface = str(proxy["interface-name"]);
            |    return [server, port, type, dialer, sni, network, wsPath, realityKey, iface].join("|");
            |  }
            |  function legacyEndpointOf(proxy) {
            |    if (!proxy) return "";
            |    var port = proxy.port === undefined || proxy.port === null ? "" : String(proxy.port).trim();
            |    return str(proxy.server) + "|" + port + "|" + str(proxy.type);
            |  }
            |  function dialerLeadsDirect(proxy) {
            |    var dialer = proxy ? str(proxy["dialer-proxy"]) : "";
            |    if (!dialer) return false;
            |    if (dialer === "direct") return true;
            |    var target = null;
            |    for (var k in proxyByName) {
            |      if (k.toLowerCase() === dialer) { target = proxyByName[k]; break; }
            |    }
            |    if (target) return str(target.type) === "direct";
            |    return groupLeadsDirect(dialer, 0);
            |  }
            |  function groupLeadsDirect(groupName, depth) {
            |    if (depth > 4) return false;
            |    var allGroups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |    for (var gi = 0; gi < allGroups.length; gi++) {
            |      var g = allGroups[gi];
            |      if (!g || str(g.name) !== groupName || !Array.isArray(g.proxies) || !g.proxies.length) continue;
            |      var allDirect = true;
            |      for (var pi = 0; pi < g.proxies.length; pi++) {
            |        var member = proxyByName[g.proxies[pi]];
            |        if (member) {
            |          if (str(member.type) !== "direct") { allDirect = false; break; }
            |        } else if (!groupLeadsDirect(str(g.proxies[pi]), depth + 1)) {
            |          allDirect = false; break;
            |        }
            |      }
            |      return allDirect;
            |    }
            |    return false;
            |  }
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  groups = groups.filter(function (g) {
            |    return !(g && typeof g.name === "string" && g.name.indexOf("__appbind_") === 0);
            |  });
            |  var rules = Array.isArray(profile.rules) ? profile.rules : [];
            |  rules = rules.filter(function (r) {
            |    if (typeof r !== "string") return true;
            |    if (!userAllowIpv6 && r === ipv6RejectRule) return false;
            |    var parts = r.split(",");
            |    var target = parts[parts.length - 1].trim();
            |    return target.indexOf("__appbind_") !== 0;
            |  });
            |  var bindRules = [];
            |  for (var b = 0; b < bindings.length; b++) {
            |    var groupName = "__appbind_" + b;
            |    var nodeName = bindings[b].nodeName;
            |    var proxy = proxyByName[nodeName];
            |    var baseline = typeof bindings[b].baselineEndpoint === "string" ? bindings[b].baselineEndpoint : "";
            |    var environmentOk = !!proxy && !bindings[b].guardTripped &&
            |      (baseline === "" || endpointOf(proxy) === baseline || legacyEndpointOf(proxy) === baseline) &&
            |      !dialerLeadsDirect(proxy);
            |    groups.push({
            |      name: groupName,
            |      type: "select",
            |      hidden: true,
            |      proxies: [environmentOk ? nodeName : "REJECT"]
            |    });
            |    bindRules.push("PROCESS-NAME," + bindings[b].packageName + "," + groupName);
            |  }
            |  bindRules.push("PROCESS-NAME-REGEX,^$,REJECT");
            |  if (!userAllowIpv6) {
            |    bindRules.push(ipv6RejectRule);
            |    if (!profile.dns || typeof profile.dns !== "object") profile.dns = {};
            |    profile.dns.ipv6 = false;
            |  }
            |  profile["proxy-groups"] = groups;
            |  profile.rules = bindRules.concat(rules);
            |  var listeners = Array.isArray(profile.listeners) ? profile.listeners : [];
            |  listeners = listeners.filter(function (l) {
            |    return !(l && typeof l.name === "string" && l.name.indexOf("__appbind_probe_") === 0);
            |  });
            |  for (var p = 0; p < bindings.length; p++) {
            |    listeners.push({
            |      name: "__appbind_probe_" + p,
            |      type: "socks",
            |      port: bindings[p].probePort,
            |      listen: "127.0.0.1",
            |      proxy: "__appbind_" + p,
            |      users: [{ username: bindings[p].probeUser, password: bindings[p].probePassword }]
            |    });
            |  }
            |  profile.listeners = listeners;
            |  return profile;
            |}
            """.trimMargin()
    }
}
