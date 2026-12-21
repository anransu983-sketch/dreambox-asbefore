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
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom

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
 *   renamed the node, node hidden/deleted, or the node only exists inside a proxy-provider
 *   whose definition this pass cannot verify), the group member becomes REJECT, so the app
 *   stays offline until the binding is fixed.
 * - The bound node itself being a `direct`/`pass` type, an empty baseline fingerprint, or a
 *   dialer chain that may reach DIRECT (any group member direct, unknown/provider member,
 *   cycle, or excessive nesting) all fail closed to REJECT (A-15). An empty baseline means
 *   the environment was never captured, so it cannot be verified — re-binding (which captures
 *   a baseline) is required instead of silently trusting the current endpoint.
 * - The rule is prepended ahead of every profile rule and does not consult the user's selector
 *   choices, so switching the Proxy group never moves a bound app off its node. TempRuleOverride
 *   inserts its rules behind this isolation block, never ahead of it (A-13).
 * - Environment guard: when the node's endpoint fingerprint no longer matches the baseline
 *   captured at bind time, or the runtime monitor has tripped the guard (resolved IP / ASN
 *   drifted), the group member becomes REJECT until the user confirms the new environment.
 * - Corrupt binding store: when [AppBindingStore.hasCorruptPayload] is true, `load()` returns
 *   an empty list that must not be trusted as "no bindings". Materialize then emits an
 *   all-REJECT script instead of returning null. Throwing instead would fail spec creation and
 *   leave the TUN down, letting bound apps go direct (fail-open); an all-REJECT config keeps
 *   the TUN up and blocks everything until the user repairs/discards the corrupt file. This
 *   also keeps the guardian's fire-and-forget materialize call (SessionRuntime) safe.
 * - Unknown-process fail-closed (A-39, deliberately kept): a `PROCESS-NAME-REGEX,^$,REJECT`
 *   rule sits right behind the PROCESS-NAME rules. When socket-owner lookup fails (isolated
 *   processes, system-mediated traffic, lookup races) the process name is empty and there is
 *   no way to tell a bound app from a system service — any exemption (by port, destination,
 *   or removing the rule) reopens a leak path for bound apps whose lookup raced. The cost is
 *   that non-bound/system traffic with unresolvable process names is also rejected while any
 *   binding is enabled; that blast radius is the price of the isolation guarantee and is
 *   scoped to "at least one binding enabled". Likewise `mode` is forced to `rule`, since
 *   global/direct mode would bypass the binding rules entirely.
 * - IPv6 scoping: the TUN captures IPv6 whenever a binding is enabled so bound apps cannot
 *   leak around it, but that capture must not change other apps' IPv6 policy. When the user
 *   has IPv6 disabled, `dns.ipv6` is forced off so AAAA answers are not issued, and an
 *   `IP-CIDR6,::/0,REJECT,no-resolve` rule sits right behind the PROCESS-NAME rules: bound
 *   apps match their PROCESS-NAME rule first (IPv4 and IPv6 alike), while non-bound apps'
 *   IPv6 destinations (literal or DoH-obtained) are rejected so they fall back to IPv4
 *   instead of stalling on the captured IPv6 path. When the user has IPv6 enabled, no such
 *   rule is added and non-bound apps keep normal IPv6 routing.
 * - Probe listeners (A-38): credentials are generated once under a lock, persisted atomically,
 *   and read back for verification; a persistence failure throws instead of returning
 *   divergent credentials that would make every guard probe fail open. A subscription listener
 *   already occupying a probe port is removed so the probe listener can bind (the guard probe
 *   connects to the fixed port; silently moving the probe would break the guard).
 *
 * Applied after [NodeFilterOverride] so a hidden/deleted bound node is already gone from
 * `profile.proxies` when this pass decides between the node and REJECT, and applied even when
 * user overrides are disabled: isolation is an app-level decision, not a user override.
 * Returns null (and deletes any stale script, which embeds probe credentials) when no binding
 * is enabled and the store is not corrupt, so the common case adds no JS pass.
 */
object AppBindingOverride {
    const val FILE_NAME = "__app_binding__.js"

    fun materialize(filesDir: File, profileDir: File, userAllowIpv6: Boolean): OverrideSpec? {
        val file = File(profileDir, FILE_NAME)
        if (AppBindingStore.hasCorruptPayload(filesDir)) {
            // Binding file exists but is unreadable: never treat as "no bindings".
            profileDir.mkdirs()
            writeAtomically(file, buildCorruptScript())
            return OverrideSpec(path = file.absolutePath, ext = "js")
        }
        val bindings = AppBindingStore.load(filesDir).filter { it.enabled }
        if (bindings.isEmpty()) {
            runCatching { if (file.exists()) file.delete() }
            return null
        }
        profileDir.mkdirs()
        writeAtomically(file, buildScript(bindings, userAllowIpv6, probeCredentials(filesDir)))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    /** All-REJECT script for a corrupt binding store; see class doc for why not throw. */
    private fun buildCorruptScript(): String =
        """
        |function main(profile) {
        |  profile["find-process-mode"] = "always";
        |  profile.mode = "rule";
        |  if (!profile.dns || typeof profile.dns !== "object") profile.dns = {};
        |  profile.dns.ipv6 = false;
        |  profile.rules = ["MATCH,REJECT"];
        |  if (Array.isArray(profile.listeners)) {
        |    profile.listeners = profile.listeners.filter(function (l) {
        |      return !(l && typeof l.name === "string" && l.name.indexOf("__appbind_probe_") === 0);
        |    });
        |  }
        |  return profile;
        |}
        """.trimMargin()

    /** SOCKS probe listener port for the binding at [index] in the enabled, package-sorted list. */
    fun probePort(index: Int): Int = PROBE_PORT_BASE + index

    private val probeCredentialsLock = Any()

    /**
     * Random SOCKS credentials for the probe listeners, persisted app-private.
     *
     * Serialized in-process and across processes (file lock), written atomically and
     * verified by read-back. Any persistence failure throws: returning freshly generated
     * but unpersisted credentials would make materialize embed one pair while the guard
     * probe reads another, so probes would fail forever and the guard would never trip.
     */
    fun probeCredentials(filesDir: File): Pair<String, String> =
        synchronized(probeCredentialsLock) {
            filesDir.mkdirs()
            val file = File(filesDir, PROBE_AUTH_FILE)
            RandomAccessFile(File(filesDir, "$PROBE_AUTH_FILE.lock"), "rw").use { lockFile ->
                lockFile.channel.lock().use {
                    val existing = runCatching { file.readText().trim() }.getOrNull()
                    val parts = existing?.split(":").orEmpty()
                    if (parts.size == 2 &&
                        parts.all { part -> part.isNotEmpty() && part.none { it.isWhitespace() } }
                    ) {
                        parts[0] to parts[1]
                    } else {
                        val random = SecureRandom()
                        fun hex(bytes: Int): String =
                            ByteArray(bytes).also(random::nextBytes)
                                .joinToString("") { "%02x".format(it) }
                        val credentials = "probe" + hex(4) to hex(16)
                        writeAtomically(file, "${credentials.first}:${credentials.second}")
                        val persisted = runCatching { file.readText().trim() }.getOrNull()
                        check(persisted == "${credentials.first}:${credentials.second}") {
                            "failed to persist app-binding probe credentials"
                        }
                        credentials
                    }
                }
            }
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
            |  var proxyByLowerName = {};
            |  if (Array.isArray(profile.proxies)) {
            |    for (var i = 0; i < profile.proxies.length; i++) {
            |      var p = profile.proxies[i];
            |      if (p && typeof p.name === "string") {
            |        proxyByName[p.name] = p;
            |        proxyByLowerName[p.name.toLowerCase()] = p;
            |      }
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
            |  // A-15: "may lead direct" — any reachable DIRECT/PASS, unknown or
            |  // provider-only member, cycle, or excessive nesting counts as direct.
            |  // The previous all-members-direct check let a mixed select group whose
            |  // current selection was DIRECT pass as safe.
            |  function isDirectType(proxy) {
            |    var t = str(proxy && proxy.type);
            |    return t === "direct" || t === "pass" || t === "pass-rule";
            |  }
            |  function proxyMayLeadDirect(proxy, depth, seen) {
            |    if (!proxy) return true;
            |    if (isDirectType(proxy)) return true;
            |    var dialer = str(proxy["dialer-proxy"]);
            |    if (!dialer) return false;
            |    return nameMayLeadDirect(dialer, depth + 1, seen);
            |  }
            |  function nameMayLeadDirect(name, depth, seen) {
            |    if (name === "direct" || name === "pass" || name === "compatible") return true;
            |    if (name === "reject" || name === "reject-drop") return false;
            |    if (depth > 8) return true;
            |    if (seen[name]) return true;
            |    var target = proxyByLowerName[name];
            |    if (target) {
            |      seen[name] = true;
            |      var result = proxyMayLeadDirect(target, depth, seen);
            |      delete seen[name];
            |      return result;
            |    }
            |    var allGroups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |    for (var gi = 0; gi < allGroups.length; gi++) {
            |      var g = allGroups[gi];
            |      if (!g || str(g.name) !== name) continue;
            |      // Provider-sourced members cannot be inspected here.
            |      if (Array.isArray(g.use) && g.use.length) return true;
            |      if (!Array.isArray(g.proxies) || !g.proxies.length) return true;
            |      seen[name] = true;
            |      for (var pi = 0; pi < g.proxies.length; pi++) {
            |        if (nameMayLeadDirect(str(g.proxies[pi]), depth + 1, seen)) {
            |          delete seen[name];
            |          return true;
            |        }
            |      }
            |      delete seen[name];
            |      return false;
            |    }
            |    // Dialer target is neither a known proxy nor a known group
            |    // (e.g. provider-only node): cannot verify, fail closed.
            |    return true;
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
            |    // Empty baseline = environment never captured: cannot verify, REJECT.
            |    var environmentOk = !!proxy && !bindings[b].guardTripped && baseline !== "" &&
            |      (endpointOf(proxy) === baseline || legacyEndpointOf(proxy) === baseline) &&
            |      !proxyMayLeadDirect(proxy, 0, {});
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
            |  var probePorts = {};
            |  for (var pp = 0; pp < bindings.length; pp++) probePorts[bindings[pp].probePort] = true;
            |  var listeners = Array.isArray(profile.listeners) ? profile.listeners : [];
            |  listeners = listeners.filter(function (l) {
            |    if (l && typeof l.name === "string" && l.name.indexOf("__appbind_probe_") === 0) return false;
            |    // A-38: a subscription listener on a probe port would make the probe
            |    // listener fail to bind (or the guard probe hit the wrong listener).
            |    // Isolation wins over an inbound on this obscure port range.
            |    if (l && probePorts[l.port]) return false;
            |    return true;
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

    /** tmp+rename 原子写，避免并发编译读到半截脚本（A-17）。 */
    private fun writeAtomically(file: File, text: String) {
        val dir = file.parentFile
        dir?.mkdirs()
        val tmp = File.createTempFile(file.name + ".", ".tmp", dir)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) throw IOException("atomic rename failed for ${file.name}")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
