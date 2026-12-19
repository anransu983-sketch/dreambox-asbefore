package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.ChainGroup
import com.suanran.dreambox.core.util.ChainGroupLogic
import com.suanran.dreambox.core.util.ChainGroupStore
import com.suanran.dreambox.core.util.ChainNodeCatalog
import com.suanran.dreambox.core.util.YamlCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 内置 JS 覆写：把链式组定义（见 [ChainGroupStore]）编译进当前配置。
 *
 * 1.276 跨配置：入口/出口可来自不同配置。定义只存来源配置标识+节点名，
 * 编译时（materialize）从来源配置最新 config.yaml 现读节点定义，嵌入
 * 生成的覆写脚本（设备本地文件，凭据不进日志/诊断）；来源订阅更新换
 * 凭据后下次重载自动用新定义。节点就在当前活动配置时不嵌入定义，
 * JS 从 profile.proxies 现克隆（排在 NodeFilter 之后，隐藏节点判失效
 * 的口径不变）。
 *
 * 每条启用的链式组生成：
 * - 跨配置入口/出口的直连克隆（内部唯一名防与当前配置节点重名）；
 * - 一个克隆出口定义、加 `dialer-proxy: 入口直连名` 的链式节点；
 * - 一个 select 策略组，成员 [链式节点, 出口直连, 入口直连]，手动
 *   选择。绝不生成 url-test/fallback：选哪个切回来还是哪个，哪怕炸了
 *   也不自动漂移（用户节点粘性要求）。
 *
 * 失效口径（不静默）：来源配置被删、节点消失、定义解析失败、入口/出口
 * 本身带 dialer-proxy（链套链）时，不生成链式节点，组内首项 REJECT
 * （外加尚存在的直连成员），选它就明确断；界面另有具体失效原因文案。
 *
 * 顺序：NodeFilterOverride 之后、AppBindingOverride 之前（应用隔离可绑
 * 链式节点，指纹含 dialer-proxy 的既有逻辑原样生效）。模块聚合覆写
 * 排在更前面，MITM 的 dreambox-mitm 节点/组不受影响。
 *
 * 作用域（1.278）：只注入与当前配置相关的链式组——入口来源配置 +
 * 出口来源配置（见 ChainGroupLogic.appliesToProfile）。无关配置不生成
 * 链式组/克隆节点、不追加引用，定义与凭据也不嵌入该配置的覆写脚本；
 * 存量链式组按定义里的来源 uuid 自动迁移，无需用户重建。
 */
object ChainGroupOverride {
    const val FILE_NAME = "__chain_groups__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        val activeProfileUuid = profileDir.name
        val all = ChainGroupStore.load(filesDir)
            .filter { ChainGroupLogic.appliesToProfile(it, activeProfileUuid) }
        val chains = all.filter { it.enabled }
        val disabledNames = all.filter { !it.enabled }.map { it.name }
        if (chains.isEmpty() && disabledNames.isEmpty()) return null
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript(filesDir, profileDir.name, chains, disabledNames))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    /**
     * 一侧（入口或出口）的注入数据：
     * - current：节点在当前活动配置，JS 从 profile.proxies 按名找；
     * - clone：跨配置，def 是现读的完整节点定义；
     * - missing：来源没了/解析失败/节点消失，JS 只放 REJECT。
     */
    private fun sideJson(
        filesDir: File,
        activeProfileUuid: String,
        profileUuid: String,
        nodeName: String,
    ): JsonObject {
        if (profileUuid.isBlank() || profileUuid == activeProfileUuid) {
            return JsonObject(
                mapOf(
                    "mode" to JsonPrimitive("current"),
                    "name" to JsonPrimitive(nodeName),
                    "def" to JsonNull,
                ),
            )
        }
        return when (val result = ChainNodeCatalog.readNodeDef(filesDir, profileUuid, nodeName)) {
            is ChainNodeCatalog.NodeDefResult.Found -> JsonObject(
                mapOf(
                    "mode" to JsonPrimitive("clone"),
                    "name" to JsonPrimitive(nodeName),
                    "def" to YamlCodec.jsonElementOf(result.def),
                ),
            )
            is ChainNodeCatalog.NodeDefResult.Missing -> JsonObject(
                mapOf(
                    "mode" to JsonPrimitive("missing"),
                    "name" to JsonPrimitive(nodeName),
                    "def" to JsonNull,
                ),
            )
        }
    }

    fun buildScript(
        filesDir: File,
        activeProfileUuid: String,
        chains: List<ChainGroup>,
        disabledNames: List<String> = emptyList(),
    ): String {
        val chainsJson =
            JsonArray(
                chains.map { chain ->
                    JsonObject(
                        mapOf(
                            "name" to JsonPrimitive(chain.name),
                            "proxyName" to JsonPrimitive(chain.chainProxyName),
                            "entryDirectName" to JsonPrimitive(chain.entryDirectName),
                            "exitDirectName" to JsonPrimitive(chain.exitDirectName),
                            "legacyNames" to JsonArray(
                                chain.legacyMemberNames.map { JsonPrimitive(it) },
                            ),
                            "entryKey" to JsonPrimitive(chain.entryKey),
                            "exitKey" to JsonPrimitive(chain.exitKey),
                            "entry" to sideJson(
                                filesDir, activeProfileUuid,
                                chain.entryProfileUuid, chain.entryName,
                            ),
                            "exit" to sideJson(
                                filesDir, activeProfileUuid,
                                chain.exitProfileUuid, chain.exitName,
                            ),
                        ),
                    )
                },
            ).toString()
        val disabledJson = JsonArray(disabledNames.map { JsonPrimitive(it) }).toString()
        return """
            |function main(profile) {
            |  var chains = $chainsJson;
            |  var disabledChainNames = $disabledJson;
            |  var proxies = Array.isArray(profile.proxies) ? profile.proxies : [];
            |  var groups = Array.isArray(profile["proxy-groups"]) ? profile["proxy-groups"] : [];
            |  var stripNames = {};
            |  var chainGroupNames = {};
            |  for (var i = 0; i < chains.length; i++) {
            |    stripNames[chains[i].proxyName] = true;
            |    stripNames[chains[i].entryDirectName] = true;
            |    stripNames[chains[i].exitDirectName] = true;
            |    var legacy = chains[i].legacyNames || [];
            |    for (var li = 0; li < legacy.length; li++) stripNames[legacy[li]] = true;
            |    chainGroupNames[chains[i].name] = true;
            |  }
            |  // 先摘掉上一轮可能残留的同名链式节点/组，避免重复注入。
            |  proxies = proxies.filter(function (p) {
            |    return !(p && typeof p.name === "string" && stripNames[p.name]);
            |  });
            |  groups = groups.filter(function (g) {
            |    return !(g && typeof g.name === "string" && chainGroupNames[g.name]);
            |  });
            |  // 停用的链式组：组本身与各组里的引用一并移除。
            |  if (disabledChainNames.length) {
            |    var disabledSet = {};
            |    for (var di = 0; di < disabledChainNames.length; di++) {
            |      disabledSet[disabledChainNames[di]] = true;
            |    }
            |    groups = groups.filter(function (g) {
            |      return !(g && typeof g.name === "string" && disabledSet[g.name]);
            |    });
            |    for (var dg = 0; dg < groups.length; dg++) {
            |      var dgrp = groups[dg];
            |      if (dgrp && Array.isArray(dgrp.proxies)) {
            |        dgrp.proxies = dgrp.proxies.filter(function (m) { return !disabledSet[m]; });
            |      }
            |    }
            |  }
            |  var proxyByName = {};
            |  var taken = {};
            |  for (var j = 0; j < proxies.length; j++) {
            |    var p0 = proxies[j];
            |    if (p0 && typeof p0.name === "string") { proxyByName[p0.name] = p0; taken[p0.name] = true; }
            |  }
            |  for (var k = 0; k < groups.length; k++) {
            |    var g0 = groups[k];
            |    if (g0 && typeof g0.name === "string") taken[g0.name] = true;
            |  }
            |  function str(v) { return typeof v === "string" ? v.trim() : ""; }
            |  function unique(desired) {
            |    if (!taken[desired]) { taken[desired] = true; return desired; }
            |    var n = 2;
            |    while (taken[desired + " " + n]) n++;
            |    var name = desired + " " + n;
            |    taken[name] = true;
            |    return name;
            |  }
            |  // 解析一侧：返回 {def, directName} 或 null（失效）。
            |  // 跨配置克隆用内部唯一名，防与当前配置同名节点撞名/串节点。
            |  function resolveSide(side, directDesired) {
            |    if (!side) return null;
            |    if (side.mode === "current") {
            |      var cur = proxyByName[side.name];
            |      if (!cur) return null;
            |      return { def: cur, directName: side.name, cloned: false };
            |    }
            |    if (side.mode === "clone" && side.def && typeof side.def === "object") {
            |      if (str(side.def["dialer-proxy"]) !== "") return null;
            |      var clone = JSON.parse(JSON.stringify(side.def));
            |      clone.name = unique(directDesired);
            |      delete clone["dialer-proxy"];
            |      proxies.push(clone);
            |      return { def: clone, directName: clone.name, cloned: true };
            |    }
            |    return null;
            |  }
            |  for (var c = 0; c < chains.length; c++) {
            |    var chain = chains[c];
            |    var entry = resolveSide(chain.entry, chain.entryDirectName);
            |    var exit = resolveSide(chain.exit, chain.exitDirectName);
            |    var members = [];
            |    var ok = !!entry && !!exit && chain.entryKey !== chain.exitKey &&
            |      str(entry.def["dialer-proxy"]) === "" &&
            |      str(exit.def["dialer-proxy"]) === "" &&
            |      (entry.cloned || !stripNames[entry.directName]) &&
            |      (exit.cloned || !stripNames[exit.directName]) &&
            |      !chainGroupNames[entry.directName] && !chainGroupNames[exit.directName];
            |    if (ok) {
            |      var clone = JSON.parse(JSON.stringify(exit.def));
            |      clone.name = unique(chain.proxyName);
            |      clone["dialer-proxy"] = entry.directName;
            |      proxies.push(clone);
            |      members.push(clone.name);
            |    } else {
            |      members.push("REJECT");
            |    }
            |    if (exit && members.indexOf(exit.directName) < 0) members.push(exit.directName);
            |    if (entry && members.indexOf(entry.directName) < 0) members.push(entry.directName);
            |    groups.push({ name: chain.name, type: "select", proxies: members });
            |  }
            |  // 链式组追加进现有 select 策略组（Proxy/AI增强/漏网之鱼等），
            |  // 用户才能把主流量切到链式（1.276 真机缺陷：链式组是孤立
            |  // SELECTOR，Proxy 里选不到）。排除 GLOBAL、非 select 组、
            |  // 链式组自身与内部组；去重幂等；不碰各组 now/fixed 选中项。
            |  for (var ag = 0; ag < groups.length; ag++) {
            |    var grp = groups[ag];
            |    if (!grp || typeof grp.name !== "string") continue;
            |    if (chainGroupNames[grp.name]) continue;
            |    if (grp.name === "GLOBAL" || grp.name === "dreambox-mitm-out") continue;
            |    if (grp.name.indexOf("__appbind_") === 0) continue;
            |    if (String(grp.type || "").toLowerCase() !== "select") continue;
            |    if (!Array.isArray(grp.proxies)) grp.proxies = [];
            |    for (var ac = 0; ac < chains.length; ac++) {
            |      if (grp.proxies.indexOf(chains[ac].name) < 0) grp.proxies.push(chains[ac].name);
            |    }
            |  }
            |  profile.proxies = proxies;
            |  profile["proxy-groups"] = groups;
            |  return profile;
            |}
            """.trimMargin()
    }
}
