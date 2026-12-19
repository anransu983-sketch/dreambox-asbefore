#!/usr/bin/env node
// 链式组配置生成 fixture：从 ChainGroupOverride.kt 里抽出 JS 覆写模板实跑，
// 断言克隆字段完整、dialer-proxy 正确、组类型 select、失效节点处理、环检测。
// 用法：node scripts/chain-group-fixture-test.mjs
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const kt = readFileSync(
  join(root, "runtime/service/src/session/ChainGroupOverride.kt"),
  "utf8",
);
const start = kt.indexOf('return """');
const end = kt.indexOf('""".trimMargin()');
if (start < 0 || end < 0) throw new Error("JS 模板定位失败");
const template = kt
  .slice(start + 'return """'.length, end)
  .split("\n")
  .map((line) => line.replace(/^\s*\|/, ""))
  .join("\n");

function buildMain(chains) {
  const src = template.replace("$chainsJson", JSON.stringify(chains));
  return new Function(`${src}; return main;`)();
}

let failures = 0;
function check(label, cond) {
  console.log(`${cond ? "PASS" : "FAIL"} ${label}`);
  if (!cond) failures++;
}

const hk = { name: "🇭🇰 hk-v6快乐🐔", type: "vless", server: "hk.example", port: 443, uuid: "u-hk" };
const sj = {
  name: "圣何塞 cn2",
  type: "vless",
  server: "sj.example",
  port: 443,
  uuid: "u-sj",
  flow: "xtls-rprx-vision",
  tls: true,
  servername: "www.microsoft.com",
  "reality-opts": { "public-key": "pk", "short-id": "ab" },
  udp: true,
};
const chain = {
  name: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2",
  proxyName: "链式·🇭🇰 hk-v6快乐🐔→圣何塞 cn2·链路",
  entryName: hk.name,
  exitName: sj.name,
};

// 1) 正常克隆
{
  const profile = {
    proxies: [structuredClone(hk), structuredClone(sj)],
    "proxy-groups": [{ name: "GLOBAL", type: "select", proxies: [hk.name, sj.name] }],
  };
  const out = buildMain([chain])(profile);
  const clone = out.proxies.find((p) => p.name === chain.proxyName);
  check("克隆节点存在", !!clone);
  check("dialer-proxy 指向入口", clone?.["dialer-proxy"] === hk.name);
  check("克隆字段完整(uuid/flow/reality)", clone?.uuid === "u-sj" && clone?.flow === "xtls-rprx-vision" && clone?.["reality-opts"]?.["public-key"] === "pk");
  check("原出口节点未被改动", out.proxies.find((p) => p.name === sj.name)?.["dialer-proxy"] === undefined);
  const group = out["proxy-groups"].find((g) => g.name === chain.name);
  check("组类型 select（不漂移）", group?.type === "select");
  check("组成员=链式+出口直连+入口直连", JSON.stringify(group?.proxies) === JSON.stringify([chain.proxyName, sj.name, hk.name]));
  check("无 url-test/fallback", out["proxy-groups"].every((g) => g.type === "select"));
}

// 2) 失效节点：出口消失
{
  const profile = { proxies: [structuredClone(hk)], "proxy-groups": [] };
  const out = buildMain([chain])(profile);
  const group = out["proxy-groups"].find((g) => g.name === chain.name);
  check("出口消失时不生成链式节点", !out.proxies.some((p) => p.name === chain.proxyName));
  check("失效组首项 REJECT 且保留入口直连", JSON.stringify(group?.proxies) === JSON.stringify(["REJECT", hk.name]));
}

// 3) 环/链套链：出口本身带 dialer-proxy
{
  const exitChained = { ...structuredClone(sj), "dialer-proxy": hk.name };
  const profile = { proxies: [structuredClone(hk), exitChained], "proxy-groups": [] };
  const out = buildMain([chain])(profile);
  check("出口带 dialer-proxy 时拒绝套链", !out.proxies.some((p) => p.name === chain.proxyName));
  const group = out["proxy-groups"].find((g) => g.name === chain.name);
  check("套链组首项 REJECT", group?.proxies?.[0] === "REJECT");
}

// 4) 入口=出口
{
  const bad = { ...chain, exitName: hk.name };
  const profile = { proxies: [structuredClone(hk), structuredClone(sj)], "proxy-groups": [] };
  const out = buildMain([bad])(profile);
  check("入口=出口时拒绝生成", !out.proxies.some((p) => p.name === bad.proxyName));
}

// 5) 重复注入幂等（runtime.yaml 被再次编译）
{
  const main = buildMain([chain]);
  const once = main({ proxies: [structuredClone(hk), structuredClone(sj)], "proxy-groups": [] });
  const twice = main(structuredClone(once));
  check("重复注入不产生重复节点", twice.proxies.filter((p) => p.name === chain.proxyName).length === 1);
  check("重复注入不产生重复组", twice["proxy-groups"].filter((g) => g.name === chain.name).length === 1);
}

console.log(failures === 0 ? "ALL PASS" : `${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
