package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.TempRule
import com.suanran.dreambox.core.util.TempRuleAction
import com.suanran.dreambox.core.util.TempRuleKind
import com.suanran.dreambox.core.util.TempRuleStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 临时规则覆写（1.251）：把 [TempRuleStore] 里未过期的临时规则编译成 JS 覆写，
 * 置顶插到 profile.rules 最前面——临时规则永远优先于配置自带规则与应用隔离
 * 绑定，排查「这个站走错路了」时不用改配置、不用加覆写。
 *
 * 动作映射：
 * - DIRECT / REJECT：mihomo 原生规则目标，直接用；
 * - PROXY：指到名为 "Proxy" 的策略组；没有就取第一个 select/url-test/
 *   fallback 组；再没有才回落 DIRECT（JS 里算，缺组时不断网、只记不住）；
 * - NODE（1.255）：指到 targetName 写明的具体节点/策略组（吞吐测速选节点
 *   用）；名字已在 TempRuleStore 校验过不含逗号/换行，写进规则不会拆坏。
 * 目标写法：
 * - 域名：DOMAIN-SUFFIX,<domain>,<target>（*.example.com 去掉 *. 后同样处理）；
 * - IP：IP-CIDR,<ip或CIDR>,<target>,no-resolve（裸 IP 补 /32 或 /128）；
 * - 应用：PROCESS-NAME,<package>,<target>（需 find-process-mode，mihomo
 *   在 TUN 下默认已解析进程名；与隔离绑定同一机制）。
 *
 * 无有效规则时返回 null，不加 JS pass。过期由 TempRuleStore.load 过滤，
 * 应用重启由 App.onCreate 清文件，所以这里只认文件里剩下的有效规则。
 */
object TempRuleOverride {
    const val FILE_NAME = "__temp_rules__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        val rules = TempRuleStore.load(filesDir)
        if (rules.isEmpty()) return null
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(rules))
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
                    ),
                )
            },
        ).toString()
        return """
            |function main(profile) {
            |  var rules = $rulesJson;
            |  if (!rules.length) return profile;
            |  function proxyTarget() {
            |    var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |    for (var i = 0; i < groups.length; i++) {
            |      if (groups[i] && groups[i].name === "Proxy") return "Proxy";
            |    }
            |    for (var j = 0; j < groups.length; j++) {
            |      var t = groups[j] && typeof groups[j].type === "string" ? groups[j].type : "";
            |      if (t === "select" || t === "url-test" || t === "fallback") return groups[j].name;
            |    }
            |    return "DIRECT";
            |  }
            |  function targetOf(r) {
            |    if (r.action === "DIRECT") return "DIRECT";
            |    if (r.action === "REJECT") return "REJECT";
            |    if (r.action === "NODE" && typeof r.targetName === "string" && r.targetName.trim()) return r.targetName.trim();
            |    return proxyTarget();
            |  }
            |  function ipRule(target, r) {
            |    var t = target;
            |    if (t.indexOf("/") < 0) t = t + (t.indexOf(":") >= 0 ? "/128" : "/32");
            |    return "IP-CIDR," + t + "," + targetOf(r) + ",no-resolve";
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
            |  profile.rules = tempRules.concat(existing);
            |  return profile;
            |}
            """.trimMargin()
    }
}
