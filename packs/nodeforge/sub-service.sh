#!/bin/bash
# ============================================================
# NodeForge 订阅小服务（双引擎共用，被 deploy*.sh source 后调用）
# 作用：把一份 Clash YAML 放在随机令牌路径后用极简 HTTP 服务发出，
#       供梦盒远程导入/更新。隐私口径：
#       - 路径令牌 128 位随机（openssl rand -hex 16），落盘复用，只存
#         /usr/local/etc/nodeforge-sub/server.json（600，目录 700）
#       - 服务只认确切令牌路径（可带 .yaml 后缀），其余一律 404
#       - 不写访问日志（免令牌被记进 journal），响应禁缓存、noindex
#       - systemd 沙箱：NoNewPrivileges + ProtectSystem=strict + 空能力集
# 用法：nfsub_setup full <template> <uuid> <pub> <sid>   （sing-box）
#       nfsub_setup hy2only                             （s-ui，参数取全局变量）
# 结果变量：NF_SUB_URL / NF_SUB_PORT / NF_SUB_OK
# ============================================================

NFSUB_DIR="/usr/local/etc/nodeforge-sub"
NFSUB_CFG="$NFSUB_DIR/server.json"
NFSUB_YAML="$NFSUB_DIR/clash.yaml"
NFSUB_BIN="/usr/local/bin/nodeforge-sub.py"
NFSUB_UNIT="/etc/systemd/system/nodeforge-sub.service"

nfsub_port_busy() {
    if command -v ss >/dev/null 2>&1; then
        ss -tln 2>/dev/null | grep -q ":$1 "
    else
        netstat -tln 2>/dev/null | grep -q ":$1 "
    fi
}

nfsub_write_files() {
    cat > "$NFSUB_BIN" <<'PYEOF'
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CFG = "/usr/local/etc/nodeforge-sub/server.json"
_cfg = json.load(open(CFG))
TOKEN = _cfg["token"]
FILE = _cfg["file"]
PORT = int(_cfg["port"])

class Handler(BaseHTTPRequestHandler):
    # 慢连接超时（C-29）：读请求行/头超过 10 秒即断，不被慢速连接占满线程。
    timeout = 10
    def log_message(self, *args):
        pass

    def _serve(self, head=False):
        path = self.path.split("?", 1)[0].split("#", 1)[0]
        if path not in ("/" + TOKEN, "/" + TOKEN + ".yaml"):
            body = b"not found"
            self.send_response(404)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if not head:
                self.wfile.write(body)
            return
        try:
            with open(FILE, "rb") as f:
                data = f.read()
        except OSError:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/yaml; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Robots-Tag", "noindex, nofollow")
        self.end_headers()
        if not head:
            self.wfile.write(data)

    def do_GET(self):
        self._serve(False)

    def do_HEAD(self):
        self._serve(True)

    def do_POST(self):
        self._serve(True)

    def do_PUT(self):
        self._serve(True)

    def do_DELETE(self):
        self._serve(True)

class Server(ThreadingHTTPServer):
    daemon_threads = True
    # 并发上限：最多 32 个连接同时处理，其余排队/拒绝，防连接洪泛耗线程。
    _sem = threading.BoundedSemaphore(32)

    def process_request(self, request, client_address):
        if not self._sem.acquire(blocking=False):
            try:
                request.close()
            except OSError:
                pass
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self._sem.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._sem.release()

Server(("0.0.0.0", PORT), Handler).serve_forever()
PYEOF
    chmod 755 "$NFSUB_BIN"
    # 非 root 运行（C-29）：专用系统用户 nodeforge-sub（setup 里创建并给
    # 目录/文件组读权限）；创建失败才退回 root + 沙箱。订阅端口可能 <1024
    # （节点端口+5），非 root 靠 CAP_NET_BIND_SERVICE 绑低端口。
    local nfsub_user="${NFSUB_USER:-root}" nfsub_caps=""
    if [ "$nfsub_user" != "root" ]; then
        nfsub_caps="AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE"
    else
        nfsub_caps="CapabilityBoundingSet="
    fi
    cat > "$NFSUB_UNIT" <<UNITEOF
[Unit]
Description=NodeForge subscription file server (token path only)
After=network.target

[Service]
ExecStart=/usr/bin/python3 /usr/local/bin/nodeforge-sub.py
Restart=on-failure
RestartSec=3
User=$nfsub_user
NoNewPrivileges=true
PrivateTmp=true
PrivateDevices=true
ProtectHome=true
ProtectSystem=strict
ReadOnlyPaths=/usr/local/etc/nodeforge-sub
$nfsub_caps

[Install]
WantedBy=multi-user.target
UNITEOF
}

nfsub_render_full() { # $1=template $2=uuid $3=pub $4=sid $5=tuic_uuid $6=tuic_pass $7=tuic_port [$8=tsubasa_pass $9=tsubasa_port]
    python3 - "$1" "$NFSUB_YAML" "$PUBLIC_HOST" "$NODE_PORT" "$2" "$3" "$4" \
        "$SNI" "$NODE_NAME" "$SUB_ID" "$PROTOCOLS" "$HY2_PASS" "$HY2_PORT" \
        "$SS_KEY" "$SS_PORT" "$5" "$6" "$7" "${8:-}" "${9:-0}" <<'PYEOF'
import json, sys
(tpl_path, out_path, host, node_port, uuid, pub, sid, sni,
 name, sub_id, protos, hy2_pass, hy2_port, ss_key, ss_port,
 tuic_uuid, tuic_pass, tuic_port, tsubasa_pass, tsubasa_port) = sys.argv[1:21]
with open(tpl_path) as f:
    yaml = f.read()
disp = name if name else sub_id
# 一切外部值 json.dumps 双引号转义（C-22）：节点名/server 含换行或 ": "
# 也注入不了 YAML 键。端口强制 int。
q = lambda s: json.dumps(s, ensure_ascii=False)
yaml = (yaml.replace("{{NODE_NAME}}", q(disp))
            .replace("{{SERVER}}", q(host))
            .replace("{{PORT}}", str(int(node_port)))
            .replace("{{UUID}}", q(uuid))
            .replace("{{PUBLIC_KEY}}", q(pub))
            .replace("{{SHORT_ID}}", q(sid)))
plist = [p for p in protos.split(",") if p]
extras = []
if "hy2" in plist:
    extras.append((disp + " Hy2",
                   "- name: %s\n  type: hysteria2\n  server: %s\n  port: %s\n  password: %s\n  sni: %s\n  skip-cert-verify: true"
                   % (q(disp + " Hy2"), q(host), int(hy2_port), q(hy2_pass), q(sni))))
if "ss" in plist:
    extras.append((disp + " SS",
                   "- name: %s\n  type: ss\n  server: %s\n  port: %s\n  cipher: 2022-blake3-aes-256-gcm\n  password: %s\n  udp: true"
                   % (q(disp + " SS"), q(host), int(ss_port), q(ss_key))))
if "tuic" in plist:
    extras.append((disp + " TUIC",
                   "- name: %s\n  type: tuic\n  server: %s\n  port: %s\n  uuid: %s\n  password: %s\n  sni: %s\n  alpn: [h3]\n  congestion-controller: bbr\n  udp-relay-mode: native\n  skip-cert-verify: true\n  udp: true"
                   % (q(disp + " TUIC"), q(host), int(tuic_port), q(tuic_uuid), q(tuic_pass), q(sni))))
if "tsubasa" in plist and tsubasa_pass and int(tsubasa_port or 0) > 0:
    extras.append((disp + " Tsubasa",
                   "- name: %s\n  type: tsubasa\n  server: %s\n  port: %s\n  password: %s\n  udp: true\n  paths: 4\n  mtu: 1452\n  fec: true\n  obfs: true\n  obfs-prefix: tls"
                   % (q(disp + " Tsubasa"), q(host), int(tsubasa_port), q(tsubasa_pass))))
if extras:
    block = "\n".join(lines for _, lines in extras)
    yaml = yaml.replace("\nproxy-groups:", "\n" + block + "\nproxy-groups:", 1)
    names = [n for n, _ in extras]
    for anchor in ("  - " + q(disp) + "\n  - Auto",
                   "  tolerance: 50\n  proxies:\n  - " + q(disp)):
        idx = yaml.find(anchor)
        if idx >= 0:
            ins = "".join("\n  - " + q(n) for n in names)
            yaml = yaml[:idx + len(anchor)] + ins + yaml[idx + len(anchor):]
with open(out_path, "w") as f:
    f.write(yaml)
PYEOF
}

nfsub_render_hy2only() {
    python3 - "$NFSUB_YAML" "$PUBLIC_HOST" "$HY2_PORT" "$HY2_PASS" "$SNI" \
        "$NODE_NAME" "$SUB_ID" <<'PYEOF'
import json, sys
(out_path, host, hy2_port, hy2_pass, sni, name, sub_id) = sys.argv[1:8]
disp = (name if name else sub_id) + " Hy2"
q = lambda s: json.dumps(s, ensure_ascii=False)
lines = [
    "mixed-port: 7890",
    "mode: rule",
    "log-level: info",
    "proxies:",
    "- name: " + q(disp),
    "  type: hysteria2",
    "  server: " + q(host),
    "  port: " + str(int(hy2_port)),
    "  password: " + q(hy2_pass),
    "  sni: " + q(sni),
    "  skip-cert-verify: true",
    "proxy-groups:",
    "- name: Proxy",
    "  type: select",
    "  proxies:",
    "  - " + q(disp),
    "rules:",
    "- MATCH,Proxy",
    "",
]
with open(out_path, "w") as f:
    f.write("\n".join(lines))
PYEOF
}

nfsub_setup() {
    NF_SUB_URL=""; NF_SUB_PORT=0; NF_SUB_OK="fail"
    local mode="$1"
    # 拒符号链接目录：令牌/YAML 不写进被掉包的路径。
    if [ -L "$NFSUB_DIR" ]; then
        log "订阅目录是符号链接，跳过订阅服务（节点不受影响）"
        return 0
    fi
    mkdir -p "$NFSUB_DIR"
    [ -L "$NFSUB_DIR" ] && return 0
    chmod 700 "$NFSUB_DIR" 2>/dev/null || true
    # 非 root 运行用户（C-29）：建专用系统用户，失败退回 root+沙箱并明说。
    NFSUB_USER="root"
    if id nodeforge-sub >/dev/null 2>&1 \
        || useradd --system --no-create-home --shell /usr/sbin/nologin nodeforge-sub >/dev/null 2>&1 \
        || useradd --system --no-create-home --shell /sbin/nologin nodeforge-sub >/dev/null 2>&1; then
        NFSUB_USER="nodeforge-sub"
    else
        log "订阅服务专用用户创建失败，退回 root 运行（沙箱仍在）"
    fi
    local token="" port=""
    if [ -f "$NFSUB_CFG" ]; then
        token="$(python3 -c 'import json;print(json.load(open("/usr/local/etc/nodeforge-sub/server.json")).get("token",""))' 2>/dev/null || true)"
        port="$(python3 -c 'import json;print(json.load(open("/usr/local/etc/nodeforge-sub/server.json")).get("port",""))' 2>/dev/null || true)"
    fi
    if [ -z "$token" ]; then token="$(openssl rand -hex 16)" || return 0; fi
    if [ -z "$port" ]; then
        local cand=$((NODE_PORT + 5)) tries=0
        if [ "$cand" -gt 65535 ]; then cand=18096; fi
        while [ $tries -lt 8 ] && [ "$cand" -le 65535 ]; do
            if ! nfsub_port_busy "$cand"; then port="$cand"; break; fi
            cand=$((cand + 1)); tries=$((tries + 1))
        done
        [ -n "$port" ] || return 0
    fi
    if [ "$mode" = "full" ]; then
        [ -f "$2" ] || { log "订阅模板缺失，跳过订阅服务（本地导入仍可用）"; return 0; }
        nfsub_render_full "$2" "$3" "$4" "$5" "$6" "$7" "$8" "${9:-}" "${10:-0}" || return 0
    else
        nfsub_render_hy2only || return 0
    fi
    chmod 600 "$NFSUB_YAML" 2>/dev/null || true
    python3 - "$NFSUB_CFG" "$token" "$port" "$NFSUB_YAML" <<'PYEOF'
import json, os, sys
cfg = {"token": sys.argv[2], "port": int(sys.argv[3]), "file": sys.argv[4]}
tmp = sys.argv[1] + ".tmp"
with open(tmp, "w") as f:
    json.dump(cfg, f)
    f.flush()
    os.fsync(f.fileno())
os.rename(tmp, sys.argv[1])
PYEOF
    chmod 600 "$NFSUB_CFG" 2>/dev/null || true
    if [ "$NFSUB_USER" != "root" ]; then
        # 目录 root:组 750、文件 root:组 640：服务用户只读，别人读不到令牌。
        chgrp "$NFSUB_USER" "$NFSUB_DIR" "$NFSUB_CFG" "$NFSUB_YAML" 2>/dev/null || true
        chmod 750 "$NFSUB_DIR" 2>/dev/null || true
        chmod 640 "$NFSUB_CFG" "$NFSUB_YAML" 2>/dev/null || true
    fi
    nfsub_write_files
    systemctl daemon-reload >/dev/null 2>&1 || true
    systemctl enable nodeforge-sub >/dev/null 2>&1 || true
    systemctl restart nodeforge-sub >/dev/null 2>&1 || return 0
    sleep 1
    systemctl is-active --quiet nodeforge-sub || { log "订阅服务未启动（节点不受影响）"; return 0; }
    if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi 'status: active'; then
        ufw allow "$port"/tcp >/dev/null 2>&1 || true
    elif command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
        firewall-cmd --permanent --add-port="$port"/tcp >/dev/null 2>&1 || true
        firewall-cmd --reload >/dev/null 2>&1 || true
    fi
    local code_ok code_bad test_file
    test_file="$(mktemp)" || return 0
    code_ok="$(curl -s -o "$test_file" -w '%{http_code}' --max-time 8 "http://127.0.0.1:$port/$token" 2>/dev/null || true)"
    code_bad="$(curl -s -o /dev/null -w '%{http_code}' --max-time 8 "http://127.0.0.1:$port/" 2>/dev/null || true)"
    if [ "$code_ok" = "200" ] && [ "$code_bad" = "404" ] && grep -q 'proxies:' "$test_file" 2>/dev/null; then
        NF_SUB_PORT="$port"
        case "$PUBLIC_HOST" in *:*) NF_SUB_URL="http://[${PUBLIC_HOST}]:${port}/${token}" ;; *) NF_SUB_URL="http://${PUBLIC_HOST}:${port}/${token}" ;; esac
        NF_SUB_OK="ok"
        log "订阅服务就绪（端口 $port，令牌路径，错路径 404 已验）"
    else
        log "订阅服务自检未过（ok=$code_ok bad=$code_bad，节点不受影响）"
    fi
    rm -f "$test_file"
    return 0
}
