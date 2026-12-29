#!/bin/bash
# ============================================================
# NodeForge 一键部署 · sing-box 引擎（无面板）
# 目标：全新机器 → sing-box + VLESS+Reality（主）/ Hysteria2 /
#       Shadowsocks 2022 入站，systemd 托管；客户端链接与配置
#       直接打印在部署终端里，复制即用。
# v20 起另起一个极简订阅服务（sub-service.sh）：只认 128 位随机
#       令牌路径、其余 404、不记日志，供梦盒远程导入/更新。
# 输入（环境变量）：NF_NODE_PORT / NF_SSH_PORT / NF_PUBLIC_HOST /
#       NF_NODE_NAME / NF_PROTOCOLS / NF_SUB_ID
# 输出：进度行 "== ..."；成功最后打印 "NF_RESULT {json}"；
#       失败打印 "NF_ERROR: ..." 并非零退出。
# 密钥落盘 /usr/local/etc/sing-box/nf-secrets.env（600），重跑复用。
# ============================================================
set -u
export DEBIAN_FRONTEND=noninteractive

# 固定版本（C-12）：不再查 latest，下载失败直接报错；
# 上游未提供可离线核实的 sha256，哈希未钉（见报告）。
SB_VER="1.14.4"
TSUBASA_VER="313.43"
SNI="www.microsoft.com"
NODE_PORT="${NF_NODE_PORT:-443}"
SSH_PORT="${NF_SSH_PORT:-22}"
SUB_ID="${NF_SUB_ID:-nf-node}"
PUBLIC_HOST="${NF_PUBLIC_HOST:-}"
NODE_NAME="${NF_NODE_NAME:-}"
PROTOCOLS="${NF_PROTOCOLS:-reality}"
has_proto() { case ",$PROTOCOLS," in *",$1,"*) return 0 ;; *) return 1 ;; esac }
# 端口先纯数字校验再进算术展开（C-31 同款）。
case "$NODE_PORT" in ''|*[!0-9]*) echo "NF_ERROR: 节点端口必须是纯数字" >&2; exit 1;; esac
case "$SSH_PORT" in ''|*[!0-9]*) echo "NF_ERROR: SSH 端口必须是纯数字" >&2; exit 1;; esac
[ "${#NODE_PORT}" -le 5 ] && [ "${#SSH_PORT}" -le 5 ] \
    || { echo "NF_ERROR: 端口位数不合法" >&2; exit 1; }
case "$SUB_ID" in *[!A-Za-z0-9_-]*) echo "NF_ERROR: 订阅 ID 只能用字母数字与 -_" >&2; exit 1;; esac
HY2_PORT=$((NODE_PORT + 1))
TUIC_PORT=$((NODE_PORT + 2))
SS_PORT=$((NODE_PORT + 3))
TSUBASA_PORT=$((NODE_PORT + 4))
TSUBASA_OK="fail"
TSUBASA_LINK=""
if [ "$NODE_PORT" -lt 1 ] || [ $((NODE_PORT + 4)) -gt 65535 ]; then
    echo "NF_ERROR: 节点端口不合法（多协议顺延需要主端口+4 不超过 65535）" >&2
    exit 1
fi

log() { echo "== $*"; }
fail() { echo "NF_ERROR: $*" >&2; exit 1; }

[ "$(id -u)" = "0" ] || fail "需要 root 执行"
[ -n "$PUBLIC_HOST" ] || fail "缺少服务器地址"

CFG_DIR="/usr/local/etc/sing-box"
CFG_FILE="$CFG_DIR/config.json"
SECRETS_FILE="$CFG_DIR/nf-secrets.env"
SB_BIN="/usr/local/bin/sing-box"
mkdir -p "$CFG_DIR"

# ── 0. 基础工具 ────────────────────────────────────────────
need_pkgs=""
command -v curl    >/dev/null 2>&1 || need_pkgs="$need_pkgs curl"
command -v openssl >/dev/null 2>&1 || need_pkgs="$need_pkgs openssl"
command -v python3 >/dev/null 2>&1 || need_pkgs="$need_pkgs python3"
if [ -n "$need_pkgs" ]; then
    log "安装基础工具：$need_pkgs"
    if command -v apt-get >/dev/null 2>&1; then
        APT_OPTS="-o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20 -o Acquire::Retries=1"
        apt-get update -qq $APT_OPTS || apt-get update -qq $APT_OPTS || fail "apt-get update 失败"
        apt-get install -y -qq $need_pkgs >/dev/null 2>&1 || fail "基础工具安装失败"
    elif command -v dnf >/dev/null 2>&1; then
        dnf install -y -q $need_pkgs >/dev/null || fail "基础工具安装失败"
    elif command -v yum >/dev/null 2>&1; then
        yum install -y -q $need_pkgs >/dev/null || fail "基础工具安装失败"
    else
        fail "不支持的系统（没有 apt/dnf/yum）"
    fi
fi
command -v systemctl >/dev/null 2>&1 || fail "没有 systemd，sing-box 引擎需要 systemd 发行版"

# ── 1. 安装 sing-box ───────────────────────────────────────
if [ -x "$SB_BIN" ]; then
    SB_VER="$("$SB_BIN" version 2>/dev/null | head -1 | awk '{print $3}')"
    log "sing-box 已安装（版本 ${SB_VER:-未知}），跳过安装"
else
    case "$(uname -m)" in
        x86_64|amd64) SB_ARCH="amd64" ;;
        aarch64|arm64) SB_ARCH="arm64" ;;
        *) fail "不支持的 CPU 架构：$(uname -m)" ;;
    esac
    log "下载 sing-box v$SB_VER（$SB_ARCH，固定版本）"
    # 下载/解压都在 mktemp 随机目录（C-14），不用可预测 /tmp 路径、不 rm -rf 固定路径。
    SB_WORK="$(mktemp -d)" || fail "创建临时目录失败"
    chmod 700 "$SB_WORK"
    curl -fLs --proto '=https' --tlsv1.2 --max-time 300 -o "$SB_WORK/sb.tgz" \
        "https://github.com/SagerNet/sing-box/releases/download/v$SB_VER/sing-box-$SB_VER-linux-$SB_ARCH.tar.gz" \
        || { rm -rf "$SB_WORK"; fail "sing-box 下载失败（检查服务器能否访问 GitHub）"; }
    tar -xzf "$SB_WORK/sb.tgz" -C "$SB_WORK" \
        || { rm -rf "$SB_WORK"; fail "sing-box 解压失败"; }
    [ -f "$SB_WORK/sing-box-$SB_VER-linux-$SB_ARCH/sing-box" ] \
        && [ ! -L "$SB_WORK/sing-box-$SB_VER-linux-$SB_ARCH/sing-box" ] \
        || { rm -rf "$SB_WORK"; fail "sing-box 解压内容不完整"; }
    install -m 755 "$SB_WORK/sing-box-$SB_VER-linux-$SB_ARCH/sing-box" "$SB_BIN" \
        || { rm -rf "$SB_WORK"; fail "sing-box 安装失败"; }
    case "$SB_WORK" in /tmp/tmp.*) [ ! -L "$SB_WORK" ] && rm -rf "$SB_WORK" ;; esac
    log "sing-box v$SB_VER 安装完成"
fi

# ── 2. 密钥（落盘复用） ────────────────────────────────────
UUID=""; REALITY_PRIV=""; REALITY_PUB=""; SHORT_ID=""; HY2_PASS=""; SS_KEY=""; TUIC_UUID=""; TUIC_PASS=""; TSUBASA_PASS=""
if [ -f "$SECRETS_FILE" ]; then . "$SECRETS_FILE" || true; fi
GEN_NEW=""
if [ -z "$UUID" ]; then UUID="$(cat /proc/sys/kernel/random/uuid)"; GEN_NEW=1; fi
if [ -z "$REALITY_PRIV" ] || [ -z "$REALITY_PUB" ]; then
    KP="$("$SB_BIN" generate reality-keypair)" || fail "生成 Reality 密钥失败"
    REALITY_PRIV="$(printf '%s' "$KP" | sed -n 's/.*PrivateKey:[[:space:]]*//p' | head -1)"
    REALITY_PUB="$(printf '%s' "$KP" | sed -n 's/.*PublicKey:[[:space:]]*//p' | head -1)"
    [ -n "$REALITY_PRIV" ] && [ -n "$REALITY_PUB" ] || fail "Reality 密钥解析失败"
    GEN_NEW=1
fi
if [ -z "$SHORT_ID" ]; then SHORT_ID="$(openssl rand -hex 8)"; GEN_NEW=1; fi
if has_proto hy2 && [ -z "$HY2_PASS" ]; then HY2_PASS="$(openssl rand -hex 12)"; GEN_NEW=1; fi
if has_proto ss && [ -z "$SS_KEY" ]; then SS_KEY="$(openssl rand -base64 32 | tr -d '\n')"; GEN_NEW=1; fi
if has_proto tuic && [ -z "$TUIC_UUID" ]; then TUIC_UUID="$(cat /proc/sys/kernel/random/uuid)"; GEN_NEW=1; fi
if has_proto tuic && [ -z "$TUIC_PASS" ]; then TUIC_PASS="$(openssl rand -hex 12)"; GEN_NEW=1; fi
if has_proto tsubasa && [ -z "$TSUBASA_PASS" ]; then TSUBASA_PASS="$(openssl rand -hex 16)"; GEN_NEW=1; fi
if [ -n "$GEN_NEW" ]; then
    umask 077
    SECRETS_TMP="$(mktemp "$CFG_DIR/.nf-secrets.XXXXXX")"
    { echo "UUID=$UUID"; echo "REALITY_PRIV=$REALITY_PRIV"; echo "REALITY_PUB=$REALITY_PUB"
      echo "SHORT_ID=$SHORT_ID"; echo "HY2_PASS=$HY2_PASS"; echo "SS_KEY=$SS_KEY"
      echo "TUIC_UUID=$TUIC_UUID"; echo "TUIC_PASS=$TUIC_PASS"
      echo "TSUBASA_PASS=$TSUBASA_PASS"
    } > "$SECRETS_TMP"
    chmod 600 "$SECRETS_TMP" 2>/dev/null || true
    mv -f "$SECRETS_TMP" "$SECRETS_FILE"
    log "密钥已就绪（重跑复用同一套）"
fi

# ── 3. Hy2/TUIC 自签证书（同一把，CN=$SNI，两协议共用） ──
HY2_CERT="$CFG_DIR/hy2-cert.pem"
HY2_KEY="$CFG_DIR/hy2-key.pem"
if { has_proto hy2 || has_proto tuic; } && [ ! -f "$HY2_CERT" ]; then
    openssl req -x509 -newkey rsa:2048 -keyout "$HY2_KEY" -out "$HY2_CERT" \
        -days 3650 -nodes -subj "/CN=$SNI" >/dev/null 2>&1 || fail "Hy2 证书生成失败"
    chmod 600 "$HY2_KEY" 2>/dev/null || true
    log "Hy2/TUIC 自签证书已生成"
fi

# ── 4. 写配置并校验 ────────────────────────────────────────
if [ -n "$NODE_NAME" ]; then VLESS_TAG="$NODE_NAME"; else VLESS_TAG="nf-vless"; fi
python3 - "$CFG_FILE" "$VLESS_TAG" "$SUB_ID" "$UUID" "$NODE_PORT" "$SNI" \
    "$REALITY_PRIV" "$SHORT_ID" "$PROTOCOLS" "$HY2_PORT" "$HY2_PASS" \
    "$HY2_CERT" "$HY2_KEY" "$SS_PORT" "$SS_KEY" \
    "$TUIC_PORT" "$TUIC_UUID" "$TUIC_PASS" <<'PYEOF'
import json, sys
(cfg, tag, user, uuid, port, sni, priv, sid, protos,
 hy2_port, hy2_pass, cert, key, ss_port, ss_key,
 tuic_port, tuic_uuid, tuic_pass) = sys.argv[1:19]
plist = [p for p in protos.split(",") if p]
inbounds = [{
    "type": "vless", "tag": tag, "listen": "::", "listen_port": int(port),
    "users": [{"name": user, "uuid": uuid, "flow": "xtls-rprx-vision"}],
    "tls": {"enabled": True, "server_name": sni,
            "reality": {"enabled": True,
                        "handshake": {"server": sni, "server_port": 443},
                        "private_key": priv, "short_id": [sid]}},
}]
if "hy2" in plist:
    inbounds.append({
        "type": "hysteria2", "tag": "nf-hy2", "listen": "::",
        "listen_port": int(hy2_port), "users": [{"password": hy2_pass}],
        "tls": {"enabled": True, "alpn": ["h3"],
                "certificate_path": cert, "key_path": key},
    })
if "ss" in plist:
    inbounds.append({
        "type": "shadowsocks", "tag": "nf-ss", "listen": "::",
        "listen_port": int(ss_port),
        "method": "2022-blake3-aes-256-gcm", "password": ss_key,
    })
if "tuic" in plist:
    tuic_tag = tag + " TUIC" if tag != "nf-vless" else "nf-tuic"
    inbounds.append({
        "type": "tuic", "tag": tuic_tag, "listen": "::",
        "listen_port": int(tuic_port),
        "users": [{"uuid": tuic_uuid, "password": tuic_pass}],
        "congestion_control": "bbr",
        "tls": {"enabled": True, "server_name": sni, "alpn": ["h3"],
                "certificate_path": cert, "key_path": key},
    })
conf = {"log": {"level": "warn"},
        "inbounds": inbounds,
        "outbounds": [{"type": "direct", "tag": "direct"}],
        "route": {"final": "direct"}}
with open(cfg, "w") as f:
    json.dump(conf, f, indent=2)
PYEOF
[ -f "$CFG_FILE" ] || fail "配置生成失败"
"$SB_BIN" check -c "$CFG_FILE" || fail "sing-box 配置校验不通过"
log "配置校验通过（协议：$PROTOCOLS）"

# ── 5. systemd 托管 ────────────────────────────────────────
cat > /etc/systemd/system/sing-box.service <<'UNITEOF'
[Unit]
Description=sing-box (NodeForge)
After=network.target nss-lookup.target

[Service]
User=root
ExecStart=/usr/local/bin/sing-box run -c /usr/local/etc/sing-box/config.json
Restart=on-failure
RestartSec=3
LimitNOFILE=1048576

[Install]
WantedBy=multi-user.target
UNITEOF
systemctl daemon-reload || fail "systemd 重载失败"
systemctl enable sing-box >/dev/null 2>&1 || true
systemctl restart sing-box || fail "sing-box 启动失败"
sleep 1
if ! systemctl is-active --quiet sing-box; then
    journalctl -u sing-box -n 15 --no-pager 2>/dev/null | tail -15
    fail "sing-box 服务未运行（上面是最近日志，常见原因：端口被别的程序占用）"
fi
log "sing-box 服务已运行"

# ── 5.5 Tsubasa 独立服务（可选协议，抗丢包多路 UDP 隧道，坏了不影响主节点） ──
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
                TSB_WORK="$(mktemp -d)" || TSB_WORK=""
                if [ -n "$TSB_WORK" ]; then
                    chmod 700 "$TSB_WORK"
                    TSB_TGZ="$TSB_WORK/tsubasa.tgz"
                    TSB_URL="https://github.com/AFK-in-RL/tsubasa/releases/download/v${TSUBASA_VER}/tsubasa-${TSUBASA_VER}-linux-${TSB_ARCH}.tar.gz"
                    log "下载 tsubasa v${TSUBASA_VER}（${TSB_ARCH}，钉 SHA-256）"
                    if curl -fLs --proto '=https' --tlsv1.2 --max-time 240 -o "$TSB_TGZ" "$TSB_URL" \
                        && [ -s "$TSB_TGZ" ] \
                        && [ "$(sha256sum "$TSB_TGZ" | awk '{print $1}')" = "$TSB_SHA" ] \
                        && tar -xzf "$TSB_TGZ" -C "$TSB_WORK"; then
                        TSB_EXTRACTED="$(find "$TSB_WORK" -maxdepth 2 -type f -name tsubasa-tun ! -type l | head -1)"
                        if [ -n "$TSB_EXTRACTED" ]; then
                            install -m 755 "$TSB_EXTRACTED" "$TSB_BIN" || true
                        else
                            log "Tsubasa 解压内容缺少 tsubasa-tun，跳过（主节点不受影响）"
                        fi
                    else
                        log "Tsubasa 下载或 SHA-256 校验失败，跳过（主节点不受影响）"
                    fi
                    case "$TSB_WORK" in /tmp/tmp.*) [ ! -L "$TSB_WORK" ] && rm -rf "$TSB_WORK" ;; esac
                fi
            fi
        fi
        if [ -x "$TSB_BIN" ]; then
            if [ -L /etc/tsubasa ]; then
                log "警告：/etc/tsubasa 是符号链接，跳过 Tsubasa（主节点不受影响）"
            else
                mkdir -p /etc/tsubasa && chmod 700 /etc/tsubasa
                # 隧道内网段：重跑沿用已有配置，否则挑一个未冲突的 10.9.<N>.1/24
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
                    if systemctl is-active --quiet tsubasa-tun 2>/dev/null; then
                        TSUBASA_OK="ok"
                        log "Tsubasa 已启动（:$TSUBASA_PORT/udp，网段 $TSB_TUN_ADDR）"
                    else
                        log "Tsubasa 未能启动（主节点不受影响，可 journalctl -u tsubasa-tun 查）"
                    fi
                else
                    log "Tsubasa 配置校验未通过，跳过启动（主节点不受影响）"
                fi
            fi
        fi
    fi
fi

# ── 6. 防火墙放行（只放节点端口；订阅端口在第 9 节单独放行） ──
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi 'status: active'; then
    ufw allow "$SSH_PORT"/tcp >/dev/null 2>&1 || true
    ufw allow "$NODE_PORT"/tcp >/dev/null 2>&1 || true
    if has_proto ss; then ufw allow "$SS_PORT"/tcp >/dev/null 2>&1 || true; ufw allow "$SS_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto hy2; then ufw allow "$HY2_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tuic; then ufw allow "$TUIC_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tsubasa; then ufw allow "$TSUBASA_PORT"/udp >/dev/null 2>&1 || true; fi
    log "ufw 已放行节点端口"
elif command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    firewall-cmd --permanent --add-port="$NODE_PORT"/tcp >/dev/null 2>&1 || true
    if has_proto ss; then firewall-cmd --permanent --add-port="$SS_PORT"/tcp >/dev/null 2>&1 || true; firewall-cmd --permanent --add-port="$SS_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto hy2; then firewall-cmd --permanent --add-port="$HY2_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tuic; then firewall-cmd --permanent --add-port="$TUIC_PORT"/udp >/dev/null 2>&1 || true; fi
    if has_proto tsubasa; then firewall-cmd --permanent --add-port="$TSUBASA_PORT"/udp >/dev/null 2>&1 || true; fi
    firewall-cmd --reload >/dev/null 2>&1 || true
    log "firewalld 已放行节点端口"
elif command -v iptables >/dev/null 2>&1; then
    iptables -C INPUT -p tcp --dport "$NODE_PORT" -j ACCEPT 2>/dev/null || \
        iptables -I INPUT -p tcp --dport "$NODE_PORT" -j ACCEPT 2>/dev/null || true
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
    log "iptables 已补放行节点端口"
fi

# ── 7. 监听自检 ────────────────────────────────────────────
port_listening() { # $1=port $2=tcp|udp
    if command -v ss >/dev/null 2>&1; then
        if [ "$2" = "udp" ]; then ss -uln 2>/dev/null | grep -q ":$1 "; else ss -tln 2>/dev/null | grep -q ":$1 "; fi
    else
        netstat -ln 2>/dev/null | grep -q ":$1 "
    fi
}
VERIFY="fail"
if port_listening "$NODE_PORT" tcp; then VERIFY="ok"; log "VLESS Reality 已监听 $NODE_PORT/tcp"; else log "警告：$NODE_PORT/tcp 未见监听"; fi
HY2_OK="fail"; SS_VERIFY="fail"; TUIC_OK="fail"
if has_proto hy2; then
    if port_listening "$HY2_PORT" udp; then HY2_OK="ok"; log "Hysteria2 已监听 $HY2_PORT/udp"; else log "警告：$HY2_PORT/udp 未见监听"; fi
fi
if has_proto ss; then
    if port_listening "$SS_PORT" tcp; then SS_VERIFY="ok"; log "SS 2022 已监听 $SS_PORT"; else log "警告：$SS_PORT 未见监听"; fi
fi
if has_proto tuic; then
    if port_listening "$TUIC_PORT" udp; then TUIC_OK="ok"; log "TUIC 已监听 $TUIC_PORT/udp"; else log "警告：$TUIC_PORT/udp 未见监听"; fi
fi
if has_proto tsubasa && [ "$TSUBASA_OK" = "ok" ]; then
    if port_listening "$TSUBASA_PORT" udp; then
        log "Tsubasa 已监听 $TSUBASA_PORT/udp"
    else
        TSUBASA_OK="fail"
        log "警告：$TSUBASA_PORT/udp 未见监听（Tsubasa 标记失败）"
    fi
fi

# ── 8. 客户端链接：直接打印在终端里（无网址） ──────────────
TSUBASA_PASS_FOR_OUT=""
if [ "$TSUBASA_OK" = "ok" ]; then TSUBASA_PASS_FOR_OUT="$TSUBASA_PASS"; fi
LINKS="$(python3 - "$PUBLIC_HOST" "$NODE_NAME" "$SUB_ID" "$UUID" "$NODE_PORT" \
    "$REALITY_PUB" "$SHORT_ID" "$SNI" "$PROTOCOLS" "$HY2_PASS" "$HY2_PORT" \
    "$SS_KEY" "$SS_PORT" "$TUIC_UUID" "$TUIC_PASS" "$TUIC_PORT" \
    "$TSUBASA_PASS_FOR_OUT" "$TSUBASA_PORT" <<'PYEOF'
import sys, base64
from urllib.parse import quote
(host, name, sub_id, uuid, port, pub, sid, sni, protos,
 hy2_pass, hy2_port, ss_key, ss_port,
 tuic_uuid, tuic_pass, tuic_port,
 tsubasa_pass, tsubasa_port) = sys.argv[1:19]
disp = name if name else sub_id
host_url = ("[" + host + "]") if (":" in host and not host.startswith("[")) else host
enc = quote(disp, safe="")
plist = [p for p in protos.split(",") if p]
out = []
out.append("vless://%s@%s:%s?security=reality&encryption=none&pbk=%s&fp=chrome&type=tcp&sni=%s&sid=%s&flow=xtls-rprx-vision#%s"
           % (uuid, host_url, port, pub, sni, sid, enc))
if "hy2" in plist:
    out.append("hysteria2://%s@%s:%s/?insecure=1&sni=%s#%s"
               % (hy2_pass, host_url, hy2_port, sni, enc))
if "ss" in plist:
    b64 = base64.urlsafe_b64encode(("2022-blake3-aes-256-gcm:" + ss_key).encode()).decode()
    out.append("ss://%s@%s:%s#%s" % (b64, host_url, ss_port, enc))
if "tuic" in plist:
    out.append("tuic://%s:%s@%s:%s?congestion_control=bbr&alpn=h3&sni=%s&udp_relay_mode=native&allow_insecure=1#%s%%20TUIC"
               % (tuic_uuid, tuic_pass, host_url, tuic_port, sni, enc))
if "tsubasa" in plist and tsubasa_pass:
    out.append("tsubasa://%s@%s:%s?transport=udp&obfs=tls&fec=1#%s%%20Tsubasa"
               % (quote(tsubasa_pass, safe=""), host_url, tsubasa_port, enc))
print("\n".join(out))
PYEOF
)"
VLESS_LINK="$(printf '%s' "$LINKS" | grep '^vless://' || true)"
HY2_LINK=""; SS_LINK=""
if has_proto hy2; then HY2_LINK="$(printf '%s' "$LINKS" | grep '^hysteria2://' || true)"; fi
if has_proto ss; then SS_LINK="$(printf '%s' "$LINKS" | grep '^ss://' || true)"; fi
TUIC_LINK=""
if has_proto tuic; then TUIC_LINK="$(printf '%s' "$LINKS" | grep '^tuic://' || true)"; fi
if has_proto tsubasa && [ "$TSUBASA_OK" = "ok" ]; then TSUBASA_LINK="$(printf '%s' "$LINKS" | grep '^tsubasa://' || true)"; fi
log "客户端配置（sing-box 无面板无订阅，下面就是全部配置，复制保存）"
printf '%s\n' "$LINKS"

# ── 9. 订阅服务（令牌路径，供梦盒远程导入） ────────────────
NF_SUB_URL=""; NF_SUB_PORT=0; NF_SUB_OK="fail"
RUN_DIR="$(cd "$(dirname "$0")" && pwd)"
if [ -f "$RUN_DIR/sub-service.sh" ]; then
    . "$RUN_DIR/sub-service.sh"
    nfsub_setup full "$RUN_DIR/template.yaml" "$UUID" "$REALITY_PUB" "$SHORT_ID" "$TUIC_UUID" "$TUIC_PASS" "$TUIC_PORT" "$TSUBASA_PASS_FOR_OUT" "$TSUBASA_PORT" || true
fi

# ── 10. SSH 公钥 / 关密码登录（可选，表单填了公钥才执行；可多行，一行一把全装） ──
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

# ── 11. 结果 ───────────────────────────────────────────────
python3 - "$UUID" "$REALITY_PUB" "$SHORT_ID" "$NODE_PORT" "$SNI" "$VLESS_LINK" \
    "$VERIFY" "$PROTOCOLS" "$SS_LINK" "$SS_PORT" "$SS_VERIFY" \
    "$HY2_LINK" "$HY2_PORT" "$HY2_OK" "$SB_VER" \
    "$NF_SUB_URL" "$NF_SUB_PORT" "$NF_SUB_OK" "$SSH_KEY_OK" "$SSH_PW_CLOSED" "$SSH_KEY_CNT" \
    "$TUIC_LINK" "$TUIC_PORT" "$TUIC_OK" \
    "$TSUBASA_LINK" "$TSUBASA_PORT" "$TSUBASA_OK" <<'PYEOF'
import json, sys
(uuid, pub, sid, node_port, sni, vless, verify, protocols,
 ss_link, ss_port, ss_verify, hy2_link, hy2_port, hy2_ok, sb_ver,
 sub_url, sub_port, sub_ok, ssh_key_ok, ssh_pw_closed, ssh_key_cnt,
 tuic_link, tuic_port, tuic_ok,
 tsubasa_link, tsubasa_port, tsubasa_ok) = sys.argv[1:28]
print("NF_RESULT " + json.dumps({
    "engine": "singbox", "sbVersion": sb_ver,
    "uuid": uuid, "publicKey": pub, "shortId": sid,
    "nodePort": int(node_port), "sni": sni, "vlessLink": vless,
    "verified": verify == "ok",
    "protocols": protocols, "ssLink": ss_link, "ssPort": int(ss_port),
    "ssVerified": ss_verify == "ok", "hy2Link": hy2_link,
    "tuicLink": tuic_link, "tuicPort": int(tuic_port),
    "tuicVerified": tuic_ok == "ok",
    "hy2Port": int(hy2_port), "hy2Ok": hy2_ok == "ok",
    "tsubasaLink": tsubasa_link, "tsubasaPort": int(tsubasa_port),
    "tsubasaOk": tsubasa_ok == "ok",
    "subUrl": sub_url, "subPort": int(sub_port), "subOk": sub_ok == "ok",
    "sshKeyOk": ssh_key_ok == "ok", "sshPwClosed": ssh_pw_closed == "ok",
    "sshKeys": int(ssh_key_cnt),
}))
PYEOF
log "部署完成"
