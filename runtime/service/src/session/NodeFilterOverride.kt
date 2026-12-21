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
import com.suanran.dreambox.core.util.NodeVisibilityStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException

/**
 * Built-in JS override that removes hidden/deleted nodes (see [NodeVisibilityStore]) from the
 * compiled config: the node definitions themselves, every proxy-group member list, and any rule
 * whose target is one of those nodes. Without this, a hidden node would still be probed and
 * selected by url-test groups even though the UI no longer shows it.
 *
 * A-36 completeness: also strips references that would otherwise resurrect the node or make
 * mihomo reject the whole config — proxy-provider payloads and an appended `exclude-filter`
 * for remote/file providers, proxies whose `dialer-proxy` points at a removed node (cascading),
 * listeners bound to a removed proxy, `sub-rules`, and inline rule-provider payloads. A hidden
 * name that is actually a proxy-group name (and not a node) does not strip group references.
 *
 * Position in the chain (SessionRuntimeSpecFactory): after user overrides (so they cannot
 * resurrect a removed node) and before ChainGroup/AppBinding/TempRule overrides, which then
 * see the node as absent and fail closed (REJECT) instead of referencing a missing proxy.
 * Applied even when user overrides are disabled: node visibility is an app-level decision,
 * not a user override. Returns null (and deletes any stale script) when nothing is excluded,
 * so the common case adds no JS pass.
 *
 * Corrupt store (C-15): when [NodeVisibilityStore.hasCorruptPayload] is true, `load()` returns
 * an empty visibility that must not be trusted as "nothing hidden" — that would resurrect every
 * hidden/deleted node into the compiled config. Materialize throws instead, failing spec
 * creation through the same channel as a corrupt override metadata index
 * (CompiledConfigPipeline: "refusing to start"), so no config is produced until the user
 * repairs/discards the corrupt file. The stale script is left untouched: no new spec
 * references it, and a still-running session keeps its already-compiled config.
 */
object NodeFilterOverride {
    const val FILE_NAME = "__node_filter__.js"

    fun materialize(profileDir: File): OverrideSpec? {
        // C-15 fail-closed: never compile with the corrupt store's empty
        // fallback, or hidden/deleted nodes silently resurrect. Checked
        // before and after load: the store locks per call, so a file that
        // corrupts between the two calls would otherwise slip through as
        // a legitimately empty visibility.
        if (NodeVisibilityStore.hasCorruptPayload(profileDir)) throwCorrupt()
        val excluded = NodeVisibilityStore.load(profileDir).excluded
        if (excluded.isEmpty() && NodeVisibilityStore.hasCorruptPayload(profileDir)) {
            throwCorrupt()
        }
        val file = File(profileDir, FILE_NAME)
        if (excluded.isEmpty()) {
            runCatching { if (file.exists()) file.delete() }
            return null
        }
        profileDir.mkdirs()
        writeAtomically(file, buildScript(excluded))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    private fun throwCorrupt(): Nothing =
        throw IllegalStateException(
            "Node visibility store corrupt (${NodeVisibilityStore.FILE_NAME}); " +
                "refusing to compile a config that would resurrect hidden/deleted nodes",
        )

    fun buildScript(excluded: Set<String>): String {
        val namesJson = JsonArray(excluded.sorted().map { JsonPrimitive(it) }).toString()
        return """
            |function main(profile) {
            |  var excluded = {};
            |  var names = $namesJson;
            |  for (var i = 0; i < names.length; i++) excluded[names[i]] = true;
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  var groupNames = {};
            |  for (var gi = 0; gi < groups.length; gi++) {
            |    if (groups[gi] && typeof groups[gi].name === "string") groupNames[groups[gi].name] = true;
            |  }
            |  // Names whose references must be stripped. A hidden name that is only a
            |  // group name (no such node) must not strip references to that group.
            |  var refExcluded = {};
            |  for (var n in excluded) if (!groupNames[n]) refExcluded[n] = true;
            |  // Remove node definitions, cascading to proxies that dial through a
            |  // removed node: keeping them would reference a missing dialer-proxy
            |  // and mihomo may reject the whole config.
            |  if (Array.isArray(profile.proxies)) {
            |    var removed = {};
            |    for (var rn in excluded) removed[rn] = true;
            |    var changed = true;
            |    while (changed) {
            |      changed = false;
            |      for (var pi = 0; pi < profile.proxies.length; pi++) {
            |        var p = profile.proxies[pi];
            |        if (!p || typeof p.name !== "string" || removed[p.name]) continue;
            |        var dialer = typeof p["dialer-proxy"] === "string" ? p["dialer-proxy"].trim() : "";
            |        if (dialer && removed[dialer] && !groupNames[dialer]) {
            |          removed[p.name] = true;
            |          if (!groupNames[p.name]) refExcluded[p.name] = true;
            |          changed = true;
            |        }
            |      }
            |    }
            |    profile.proxies = profile.proxies.filter(function (p) {
            |      return p && !removed[p.name];
            |    });
            |  }
            |  // Proxy providers: filter inline payloads, and append an exact-name
            |  // exclude-filter so remote/file provider nodes stay hidden too.
            |  function escapeRegExp(s) {
            |    return s.replace(/[.*+?^${'$'}()|[\]\\]/g, "\\$&");
            |  }
            |  var providers = profile["proxy-providers"];
            |  if (providers && typeof providers === "object" && !Array.isArray(providers)) {
            |    var excludePattern = "^(?:" + names.map(escapeRegExp).join("|") + ")$";
            |    for (var key in providers) {
            |      var provider = providers[key];
            |      if (!provider || typeof provider !== "object") continue;
            |      if (Array.isArray(provider.payload)) {
            |        provider.payload = provider.payload.filter(function (p) {
            |          if (!p || excluded[p.name]) return false;
            |          var d = typeof p["dialer-proxy"] === "string" ? p["dialer-proxy"].trim() : "";
            |          return !(d && excluded[d] && !groupNames[d]);
            |        });
            |      }
            |      var existingExclude = typeof provider["exclude-filter"] === "string"
            |        ? provider["exclude-filter"].trim() : "";
            |      provider["exclude-filter"] = existingExclude
            |        ? "(?:" + existingExclude + ")|(?:" + excludePattern + ")"
            |        : excludePattern;
            |    }
            |  }
            |  for (var g = 0; g < groups.length; g++) {
            |    var group = groups[g];
            |    if (!group || !Array.isArray(group.proxies)) continue;
            |    group.proxies = group.proxies.filter(function (n) {
            |      return typeof n !== "string" || !refExcluded[n];
            |    });
            |    // A group left with no members and no provider source cannot load; keep it
            |    // valid with REJECT (fail closed). The UI blocks hiding/deleting a group's last member,
            |    // so this only covers subscriptions that later drop the remaining nodes.
            |    var hasUse = Array.isArray(group.use) && group.use.length > 0;
            |    if (group.proxies.length === 0 && !hasUse) group.proxies = ["REJECT"];
            |  }
            |  function ruleTargetRemoved(r) {
            |    if (typeof r !== "string") return false;
            |    var parts = r.split(",");
            |    var end = parts.length;
            |    while (end > 1 && (parts[end - 1].trim() === "no-resolve" || parts[end - 1].trim() === "src")) end--;
            |    var target = end >= 2 ? parts[end - 1].trim() : "";
            |    return !!refExcluded[target];
            |  }
            |  if (Array.isArray(profile.rules)) {
            |    profile.rules = profile.rules.filter(function (r) { return !ruleTargetRemoved(r); });
            |  }
            |  var subRules = profile["sub-rules"];
            |  if (subRules && typeof subRules === "object" && !Array.isArray(subRules)) {
            |    for (var sk in subRules) {
            |      if (Array.isArray(subRules[sk])) {
            |        subRules[sk] = subRules[sk].filter(function (r) { return !ruleTargetRemoved(r); });
            |      }
            |    }
            |  }
            |  var ruleProviders = profile["rule-providers"];
            |  if (ruleProviders && typeof ruleProviders === "object" && !Array.isArray(ruleProviders)) {
            |    for (var rk in ruleProviders) {
            |      var rp = ruleProviders[rk];
            |      if (rp && Array.isArray(rp.payload)) {
            |        rp.payload = rp.payload.filter(function (r) { return !ruleTargetRemoved(r); });
            |      }
            |    }
            |  }
            |  // Listeners bound to a removed proxy would fail config load; drop them.
            |  if (Array.isArray(profile.listeners)) {
            |    profile.listeners = profile.listeners.filter(function (l) {
            |      if (!l || typeof l.proxy !== "string") return true;
            |      return !refExcluded[l.proxy.trim()];
            |    });
            |  }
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
