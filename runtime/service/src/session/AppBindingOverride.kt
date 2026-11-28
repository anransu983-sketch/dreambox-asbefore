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
 *
 * Applied after [NodeFilterOverride] so a hidden/deleted bound node is already gone from
 * `profile.proxies` when this pass decides between the node and REJECT, and applied even when
 * user overrides are disabled: isolation is an app-level decision, not a user override.
 * Returns null when no binding is enabled, so the common case adds no JS pass.
 */
object AppBindingOverride {
    const val FILE_NAME = "__app_binding__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        val bindings = AppBindingStore.load(filesDir).filter { it.enabled }
        if (bindings.isEmpty()) return null
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(bindings))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    fun buildScript(bindings: List<AppBinding>): String {
        val bindingsJson =
            JsonArray(
                bindings.map {
                    JsonObject(
                        mapOf(
                            "packageName" to JsonPrimitive(it.packageName),
                            "nodeName" to JsonPrimitive(it.nodeName),
                            "baselineEndpoint" to JsonPrimitive(it.baselineEndpoint),
                            "guardTripped" to JsonPrimitive(it.guardTripped),
                        ),
                    )
                },
            ).toString()
        return """
            |function main(profile) {
            |  var bindings = $bindingsJson;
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
            |  function endpointOf(proxy) {
            |    if (!proxy) return "";
            |    var server = typeof proxy.server === "string" ? proxy.server.trim().toLowerCase() : "";
            |    var port = proxy.port === undefined || proxy.port === null ? "" : String(proxy.port).trim();
            |    var type = typeof proxy.type === "string" ? proxy.type.trim().toLowerCase() : "";
            |    return server + "|" + port + "|" + type;
            |  }
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  groups = groups.filter(function (g) {
            |    return !(g && typeof g.name === "string" && g.name.indexOf("__appbind_") === 0);
            |  });
            |  var rules = Array.isArray(profile.rules) ? profile.rules : [];
            |  rules = rules.filter(function (r) {
            |    if (typeof r !== "string") return true;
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
            |      (baseline === "" || endpointOf(proxy) === baseline);
            |    groups.push({
            |      name: groupName,
            |      type: "select",
            |      hidden: true,
            |      proxies: [environmentOk ? nodeName : "REJECT"]
            |    });
            |    bindRules.push("PROCESS-NAME," + bindings[b].packageName + "," + groupName);
            |  }
            |  profile["proxy-groups"] = groups;
            |  profile.rules = bindRules.concat(rules);
            |  return profile;
            |}
            """.trimMargin()
    }
}
