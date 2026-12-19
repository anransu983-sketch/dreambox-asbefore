#!/usr/bin/env node
// 链式组配置生成 fixture：从 ChainGroupOverride.kt 抽 JS 模板实跑，断言
// 同配置克隆、跨配置克隆注入、跨配置同名、来源更新新凭据、来源消失
// REJECT、环拦截、select 不漂移；1.277 另断言短名成员、预选排序与
// 地址族警告的 Kotlin 源码口径（无 Kotlin 单测基建，源码断言+编译兜底）。
// 用法：node scripts/chain-group-fixture-test.mjs
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const kt = readFileSync(join(root, "runtime/service/src/session/ChainGroupOverride.kt"), "utf8");
const start = kt.indexOf('return """');
const end = kt.indexOf('""".trimMargin()');
if (start < 0 || end < 0) throw new Error("JS 模板定位失败");
const template = kt.slice(start + 'return """'.length, end).split("\n")
  .map((l) => l.replace(/^\s*\|/, "")).join("\n");
const buildMain = (chains, disabled = []) =>
  new Function(`${template.replace("$chainsJson", JSON.stringify(chains))
    .replace("$disabledJson", JSON.stringify(disabled))}; return main;`)();
let failures = 0;
const check = (label, cond) => { console.log(`${cond ? "PASS" : "FAIL"} ${label}`); if (!cond) failures++; };

const hk = { name: "🇭🇰 hk-v6快乐🐔", type: "vless", server: "hk.example", port: 443, uuid: "u-hk" };
const sj = { name: "圣何塞 cn2", type: "vless", server: "sj.example", port: 443, uuid: "u-sj",
  flow: "xtls-rprx-vision", tls: true, servername: "www.microsoft.com",
  "reality-opts": { "public-key": "pk", "short-id": "ab" }, udp: true };
const base = {
  name: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2",
  proxyName: "链路·圣何塞 cn2",
  entryDirectName: "入口直连·🇭🇰 hk-v6快乐🐔",
  exitDirectName: "出口直连·圣何塞 cn2",
  legacyNames: ["链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·链路",
    "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·入口直连",
    "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·出口直连"],
  entryKey: "hk-uuid|" + hk.name, exitKey: "sj-uuid|" + sj.name,
};
const sameChain = { ...base,
  entry: { mode: "current", name: hk.name, def: null },
  exit: { mode: "current", name: sj.name, def: null } };
const crossChain = { ...base,
  entry: { mode: "current", name: hk.name, def: null },
  exit: { mode: "clone", name: sj.name, def: sj } };

// 1) 同配置克隆
{
  const out = buildMain([sameChain])({ proxies: [structuredClone(hk), structuredClone(sj)],
    "proxy-groups": [{ name: "GLOBAL", type: "select", proxies: [hk.name, sj.name] }] });
  const clone = out.proxies.find((p) => p.name === base.proxyName);
  check("同配置克隆节点存在", !!clone);
  check("dialer-proxy 指向入口", clone?.["dialer-proxy"] === hk.name);
  check("克隆字段完整", clone?.uuid === "u-sj" && clone?.flow === "xtls-rprx-vision" && clone?.["reality-opts"]?.["public-key"] === "pk");
  check("原出口未被改动", out.proxies.find((p) => p.name === sj.name)?.["dialer-proxy"] === undefined);
  const g = out["proxy-groups"].find((x) => x.name === base.name);
  check("组 select 不漂移", g?.type === "select");
  check("组成员=链式+出口直连+入口直连", JSON.stringify(g?.proxies) === JSON.stringify([base.proxyName, sj.name, hk.name]));
}
// 2) 跨配置克隆注入（真机结构：当前配置只有 hk+Auto）
{
  const out = buildMain([crossChain])({ proxies: [structuredClone(hk)],
    "proxy-groups": [{ name: "Proxy", type: "select", proxies: [hk.name, "Auto"] },
                     { name: "Auto", type: "url-test", proxies: [hk.name] }] });
  const exitDirect = out.proxies.find((p) => p.name === base.exitDirectName);
  check("跨配置出口直连克隆注入", !!exitDirect && exitDirect.uuid === "u-sj" && exitDirect["dialer-proxy"] === undefined);
  const clone = out.proxies.find((p) => p.name === base.proxyName);
  check("跨配置链式 dialer 指向当前配置入口", clone?.["dialer-proxy"] === hk.name);
  check("跨配置链式字段完整", clone?.uuid === "u-sj" && clone?.["reality-opts"]?.["public-key"] === "pk");
  const g = out["proxy-groups"].find((x) => x.name === base.name);
  check("跨配置组成员", JSON.stringify(g?.proxies) === JSON.stringify([base.proxyName, base.exitDirectName, hk.name]));
  check("跨配置组 select", g?.type === "select");
}
// 3) 跨配置同名不串：当前配置有同名别的节点
{
  const impostor = { name: sj.name, type: "ss", server: "other.example", port: 8388, cipher: "aes-128-gcm" };
  const out = buildMain([crossChain])({ proxies: [structuredClone(hk), impostor], "proxy-groups": [] });
  const clone = out.proxies.find((p) => p.name === base.proxyName);
  check("同名不串：链式克隆来源定义", clone?.uuid === "u-sj" && clone?.server === "sj.example");
  check("同名不串：当前配置原节点保留", out.proxies.find((p) => p.name === sj.name)?.server === "other.example");
  check("同名不串：出口直连内部名克隆", out.proxies.find((p) => p.name === base.exitDirectName)?.server === "sj.example");
}
// 4) 来源更新后新凭据生效
{
  const sjNew = { ...structuredClone(sj), uuid: "u-sj-NEW", port: 8443 };
  const chainNew = { ...crossChain, exit: { mode: "clone", name: sj.name, def: sjNew } };
  const out = buildMain([chainNew])({ proxies: [structuredClone(hk)], "proxy-groups": [] });
  check("来源更新链式用新凭据", out.proxies.find((p) => p.name === base.proxyName)?.uuid === "u-sj-NEW");
  check("来源更新出口直连用新凭据", out.proxies.find((p) => p.name === base.exitDirectName)?.port === 8443);
}
// 5) 来源消失 → REJECT
{
  const gone = { ...crossChain, exit: { mode: "missing", name: sj.name, def: null } };
  const out = buildMain([gone])({ proxies: [structuredClone(hk)], "proxy-groups": [] });
  check("来源消失不生成链式节点", !out.proxies.some((p) => p.name === base.proxyName));
  const g = out["proxy-groups"].find((x) => x.name === base.name);
  check("来源消失组首项 REJECT 保留入口直连", JSON.stringify(g?.proxies) === JSON.stringify(["REJECT", hk.name]));
}
// 6) 环：出口带 dialer-proxy
{
  const bad = { ...crossChain, exit: { mode: "clone", name: sj.name,
    def: { ...structuredClone(sj), "dialer-proxy": hk.name } } };
  const out = buildMain([bad])({ proxies: [structuredClone(hk)], "proxy-groups": [] });
  check("出口带 dialer 拒绝套链", !out.proxies.some((p) => p.name === base.proxyName));
  check("套链组首项 REJECT", out["proxy-groups"].find((x) => x.name === base.name)?.proxies?.[0] === "REJECT");
}
// 7) 入口=出口同 key 拒绝
{
  const bad = { ...sameChain, exitKey: sameChain.entryKey,
    exit: { mode: "current", name: hk.name, def: null } };
  const out = buildMain([bad])({ proxies: [structuredClone(hk), structuredClone(sj)], "proxy-groups": [] });
  check("入口=出口拒绝生成", !out.proxies.some((p) => p.name === base.proxyName));
}
// 8) 跨配置同名入口+出口（不同 key）可建
{
  const chain = { name: "链式·node1→node1", proxyName: "链路·node1",
    entryDirectName: "入口直连·node1", exitDirectName: "出口直连·node1",
    legacyNames: ["链式·node1→node1·链路", "链式·node1→node1·入口直连", "链式·node1→node1·出口直连"],
    entryKey: "hk-uuid|node1", exitKey: "sj-uuid|node1",
    entry: { mode: "clone", name: "node1", def: { name: "node1", type: "vless", server: "hk.example", port: 443, uuid: "u-hk" } },
    exit: { mode: "clone", name: "node1", def: { name: "node1", type: "vless", server: "sj.example", port: 443, uuid: "u-sj" } } };
  const out = buildMain([chain])({ proxies: [], "proxy-groups": [] });
  const clone = out.proxies.find((p) => p.name === chain.proxyName);
  check("跨配置同名可建", !!clone && clone.uuid === "u-sj");
  check("同名 dialer 指向入口克隆内部名", clone?.["dialer-proxy"] === chain.entryDirectName);
  const g = out["proxy-groups"].find((x) => x.name === chain.name);
  check("同名组成员三项互不相同", new Set(g?.proxies).size === 3);
}
// 9) 重复注入幂等
{
  const main = buildMain([crossChain]);
  const twice = main(structuredClone(main({ proxies: [structuredClone(hk)], "proxy-groups": [] })));
  check("重复注入链式节点唯一", twice.proxies.filter((p) => p.name === base.proxyName).length === 1);
  check("重复注入出口直连唯一", twice.proxies.filter((p) => p.name === base.exitDirectName).length === 1);
  check("重复注入组唯一", twice["proxy-groups"].filter((g) => g.name === base.name).length === 1);
}
// 10) 1.277 短名：三成员角色前缀互不相同，卡片截断也可区分
{
  const prefixes = [base.proxyName, base.exitDirectName, base.entryDirectName]
    .map((n) => n.split("·")[0]);
  check("短名三成员前缀互不相同", new Set(prefixes).size === 3);
  check("短名不带组名长串", ![base.proxyName, base.exitDirectName, base.entryDirectName]
    .some((n) => n.includes("→")));
  // 升级残留：旧长名成员被摘除
  const stale = { proxies: [structuredClone(hk),
      { name: base.legacyNames[0], type: "vless", server: "old.example", port: 443 },
      { name: base.legacyNames[2], type: "vless", server: "old.example", port: 443 }],
    "proxy-groups": [] };
  const out = buildMain([crossChain])(stale);
  check("升级摘除旧长名成员", !out.proxies.some((p) => base.legacyNames.includes(p.name)));
  check("升级后短名链路在", out.proxies.some((p) => p.name === base.proxyName));
}
// 11) Kotlin 源码口径断言：短名模板、预选排序、地址族警告、自检结论
{
  const store = readFileSync(join(root, "core/src/core/util/ChainGroupStore.kt"), "utf8");
  check("短名模板链路", store.includes('val chainProxyName: String get() = "链路·$exitName"'));
  check("短名模板入口直连", store.includes('val entryDirectName: String get() = "入口直连·$entryName"'));
  check("短名模板出口直连", store.includes('val exitDirectName: String get() = "出口直连·$exitName"'));
  check("预选 hk 档位优先于泛香港", store.indexOf("hk && !pureV6(c) -> 0") >= 0 &&
    store.indexOf("hk && !pureV6(c) -> 0") < store.indexOf("hkWord && !pureV6(c) -> 1"));
  check("预选纯v6标记降档", store.includes('"直连v6" in n') && store.includes("hkWord && pureV6(c) -> 3"));
  check("预选出口圣何塞cn2最高档", store.includes('"圣何塞" in all || "cn2" in all -> 0'));
  check("地址族 v6 入口+v4 出口警告", store.includes('serverFamily(entry.server) != "v6"') &&
    store.includes('serverFamily(exit.server) != "v4"'));
  check("自检结论入口拨不到出口", store.includes("入口服务器拨不到出口地址"));
  const vm = readFileSync(join(root,
    "feature/proxy/src/presentation/viewmodel/ProxyViewModel.kt"), "utf8");
  check("自检不查 queryRules", !/runChainSelfCheck[\s\S]{0,3000}queryRules/.test(vm));
  check("自检不切换选择", !/runChainSelfCheck[\s\S]{0,3000}selectProxy\(/.test(vm));
}
// 12) 链式组追加进现有 select 组（1.276 真机缺陷：Proxy 里没有链式）
{
  const profile = () => ({ proxies: [structuredClone(hk)],
    "proxy-groups": [
      { name: "Proxy", type: "select", proxies: [hk.name, "Auto"], now: hk.name },
      { name: "AI 增强", type: "select", proxies: ["Proxy"], now: "Proxy" },
      { name: "漏网之鱼", type: "select", proxies: ["Proxy"], now: "Proxy" },
      { name: "Auto", type: "url-test", proxies: [hk.name] },
      { name: "GLOBAL", type: "select", proxies: ["DIRECT", "Proxy"], now: "DIRECT" },
      { name: "dreambox-mitm-out", type: "select", proxies: [hk.name] },
    ] });
  const out = buildMain([crossChain])(profile());
  const byName = (n) => out["proxy-groups"].find((g) => g.name === n);
  check("Proxy 组含链式组", byName("Proxy")?.proxies?.includes(base.name));
  check("AI增强组含链式组", byName("AI 增强")?.proxies?.includes(base.name));
  check("漏网之鱼组含链式组", byName("漏网之鱼")?.proxies?.includes(base.name));
  check("url-test 组不追加", !byName("Auto")?.proxies?.includes(base.name));
  check("GLOBAL 不追加", !byName("GLOBAL")?.proxies?.includes(base.name));
  check("内部组不追加", !byName("dreambox-mitm-out")?.proxies?.includes(base.name));
  check("原选中项不变", byName("Proxy")?.now === hk.name && byName("AI 增强")?.now === "Proxy");
  const twice = buildMain([crossChain])(structuredClone(out));
  check("重复注入 Proxy 不重复添加",
    twice["proxy-groups"].find((g) => g.name === "Proxy")
      ?.proxies?.filter((m) => m === base.name).length === 1);
  // 停用：disabledNames 传入后组与引用移除
  const off = buildMain([], [base.name])(structuredClone(out));
  check("停用后链式组移除", !off["proxy-groups"].some((g) => g.name === base.name));
  check("停用后 Proxy 引用移除",
    !off["proxy-groups"].find((g) => g.name === "Proxy")?.proxies?.includes(base.name));
  // 删除：新 profile 重新编译不再追加（源 profile 无链式引用）
  const fresh = buildMain([])(profile());
  check("删除后重新编译 Proxy 无链式",
    !fresh["proxy-groups"].find((g) => g.name === "Proxy")?.proxies?.includes(base.name));
}
// 13) 作用域（1.278 真机缺陷：香港配置 Proxy 里冒出圣何塞链式组）
// Kotlin materialize 按 appliesToProfile 过滤后再生成脚本；这里镜像
// 同一口径（scope=入口+出口来源 uuid，空 scope=旧定义全配置）模拟
// 三配置注入，并用源码断言钉住 Kotlin 过滤行。
{
  const us = { name: "🇺🇸 美西4837", type: "vless", server: "us.example", port: 8691, uuid: "u-us" };
  const mkChain = (name, entryName, exitName, scope, entry, exit) => ({
    name, proxyName: `链路·${exitName}`, entryDirectName: `入口直连·${entryName}`,
    exitDirectName: `出口直连·${exitName}`,
    legacyNames: [`${name}·链路`, `${name}·入口直连`, `${name}·出口直连`],
    entryKey: scope[0] + "|" + entryName, exitKey: scope[1] + "|" + exitName,
    scope, entry, exit,
  });
  const hkChainInHk = mkChain("链式·hk-v6快乐→美西4837", hk.name, us.name,
    ["hk-uuid", "us-uuid"],
    { mode: "current", name: hk.name, def: null },
    { mode: "clone", name: us.name, def: us });
  const sjChainInHk = mkChain("链式·圣何塞cn2→美西4837", sj.name, us.name,
    ["sj-uuid", "us-uuid"],
    { mode: "clone", name: sj.name, def: sj },
    { mode: "clone", name: us.name, def: us });
  const sjChainInSj = mkChain("链式·圣何塞cn2→美西4837", sj.name, us.name,
    ["sj-uuid", "us-uuid"],
    { mode: "current", name: sj.name, def: null },
    { mode: "clone", name: us.name, def: us });
  const hkChainInUs = mkChain("链式·hk-v6快乐→美西4837", hk.name, us.name,
    ["hk-uuid", "us-uuid"],
    { mode: "clone", name: hk.name, def: hk },
    { mode: "current", name: us.name, def: null });
  const sjChainInUs = mkChain("链式·圣何塞cn2→美西4837", sj.name, us.name,
    ["sj-uuid", "us-uuid"],
    { mode: "clone", name: sj.name, def: sj },
    { mode: "current", name: us.name, def: null });
  const applies = (chain, uuid) => chain.scope.length === 0 || chain.scope.includes(uuid);
  const profile = (node) => ({ proxies: [structuredClone(node)],
    "proxy-groups": [{ name: "Proxy", type: "select", proxies: [node.name], now: node.name }] });

  // 香港配置：只注入 hk 链式，圣何塞链式零注入零引用
  const hkChains = [hkChainInHk, sjChainInHk].filter((c) => applies(c, "hk-uuid"));
  const hkOut = buildMain(hkChains)(profile(hk));
  check("作用域：香港配置有 hk 链式组",
    hkOut["proxy-groups"].some((g) => g.name === hkChainInHk.name));
  check("作用域：香港配置无圣何塞链式组",
    !hkOut["proxy-groups"].some((g) => g.name === sjChainInHk.name));
  check("作用域：香港 Proxy 只引用 hk 链式",
    JSON.stringify(hkOut["proxy-groups"].find((g) => g.name === "Proxy").proxies)
      === JSON.stringify([hk.name, hkChainInHk.name]));
  check("作用域：香港配置无圣何塞克隆节点",
    !hkOut.proxies.some((p) => p.uuid === "u-sj"));
  check("作用域：香港配置选中不变",
    hkOut["proxy-groups"].find((g) => g.name === "Proxy").now === hk.name);

  // 圣何塞配置：只注入圣何塞链式
  const sjChains = [hkChainInHk, sjChainInSj].filter((c) => applies(c, "sj-uuid"));
  const sjOut = buildMain(sjChains)(profile(sj));
  check("作用域：圣何塞配置有圣何塞链式组",
    sjOut["proxy-groups"].some((g) => g.name === sjChainInSj.name));
  check("作用域：圣何塞配置无 hk 链式组/克隆",
    !sjOut["proxy-groups"].some((g) => g.name === hkChainInHk.name) &&
    !sjOut.proxies.some((p) => p.uuid === "u-hk"));

  // 4837 配置：两条都相关（共同出口），都注入
  const usChains = [hkChainInUs, sjChainInUs].filter((c) => applies(c, "us-uuid"));
  const usOut = buildMain(usChains)(profile(us));
  check("作用域：4837 配置两条链式都在",
    usOut["proxy-groups"].some((g) => g.name === hkChainInUs.name) &&
    usOut["proxy-groups"].some((g) => g.name === sjChainInUs.name));
  check("作用域：4837 Proxy 引用两条链式",
    [hkChainInUs.name, sjChainInUs.name].every((n) =>
      usOut["proxy-groups"].find((g) => g.name === "Proxy").proxies.includes(n)));

  // 入口出口同配置：只注入该配置
  const sameScope = mkChain("链式·hk→hk2", hk.name, "hk2", ["hk-uuid", "hk-uuid"],
    { mode: "current", name: hk.name, def: null },
    { mode: "current", name: "hk2", def: null });
  check("作用域：同配置链式不进圣何塞",
    !applies(sameScope, "sj-uuid") && applies(sameScope, "hk-uuid"));

  // 停用清理只作用于相关配置：香港配置停用 hk 链式后组与引用移除，
  // 圣何塞链式停用名单不进香港脚本（Kotlin 同过滤），香港不受影响。
  const hkOff = buildMain([], [hkChainInHk.name])(structuredClone(hkOut));
  check("作用域：停用后香港组与引用移除",
    !hkOff["proxy-groups"].some((g) => g.name === hkChainInHk.name) &&
    !hkOff["proxy-groups"].find((g) => g.name === "Proxy").proxies.includes(hkChainInHk.name));

  // Kotlin 源码口径：作用域定义 + materialize 过滤 + 抽屉标注
  const store = readFileSync(join(root, "core/src/core/util/ChainGroupStore.kt"), "utf8");
  const override = readFileSync(join(root,
    "runtime/service/src/session/ChainGroupOverride.kt"), "utf8");
  const sheet = readFileSync(join(root,
    "feature/proxy/src/presentation/screen/ChainGroupSheets.kt"), "utf8");
  check("作用域：scope=入口+出口来源 uuid",
    store.includes("listOf(chain.entryProfileUuid, chain.exitProfileUuid)"));
  check("作用域：appliesToProfile 空 scope 旧定义兼容",
    store.includes("return scope.isEmpty() || activeProfileUuid.trim() in scope"));
  check("作用域：materialize 按当前配置过滤",
    override.includes("ChainGroupLogic.appliesToProfile(it, activeProfileUuid)"));
  check("作用域：抽屉标注作用域配置名",
    sheet.includes("ChainGroupLogic.scopeLabel(chain, scan.profileNames)") &&
    store.includes("只在这些配置出现"));
}
console.log(failures === 0 ? "ALL PASS" : `${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
