#!/bin/bash
# ============================================================
# NodeForge 一键部署（梦盒「一键节点」功能包通过 SSH 喂入执行）
# 目标：全新机器 → s-ui v1.6.7 + VLESS+Reality 入站 + 客户端，
#       可选加 TUIC（QUIC/UDP，+2 端口）/ Hysteria2（+1）/ SS 2022（+3）。
#       面板只绑 127.0.0.1（公网打不开，管理走 SSH 隧道），
#       防火墙放行 节点端口/订阅端口/SSH，面板端口不放行。
# 输入（环境变量，密码不进 argv、不落盘）：
#   NF_ADMIN_USER  面板管理员用户名
#   NF_ADMIN_PASS  面板管理员密码
#   NF_SUB_ID      客户端名（= 订阅 ID，只能字母数字与 -_）
#   NF_NODE_PORT   节点监听端口（默认 443）
#   NF_SSH_PORT    SSH 端口（防火墙放行用，默认 22）
# 输出：每步 echo "== ..." 进度行；成功最后打印一行
#   NF_RESULT {json}（不含管理员密码，密码在调用方手里）
# 失败：打印 "NF_ERROR: ..." 并非零退出。
# 依据：alireza0/s-ui v1.6.7 源码核实（install.sh 提问顺序、
#   sui CLI、/app/api 的 login/keypairs/save、webListen 设置）。
# ============================================================
set -u
export SUI_LANG=en
export DEBIAN_FRONTEND=noninteractive

SUI_VER="v1.6.7"
TSUBASA_VER="313.43"
PANEL_PORT=2095
PANEL_PATH="/app/"
SUB_PORT=2096
SUB_PATH="/sub/"
SNI="www.microsoft.com"
NODE_PORT="${NF_NODE_PORT:-443}"
SSH_PORT="${NF_SSH_PORT:-22}"
SUB_ID="${NF_SUB_ID:-}"
PUBLIC_HOST="${NF_PUBLIC_HOST:-}"
QUOTA_GB="${NF_QUOTA_GB:-}"
EXPIRE_DATE="${NF_EXPIRE_DATE:-}"
NODE_NAME="${NF_NODE_NAME:-}"
ADMIN_USER="${NF_ADMIN_USER:-}"
ADMIN_PASS="${NF_ADMIN_PASS:-}"
TLS_NAME="nf-reality"
# 节点名（含旗帜）直接做入站 tag：s-ui 订阅按 outbound tag 给节点命名，
# 显示名就等于她填的名字、不带任何后缀（备注 remark 必须留空，
# 否则 JoinRemark 会再拼一段前缀）。未填名时用默认 tag。
if [ -n "$NODE_NAME" ]; then INBOUND_TAG="$NODE_NAME"; else INBOUND_TAG="nf-vless"; fi

PROTOCOLS="${NF_PROTOCOLS:-reality}"
has_proto() { case ",$PROTOCOLS," in *",$1,"*) return 0 ;; *) return 1 ;; esac }
# 端口先做纯数字校验再进算术展开（C-31：防数组下标式算术求值注入，
# 手动以污染环境变量跑脚本时也成立）。
case "$NODE_PORT" in ''|*[!0-9]*) echo "NF_ERROR: 节点端口必须是纯数字" >&2; exit 1;; esac
case "$SSH_PORT" in ''|*[!0-9]*) echo "NF_ERROR: SSH 端口必须是纯数字" >&2; exit 1;; esac
[ "${#NODE_PORT}" -le 5 ] && [ "${#SSH_PORT}" -le 5 ] \
    || { echo "NF_ERROR: 端口位数不合法" >&2; exit 1; }
HY2_PORT=$((NODE_PORT + 1))
TUIC_PORT=$((NODE_PORT + 2))
SS_PORT=$((NODE_PORT + 3))
TSUBASA_PORT=$((NODE_PORT + 4))
HY2_OK="fail"
HY2_LINK=""
SS_VERIFY="fail"
TUIC_VERIFY="fail"
TUIC_LINK=""
TSUBASA_OK="fail"
TSUBASA_LINK=""
if [ "$NODE_PORT" -lt 1 ] || [ $((NODE_PORT + 4)) -gt 65535 ]; then
    echo "NF_ERROR: 节点端口不合法（多协议顺延需要主端口+4 不超过 65535）" >&2
    exit 1
fi

log() { echo "== $*"; }
fail() { echo "NF_ERROR: $*" >&2; exit 1; }

[ "$(id -u)" = "0" ] || fail "需要 root 执行"
[ -n "$ADMIN_USER" ] && [ -n "$ADMIN_PASS" ] || fail "缺少管理员用户名或密码"
# 订阅 ID 即订阅凭据（C-08）：空/默认 node1/太短一律换 128 位随机令牌，
# 实际值随 NF_RESULT.subId 回传页面；生成失败宁可报错也不用可预测 ID。
if [ -z "$SUB_ID" ] || [ "$SUB_ID" = "node1" ] || [ "${#SUB_ID}" -lt 12 ]; then
    SUB_ID="nf$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
fi
case "$SUB_ID" in *[!A-Za-z0-9_-]*) fail "订阅 ID 只能用字母数字与 -_";; esac
[ "${#SUB_ID}" -ge 12 ] && [ "${#SUB_ID}" -le 64 ] || fail "订阅 ID 长度不合法（12-64）"
# 面板部署窗口防护（C-08）：装机前先给面板端口加非回环 DROP，面板在
# 绑回 127.0.0.1 之前也不公网裸奔；规则保留（管理走 SSH 隧道=回环）。
# 云厂商安全组不在本机控制内，仍建议用户不要放行面板端口。
block_panel_port() {
    if command -v iptables >/dev/null 2>&1; then
        iptables -C INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || \
            iptables -I INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || true
    fi
    if command -v ip6tables >/dev/null 2>&1; then
        ip6tables -C INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || \
            ip6tables -I INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || true
    fi
    if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi 'status: active'; then
        ufw deny "$PANEL_PORT"/tcp >/dev/null 2>&1 || true
    fi
    if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
        firewall-cmd --permanent --add-rich-rule="rule family=ipv4 source not address=127.0.0.0/8 port port=$PANEL_PORT protocol=tcp drop" >/dev/null 2>&1 || true
        firewall-cmd --permanent --add-rich-rule="rule family=ipv6 source not address=::1/128 port port=$PANEL_PORT protocol=tcp drop" >/dev/null 2>&1 || true
        firewall-cmd --reload >/dev/null 2>&1 || true
    fi
}
block_panel_port

# ── 0. 基础工具（curl / openssl / python3 / uuidgen） ──────
need_pkgs=""
command -v curl    >/dev/null 2>&1 || need_pkgs="$need_pkgs curl"
command -v openssl >/dev/null 2>&1 || need_pkgs="$need_pkgs openssl"
command -v python3 >/dev/null 2>&1 || need_pkgs="$need_pkgs python3"
command -v uuidgen >/dev/null 2>&1 || need_pkgs="$need_pkgs uuid-runtime"
if [ -n "$need_pkgs" ]; then
    log "安装基础工具：$need_pkgs"
    if command -v apt-get >/dev/null 2>&1; then
        # uuid-runtime 只在 Debian 系有，别的包名在 apt 里同名
        APT_OPTS="-o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20 -o Acquire::Retries=1"
        apt-get update -qq $APT_OPTS || apt-get update -qq $APT_OPTS || fail "apt-get update 失败"
        apt-get install -y -qq $need_pkgs >/dev/null 2>&1 || \
        apt-get install -y -qq curl openssl python3 util-linux >/dev/null || fail "基础工具安装失败"
    elif command -v dnf >/dev/null 2>&1; then
        dnf install -y -q curl openssl python3 util-linux >/dev/null || fail "基础工具安装失败"
    elif command -v yum >/dev/null 2>&1; then
        yum install -y -q curl openssl python3 util-linux >/dev/null || fail "基础工具安装失败"
    else
        fail "不支持的系统（无 apt/dnf/yum），请手动装 curl/openssl/python3 后重试"
    fi
fi
command -v python3 >/dev/null 2>&1 || fail "python3 不可用，无法继续"

gen_uuid() {
    if command -v uuidgen >/dev/null 2>&1; then uuidgen; else cat /proc/sys/kernel/random/uuid; fi
}

# ── 1. 安装 s-ui（已装则跳过装机，只校准设置） ────────────
# 本轮随机工作目录（C-14）：下载/表单/cookie 都放这里，不用可预测 /tmp 路径；
# 退出时校验路径形态后才 rm -rf。
NF_WORK="$(mktemp -d)" || fail "创建临时目录失败"
chmod 700 "$NF_WORK"
trap 'case "$NF_WORK" in /tmp/tmp.*) [ ! -L "$NF_WORK" ] && rm -rf "$NF_WORK" ;; esac' EXIT

if [ -x /usr/local/s-ui/sui ]; then
    log "检测到已安装 s-ui，跳过装机（将按新给的管理员账号校准）"
else
    log "下载 s-ui $SUI_VER 安装脚本"
    # 固定版本 tag（C-12）：下载失败直接报错，不回退 latest/main。
    # 上游未提供可离线核实的 sha256，哈希未钉（见报告），靠 HTTPS+固定 tag。
    curl -fLs --proto '=https' --tlsv1.2 --max-time 120 --max-filesize 1048576 \
        -o "$NF_WORK/sui-install.sh" \
        "https://raw.githubusercontent.com/alireza0/s-ui/$SUI_VER/install.sh" \
        || fail "安装脚本下载失败（机器需能访问 GitHub）"
    bash -n "$NF_WORK/sui-install.sh" || fail "安装脚本语法校验失败"
    log "安装 s-ui（向导全自动应答）"
    # 提问顺序（v1.6.7 config_after_install 源码核实）：
    # 确认 / 面板端口 / 面板路径 / 订阅端口 / 订阅路径 / 改账号确认 / 用户名 / 密码
    # 密码走 stdin，不进 argv（C-17）。
    printf '%s\n' 'y' "$PANEL_PORT" "$PANEL_PATH" "$SUB_PORT" "$SUB_PATH" 'y' "$ADMIN_USER" "$ADMIN_PASS" \
        | bash "$NF_WORK/sui-install.sh" "$SUI_VER" || fail "s-ui 安装失败"
    rm -f "$NF_WORK/sui-install.sh"
fi
# CLI 校准端口/路径（无秘密）；管理员账号先试登录、登不上才用 CLI 重置
# （sui admin 的 -password 在 argv 里，C-17：能不走就不走）。
/usr/local/s-ui/sui setting -port "$PANEL_PORT" -path "$PANEL_PATH" -subPort "$SUB_PORT" -subPath "$SUB_PATH" >/dev/null 2>&1
systemctl enable s-ui --now >/dev/null 2>&1 || true

log "等待面板就绪"
ok=0
for _ in $(seq 1 30); do
    if /usr/local/s-ui/sui healthcheck >/dev/null 2>&1 || curl -s -o /dev/null --max-time 3 "http://127.0.0.1:${PANEL_PORT}${PANEL_PATH}"; then ok=1; break; fi
    sleep 1
done
[ "$ok" = "1" ] || fail "面板 30 秒内未就绪"

API="http://127.0.0.1:${PANEL_PORT}${PANEL_PATH}api"
CJ="$NF_WORK/cookies.txt"
HDR='X-Requested-With: XMLHttpRequest'

api_post_ok() {
    # $1=action 其余为 --data-urlencode k=v 参数；回包 success 不为 true 即失败。
    # 表单体（含密钥的 data JSON）经 stdin 管道组装进 600 临时文件再
    # --data-binary @file 发送，秘密不进 curl argv（C-17，ps 看不到）。
    local action="$1"; shift
    local body resp
    body="$(mktemp "$NF_WORK/form.XXXXXX")" || fail "创建临时文件失败"
    chmod 600 "$body"
    if ! printf '%s\0' "$@" | python3 -c '
import sys, urllib.parse
raw = sys.stdin.buffer.read().split(b"\0")
args = [a.decode("utf-8", "surrogateescape") for a in raw if a]
pairs = []
i = 0
while i < len(args):
    if args[i] == "--data-urlencode" and i + 1 < len(args):
        kv = args[i + 1]
        k, _, v = kv.partition("=")
        pairs.append((k, v))
        i += 2
    else:
        i += 1
sys.stdout.write(urllib.parse.urlencode(pairs))
' > "$body"; then
        rm -f "$body"
        fail "组装 $action 请求失败"
    fi
    resp="$(curl -s --max-time 25 -b "$CJ" -H "$HDR" \
        -H 'Content-Type: application/x-www-form-urlencoded' \
        --data-binary "@$body" "$API/$action")"
    local curl_rc=$?
    rm -f "$body"
    [ "$curl_rc" = "0" ] || fail "调用 $action 网络失败"
    if ! printf '%s' "$resp" | grep -q '"success": *true'; then
        echo "NF_ERROR: $action 返回失败：$(printf '%s' "$resp" | head -c 300)" >&2
        exit 1
    fi
    printf '%s' "$resp"
}

panel_login() {
    # 登录表单 URL 编码 + 密码不进 argv（C-17）：凭据经环境变量给 python
    # 组装进 600 文件，curl --data-binary @file。特殊字符密码不再被截断。
    local body
    body="$(mktemp "$NF_WORK/login.XXXXXX")" || return 1
    chmod 600 "$body"
    NF_LOGIN_USER="$ADMIN_USER" NF_LOGIN_PASS="$ADMIN_PASS" python3 -c '
import os, sys, urllib.parse
sys.stdout.write(urllib.parse.urlencode(
    [("user", os.environ["NF_LOGIN_USER"]), ("pass", os.environ["NF_LOGIN_PASS"])]))
' > "$body" || { rm -f "$body"; return 1; }
    login_resp="$(curl -s --max-time 25 -c "$CJ" -H "$HDR" \
        -H 'Content-Type: application/x-www-form-urlencoded' \
        --data-binary "@$body" "$API/login")"
    rm -f "$body"
    printf '%s' "$login_resp" | grep -q '"success": *true'
}

wait_panel() {
    local i
    for i in $(seq 1 30); do
        if /usr/local/s-ui/sui healthcheck >/dev/null 2>&1 || curl -s -o /dev/null --max-time 3 "http://127.0.0.1:${PANEL_PORT}${PANEL_PATH}"; then
            return 0
        fi
        sleep 1
    done
    return 1
}

# ── 2. 登录 ────────────────────────────────────────────────
log "登录面板 API"
if ! panel_login; then
    # 已装 s-ui 且管理员与表单不一致：CLI 重置（-password 进 argv 是 sui CLI
    # 的唯一入口，仅此兜底路径短暂暴露，见报告），重启后重新登录。
    log "现有管理员登不上，按表单重置管理员账号"
    /usr/local/s-ui/sui admin -username "$ADMIN_USER" -password "$ADMIN_PASS" >/dev/null 2>&1 \
        || fail "设置管理员失败"
    systemctl restart s-ui >/dev/null 2>&1 || true
    wait_panel || fail "重置管理员后面板未就绪"
    panel_login || fail "面板登录失败：$(printf '%s' "$login_resp" | head -c 200)"
fi

# 面板尽早绑回环（C-08）：不等到第 8 步，登录后立刻收回 127.0.0.1，
# 缩短公网监听窗口（装机前已有防火墙 DROP 兜底）。失败不中断，第 8 步再断言。
log "面板收回 127.0.0.1 绑定（提前）"
if (api_post_ok save --data-urlencode object=settings \
        --data-urlencode data='{"webListen":"127.0.0.1"}' >/dev/null); then
    curl -s --max-time 25 -b "$CJ" -H "$HDR" -X POST "$API/restartApp" >/dev/null 2>&1 || true
    sleep 2
    if ! wait_panel; then
        systemctl restart s-ui >/dev/null 2>&1 || true
        wait_panel || fail "面板绑回环后未恢复（可手动 systemctl restart s-ui）"
    fi
    panel_login || fail "面板绑回环后重新登录失败"
else
    log "提前绑回环失败，将在第 8 步重试（防火墙已拦截面板端口）"
fi

# ── 3. TLS 记录：已有同名则整套复用（含密钥），重跑幂等 ──
# s-ui 列表接口的 obj 形态不稳（数组/对象/JSON 字符串都见过），解析统一归一化：
# obj 与 server/client/config 子字段都可能是 JSON 字符串，先 norm 再取。
log "检查已有 TLS 记录"
TLS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/tls")"
TLS_FOUND="$(printf '%s' "$TLS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("name") == sys.argv[1]]
if hits:
    t = hits[-1]
    srv = norm(t.get("server")) or {}
    cli = norm(t.get("client")) or {}
    sreal = srv.get("reality") or {}
    creal = cli.get("reality") or {}
    sid = creal.get("short_id") or ""
    if isinstance(sid, list): sid = sid[0] if sid else ""
    print(t.get("id"), sreal.get("private_key", ""), creal.get("public_key", ""), sid)
' "$TLS_NAME")"
TLS_ID=""; PRIV=""; PUB=""; SID=""
if [ -n "$TLS_FOUND" ]; then
    read -r TLS_ID PRIV PUB SID <<< "$TLS_FOUND"
fi
if [ -n "$TLS_ID" ] && [ -n "$PRIV" ] && [ -n "$PUB" ]; then
    log "复用已有 TLS 记录（含原密钥对）"
else
    TLS_ID=""
    log "生成 Reality 密钥对"
    kp="$(curl -s --max-time 25 -b "$CJ" "$API/keypairs?k=reality")"
    PRIV="$(printf '%s' "$kp" | grep -o 'PrivateKey: [^"]*' | head -1 | cut -d' ' -f2)"
    PUB="$(printf '%s' "$kp" | grep -o 'PublicKey: [^"]*' | head -1 | cut -d' ' -f2)"
    [ -n "$PRIV" ] && [ -n "$PUB" ] || fail "密钥对生成失败：$(printf '%s' "$kp" | head -c 200)"
    SID="$(openssl rand -hex 4)"
fi
UUID="$(gen_uuid)"
log "UUID 与 Short ID 已就绪"
# ── 3.5 多协议密钥（SS/Hy2/TUIC/Tsubasa）：一次生成、落盘复用，重跑不换 ──
SECRETS_FILE="/usr/local/s-ui/nf-secrets.env"
SS_PSK=""; SS_USER_PSK=""; HY2_PASS=""; TUIC_UUID=""; TUIC_PASS=""; TSUBASA_PASS=""
if [ -f "$SECRETS_FILE" ]; then . "$SECRETS_FILE" || true; fi
if has_proto ss && [ -z "$SS_PSK" ]; then SS_PSK="$(openssl rand -base64 16 | tr -d '\n')"; fi
if has_proto ss && [ -z "$SS_USER_PSK" ]; then SS_USER_PSK="$(openssl rand -base64 16 | tr -d '\n')"; fi
if has_proto hy2 && [ -z "$HY2_PASS" ]; then HY2_PASS="$(openssl rand -hex 12)"; fi
if has_proto tuic && [ -z "$TUIC_UUID" ]; then TUIC_UUID="$(gen_uuid)"; fi
if has_proto tuic && [ -z "$TUIC_PASS" ]; then TUIC_PASS="$(openssl rand -hex 12)"; fi
if has_proto tsubasa && [ -z "$TSUBASA_PASS" ]; then TSUBASA_PASS="$(openssl rand -hex 16)"; fi
if has_proto ss || has_proto hy2 || has_proto tuic || has_proto tsubasa; then
    umask 077
    SECRETS_TMP="$(mktemp "$(dirname "$SECRETS_FILE")/.nf-secrets.XXXXXX")"
    { echo "SS_PSK=$SS_PSK"; echo "SS_USER_PSK=$SS_USER_PSK"; echo "HY2_PASS=$HY2_PASS"; echo "TUIC_UUID=$TUIC_UUID"; echo "TUIC_PASS=$TUIC_PASS"; echo "TSUBASA_PASS=$TSUBASA_PASS"; } > "$SECRETS_TMP"
    chmod 600 "$SECRETS_TMP" 2>/dev/null || true
    mv -f "$SECRETS_TMP" "$SECRETS_FILE"
    log "多协议密钥已就绪（重跑复用同一套）"
fi


# ── 4. TLS 记录（新建时才写） ─────────────────────────────
if [ -z "$TLS_ID" ]; then
    log "创建 TLS 记录"
    tls_data="$(python3 - "$SNI" "$PRIV" "$PUB" "$SID" "$TLS_NAME" <<'PYEOF2'
import json, sys
sni, priv, pub, sid, name = sys.argv[1:6]
data = {
    "name": name,
    "server": {
        "enabled": True,
        "server_name": sni,
        "reality": {
            "enabled": True,
            "handshake": {"server": sni, "server_port": 443},
            "private_key": priv,
            "short_id": [sid],
        },
    },
    "client": {
        "enabled": True,
        "server_name": sni,
        "utls": {"enabled": True, "fingerprint": "chrome"},
        "reality": {"enabled": True, "public_key": pub, "short_id": sid},
    },
}
print(json.dumps(data, separators=(",", ":")))
PYEOF2
)" || fail "TLS 数据组装失败"
    api_post_ok save --data-urlencode object=tls --data-urlencode action=new \
        --data-urlencode "data=$tls_data" >/dev/null
    TLS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/tls")"
    TLS_ID="$(printf '%s' "$TLS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("name") == sys.argv[1]]
print(hits[-1].get("id") if hits else "")
' "$TLS_NAME")"
    [ -n "$TLS_ID" ] || fail "TLS 记录创建后未找到"
fi

# ── 5. 入站（VLESS + Reality）：已有同 tag 则复用 ─────────
# 订阅链接里的节点地址取自入站 addrs；不写 addrs 时 s-ui 会用「保存请求的
# 主机名」——本脚本在本机用 127.0.0.1 调 API，链接就会被写成 127.0.0.1。
if [ -z "$PUBLIC_HOST" ]; then
    PUBLIC_HOST="$(curl -s --max-time 8 https://api.ipify.org 2>/dev/null || true)"
    [ -n "$PUBLIC_HOST" ] && log "公网地址自动探测为 $PUBLIC_HOST（订阅链接用）"
fi
# IPv6 地址拼进链接要包方括号，否则冒号被当端口分隔符
case "$PUBLIC_HOST" in *:*) URL_HOST="[${PUBLIC_HOST}]" ;; *) URL_HOST="$PUBLIC_HOST" ;; esac
log "检查已有入站"
INB_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
# 认领优先级（v13 实测教训：表单端口填错时按 tag/端口都认不到，
# 部署另起新入站、客户端还挂在旧入站上，节点名/验证全线分叉）：
# ① 客户端实际挂着的入站（数据库为准）② 本次 tag ③ 旧默认 tag ④ 表单端口。
CLI_INB_IDS="$(python3 - "$SUB_ID" <<'PYEOF5'
import sqlite3, glob, json, sys
ids = ""
try:
    db = glob.glob('/usr/local/s-ui/**/s-ui.db', recursive=True)[0]
    con = sqlite3.connect(db)
    row = con.execute('select inbounds from clients where name=?', (sys.argv[1],)).fetchone()
    if row:
        v = row[0]
        if isinstance(v, bytes):
            v = v.decode('utf-8', 'replace')
        x = json.loads(v) if isinstance(v, str) else v
        while isinstance(x, str):
            x = json.loads(x)
        if isinstance(x, list):
            ids = ",".join(str(int(i)) for i in x)
except Exception:
    ids = ""
print(ids)
PYEOF5
)"
INB_FOUND="$(printf '%s' "$INB_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
want_tag, want_port, cli_ids = sys.argv[1], sys.argv[2], sys.argv[3]
idset = set()
for p in cli_ids.split(","):
    p = p.strip()
    if p.isdigit(): idset.add(int(p))
vitems = [t for t in items if t.get("type") == "vless"]
hits = [t for t in vitems if t.get("id") in idset]
if not hits:
    hits = [t for t in vitems if t.get("tag") == want_tag]
if not hits:
    hits = [t for t in vitems if t.get("tag") == "nf-vless"]
if not hits:
    hits = [t for t in vitems if str(t.get("listen_port", "")) == want_port]
if hits:
    t = hits[0]
    print(t.get("id"), t.get("listen_port", ""))
' "$INBOUND_TAG" "$NODE_PORT" "$CLI_INB_IDS")"
INBOUND_ID=""; INB_PORT=""
if [ -n "$INB_FOUND" ]; then
    read -r INBOUND_ID INB_PORT <<< "$INB_FOUND"
fi
if [ -n "$INBOUND_ID" ]; then
    log "复用已有入站（端口 $INB_PORT）"
    if [ -n "$INB_PORT" ] && [ "$INB_PORT" != "$NODE_PORT" ]; then
        # 端口以表单为准：把已有入站搬到本次填写的端口（下方 edit 一并改
        # listen_port 与 addrs 端口），不再沿用旧端口。
        log "按表单把入站端口从 $INB_PORT 改为 $NODE_PORT"
    fi
    # 同名残留清除：别的入站若占着本次 tag（如旧版部署分叉留下的孤儿），
    # 直接删除——它没挂任何客户端，留着只会占名、占监听端口
    # （v15 实测：残留占着 8451，正牌入站搬过去 bind 冲突部署失败）。
    # s-ui 的 del 按 tag 删：从核心摘除＋删库行＋清客户端挂载。
    if [ -n "$NODE_NAME" ]; then
        INB_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
        SWEEP="$(printf '%s' "$INB_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
mounted = set()
for p in sys.argv[3].split(","):
    p = p.strip()
    if p.isdigit(): mounted.add(int(p))
for t in items:
    if t.get("tag") == sys.argv[1] and str(t.get("id")) != sys.argv[2] \
            and t.get("type") == "vless" and t.get("id") not in mounted:
        print(json.dumps(t.get("tag")))
' "$INBOUND_TAG" "$INBOUND_ID" "$CLI_INB_IDS")"
        if [ -n "$SWEEP" ]; then
            printf '%s\n' "$SWEEP" | while IFS= read -r line; do
                [ -n "$line" ] || continue
                api_post_ok save --data-urlencode object=inbounds --data-urlencode action=del \
                    --data-urlencode "data=$line" >/dev/null 2>&1 || true
            done
            log "已清除同名残留入站（避免节点名/端口冲突）"
            INB_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
        fi
    fi
    # 复用入站：addrs 为空/不对则整对象 edit 回写（edit 会连带重生成客户端链接）
    if [ -n "$PUBLIC_HOST" ]; then
        EDIT_DATA="$(printf '%s' "$INB_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if str(t.get("id")) == sys.argv[4]]
if not hits:
    hits = [t for t in items if t.get("tag") == sys.argv[1]]
host, port = sys.argv[2], int(sys.argv[3])
if hits:
    t = hits[-1]
    tls_id = t.get("tls_id") or 0
    if int(tls_id) > 0:
        d = {"id": int(t["id"]), "type": "vless", "tag": sys.argv[1], "listen": "::",
             "listen_port": port, "tls_id": int(tls_id),
             "addrs": [{"server": host, "server_port": port}]}
        print(json.dumps(d, separators=(",", ":")))
' "$INBOUND_TAG" "$PUBLIC_HOST" "$NODE_PORT" "$INBOUND_ID")"
        if [ -n "$EDIT_DATA" ]; then
            if api_post_ok save --data-urlencode object=inbounds --data-urlencode action=edit \
                --data-urlencode "data=$EDIT_DATA" >/dev/null; then
                log "已校正入站（公网地址 $PUBLIC_HOST／节点名）"
            else
                log "入站地址校正失败（订阅地址可能不对，文末校验会确认）"
            fi
        else
            log "入站地址已是公网地址 $PUBLIC_HOST"
        fi
    fi
else
    log "创建 VLESS 入站（端口 $NODE_PORT）"
    inbound_data="$(python3 -c '
import json, sys
d = {"type": "vless", "tag": sys.argv[4], "listen": "::",
     "listen_port": int(sys.argv[1]), "tls_id": int(sys.argv[2])}
host = sys.argv[3].strip()
if host:
    d["addrs"] = [{"server": host, "server_port": int(sys.argv[1])}]
print(json.dumps(d, separators=(",", ":")))
' "$NODE_PORT" "$TLS_ID" "$PUBLIC_HOST" "$INBOUND_TAG")"
    api_post_ok save --data-urlencode object=inbounds --data-urlencode action=new \
        --data-urlencode "data=$inbound_data" >/dev/null
    INB_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
    INBOUND_ID="$(printf '%s' "$INB_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("tag") == sys.argv[1]]
print(hits[-1].get("id") if hits else "")
' "$INBOUND_TAG")"
    [ -n "$INBOUND_ID" ] || fail "入站创建后未找到"
fi

# ── 5.5 Shadowsocks 2022 入站（可选，多协议） ─────────────
SS_INBOUND_ID=""
SS_TAG="nf-ss"
if [ -n "$NODE_NAME" ]; then SS_TAG="$NODE_NAME SS"; fi
if has_proto ss; then
    log "处理 Shadowsocks 2022 入站（端口 $SS_PORT）"
    SS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
    SS_ID_FOUND="$(printf '%s' "$SS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
sitems = [t for t in items if t.get("type") == "shadowsocks"]
hits = [t for t in sitems if t.get("tag") == sys.argv[1]]
if not hits:
    hits = [t for t in sitems if t.get("tag") == "nf-ss"]
if not hits:
    hits = [t for t in sitems if str(t.get("listen_port", "")) == sys.argv[2]]
print(hits[0].get("id") if hits else "")
' "$SS_TAG" "$SS_PORT")"
    if [ -n "$SS_ID_FOUND" ]; then
        SS_INBOUND_ID="$SS_ID_FOUND"
        SS_EDIT="$(printf '%s' "$SS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if str(t.get("id")) == sys.argv[1]]
port, psk, host = int(sys.argv[2]), sys.argv[3], sys.argv[4]
if hits:
    t = hits[-1]
    d = {"id": int(t["id"]), "type": "shadowsocks", "tag": sys.argv[5],
         "listen": "::", "listen_port": port,
         "method": "2022-blake3-aes-128-gcm", "password": psk}
    if host:
        d["addrs"] = [{"server": host, "server_port": port}]
    print(json.dumps(d, separators=(",", ":")))
' "$SS_INBOUND_ID" "$SS_PORT" "$SS_PSK" "$PUBLIC_HOST" "$SS_TAG")"
        if [ -n "$SS_EDIT" ]; then
            if api_post_ok save --data-urlencode object=inbounds --data-urlencode action=edit \
                --data-urlencode "data=$SS_EDIT" >/dev/null; then
                log "已校正 SS 入站（端口 $SS_PORT）"
            else
                log "SS 入站校正失败（继续，文末校验会确认）"
            fi
        else
            log "复用已有 SS 入站（端口 $SS_PORT）"
        fi
    else
        ss_data="$(python3 -c '
import json, sys
d = {"type": "shadowsocks", "tag": sys.argv[1], "listen": "::",
     "listen_port": int(sys.argv[2]), "method": "2022-blake3-aes-128-gcm",
     "password": sys.argv[3]}
host = sys.argv[4].strip()
if host:
    d["addrs"] = [{"server": host, "server_port": int(sys.argv[2])}]
print(json.dumps(d, separators=(",", ":")))
' "$SS_TAG" "$SS_PORT" "$SS_PSK" "$PUBLIC_HOST")"
        api_post_ok save --data-urlencode object=inbounds --data-urlencode action=new \
            --data-urlencode "data=$ss_data" >/dev/null
        SS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
        SS_INBOUND_ID="$(printf '%s' "$SS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("tag") == sys.argv[1] and t.get("type") == "shadowsocks"]
print(hits[-1].get("id") if hits else "")
' "$SS_TAG")"
        [ -n "$SS_INBOUND_ID" ] || fail "SS 入站创建后未找到"
        log "SS 入站已创建（端口 $SS_PORT）"
    fi
fi

# ── 5.6 TUIC v5 入站（可选，多协议；UDP/QUIC，TCP 被整墙时仍可用） ──
# s-ui v1.6.7 源码核实：TUIC 入站走 sing-box TUICInboundOptions，
# TLS 必须启用（无 TLS 直接拒绝）；订阅链接由 s-ui 按客户端 config
# 的 "tuic" 键（uuid/password）+ 入站 congestion_control /
# out_json 的 udp_relay_mode 生成；Clash 订阅转成 skip-cert-verify。
TUIC_INBOUND_ID=""
TUIC_TAG="nf-tuic"
TUIC_TLS_NAME="nf-tuic"
if [ -n "$NODE_NAME" ]; then TUIC_TAG="$NODE_NAME TUIC"; fi
if has_proto tuic; then
    log "处理 TUIC 入站（端口 $TUIC_PORT/udp）"
    # 自签证书（与 Hy2 同款：CN=www.microsoft.com，重跑复用）
    mkdir -p /etc/tuic
    if [ ! -f /etc/tuic/cert.pem ]; then
        openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -days 3650 -nodes \
            -keyout /etc/tuic/key.pem -out /etc/tuic/cert.pem \
            -subj "/CN=www.microsoft.com" -addext "subjectAltName=DNS:www.microsoft.com" \
            >/dev/null 2>&1 \
        || openssl req -x509 -newkey rsa:2048 -days 3650 -nodes \
            -keyout /etc/tuic/key.pem -out /etc/tuic/cert.pem \
            -subj "/CN=www.microsoft.com" >/dev/null 2>&1 || true
        chmod 600 /etc/tuic/key.pem 2>/dev/null || true
    fi
    # TLS 记录：已有同名则复用 id，否则新建（server 供入站 TLS，
    # client 的 insecure:true 让订阅链接带 insecure=1 → Clash 转 skip-cert-verify）
    TUIC_TLS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/tls")"
    TUIC_TLS_ID="$(printf '%s' "$TUIC_TLS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("name") == sys.argv[1]]
print(hits[-1].get("id") if hits else "")
' "$TUIC_TLS_NAME")"
    if [ -z "$TUIC_TLS_ID" ]; then
        tuic_tls_data="$(python3 - <<'PYEOF2'
import json
data = {
    "name": "nf-tuic",
    "server": {
        "enabled": True,
        "server_name": "www.microsoft.com",
        "alpn": ["h3"],
        "certificate_path": "/etc/tuic/cert.pem",
        "key_path": "/etc/tuic/key.pem",
    },
    "client": {
        "enabled": True,
        "server_name": "www.microsoft.com",
        "alpn": ["h3"],
        "insecure": True,
    },
}
print(json.dumps(data, separators=(",", ":")))
PYEOF2
)" || fail "TUIC TLS 数据组装失败"
        api_post_ok save --data-urlencode object=tls --data-urlencode action=new \
            --data-urlencode "data=$tuic_tls_data" >/dev/null
        TUIC_TLS_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/tls")"
        TUIC_TLS_ID="$(printf '%s' "$TUIC_TLS_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("name") == sys.argv[1]]
print(hits[-1].get("id") if hits else "")
' "$TUIC_TLS_NAME")"
        [ -n "$TUIC_TLS_ID" ] || fail "TUIC TLS 记录创建后未找到"
        log "TUIC TLS 记录已创建"
    else
        log "复用已有 TUIC TLS 记录"
    fi
    # 入站：认领优先级与 SS 一致（本次 tag → 旧默认 tag → 表单端口），取首个
    TUIC_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
    TUIC_ID_FOUND="$(printf '%s' "$TUIC_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
titems = [t for t in items if t.get("type") == "tuic"]
hits = [t for t in titems if t.get("tag") == sys.argv[1]]
if not hits:
    hits = [t for t in titems if t.get("tag") == "nf-tuic"]
if not hits:
    hits = [t for t in titems if str(t.get("listen_port", "")) == sys.argv[2]]
print(hits[0].get("id") if hits else "")
' "$TUIC_TAG" "$TUIC_PORT")"
    if [ -n "$TUIC_ID_FOUND" ]; then
        TUIC_INBOUND_ID="$TUIC_ID_FOUND"
        TUIC_EDIT="$(printf '%s' "$TUIC_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if str(t.get("id")) == sys.argv[1]]
port, host = int(sys.argv[2]), sys.argv[4]
if hits:
    t = hits[-1]
    tls_id = t.get("tls_id") or sys.argv[3]
    d = {"id": int(t["id"]), "type": "tuic", "tag": sys.argv[5], "listen": "::",
         "listen_port": port, "tls_id": int(tls_id),
         "congestion_control": "bbr",
         "out_json": {"udp_relay_mode": "native"}}
    if host:
        d["addrs"] = [{"server": host, "server_port": port}]
    print(json.dumps(d, separators=(",", ":")))
' "$TUIC_INBOUND_ID" "$TUIC_PORT" "$TUIC_TLS_ID" "$PUBLIC_HOST" "$TUIC_TAG")"
        if [ -n "$TUIC_EDIT" ]; then
            if api_post_ok save --data-urlencode object=inbounds --data-urlencode action=edit \
                --data-urlencode "data=$TUIC_EDIT" >/dev/null; then
                log "已校正 TUIC 入站（端口 $TUIC_PORT）"
            else
                log "TUIC 入站校正失败（继续，文末校验会确认）"
            fi
        else
            log "复用已有 TUIC 入站（端口 $TUIC_PORT）"
        fi
    else
        tuic_data="$(python3 -c '
import json, sys
d = {"type": "tuic", "tag": sys.argv[1], "listen": "::",
     "listen_port": int(sys.argv[2]), "tls_id": int(sys.argv[3]),
     "congestion_control": "bbr",
     "out_json": {"udp_relay_mode": "native"}}
host = sys.argv[4].strip()
if host:
    d["addrs"] = [{"server": host, "server_port": int(sys.argv[2])}]
print(json.dumps(d, separators=(",", ":")))
' "$TUIC_TAG" "$TUIC_PORT" "$TUIC_TLS_ID" "$PUBLIC_HOST")"
        api_post_ok save --data-urlencode object=inbounds --data-urlencode action=new \
            --data-urlencode "data=$tuic_data" >/dev/null
        TUIC_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/inbounds")"
        TUIC_INBOUND_ID="$(printf '%s' "$TUIC_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [t for t in items if t.get("tag") == sys.argv[1] and t.get("type") == "tuic"]
print(hits[-1].get("id") if hits else "")
' "$TUIC_TAG")"
        [ -n "$TUIC_INBOUND_ID" ] || fail "TUIC 入站创建后未找到"
        log "TUIC 入站已创建（端口 $TUIC_PORT）"
    fi
fi

# Hy2 链接提前组装：§6 要把它作为 external 链接写进 s-ui 客户端，
# 订阅生成时 s-ui 会把 external 链接转成节点并入同一份订阅（本地实测）。
HY2_LINK=""
if has_proto hy2 && [ -n "$PUBLIC_HOST" ] && [ -n "$HY2_PASS" ]; then
    HY2_NAME_ENC="$(python3 -c 'import urllib.parse, sys; print(urllib.parse.quote(sys.argv[1]))' "$NODE_NAME")"
    if [ -n "$HY2_NAME_ENC" ]; then
        HY2_LINK="hysteria2://${HY2_PASS}@${URL_HOST}:${HY2_PORT}/?insecure=1&sni=www.microsoft.com#${HY2_NAME_ENC}%20Hy2"
    else
        HY2_LINK="hysteria2://${HY2_PASS}@${URL_HOST}:${HY2_PORT}/?insecure=1&sni=www.microsoft.com#Hy2"
    fi
fi
# Tsubasa 链接提前组装：作为 external 链接挂入原始订阅，Clash 订阅由 §7.5 subClashExt 合并注入。
TSUBASA_LINK=""
if has_proto tsubasa && [ -n "$PUBLIC_HOST" ] && [ -n "$TSUBASA_PASS" ]; then
    TSB_NAME_ENC="$(python3 -c 'import urllib.parse, sys; print(urllib.parse.quote(sys.argv[1]))' "$NODE_NAME")"
    TSB_PASS_ENC="$(python3 -c 'import urllib.parse, sys; print(urllib.parse.quote(sys.argv[1], safe=""))' "$TSUBASA_PASS")"
    if [ -n "$TSB_NAME_ENC" ]; then
        TSUBASA_LINK="tsubasa://${TSB_PASS_ENC}@${URL_HOST}:${TSUBASA_PORT}?transport=udp&obfs=tls&fec=1#${TSB_NAME_ENC}%20Tsubasa"
    else
        TSUBASA_LINK="tsubasa://${TSB_PASS_ENC}@${URL_HOST}:${TSUBASA_PORT}?transport=udp&obfs=tls&fec=1#Tsubasa"
    fi
fi

# ── 5.9 流量/到期换算（订阅卡显示用，写进客户端 volume/expiry）──
VOL_BYTES=0
if [ -n "$QUOTA_GB" ]; then
    VOL_BYTES="$(python3 -c '
import sys
try: gb = float(sys.argv[1])
except Exception: gb = 0
print(int(gb * 1024**3) if gb > 0 else 0)
' "$QUOTA_GB")"
fi
EXP_EPOCH=0
if [ -n "$EXPIRE_DATE" ]; then
    EXP_EPOCH="$(date -d "$EXPIRE_DATE 23:59:59" +%s 2>/dev/null || echo 0)"
fi
NOW_EPOCH="$(date +%s)"
NEXT_RESET=$(( NOW_EPOCH + 30 * 86400 ))
if [ "$VOL_BYTES" -gt 0 ] || [ "$EXP_EPOCH" -gt 0 ]; then
    log "订阅将显示：总流量 ${QUOTA_GB:-不限} GB｜到期 ${EXPIRE_DATE:-不限}（流量按 30 天一轮自动重置）"
fi

# ── 6. 客户端（name = 订阅 ID）：已有同名则复用 ───────────
log "检查已有客户端"
CLI_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/clients")"
CLI_FOUND="$(printf '%s' "$CLI_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
hits = [c for c in items if c.get("name") == sys.argv[1]]
print("yes" if hits else "")
' "$SUB_ID")"
if [ "$CLI_FOUND" = "yes" ]; then
    log "复用已有客户端（订阅 ID：$SUB_ID）"
else
    log "创建客户端（订阅 ID：$SUB_ID）"
    client_data="$(python3 -c '
import json, sys
vol, exp, nxt = int(sys.argv[6]), int(sys.argv[7]), int(sys.argv[8])
cfg = {"vless": {"uuid": sys.argv[2], "flow": "xtls-rprx-vision"}}
inbs = [int(sys.argv[3])]
ss_id, ss_psk = sys.argv[4], sys.argv[5]
if ss_id.isdigit() and ss_psk:
    cfg["shadowsocks16"] = {"password": ss_psk}
    if int(ss_id) not in inbs:
        inbs.append(int(ss_id))
tuic_id, tuic_uuid, tuic_pass = sys.argv[11], sys.argv[12], sys.argv[13]
if tuic_id.isdigit() and tuic_uuid and tuic_pass:
    cfg["tuic"] = {"uuid": tuic_uuid, "password": tuic_pass}
    if int(tuic_id) not in inbs:
        inbs.append(int(tuic_id))
links = []
disp = sys.argv[9] if sys.argv[9] else sys.argv[1]
if sys.argv[10]:
    links.append({"remark": disp + " Hy2", "type": "external", "uri": sys.argv[10]})
if len(sys.argv) > 14 and sys.argv[14]:
    links.append({"remark": disp + " Tsubasa", "type": "external", "uri": sys.argv[14]})
print(json.dumps({"enable": True, "name": sys.argv[1],
                  "config": cfg,
                  "inbounds": inbs, "links": links,
                  "volume": vol, "expiry": exp, "remark": "",
                  "autoReset": vol > 0, "resetDays": 30 if vol > 0 else 0,
                  "nextReset": nxt if vol > 0 else 0}, separators=(",", ":")))
' "$SUB_ID" "$UUID" "$INBOUND_ID" "$SS_INBOUND_ID" "$SS_USER_PSK" "$VOL_BYTES" "$EXP_EPOCH" "$NEXT_RESET" "$NODE_NAME" "$HY2_LINK" "$TUIC_INBOUND_ID" "$TUIC_UUID" "$TUIC_PASS" "$TSUBASA_LINK")"
    api_post_ok save --data-urlencode object=clients --data-urlencode action=new \
        --data-urlencode "data=$client_data" >/dev/null
    CLI_LIST="$(curl -s --max-time 25 -b "$CJ" "$API/clients")"
fi

# 以服务端记录为准回读 UUID 与 vless 链接（复用旧客户端时 UUID 用旧的）
CLI_INFO="$(printf '%s' "$CLI_LIST" | python3 -c '
import json, sys
def norm(x):
    while isinstance(x, str):
        try: x = json.loads(x)
        except Exception: return None
    return x
try: d = json.load(sys.stdin)
except Exception: d = {}
o = norm(d.get("obj"))
if isinstance(o, dict):
    cand = [x for x in o.values() if isinstance(x, list)]
    o = cand[0] if cand else [x for x in o.values() if isinstance(x, dict)]
items = [x for x in (o or []) if isinstance(x, dict)]
uuid = ""; link = ""
for c in items:
    if c.get("name") == sys.argv[1]:
        cfg = norm(c.get("config")) or {}
        vless = cfg.get("vless") or {}
        uuid = vless.get("uuid", "") or ""
        links = c.get("links") or ""
        if isinstance(links, list):
            links = " ".join(str(x) for x in links)
        for part in str(links).replace(",", " ").split():
            if part.startswith("vless://"):
                link = part; break
        break
print(uuid, link)
' "$SUB_ID" 2>/dev/null)"
CLI_UUID=""; VLESS_LINK=""
if [ -n "$CLI_INFO" ]; then
    read -r CLI_UUID VLESS_LINK <<< "$CLI_INFO"
fi
[ -n "$CLI_UUID" ] && UUID="$CLI_UUID"

# 以订阅内容为准校正 UUID：clients 列表是摘要视图（config/links 不全），
# 复用旧客户端时上面的回读会落空、UUID 会误用本次新生成值；
# 订阅由面板按存量记录生成，是最终真相。
SUB_RAW="$(curl -s --max-time 25 "http://127.0.0.1:${SUB_PORT}${SUB_PATH}${SUB_ID}" || true)"
SUB_TXT="$(printf '%s' "$SUB_RAW" | base64 -d 2>/dev/null || true)"
[ -n "$SUB_TXT" ] || SUB_TXT="$SUB_RAW"
SUB_UUID="$(printf '%s' "$SUB_TXT" | grep -o 'vless://[0-9a-fA-F-]\{36\}@' | head -1 | sed 's|^vless://||; s|@$||')"
if [ -n "$SUB_UUID" ]; then
    UUID="$SUB_UUID"
    log "已按订阅内容校正 UUID"
fi
# vless 链接同样以订阅为准：列表摘要的 links 可能为空（v13 实测结果页链接为空），
# 订阅正文里的完整链接才是最终真相。
SUB_LINK="$(printf '%s' "$SUB_TXT" | grep -o 'vless://[^[:space:]]*' | head -1 || true)"
if [ -n "$SUB_LINK" ]; then
    VLESS_LINK="$SUB_LINK"
fi

# 复用客户端补写流量/到期/名称：全量数据从 s-ui 数据库原样读出（列表是摘要视图，
# 不能拿来回写），只改 volume/expiry/autoReset/resetDays/nextReset 五项，
# 其余字段（config/计数/时间戳）逐字保留，经 API edit 落盘。
if [ -n "$INBOUND_ID" ]; then
    CLI_EDIT="$(python3 - "$SUB_ID" "$VOL_BYTES" "$EXP_EPOCH" "$NEXT_RESET" "$NODE_NAME" "$INBOUND_ID" "$SS_INBOUND_ID" "$SS_USER_PSK" "$HY2_LINK" "$TUIC_INBOUND_ID" "$TUIC_UUID" "$TUIC_PASS" "$TSUBASA_LINK" <<'PYEOF2'
import sqlite3, glob, json, sys
name, vol, exp, nxt = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
nm = sys.argv[5] if len(sys.argv) > 5 else ''
want_ids = []
tuic_id = sys.argv[10] if len(sys.argv) > 10 else ''
tuic_uuid = sys.argv[11] if len(sys.argv) > 11 else ''
tuic_pass = sys.argv[12] if len(sys.argv) > 12 else ''
tsubasa_link = sys.argv[13] if len(sys.argv) > 13 else ''
for a in sys.argv[6:8] + [tuic_id]:
    if a and a.isdigit() and int(a) not in want_ids:
        want_ids.append(int(a))
ss_psk = sys.argv[8] if len(sys.argv) > 8 else ''
hy2_link = sys.argv[9] if len(sys.argv) > 9 else ''
try:
    db = glob.glob('/usr/local/s-ui/**/s-ui.db', recursive=True)[0]
    con = sqlite3.connect(db)
    cur = con.execute('select * from clients where name=?', (name,))
    cols = [d[0] for d in cur.description]
    row = cur.fetchone()
except Exception:
    row = None
if not row:
    print('NOROW')
else:
    r = dict(zip(cols, row))
    def b2s(v):
        # s-ui 数据库个别列是 BLOB（bytes），不转码 json.dumps 会报
        # "Object of type bytes is not JSON serializable"（v10 实测踩中）。
        return v.decode('utf-8', 'replace') if isinstance(v, bytes) else v
    def jload(v, fallback):
        try:
            x = json.loads(b2s(v)) if isinstance(b2s(v), str) else v
            while isinstance(x, str):
                x = json.loads(x)
            return x
        except Exception:
            return fallback
    new_vol = vol if vol > 0 else int(r.get('volume') or 0)
    new_exp = exp if exp > 0 else int(r.get('expiry') or 0)
    # 客户端备注必须留空：节点名由入站 tag 承担，remark 非空时
    # s-ui 会按 JoinRemark(remark, tag) 再拼一段前缀，显示名就不纯了。
    new_remark = ''
    # 挂载校正：客户端必须挂在本次认领的入站上，否则订阅出的还是旧节点。
    cur_inb = jload(r.get('inbounds'), [])
    new_inb = want_ids if want_ids else cur_inb
    cur_cfg = jload(r.get('config'), {})
    new_cfg = dict(cur_cfg) if isinstance(cur_cfg, dict) else {}
    if ss_psk:
        ss_cfg = dict(new_cfg.get('shadowsocks16') or {})
        ss_cfg['password'] = ss_psk
        new_cfg['shadowsocks16'] = ss_cfg
    if tuic_uuid and tuic_pass:
        tuic_cfg = dict(new_cfg.get('tuic') or {})
        tuic_cfg['uuid'] = tuic_uuid
        tuic_cfg['password'] = tuic_pass
        new_cfg['tuic'] = tuic_cfg
    # Hy2 / Tsubasa 以 external 链接形式挂在客户端上（重跑时先摘旧的再挂新的，
    # 取消勾选则摘除）；Clash 订阅里 Hy2 由 s-ui 转出，Tsubasa 由 §7.5 subClashExt 合并。
    cur_links = jload(r.get('links'), [])
    new_links = [l for l in cur_links if not (isinstance(l, dict) and l.get('type') == 'external'
                 and (str(l.get('uri') or '').startswith('hysteria2://')
                      or str(l.get('uri') or '').startswith('tsubasa://')))]
    disp = nm if nm else name
    if hy2_link:
        new_links.append({'remark': disp + ' Hy2', 'type': 'external', 'uri': hy2_link})
    if tsubasa_link:
        new_links.append({'remark': disp + ' Tsubasa', 'type': 'external', 'uri': tsubasa_link})
    if new_vol == int(r.get('volume') or 0) and new_exp == int(r.get('expiry') or 0) \
            and new_remark == (b2s(r.get('remark')) or '') and new_inb == cur_inb and new_cfg == cur_cfg and new_links == cur_links \
            and (vol == 0 or (r.get('auto_reset') in (1, True) and int(r.get('reset_days') or 0) == 30)):
        print('SAME')
    else:
        out = {
            'id': r.get('id'), 'enable': bool(r.get('enable')), 'name': b2s(r.get('name')) or '',
            'config': new_cfg, 'inbounds': new_inb,
            'links': new_links,
            'volume': new_vol, 'expiry': new_exp,
            'down': int(r.get('down') or 0), 'up': int(r.get('up') or 0),
            'desc': b2s(r.get('desc')) or '', 'group': b2s(r.get('group')) or '',
            'remark': new_remark,
            'createdAt': int(r.get('created_at') or 0), 'onlineAt': int(r.get('online_at') or 0),
            'delayStart': bool(r.get('delay_start')), 'totalUp': int(r.get('total_up') or 0),
            'totalDown': int(r.get('total_down') or 0),
        }
        if vol > 0:
            out['autoReset'] = True
            out['resetDays'] = 30
            out['nextReset'] = nxt
        else:
            out['autoReset'] = bool(r.get('auto_reset'))
            out['resetDays'] = int(r.get('reset_days') or 0)
            out['nextReset'] = int(r.get('next_reset') or 0)
        print(json.dumps(out, separators=(",", ":")))
PYEOF2
)"
    case "$CLI_EDIT" in
        SAME) log "客户端流量/到期/名称/挂载已是本次设置" ;;
        NOROW) log "未找到客户端记录，流量/到期未写入（订阅卡暂不显示）" ;;
        "" ) log "客户端流量/到期写入准备失败，已跳过（节点本身不受影响）" ;;
        * )
            if api_post_ok save --data-urlencode object=clients --data-urlencode action=edit \
                --data-urlencode "data=$CLI_EDIT" >/dev/null; then
                log "已把流量/到期/名称/挂载写入已有客户端（订阅更新后可见）"
            else
                log "客户端流量/到期写入失败（节点本身不受影响）"
            fi
            ;;
    esac
fi

# ── 7. 防火墙：放行 节点/订阅/SSH；面板端口不放行 ────────
log "配置防火墙"
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi 'status: active'; then
    ufw allow "$SSH_PORT"/tcp >/dev/null 2>&1 || true
    ufw allow "$NODE_PORT"/tcp >/dev/null 2>&1 || true
    ufw allow "$SUB_PORT"/tcp >/dev/null 2>&1 || true
    if has_proto ss; then ufw allow "$SS_PORT"/tcp >/dev/null 2>&1 || true; ufw allow "$SS_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto hy2; then ufw allow "$HY2_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tuic; then ufw allow "$TUIC_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tsubasa; then ufw allow "$TSUBASA_PORT"/udp >/dev/null 2>&1 || true; fi
    log "ufw 已放行 $SSH_PORT/$NODE_PORT/$SUB_PORT，面板 $PANEL_PORT 未放行"
elif command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    firewall-cmd --permanent --add-port="$NODE_PORT"/tcp >/dev/null 2>&1 || true
    firewall-cmd --permanent --add-port="$SUB_PORT"/tcp >/dev/null 2>&1 || true
    if has_proto ss; then firewall-cmd --permanent --add-port="$SS_PORT"/tcp >/dev/null 2>&1 || true; firewall-cmd --permanent --add-port="$SS_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto hy2; then firewall-cmd --permanent --add-port="$HY2_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tuic; then firewall-cmd --permanent --add-port="$TUIC_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tsubasa; then firewall-cmd --permanent --add-port="$TSUBASA_PORT"/udp >/dev/null 2>&1 || true; fi
    firewall-cmd --reload >/dev/null 2>&1 || true
    log "firewalld 已放行 $NODE_PORT/$SUB_PORT"
else
    # 裸 iptables：只补本节点需要的 ACCEPT 与面板 DROP，不动现有规则体系
    iptables -C INPUT -p tcp --dport "$NODE_PORT" -j ACCEPT 2>/dev/null || \
        iptables -I INPUT -p tcp --dport "$NODE_PORT" -j ACCEPT 2>/dev/null || true
    iptables -C INPUT -p tcp --dport "$SUB_PORT" -j ACCEPT 2>/dev/null || \
        iptables -I INPUT -p tcp --dport "$SUB_PORT" -j ACCEPT 2>/dev/null || true
    if has_proto ss; then
        iptables -C INPUT -p tcp --dport "$SS_PORT" -j ACCEPT 2>/dev/null || \
            iptables -I INPUT -p tcp --dport "$SS_PORT" -j ACCEPT 2>/dev/null || true
        iptables -C INPUT -p udp --dport "$SS_PORT" -j ACCEPT 2>/dev/null || \
            iptables -I INPUT -p udp --dport "$SS_PORT" -j ACCEPT 2>/dev/null || true
    fi
    if has_proto hy2; then
        iptables -C INPUT -p udp --dport "$HY2_PORT" -j ACCEPT 2>/dev/null || \
            iptables -I INPUT -p udp --dport "$HY2_PORT" -j ACCEPT 2>/dev/null || true
    fi
    if has_proto tuic; then
        iptables -C INPUT -p udp --dport "$TUIC_PORT" -j ACCEPT 2>/dev/null || \
            iptables -I INPUT -p udp --dport "$TUIC_PORT" -j ACCEPT 2>/dev/null || true
    fi
    if has_proto tsubasa; then
        iptables -C INPUT -p udp --dport "$TSUBASA_PORT" -j ACCEPT 2>/dev/null || \
            iptables -I INPUT -p udp --dport "$TSUBASA_PORT" -j ACCEPT 2>/dev/null || true
    fi
    iptables -C INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || \
        iptables -I INPUT -p tcp --dport "$PANEL_PORT" ! -i lo -j DROP 2>/dev/null || true
    log "iptables 已补放行与面板拦截（尽力而为，以面板绑回环为主要防线）"
fi

# ── 7.4 Tsubasa 独立服务（可选协议，抗丢包多路 UDP 隧道，坏了不影响主节点） ──
# 放在 §7.5 写订阅模板之前：只有服务真起来了才把 Tsubasa 节点并入 Clash 订阅。
if has_proto tsubasa; then
    log "部署 Tsubasa（端口 $TSUBASA_PORT/udp）"
    if [ ! -c /dev/net/tun ]; then
        log "警告：服务器未开启 /dev/net/tun，跳过 Tsubasa（主节点不受影响）"
    else
        TSB_BIN=/usr/local/bin/tsubasa-tun
        if [ ! -x "$TSB_BIN" ]; then
            TSB_ARCH=""; TSB_SHA=""
            case "$(uname -m)" in
                x86_64|amd64)
                    TSB_ARCH="amd64"
                    TSB_SHA="7602b5024d66b56d0b546d570c5fe7ea928478d445b0319ab530f4db08e890ae"
                    ;;
                aarch64|arm64)
                    TSB_ARCH="arm64"
                    TSB_SHA="b46975a6e4e631561d805ec0cbf4b2b7e7526247db7478835fb0f6bb0d698d6e"
                    ;;
                *)
                    log "Tsubasa 不支持的 CPU 架构：$(uname -m)，跳过（主节点不受影响）"
                    ;;
            esac
            if [ -n "$TSB_ARCH" ]; then
                TSB_DIR_WORK="$NF_WORK/tsubasa"
                mkdir -p "$TSB_DIR_WORK" && chmod 700 "$TSB_DIR_WORK"
                TSB_TGZ="$TSB_DIR_WORK/tsubasa.tgz"
                TSB_URL="https://github.com/AFK-in-RL/tsubasa/releases/download/v${TSUBASA_VER}/tsubasa-${TSUBASA_VER}-linux-${TSB_ARCH}.tar.gz"
                log "下载 tsubasa v${TSUBASA_VER}（${TSB_ARCH}，钉 SHA-256）"
                if curl -fLs --proto '=https' --tlsv1.2 --max-time 240 -o "$TSB_TGZ" "$TSB_URL" \
                    && [ -s "$TSB_TGZ" ] \
                    && [ "$(sha256sum "$TSB_TGZ" | awk '{print $1}')" = "$TSB_SHA" ] \
                    && tar -xzf "$TSB_TGZ" -C "$TSB_DIR_WORK"; then
                    TSB_EXTRACTED="$(find "$TSB_DIR_WORK" -maxdepth 2 -type f -name tsubasa-tun ! -type l | head -1)"
                    if [ -n "$TSB_EXTRACTED" ]; then
                        install -m 755 "$TSB_EXTRACTED" "$TSB_BIN" || true
                    else
                        log "Tsubasa 解压内容缺少 tsubasa-tun，跳过（主节点不受影响）"
                    fi
                else
                    log "Tsubasa 下载或 SHA-256 校验失败，跳过（主节点不受影响）"
                fi
                rm -rf "$TSB_DIR_WORK"
            fi
        fi
        if [ -x "$TSB_BIN" ]; then
            if [ -L /etc/tsubasa ]; then
                log "警告：/etc/tsubasa 是符号链接，跳过 Tsubasa（主节点不受影响）"
            else
                mkdir -p /etc/tsubasa && chmod 700 /etc/tsubasa
                TSB_TUN_ADDR=""
                if [ -f /etc/tsubasa/exit.toml ]; then
                    TSB_TUN_ADDR="$(sed -n 's/^[[:space:]]*tun-addr[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' /etc/tsubasa/exit.toml | head -1)"
                fi
                if [ -z "$TSB_TUN_ADDR" ]; then
                    TSB_USED="$(ip -o -4 addr show 2>/dev/null; ip -4 route show 2>/dev/null || true)"
                    for _i in $(seq 0 250); do
                        if ! printf '%s\n' "$TSB_USED" | grep -q "10\.9\.${_i}\."; then
                            TSB_TUN_ADDR="10.9.${_i}.1/24"
                            break
                        fi
                    done
                    [ -n "$TSB_TUN_ADDR" ] || TSB_TUN_ADDR="10.9.99.1/24"
                fi
                umask 077
                printf 'TSUBASA_PASSWORD=%s\n' "$TSUBASA_PASS" > /etc/tsubasa/tun.env
                chmod 600 /etc/tsubasa/tun.env
                cat > /etc/tsubasa/exit.toml <<TSBEOF
mode     = "server"
listen   = ":$TSUBASA_PORT"
tun-addr = "$TSB_TUN_ADDR"
gateway  = true
streams  = true
fec      = true
multi    = true
TSBEOF
                chmod 600 /etc/tsubasa/exit.toml
                if TSUBASA_PASSWORD="$TSUBASA_PASS" "$TSB_BIN" -config /etc/tsubasa/exit.toml -check >/dev/null 2>&1; then
                    cat > /etc/systemd/system/tsubasa-tun.service <<'TSBUNIT'
[Unit]
Description=Tsubasa TUN Server (NodeForge)
After=network-online.target
Wants=network-online.target

[Service]
Type=exec
EnvironmentFile=/etc/tsubasa/tun.env
ExecStart=/usr/local/bin/tsubasa-tun -config /etc/tsubasa/exit.toml
ExecReload=/bin/kill -HUP $MAINPID
Restart=on-failure
RestartSec=5s
KillSignal=SIGTERM
TimeoutStopSec=20s
LimitNOFILE=1048576

[Install]
WantedBy=multi-user.target
TSBUNIT
                    systemctl daemon-reload >/dev/null 2>&1 || true
                    systemctl enable tsubasa-tun >/dev/null 2>&1 || true
                    systemctl restart tsubasa-tun >/dev/null 2>&1 || true
                    sleep 1
                    if systemctl is-active --quiet tsubasa-tun 2>/dev/null \
                        && { ! command -v ss >/dev/null 2>&1 || ss -uln 2>/dev/null | grep -q ":$TSUBASA_PORT "; }; then
                        TSUBASA_OK="ok"
                        log "Tsubasa 已启动并监听（:$TSUBASA_PORT/udp，网段 $TSB_TUN_ADDR）"
                    else
                        log "Tsubasa 未能启动或未监听（主节点不受影响，可 journalctl -u tsubasa-tun 查）"
                    fi
                else
                    log "Tsubasa 配置校验未通过，跳过启动（主节点不受影响）"
                fi
            fi
        fi
    fi
    if [ "$TSUBASA_OK" != "ok" ]; then
        TSUBASA_LINK=""
    fi
fi

# ── 7.5 订阅模板：模板（去节点段）写进 s-ui 的 Clash 订阅扩展 ──
# subClashExt 是订阅输出的底稿：s-ui 把实时生成的节点追加进去，其余
# 键（dns/sniffer/分组/规则/tun）原样带出；分组里的 all 由 s-ui 展开为
# 该订阅自己的节点（subClashSprtAll），NoDefGrp 关掉自带简版分组。
# 若启用了 Tsubasa 且已启动：s-ui v1.6.7 的 ClashService 会保留 subClashExt
# 里预置的 proxies 并把自己的节点追加到后面，把 Tsubasa 写入 proxies + 各组
# 的 all 后面即可让整份 s-ui 订阅一步带齐全部协议。
EXT_FILE="$(cd "$(dirname "$0")" && pwd)/sub-ext.yaml"
if [ -f "$EXT_FILE" ]; then
    TSB_EXT_PASS=""
    if has_proto tsubasa && [ "$TSUBASA_OK" = "ok" ] && [ -n "$PUBLIC_HOST" ]; then
        TSB_EXT_PASS="$TSUBASA_PASS"
    fi
    EXT_JSON="$(python3 - "$EXT_FILE" "$PUBLIC_HOST" "$TSUBASA_PORT" "$TSB_EXT_PASS" "$NODE_NAME" "$SUB_ID" <<'PYEOF_EXT'
import json, sys
ext_path, host, tsb_port, tsb_pass, node_name, sub_id = sys.argv[1:7]
ext = open(ext_path, encoding="utf-8").read()
if tsb_pass and host and int(tsb_port or 0) > 0:
    q = lambda s: json.dumps(s, ensure_ascii=False)
    disp = (node_name if node_name else sub_id) + " Tsubasa"
    proxy_block = (
        "proxies:\n"
        "- name: %s\n"
        "  type: tsubasa\n"
        "  server: %s\n"
        "  port: %s\n"
        "  password: %s\n"
        "  udp: true\n"
        "  paths: 4\n"
        "  mtu: 1452\n"
        "  fec: true\n"
        "  obfs: true\n"
        "  obfs-prefix: tls\n"
    ) % (q(disp), q(host), int(tsb_port), q(tsb_pass))
    ext = ext.replace("\nproxy-groups:\n", "\n" + proxy_block + "proxy-groups:\n", 1)
    ext = ext.replace("  - all\n", "  - all\n  - " + q(disp) + "\n")
print(json.dumps({"subClashExt": ext, "subClashNoDefGrp": "true",
                  "subClashSprtAll": "true"}, separators=(",", ":")))
PYEOF_EXT
)"
    if api_post_ok save --data-urlencode object=settings \
        --data-urlencode "data=$EXT_JSON" >/dev/null; then
        log "已写入订阅模板（订阅导入将带完整分组/规则）"
    else
        log "订阅模板写入失败（订阅仍是 s-ui 简版，不影响节点）"
    fi
else
    log "包内缺少订阅模板文件，跳过（订阅仍是 s-ui 简版）"
fi

# ── 7.8 Hysteria2 独立服务（可选协议，不经 s-ui，坏了不影响主节点） ──
if has_proto hy2; then
    log "部署 Hysteria2（端口 $HY2_PORT/udp）"
    HY2_BIN=/usr/local/bin/hysteria
    if [ ! -x "$HY2_BIN" ]; then
        # 固定版本 v2.6.4（C-12）：失败就跳过 Hy2，绝不回退 latest。
        # 上游未提供可离线核实的 sha256，哈希未钉（见报告）。
        case "$(uname -m)" in
            x86_64|amd64)
                if curl -fLs --proto '=https' --tlsv1.2 --max-time 180 \
                        -o "$NF_WORK/hy2.bin" \
                        "https://github.com/apernet/hysteria/releases/download/app/v2.6.4/hysteria-linux-amd64" \
                    && [ -s "$NF_WORK/hy2.bin" ]; then
                    install -m 755 "$NF_WORK/hy2.bin" "$HY2_BIN" || true
                else
                    log "Hysteria2 固定版本下载失败，跳过（不回退 latest，主节点不受影响）"
                fi
                rm -f "$NF_WORK/hy2.bin"
                ;;
            *)
                log "Hysteria2 固定版本只有 amd64 资产，本机架构 $(uname -m) 跳过（主节点不受影响）"
                ;;
        esac
    fi
    if [ -x "$HY2_BIN" ]; then
        mkdir -p /etc/hysteria
        if [ ! -f /etc/hysteria/cert.pem ]; then
            openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -days 3650 -nodes \
                -keyout /etc/hysteria/key.pem -out /etc/hysteria/cert.pem \
                -subj "/CN=www.microsoft.com" -addext "subjectAltName=DNS:www.microsoft.com" \
                >/dev/null 2>&1 \
            || openssl req -x509 -newkey rsa:2048 -days 3650 -nodes \
                -keyout /etc/hysteria/key.pem -out /etc/hysteria/cert.pem \
                -subj "/CN=www.microsoft.com" >/dev/null 2>&1 || true
        fi
        cat > /etc/hysteria/config.yaml <<EOF2
listen: :$HY2_PORT
tls:
  cert: /etc/hysteria/cert.pem
  key: /etc/hysteria/key.pem
auth:
  type: password
  password: $HY2_PASS
masquerade:
  type: proxy
  proxy:
    url: https://www.microsoft.com
    rewriteHost: true
EOF2
        chmod 600 /etc/hysteria/config.yaml 2>/dev/null || true
        cat > /etc/systemd/system/hysteria-server.service <<'EOF3'
[Unit]
Description=Hysteria2 Server (NodeForge)
After=network.target

[Service]
ExecStart=/usr/local/bin/hysteria server -c /etc/hysteria/config.yaml
Restart=on-failure
RestartSec=3
LimitNOFILE=1048576

[Install]
WantedBy=multi-user.target
EOF3
        systemctl daemon-reload >/dev/null 2>&1 || true
        systemctl enable hysteria-server --now >/dev/null 2>&1 || true
        systemctl restart hysteria-server >/dev/null 2>&1 || true
        sleep 1
        if systemctl is-active --quiet hysteria-server 2>/dev/null; then
            HY2_OK="ok"
            log "Hysteria2 已启动（:$HY2_PORT/udp）"
        else
            log "Hysteria2 未能启动（主节点不受影响，可 journalctl -u hysteria-server 查）"
        fi
        if [ -n "$PUBLIC_HOST" ] && [ -z "$HY2_LINK" ]; then
            HY2_NAME_ENC="$(python3 -c 'import urllib.parse, sys; print(urllib.parse.quote(sys.argv[1]))' "$NODE_NAME")"
            if [ -n "$HY2_NAME_ENC" ]; then
                HY2_LINK="hysteria2://${HY2_PASS}@${URL_HOST}:${HY2_PORT}/?insecure=1&sni=www.microsoft.com#${HY2_NAME_ENC}%20Hy2"
            else
                HY2_LINK="hysteria2://${HY2_PASS}@${URL_HOST}:${HY2_PORT}/?insecure=1&sni=www.microsoft.com#Hy2"
            fi
        fi
    else
        log "Hysteria2 二进制下载失败，跳过（主节点不受影响）"
    fi
fi

# ── 8. 面板绑回环（公网不可达，管理走 SSH 隧道） ─────────
log "面板收回 127.0.0.1 绑定"
api_post_ok save --data-urlencode object=settings \
    --data-urlencode data='{"webListen":"127.0.0.1"}' >/dev/null
curl -s --max-time 25 -b "$CJ" -H "$HDR" -X POST "$API/restartApp" >/dev/null 2>&1 || true
sleep 2
ok=0
for _ in $(seq 1 30); do
    if /usr/local/s-ui/sui healthcheck >/dev/null 2>&1 || curl -s -o /dev/null --max-time 3 "http://127.0.0.1:${PANEL_PORT}${PANEL_PATH}"; then ok=1; break; fi
    sleep 1
done
if [ "$ok" != "1" ]; then
    systemctl restart s-ui >/dev/null 2>&1 || true
    for _ in $(seq 1 30); do
        if /usr/local/s-ui/sui healthcheck >/dev/null 2>&1 || curl -s -o /dev/null --max-time 3 "http://127.0.0.1:${PANEL_PORT}${PANEL_PATH}"; then ok=1; break; fi
        sleep 1
    done
fi
[ "$ok" = "1" ] || fail "面板收回回环后未恢复（可手动 systemctl restart s-ui）"
if command -v ss >/dev/null 2>&1; then
    ss -tln 2>/dev/null | grep ":$PANEL_PORT " | grep -q '127.0.0.1' \
        || log "提示：面板监听地址未确认是 127.0.0.1，请人工核查 ss -tln"
fi

# ── 9. 实测验证：重启核心后回环真连，过关才算部署成功 ────
# 实测客户端的本地监听端口动态挑空闲的：写死端口会和机器上已有服务
# 撞车（英国机 18091 被 zhixiang-logs receiver 占用、SS 实测假阴性实测）。
pick_free_port() {
    python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()' 2>/dev/null || echo 18099
}
log "重启核心使最终配置生效"
curl -s --max-time 25 -b "$CJ" -H "$HDR" -X POST "$API/restartSb" >/dev/null 2>&1 || true
for _ in $(seq 1 20); do
    ss -tln 2>/dev/null | grep -q ":$NODE_PORT " && break
    sleep 1
done
VERIFY="fail"
SB_DIR="/opt/nodeforge"; SB_BIN="$SB_DIR/sing-box"
# 验证配置含节点密钥：目录拒符号链接 + 700。
if [ -L "$SB_DIR" ]; then
    log "警告：$SB_DIR 是符号链接，跳过实测验证"
    SB_BIN="$NF_WORK/no-such-sing-box"
else
    mkdir -p "$SB_DIR" 2>/dev/null || true
    chmod 700 "$SB_DIR" 2>/dev/null || true
fi
if [ ! -x "$SB_BIN" ] && [ ! -L "$SB_DIR" ]; then
    log "下载实测工具（sing-box）"
    # 固定版本 v1.14.4（C-12），下载/解压都在随机工作目录，失败跳过验证；
    # 上游未提供可离线核实的 sha256，哈希未钉（见报告）。
    case "$(uname -m)" in
        x86_64|amd64)
            if curl -fLs --proto '=https' --tlsv1.2 --max-time 180 \
                    -o "$NF_WORK/sb.tgz" \
                    "https://github.com/SagerNet/sing-box/releases/download/v1.14.4/sing-box-1.14.4-linux-amd64.tar.gz" \
                && tar -xzf "$NF_WORK/sb.tgz" -C "$NF_WORK" \
                && [ -f "$NF_WORK/sing-box-1.14.4-linux-amd64/sing-box" ] \
                && [ ! -L "$NF_WORK/sing-box-1.14.4-linux-amd64/sing-box" ]; then
                install -m 755 "$NF_WORK/sing-box-1.14.4-linux-amd64/sing-box" "$SB_BIN" 2>/dev/null || true
            else
                log "实测工具下载失败，跳过验证（部署本身已完成）"
            fi
            ;;
        *)
            log "实测工具固定版本只有 amd64 资产，本机架构 $(uname -m) 跳过验证"
            ;;
    esac
fi
if [ -x "$SB_BIN" ]; then
    VPORT="$(pick_free_port)"
    if python3 - "$INBOUND_TAG" "$SUB_ID" "$NODE_PORT" "$SB_DIR/verify-client.json" "$VPORT" <<'PYEOF3'
import sqlite3, glob, json, sys
tag, cname, dport, out, vport = sys.argv[1:6]
db = glob.glob('/usr/local/s-ui/**/s-ui.db', recursive=True)[0]
con = sqlite3.connect(db)
row = con.execute('select tls_id, options from inbounds where tag=?', (tag,)).fetchone()
tls_id, opts = row[0], json.loads(row[1] or '{}')
port = int(opts.get('listen_port') or dport)
cli = json.loads(con.execute('select client from tls where id=?', (tls_id,)).fetchone()[0])
ucfg = json.loads(con.execute('select config from clients where name=?', (cname,)).fetchone()[0])
cfg = {
  "log": {"level": "error"},
  "inbounds": [{"type": "mixed", "tag": "vin", "listen": "127.0.0.1", "listen_port": int(vport)}],
  "outbounds": [{
    "type": "vless", "tag": "vout", "server": "127.0.0.1", "server_port": port,
    "uuid": ucfg['vless']['uuid'], "flow": "xtls-rprx-vision",
    "tls": {"enabled": True, "server_name": cli.get('server_name', 'www.microsoft.com'),
            "utls": {"enabled": True, "fingerprint": "chrome"},
            "reality": {"enabled": True, "public_key": cli['reality']['public_key'], "short_id": cli['reality'].get('short_id', '')}}
  }]
}
open(out, 'w').write(json.dumps(cfg))
print('verify client ready, port', port)
PYEOF3
    then
        "$SB_BIN" run -c "$SB_DIR/verify-client.json" > "$SB_DIR/verify.log" 2>&1 &
        VPID=$!
        sleep 2
        VCODE="$(curl -s --max-time 12 -x socks5h://127.0.0.1:$VPORT -o /dev/null -w '%{http_code}' https://www.gstatic.com/generate_204 2>/dev/null || echo 000)"
        kill "$VPID" 2>/dev/null || true
        if [ "$VCODE" = "204" ]; then
            VERIFY="ok"
            log "实测验证通过（回环真连出网 204）"
        else
            log "实测验证未通过（回环返回 $VCODE），部署数据已保留待查"
        fi
    else
        log "实测配置生成失败，跳过验证"
    fi
else
    log "实测工具不可用，跳过验证（部署本身已完成）"
fi

# SS 实测（按服务端密钥组装客户端，与订阅链接同构）
SS_VERIFY="fail"
if has_proto ss && [ -x "$SB_BIN" ]; then
    SS_COMBINED="${SS_PSK}:${SS_USER_PSK}"
    SPORT_V="$(pick_free_port)"
    if python3 - "$SS_PORT" "$SS_COMBINED" "$SB_DIR/verify-ss.json" "$SPORT_V" <<'PYEOF4'
import json, sys
cfg = {"log": {"level": "error"},
  "inbounds": [{"type": "mixed", "tag": "sin", "listen": "127.0.0.1", "listen_port": int(sys.argv[4])}],
  "outbounds": [{"type": "shadowsocks", "tag": "sout", "server": "127.0.0.1",
                 "server_port": int(sys.argv[1]), "method": "2022-blake3-aes-128-gcm",
                 "password": sys.argv[2]}]}
open(sys.argv[3], "w").write(json.dumps(cfg))
PYEOF4
    then
        "$SB_BIN" run -c "$SB_DIR/verify-ss.json" > "$SB_DIR/verify-ss.log" 2>&1 &
        SPID=$!
        sleep 2
        SCODE="$(curl -s --max-time 12 -x socks5h://127.0.0.1:$SPORT_V -o /dev/null -w '%{http_code}' https://www.gstatic.com/generate_204 2>/dev/null || echo 000)"
        kill "$SPID" 2>/dev/null || true
        if [ "$SCODE" = "204" ]; then
            SS_VERIFY="ok"
            log "SS 实测验证通过（回环真连出网 204）"
        else
            log "SS 实测验证未通过（回环返回 $SCODE）"
        fi
    fi
fi
# TUIC 实测（按服务端密钥组装客户端，与订阅链接同构）
TUIC_VERIFY="fail"
if has_proto tuic && [ -x "$SB_BIN" ]; then
    TPORT_V="$(pick_free_port)"
    if python3 - "$TUIC_PORT" "$TUIC_UUID" "$TUIC_PASS" "$SB_DIR/verify-tuic.json" "$TPORT_V" <<'PYEOF6'
import json, sys
cfg = {"log": {"level": "error"},
  "inbounds": [{"type": "mixed", "tag": "tin", "listen": "127.0.0.1", "listen_port": int(sys.argv[5])}],
  "outbounds": [{"type": "tuic", "tag": "tout", "server": "127.0.0.1",
                 "server_port": int(sys.argv[1]), "uuid": sys.argv[2], "password": sys.argv[3],
                 "congestion_control": "bbr", "udp_relay_mode": "native",
                 "tls": {"enabled": True, "server_name": "www.microsoft.com",
                         "alpn": ["h3"], "insecure": True}}]}
open(sys.argv[4], "w").write(json.dumps(cfg))
PYEOF6
    then
        "$SB_BIN" run -c "$SB_DIR/verify-tuic.json" > "$SB_DIR/verify-tuic.log" 2>&1 &
        TPID=$!
        sleep 2
        TCODE="$(curl -s --max-time 12 -x socks5h://127.0.0.1:$TPORT_V -o /dev/null -w '%{http_code}' https://www.gstatic.com/generate_204 2>/dev/null || echo 000)"
        kill "$TPID" 2>/dev/null || true
        if [ "$TCODE" = "204" ]; then
            TUIC_VERIFY="ok"
            log "TUIC 实测验证通过（回环真连出网 204）"
        else
            log "TUIC 实测验证未通过（回环返回 $TCODE）"
        fi
    fi
fi


# ── 9.5 订阅地址校验：订阅里节点的 host 必须是公网地址 ────
SUB_HOST_OK="fail"
SUB_NOW="$(curl -s --max-time 25 "http://127.0.0.1:${SUB_PORT}${SUB_PATH}${SUB_ID}" 2>/dev/null || true)"
SUB_NOW_TXT="$(printf '%s' "$SUB_NOW" | base64 -d 2>/dev/null || true)"
[ -n "$SUB_NOW_TXT" ] || SUB_NOW_TXT="$SUB_NOW"
LINK_HOST="$(printf '%s' "$SUB_NOW_TXT" | grep -o 'vless://[^@]*@[^:?#]*' | head -1 | sed 's/.*@//')"
if [ -n "$PUBLIC_HOST" ] && [ "$LINK_HOST" = "$PUBLIC_HOST" ]; then
    SUB_HOST_OK="ok"
    log "订阅地址校验通过（节点地址 $LINK_HOST）"
else
    log "订阅地址校验未通过（订阅里是 ${LINK_HOST:-空}，应为 ${PUBLIC_HOST:-未知}）——订阅导入会连不上，请用包生成的 YAML"
fi
SUB_INFO="$(curl -s -D - -o /dev/null --max-time 25 "http://127.0.0.1:${SUB_PORT}${SUB_PATH}${SUB_ID}" 2>/dev/null | grep -i '^subscription-userinfo:' | head -1 | tr -d '\r' | sed 's/^[^:]*: *//')"
[ -n "$SUB_INFO" ] && log "订阅流量信息：$SUB_INFO"
SUB_TPL_OK="fail"
CLASH_TXT="$(curl -s --max-time 25 "http://127.0.0.1:${SUB_PORT}${SUB_PATH}${SUB_ID}?format=clash" 2>/dev/null || true)"
# s-ui 的 YAML 序列化会把部分分组名写成 "\U0001F3AE Steam" 这类转义形，
# 直接 grep 原文会假阴性（v10 实测：订阅实际带完整模板却报未通过）。
# 先把 \U/\u 转义解码回原文，再查模板标志分组。
TPL_CHK="$(printf '%s' "$CLASH_TXT" | python3 -c '
import sys, re
t = sys.stdin.read()
t = re.sub(r"\\U([0-9a-fA-F]{8})", lambda m: chr(int(m.group(1), 16)), t)
t = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m.group(1), 16)), t)
groups = t.count("type: select") + t.count("type: url-test")
print("ok" if ("🎮 Steam" in t and "漏网之鱼" in t and groups >= 6) else "fail")
' 2>/dev/null || echo fail)"
if [ "$TPL_CHK" = "ok" ]; then
    SUB_TPL_OK="ok"
    log "订阅模板校验通过（Clash 订阅已带完整分组/规则）"
else
    log "订阅模板校验未通过（Clash 订阅可能仍是简版）"
fi
NAME_OK="ok"
if [ -n "$NODE_NAME" ]; then
    NAME_CHK="$(printf '%s' "$CLASH_TXT" | python3 -c '
import sys, re
t = sys.stdin.read()
t = re.sub(r"\\U([0-9a-fA-F]{8})", lambda m: chr(int(m.group(1), 16)), t)
t = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m.group(1), 16)), t)
name = sys.argv[1]
tns = re.sub(r"\s+", "", t)
nns = re.sub(r"\s+", "", name)
hit = ("name:" + nns) in tns or ("name:\"" + nns + "\"") in tns
print("ok" if hit else "fail")
' "$NODE_NAME" 2>/dev/null || echo fail)"
    if [ "$NAME_CHK" = "ok" ]; then
        NAME_OK="ok"
        log "节点名校验通过（订阅里就叫 $NODE_NAME）"
    else
        NAME_OK="fail"
        log "节点名校验未通过（订阅里未见 $NODE_NAME）"
    fi
fi

# ── 10. Hy2 订阅服务（令牌路径，供梦盒远程导入 Hy2） ──────
# Hy2 是独立进程、进不了 s-ui 订阅；用共用订阅小服务单独发一份
# Hy2-only YAML（随机令牌路径、错路径 404、不记日志）。
HY2_SUB_URL=""; HY2_SUB_PORT=0; HY2_SUB_OK="fail"
if has_proto hy2; then
    RUN_DIR="$(cd "$(dirname "$0")" && pwd)"
    if [ -f "$RUN_DIR/sub-service.sh" ]; then
        . "$RUN_DIR/sub-service.sh"
        nfsub_setup hy2only || true
        HY2_SUB_URL="$NF_SUB_URL"; HY2_SUB_PORT="$NF_SUB_PORT"; HY2_SUB_OK="$NF_SUB_OK"
    fi
fi

# ── 11. SSH 公钥 / 关密码登录（可选，表单填了公钥才执行；可多行，一行一把全装） ──
SSH_KEY_OK="fail"; SSH_PW_CLOSED="fail"; SSH_KEY_CNT=0
if [ -n "${NF_SSH_PUBKEY:-}" ]; then
    SSH_HOME_DIR="$(getent passwd "$(id -un)" | cut -d: -f6)"
    [ -n "$SSH_HOME_DIR" ] || SSH_HOME_DIR="$HOME"
    mkdir -p "$SSH_HOME_DIR/.ssh" && chmod 700 "$SSH_HOME_DIR/.ssh"
    touch "$SSH_HOME_DIR/.ssh/authorized_keys"
    KEY_TMP="$(mktemp)"
    while IFS= read -r KEY_LINE; do
        KEY_LINE="$(printf '%s' "$KEY_LINE" | tr -d '\r')"
        [ -n "$KEY_LINE" ] || continue
        printf '%s\n' "$KEY_LINE" > "$KEY_TMP"
        if ssh-keygen -l -f "$KEY_TMP" >/dev/null 2>&1; then
            if grep -qxF "$KEY_LINE" "$SSH_HOME_DIR/.ssh/authorized_keys"; then
                log "SSH 公钥已在 authorized_keys 中（跳过重复）"
            else
                printf '%s\n' "$KEY_LINE" >> "$SSH_HOME_DIR/.ssh/authorized_keys"
                log "SSH 公钥已写入 authorized_keys"
            fi
            SSH_KEY_CNT=$((SSH_KEY_CNT + 1))
        else
            log "警告：有一行公钥格式不对，已跳过该行"
        fi
    done <<NFKEYEOF
$(printf '%s' "$NF_SSH_PUBKEY" | tr -d '\r')
NFKEYEOF
    rm -f "$KEY_TMP"
    if [ "$SSH_KEY_CNT" -gt 0 ]; then
        chmod 600 "$SSH_HOME_DIR/.ssh/authorized_keys"
        SSH_KEY_OK="ok"
        if [ "${NF_CLOSE_SSH_PASSWORD:-0}" = "1" ]; then
            printf 'PasswordAuthentication no\nKbdInteractiveAuthentication no\nPubkeyAuthentication yes\n' > /etc/ssh/sshd_config.d/00-nodeforge-keyonly.conf
            if sshd -t; then
                systemctl reload ssh 2>/dev/null || systemctl reload sshd 2>/dev/null || service ssh reload 2>/dev/null || true
                SSH_PW_CLOSED="ok"
                log "SSH 密码登录已关闭（之后请用私钥连接本机）"
            else
                rm -f /etc/ssh/sshd_config.d/00-nodeforge-keyonly.conf
                log "警告：sshd 配置校验未过，已放弃关闭密码登录"
            fi
        fi
    else
        log "警告：填入的公钥没有一行能解析，已跳过写钥与关密码"
    fi
fi

# ── 12. 结果 ───────────────────────────────────────────────
SS_LINK=""
if has_proto ss; then
    SS_LINK="$(printf '%s' "$SUB_NOW_TXT" | grep -o 'ss://[^[:space:]]*' | head -1 || true)"
fi
TUIC_LINK=""
if has_proto tuic; then
    TUIC_LINK="$(printf '%s' "$SUB_NOW_TXT" | grep -o 'tuic://[^[:space:]]*' | head -1 || true)"
fi
python3 - "$UUID" "$PUB" "$SID" "$SUB_ID" "$NODE_PORT" "$PANEL_PORT" "$PANEL_PATH" "$SUB_PORT" "$SUB_PATH" "$SNI" "$VLESS_LINK" "$SUI_VER" "$VERIFY" "$SUB_HOST_OK" "$SUB_INFO" "$SUB_TPL_OK" "$NAME_OK" "$PROTOCOLS" "$SS_LINK" "$SS_PORT" "$SS_VERIFY" "$HY2_LINK" "$HY2_PORT" "$HY2_OK" "$HY2_SUB_URL" "$HY2_SUB_PORT" "$HY2_SUB_OK" "$SSH_KEY_OK" "$SSH_PW_CLOSED" "$SSH_KEY_CNT" "$TUIC_LINK" "$TUIC_PORT" "$TUIC_VERIFY" "$TSUBASA_LINK" "$TSUBASA_PORT" "$TSUBASA_OK" <<'PYEOF'
import json, sys
(uuid, pub, sid, sub_id, node_port, panel_port, panel_path,
 sub_port, sub_path, sni, vless, ver, verify, sub_host_ok, sub_info,
 sub_tpl_ok, name_ok, protocols, ss_link, ss_port, ss_verify,
 hy2_link, hy2_port, hy2_ok, hy2_sub_url, hy2_sub_port, hy2_sub_ok,
 ssh_key_ok, ssh_pw_closed, ssh_key_cnt,
 tuic_link, tuic_port, tuic_verify,
 tsubasa_link, tsubasa_port, tsubasa_ok) = sys.argv[1:37]
print("NF_RESULT " + json.dumps({
    "uuid": uuid, "publicKey": pub, "shortId": sid, "subId": sub_id,
    "nodePort": int(node_port), "panelPort": int(panel_port),
    "panelPath": panel_path, "subPort": int(sub_port), "subPath": sub_path,
    "sni": sni, "vlessLink": vless, "suiVersion": ver,
    "verified": verify == "ok", "subHostOk": sub_host_ok == "ok",
    "subInfo": sub_info, "subTplOk": sub_tpl_ok == "ok",
    "nameOk": name_ok == "ok",
    "protocols": protocols, "ssLink": ss_link, "ssPort": int(ss_port),
    "ssVerified": ss_verify == "ok", "hy2Link": hy2_link,
    "tuicLink": tuic_link, "tuicPort": int(tuic_port),
    "tuicVerified": tuic_verify == "ok",
    "hy2Port": int(hy2_port), "hy2Ok": hy2_ok == "ok",
    "tsubasaLink": tsubasa_link, "tsubasaPort": int(tsubasa_port),
    "tsubasaOk": tsubasa_ok == "ok",
    "hy2SubUrl": hy2_sub_url, "hy2SubPort": int(hy2_sub_port),
    "hy2SubOk": hy2_sub_ok == "ok",
    "sshKeyOk": ssh_key_ok == "ok", "sshPwClosed": ssh_pw_closed == "ok",
    "sshKeys": int(ssh_key_cnt),
}))
PYEOF
log "部署完成"
