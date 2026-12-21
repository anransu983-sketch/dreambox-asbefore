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
import java.io.IOException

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
 * 失效口径（fail-closed，A-34）：来源配置被删、节点消失、定义解析失败、
 * 入口/出口本身带 dialer-proxy（链套链）、来源 uuid 为空（1.275 旧定义，
 * 无法确认来源、按当前配置同名解析会串节点）时，不生成链式节点，组内
 * 只有 REJECT——不再保留出口/入口直连成员，否则 store-selected 恢复到
 * 直连成员会绕过链路直达。旧定义需在界面重新保存以补齐来源 uuid。
 * 入口/出口只存在于 proxy-provider 时同样判失效：覆写层拿不到 provider
 * 内节点定义，按名引用未验证的节点可能让整份配置被拒载，得不偿失。
 *
 * 重名口径（A-34）：订阅自带组/节点与链式组/链式节点同名时，不剥除订阅
 * 的组/节点，注入的链式组/节点改用唯一名（加序号后缀）共存。
 *
 * 追加口径（A-35）：有效的链式组只追加进普通 select 策略组；排除 GLOBAL、
 * 内部组、隐藏组、无 proxies 数组的 use-only 组，以及广告拦截/直连等
 * 纯 DIRECT/REJECT 语义组，避免误选改变语义。失效链式组不追加。
 *
 * 顺序：NodeFilterOverride 之后、AppBindingOverride 之前（应用隔离可绑
 * 链式节点，指纹含 dialer-proxy 的既有逻辑原样生效）。模块聚合覆写
 * 排在更前面，MITM 的 dreambox-mitm 节点/组不受影响。
 *
 * 作用域（1.278）：只注入与当前配置相关的链式组——入口来源配置 +
 * 出口来源配置（见 ChainGroupLogic.appliesToProfile）。无关配置不生成
 * 链式组/克隆节点、不追加引用，定义与凭据也不嵌入该配置的覆写脚本。
 *
 * 无启用/停用链式组时删除残留脚本（内嵌跨配置节点凭据）并返回 null（A-46）。
 *
 * 存储损坏（C-15 同族）：[ChainGroupStore.hasCorruptPayload] 为 true 时 load() 的空表
 * 不可信——当作「没有链式组」会静默摘掉全部链式组、流量改走普通组。materialize 直接
 * 抛错让 spec 创建失败（与覆写 metadata 损坏同一错误通道，CompiledConfigPipeline
 * 「refusing to start」），不产出配置，直到用户修复/放弃损坏文件。残留脚本不动：
 * 新 spec 不引用它，运行中会话保留已编译配置。
 */
object ChainGroupOverride {
    const val FILE_NAME = "__chain_groups__.js"

    fun materialize(filesDir: File, profileDir: File): OverrideSpec? {
        // C-15 fail-closed: never compile with the corrupt store's empty
        // fallback, or every chain group silently disappears from the
        // config. Checked before and after load: the store locks per call,
        // so a file that corrupts between the two calls would otherwise
        // slip through as a legitimately empty chain list.
        if (ChainGroupStore.hasCorruptPayload(filesDir)) throwCorrupt()
        val activeProfileUuid = profileDir.name
        val loaded = ChainGroupStore.load(filesDir)
        if (loaded.isEmpty() && ChainGroupStore.hasCorruptPayload(filesDir)) {
            throwCorrupt()
        }
        val all = loaded
            .filter { ChainGroupLogic.appliesToProfile(it, activeProfileUuid) }
        val chains = all.filter { it.enabled }
        val disabledNames = all.filter { !it.enabled }.map { it.name }
        val file = File(profileDir, FILE_NAME)
        if (chains.isEmpty() && disabledNames.isEmpty()) {
            runCatching { if (file.exists()) file.delete() }
            return null
        }
        profileDir.mkdirs()
        writeAtomically(file, buildScript(filesDir, profileDir.name, chains, disabledNames))
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    private fun throwCorrupt(): Nothing =
        throw IllegalStateException(
            "Chain group store corrupt (${ChainGroupStore.FILE_NAME}); " +
                "refusing to compile a config without the chain groups",
        )

    /**
     * 一侧（入口或出口）的注入数据：
     * - current：节点在当前活动配置，JS 从 profile.proxies 按名找；
     * - clone：跨配置，def 是现读的完整节点定义；
     * - missing：来源没了/解析失败/节点消失/来源 uuid 为空，JS 只放 REJECT。
     */
    private fun sideJson(
        filesDir: File,
        activeProfileUuid: String,
        profileUuid: String,
        nodeName: String,
    ): JsonObject {
        if (profileUuid.isBlank()) {
            // A-34: legacy definition without a source profile. Resolving by name
            // against whatever profile is active can silently pick a same-named
            // node from the wrong subscription; fail closed until re-saved.
            return JsonObject(
                mapOf(
                    "mode" to JsonPrimitive("missing"),
                    "name" to JsonPrimitive(nodeName),
                    "def" to JsonNull,
                ),
            )
        }
        if (profileUuid == activeProfileUuid) {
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
            |      // 停用组被摘空且无 provider 来源时补 REJECT，避免整份配置拒载。
            |      if (dgrp && Array.isArray(dgrp.proxies) && dgrp.proxies.length === 0 &&
            |          !(Array.isArray(dgrp.use) && dgrp.use.length)) {
            |        dgrp.proxies = ["REJECT"];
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
            |  // A-34: name collisions rename the injected chain group/node instead of
            |  // stripping the subscription's own group/node of the same name.
            |  function unique(desired) {
            |    if (!taken[desired]) { taken[desired] = true; return desired; }
            |    var n = 2;
            |    while (taken[desired + " " + n]) n++;
            |    var name = desired + " " + n;
            |    taken[name] = true;
            |    return name;
            |  }
            |  // 解析一侧：返回 {def, directName, cloned} 或 null（失效）。
            |  // 跨配置克隆用内部唯一名，防与当前配置同名节点撞名/串节点。
            |  // 克隆定义先不 push：整链失效时不留带凭据的孤儿节点。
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
            |      return { def: clone, directName: clone.name, cloned: true };
            |    }
            |    return null;
            |  }
            |  var resolvedGroupNames = [];
            |  var appendableGroupNames = [];
            |  for (var c = 0; c < chains.length; c++) {
            |    var chain = chains[c];
            |    var groupName = unique(chain.name);
            |    resolvedGroupNames.push(groupName);
            |    var entry = resolveSide(chain.entry, chain.entryDirectName);
            |    var exit = resolveSide(chain.exit, chain.exitDirectName);
            |    var ok = !!entry && !!exit && chain.entryKey !== chain.exitKey &&
            |      str(entry.def["dialer-proxy"]) === "" &&
            |      str(exit.def["dialer-proxy"]) === "" &&
            |      entry.directName !== groupName && exit.directName !== groupName;
            |    var members = [];
            |    if (ok) {
            |      if (entry.cloned) proxies.push(entry.def);
            |      if (exit.cloned) proxies.push(exit.def);
            |      var clone = JSON.parse(JSON.stringify(exit.def));
            |      clone.name = unique(chain.proxyName);
            |      clone["dialer-proxy"] = entry.directName;
            |      proxies.push(clone);
            |      members.push(clone.name);
            |      if (members.indexOf(exit.directName) < 0) members.push(exit.directName);
            |      if (members.indexOf(entry.directName) < 0) members.push(entry.directName);
            |      appendableGroupNames.push(groupName);
            |    } else {
            |      // A-34: invalid chain is REJECT-only. Keeping direct members would
            |      // let store-selected restore a direct member and bypass the chain.
            |      members.push("REJECT");
            |    }
            |    groups.push({ name: groupName, type: "select", proxies: members });
            |  }
            |  // 链式组追加进现有普通 select 策略组（Proxy/AI增强/漏网之鱼等），
            |  // 用户才能把主流量切到链式（1.276 真机缺陷：链式组是孤立
            |  // SELECTOR，Proxy 里选不到）。A-35 收窄：排除 GLOBAL、内部组、
            |  // 隐藏组、use-only 组与广告/直连语义组；只追加有效链式组；
            |  // 去重幂等；不碰各组 now/fixed 选中项。
            |  function isSemanticGroup(grp) {
            |    if (/广告|拦截|adblock|ads|reject|直连|direct/i.test(grp.name)) return true;
            |    var members = Array.isArray(grp.proxies) ? grp.proxies : [];
            |    return members.length > 0 && members.every(function (m) {
            |      var u = String(m).toUpperCase();
            |      return u === "DIRECT" || u === "REJECT" || u === "REJECT-DROP" || u === "PASS";
            |    });
            |  }
            |  for (var ag = 0; ag < groups.length; ag++) {
            |    var grp = groups[ag];
            |    if (!grp || typeof grp.name !== "string") continue;
            |    if (resolvedGroupNames.indexOf(grp.name) >= 0) continue;
            |    if (grp.name === "GLOBAL" || grp.name === "dreambox-mitm-out") continue;
            |    if (grp.name.indexOf("__appbind_") === 0) continue;
            |    if (grp.hidden === true) continue;
            |    if (String(grp.type || "").toLowerCase() !== "select") continue;
            |    if (!Array.isArray(grp.proxies)) continue;
            |    if (isSemanticGroup(grp)) continue;
            |    for (var ac = 0; ac < appendableGroupNames.length; ac++) {
            |      if (grp.proxies.indexOf(appendableGroupNames[ac]) < 0) {
            |        grp.proxies.push(appendableGroupNames[ac]);
            |      }
            |    }
            |  }
            |  profile.proxies = proxies;
            |  profile["proxy-groups"] = groups;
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
