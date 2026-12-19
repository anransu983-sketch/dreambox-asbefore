package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.ChainGroup
import com.suanran.dreambox.core.util.ChainGroupStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 内置 JS 覆写：把链式组定义（见 [ChainGroupStore]）编译进当前配置。
 *
 * 每条启用的链式组生成：
 * - 一个克隆出口节点定义的链式节点（字段全量复制，只改 name 并加
 *   `dialer-proxy: 入口节点名`），注入 profile.proxies；
 * - 一个 select 策略组（组名 = 链式组名），成员依次为
 *   [链式节点, 出口直连, 入口直连]，手动选择。绝不生成 url-test/fallback：
 *   选哪个切回来还是哪个，哪怕它炸了也不自动漂移（用户节点粘性要求）。
 *
 * 为什么在编译期克隆而不是静态 YAML proxies-merge 冻结一份定义：
 * 订阅更新换凭据/端口/域名后，静态克隆会拿着旧凭据静默失效；
 * 编译期从 profile.proxies 现克隆，每次重载/订阅更新自动重新注入且永远是新定义。
 *
 * 失效口径（不静默）：入口或出口不在当前配置、出口本身带 dialer-proxy
 * （链套链）、链式节点名与现有节点撞名时，不生成链式节点，组内只剩
 * REJECT（外加尚存在的直连成员），选它就明确断，界面另有失效原因文案。
 *
 * 顺序：排在 NodeFilterOverride 之后（隐藏/删除的节点已不在 proxies 里，
 * 失效判定才准）、AppBindingOverride 之前（应用隔离可以绑链式节点，
 * 且隔离指纹含 dialer-proxy 的既有逻辑原样生效）。模块聚合覆写是用户
 * 覆写、排在更前面，MITM 的 dreambox-mitm 节点/组不受影响。
 */
object ChainGroupOverride {
    const val FILE_NAME = "__chain_groups__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        val chains = ChainGroupStore.load(filesDir).filter { it.enabled }
        if (chains.isEmpty()) return null
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(chains))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    fun buildScript(chains: List<ChainGroup>): String {
        val chainsJson =
            JsonArray(
                chains.map { chain ->
                    JsonObject(
                        mapOf(
                            "name" to JsonPrimitive(chain.name),
                            "proxyName" to JsonPrimitive(chain.chainProxyName),
                            "entryName" to JsonPrimitive(chain.entryName),
                            "exitName" to JsonPrimitive(chain.exitName),
                        ),
                    )
                },
            ).toString()
        return """
            |function main(profile) {
            |  var chains = $chainsJson;
            |  if (!chains.length) return profile;
            |  var proxies = Array.isArray(profile.proxies) ? profile.proxies : [];
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  var chainProxyNames = {};
            |  var chainGroupNames = {};
            |  for (var i = 0; i < chains.length; i++) {
            |    chainProxyNames[chains[i].proxyName] = true;
            |    chainGroupNames[chains[i].name] = true;
            |  }
            |  // 先摘掉上一轮可能残留的同名链式节点/组，避免重复注入。
            |  proxies = proxies.filter(function (p) {
            |    return !(p && typeof p.name === "string" && chainProxyNames[p.name]);
            |  });
            |  groups = groups.filter(function (g) {
            |    return !(g && typeof g.name === "string" && chainGroupNames[g.name]);
            |  });
            |  var proxyByName = {};
            |  for (var j = 0; j < proxies.length; j++) {
            |    var p0 = proxies[j];
            |    if (p0 && typeof p0.name === "string") proxyByName[p0.name] = p0;
            |  }
            |  function str(v) { return typeof v === "string" ? v.trim() : ""; }
            |  for (var c = 0; c < chains.length; c++) {
            |    var chain = chains[c];
            |    var entry = proxyByName[chain.entryName];
            |    var exit = proxyByName[chain.exitName];
            |    var members = [];
            |    var ok = !!entry && !!exit && chain.entryName !== chain.exitName &&
            |      !chainProxyNames[chain.entryName] && !chainProxyNames[chain.exitName] &&
            |      !chainGroupNames[chain.entryName] && !chainGroupNames[chain.exitName] &&
            |      str(exit["dialer-proxy"]) === "" &&
            |      str(entry["dialer-proxy"]) !== chain.proxyName &&
            |      str(entry["dialer-proxy"]) !== chain.name;
            |    if (ok) {
            |      var clone = JSON.parse(JSON.stringify(exit));
            |      clone.name = chain.proxyName;
            |      clone["dialer-proxy"] = chain.entryName;
            |      proxies.push(clone);
            |      members.push(chain.proxyName);
            |    } else {
            |      members.push("REJECT");
            |    }
            |    if (exit) members.push(chain.exitName);
            |    if (entry) members.push(chain.entryName);
            |    groups.push({ name: chain.name, type: "select", proxies: members });
            |  }
            |  profile.proxies = proxies;
            |  profile["proxy-groups"] = groups;
            |  return profile;
            |}
            """.trimMargin()
    }
}
