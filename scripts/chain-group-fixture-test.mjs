#!/usr/bin/env node
// 链式组配置生成 fixture：从 ChainGroupOverride.kt 抽 JS 模板实跑，断言
// 同配置克隆、跨配置克隆注入、跨配置同名、来源更新新凭据、来源消失
// REJECT、环拦截、select 不漂移。用法：node scripts/chain-group-fixture-test.mjs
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
const buildMain = (chains) =>
  new Function(`${template.replace("$chainsJson", JSON.stringify(chains))}; return main;`)();
let failures = 0;
const check = (label, cond) => { console.log(`${cond ? "PASS" : "FAIL"} ${label}`); if (!cond) failures++; };

const hk = { name: "🇭🇰 hk-v6快乐🐔", type: "vless", server: "hk.example", port: 443, uuid: "u-hk" };
const sj = { name: "圣何塞 cn2", type: "vless", server: "sj.example", port: 443, uuid: "u-sj",
  flow: "xtls-rprx-vision", tls: true, servername: "www.microsoft.com",
  "reality-opts": { "public-key": "pk", "short-id": "ab" }, udp: true };
const base = {
  name: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2",
  proxyName: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·链路",
  entryDirectName: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·入口直连",
  exitDirectName: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·出口直连",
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
  const chain = { name: "链式·node1→node1", proxyName: "链式·node1→node1·链路",
    entryDirectName: "链式·node1→node1·入口直连", exitDirectName: "链式·node1→node1·出口直连",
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
console.log(failures === 0 ? "ALL PASS" : `${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
