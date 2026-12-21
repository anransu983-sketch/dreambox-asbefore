package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.TempRule
import com.suanran.dreambox.core.util.TempRuleStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException

/**
 * 临时规则覆写（1.251）：把 [TempRuleStore] 里未过期的临时规则编译成 JS 覆写，
 * 排查「这个站走错路了」时不用改配置、不用加覆写。
 *
 * 插入位置（A-13）：临时规则排在应用隔离规则（AppBindingOverride 的
 * PROCESS-NAME 绑定规则 + 未知进程 REJECT + IPv6 REJECT）之后、配置自带
 * 规则之前。隔离是 fail-closed 承诺，临时规则（尤其 DIRECT/APP）绝不能
 * 压过隔离把绑定应用放行直连或改道非绑定节点；对非绑定流量，临时规则
 * 仍优先于订阅规则。本覆写在覆写链中排在 AppBindingOverride 之后，
 * JS 里靠识别规则前缀的隔离块定位插入点。
 *
 * 过期：[TempRuleStore.load] 只返回未过期条目，JS 里再按 expiresAtMillis
 * 与编译时刻比对过滤一层。已加载进内核的规则靠 SessionRuntime 的到期
 * 调度撤销（A-13：start/reload 成功后按最近到期时刻排 reload 重编译，
 * 规则变更/删除经重载后重排，stop 时取消）；脚本内嵌的 expiresAtMillis
 * 同时被该调度读来识别「已删/已过期但仍在运行配置里」的残留。
 *
 * 动作映射：
 * - DIRECT / REJECT：mihomo 原生规则目标，直接用；
 * - PROXY：指到名为 "Proxy" 的策略组；没有就取第一个非内部、非隐藏、
 *   非纯 DIRECT/REJECT 语义的 select/url-test/fallback 组；再没有回落
 *   REJECT（A-37：绝不静默回落 DIRECT，也绝不指到 __appbind_* 隔离组）；
 * - NODE（1.255）：指到 targetName 写明的具体节点/策略组（吞吐测速选节点
 *   用）；名字已在 TempRuleStore 校验过不含逗号/换行。JS 里校验目标在
 *   编译后配置中真实存在（节点或组），不存在（如已被 NodeFilter 隐藏）
 *   时回落 REJECT，避免引用不存在代理导致整份配置拒载（A-36/A-37）。
 * 目标写法：
 * - 域名：DOMAIN-SUFFIX,<domain>,<target>（*.example.com 去掉 *. 后同样处理）；
 * - IP：IPv4 用 IP-CIDR、IPv6 用 IP-CIDR6（A-37），裸 IP 补 /32 或 /128，
 *   带 no-resolve；
 * - 应用：PROCESS-NAME,<package>,<target>（需 find-process-mode，mihomo
 *   在 TUN 下默认已解析进程名；与隔离绑定同一机制。绑定包的 APP 临时
 *   规则排在隔离规则之后，永远不会命中绑定应用——这是有意的）。
 *
 * 无有效规则时删除残留脚本并返回 null，不加 JS pass（A-46）。
 */
object TempRuleOverride {
    const val FILE_NAME = "__temp_rules__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        val rules = TempRuleStore.load(filesDir)
        val file = File(profileDir, FILE_NAME)
        if (rules.isEmpty()) {
            // 无有效规则时清掉残留脚本，避免旧临时规则文件长期留在 profileDir。
            runCatching { if (file.exists()) file.delete() }
            return null
        }
        profileDir.mkdirs()
        writeAtomically(file, buildScript(rules))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    fun buildScript(rules: List<TempRule>): String {
        val rulesJson = JsonArray(
            rules.map {
                JsonObject(
                    mapOf(
                        "target" to JsonPrimitive(it.target.trim()),
                        "kind" to JsonPrimitive(it.kind.name),
                        "action" to JsonPrimitive(it.action.name),
                        "targetName" to JsonPrimitive(it.targetName.trim()),
                        "expiresAtMillis" to JsonPrimitive(it.expiresAtMillis),
                    ),
                )
            },
        ).toString()
        return """
            |function main(profile) {
            |  var rules = $rulesJson;
            |  var now = Date.now();
            |  rules = rules.filter(function (r) {
            |    return !(typeof r.expiresAtMillis === "number" && r.expiresAtMillis > 0 &&
            |      r.expiresAtMillis <= now);
            |  });
            |  if (!rules.length) return profile;
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  var proxies = Array.isArray(profile.proxies) ? profile.proxies : [];
            |  function isInternalGroup(name) {
            |    return name === "GLOBAL" || name === "dreambox-mitm-out" ||
            |      name.indexOf("__appbind_") === 0;
            |  }
            |  function proxyTarget() {
            |    var i, g, t;
            |    for (i = 0; i < groups.length; i++) {
            |      if (groups[i] && groups[i].name === "Proxy") return "Proxy";
            |    }
            |    for (i = 0; i < groups.length; i++) {
            |      g = groups[i];
            |      if (!g || typeof g.name !== "string" || isInternalGroup(g.name)) continue;
            |      if (g.hidden === true) continue;
            |      t = typeof g.type === "string" ? g.type.toLowerCase() : "";
            |      if (t !== "select" && t !== "url-test" && t !== "fallback") continue;
            |      // 纯 DIRECT/REJECT 成员组是广告拦截/直连语义组，不能当通用代理出口。
            |      var members = Array.isArray(g.proxies) ? g.proxies : [];
            |      var hasUse = Array.isArray(g.use) && g.use.length > 0;
            |      var allBuiltin = members.length > 0 && members.every(function (m) {
            |        var u = String(m).toUpperCase();
            |        return u === "DIRECT" || u === "REJECT" || u === "REJECT-DROP" || u === "PASS";
            |      });
            |      if (allBuiltin && !hasUse) continue;
            |      if (!members.length && !hasUse) continue;
            |      return g.name;
            |    }
            |    // 无可用策略组：fail-closed，绝不静默直连。
            |    return "REJECT";
            |  }
            |  function targetExists(name) {
            |    var i;
            |    for (i = 0; i < proxies.length; i++) {
            |      if (proxies[i] && proxies[i].name === name) return true;
            |    }
            |    for (i = 0; i < groups.length; i++) {
            |      if (groups[i] && groups[i].name === name) return true;
            |    }
            |    return false;
            |  }
            |  function targetOf(r) {
            |    if (r.action === "DIRECT") return "DIRECT";
            |    if (r.action === "REJECT") return "REJECT";
            |    if (r.action === "NODE" && typeof r.targetName === "string" && r.targetName.trim()) {
            |      var name = r.targetName.trim();
            |      // 目标已被隐藏/删除/改名时引用它会让整份配置拒载；改 REJECT 明确断。
            |      return targetExists(name) ? name : "REJECT";
            |    }
            |    return proxyTarget();
            |  }
            |  function ipRule(target, r) {
            |    var t = target;
            |    var isV6 = t.indexOf(":") >= 0;
            |    if (t.indexOf("/") < 0) t = t + (isV6 ? "/128" : "/32");
            |    return (isV6 ? "IP-CIDR6," : "IP-CIDR,") + t + "," + targetOf(r) + ",no-resolve";
            |  }
            |  var tempRules = [];
            |  for (var i = 0; i < rules.length; i++) {
            |    var r = rules[i];
            |    var target = typeof r.target === "string" ? r.target.trim() : "";
            |    if (!target) continue;
            |    if (r.kind === "DOMAIN") {
            |      if (target.indexOf("*.") === 0) target = target.slice(2);
            |      tempRules.push("DOMAIN-SUFFIX," + target + "," + targetOf(r));
            |    } else if (r.kind === "IP") {
            |      tempRules.push(ipRule(target, r));
            |    } else if (r.kind === "APP") {
            |      tempRules.push("PROCESS-NAME," + target + "," + targetOf(r));
            |    }
            |  }
            |  if (!tempRules.length) return profile;
            |  var existing = Array.isArray(profile.rules) ? profile.rules : [];
            |  // 隔离块定位（A-13）：AppBindingOverride 把绑定规则置于规则表最前，
            |  // 形如 PROCESS-NAME,<pkg>,__appbind_N，其后可能跟未知进程 REJECT 与
            |  // IPv6 REJECT。临时规则插在整个隔离块之后，绝不压过隔离。
            |  function isIsolationRule(rule) {
            |    if (typeof rule !== "string") return false;
            |    if (rule === "PROCESS-NAME-REGEX,^$,REJECT") return true;
            |    if (rule === "IP-CIDR6,::/0,REJECT,no-resolve") return true;
            |    var parts = rule.split(",");
            |    return parts.length >= 3 && parts[0].trim() === "PROCESS-NAME" &&
            |      parts[parts.length - 1].trim().indexOf("__appbind_") === 0;
            |  }
            |  var insertAt = 0;
            |  if (existing.length && isIsolationRule(existing[0]) &&
            |      existing[0].indexOf("__appbind_") >= 0) {
            |    while (insertAt < existing.length && isIsolationRule(existing[insertAt])) insertAt++;
            |  }
            |  profile.rules = existing.slice(0, insertAt).concat(tempRules, existing.slice(insertAt));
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
