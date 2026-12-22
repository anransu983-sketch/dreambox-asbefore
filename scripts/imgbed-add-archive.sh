#!/bin/bash
# 图床加压缩包支持：zip / 7z / rar / tar / gz / tgz / bz2 / xz / zst，≤500MB
# （超过 80MB 自动走现有的分片上传，和视频/APK 同一档）
#
# 前提：线上 img.suanran9527.com 已是带指纹登录 + 视频/APK + 分片的新版，
#       后端 /opt/imgbed/app.py、前端 /var/www/img/index.html。
# 本脚本只做增量补丁：先备份 -> 改前端 -> 改后端 -> 重启 -> 真传一个 zip 自测，
# 任何一步失败自动回滚到备份，不会把图床改坏。
#
# 注意：不要重跑仓库里的 imgbed-install.sh，那是只收图片的旧版，
#       重跑会覆盖掉指纹/视频/APK/分片这些线上新功能。
#
# 用法（英国 9929 那台机，root 下）：
#   curl -sSL https://raw.githubusercontent.com/anransu983-sketch/dreambox-asbefore/main/scripts/imgbed-add-archive.sh | sudo bash
# 重跑安全：已经支持压缩包时只做自测，不重复改。
set -u

DOMAIN="img.suanran9527.com"
APP_PY="/opt/imgbed/app.py"
INDEX="/var/www/img/index.html"
NGINX_SITE="/etc/nginx/sites-available/imgbed"
STORE="/var/www/img"
TOKEN_FILE="/opt/imgbed/token"
TS="$(date +%Y%m%d-%H%M%S)"
BACKUP="/opt/imgbed/backup-archive-$TS"

say() { echo "[图床+压缩包] $*"; }
fail() { echo "[图床+压缩包] 失败：$*" >&2; }

[ "$(id -u)" = "0" ] || { fail "请用 root 跑（sudo bash）"; exit 1; }
for f in "$APP_PY" "$INDEX" "$TOKEN_FILE"; do
  [ -f "$f" ] || { fail "找不到 $f，这台机上不是预期的图床部署，先停"; exit 1; }
done

# ---------- 备份 ----------
mkdir -p "$BACKUP"
cp -a "$APP_PY" "$BACKUP/app.py"
cp -a "$INDEX" "$BACKUP/index.html"
[ -f "$NGINX_SITE" ] && cp -a "$NGINX_SITE" "$BACKUP/nginx-imgbed"
say "已备份到 $BACKUP"

rollback() {
  fail "$1，正在回滚……"
  cp -a "$BACKUP/app.py" "$APP_PY"
  cp -a "$BACKUP/index.html" "$INDEX"
  if [ -f "$BACKUP/nginx-imgbed" ] && [ -f "$NGINX_SITE" ]; then
    cp -a "$BACKUP/nginx-imgbed" "$NGINX_SITE"
    nginx -t >/dev/null 2>&1 && systemctl reload nginx >/dev/null 2>&1
  fi
  systemctl restart imgbed >/dev/null 2>&1
  sleep 2
  if curl -s --max-time 5 http://127.0.0.1:17235/health | grep -q ok; then
    say "已回滚，图床恢复原样（/health 正常）。把上面的输出发我，我看是哪一步对不上再改脚本。"
  else
    fail "回滚后 /health 也不通，看日志：journalctl -u imgbed -n 50"
  fi
  exit 1
}

# ---------- 打补丁（前端精确替换 + 后端按 apk 同档扩展） ----------
python3 - "$APP_PY" "$INDEX" <<'PYEOF'
import ast, re, sys

app_py, index_html = sys.argv[1], sys.argv[2]
ARCH = ['zip', '7z', 'rar', 'tar', 'gz', 'tgz', 'bz2', 'xz', 'zst']
ARCH_JS = r'zip|7z|rar|tar|gz|tgz|bz2|xz|zst'

def die(msg):
    print('[补丁] ' + msg, file=sys.stderr)
    sys.exit(1)

# ===== 前端：按线上现版原文精确替换，对不上就停（不盲改） =====
html = open(index_html, encoding='utf-8').read()
if 'isArchiveUrl' in html:
    print('[补丁] 前端已经支持压缩包，跳过前端修改。')
else:
    reps = [
        ('<h2>上传图片 / 视频</h2>',
         '<h2>上传图片 / 视频 / 压缩包</h2>'),
        ('<div class="dz-title">拖拽图片或视频到这里，或点击选择文件</div>',
         '<div class="dz-title">拖拽图片、视频或压缩包到这里，或点击选择文件</div>'),
        ('支持 png / jpg / gif / webp / mp4 / webm / mov / apk · 图片 ≤ 20MB，视频和 APK ≤ 500MB（大文件自动分片）',
         '支持 png / jpg / gif / webp / mp4 / webm / mov / apk / zip / 7z / rar / tar / gz · 图片 ≤ 20MB，视频、APK 和压缩包 ≤ 500MB（大文件自动分片）'),
        ('accept="image/png,image/jpeg,image/gif,image/webp,video/mp4,video/webm,video/quicktime,.mp4,.webm,.mov,.m4v,application/vnd.android.package-archive,.apk"',
         'accept="image/png,image/jpeg,image/gif,image/webp,video/mp4,video/webm,video/quicktime,.mp4,.webm,.mov,.m4v,application/vnd.android.package-archive,.apk,application/zip,application/x-7z-compressed,application/vnd.rar,application/x-tar,application/gzip,.zip,.7z,.rar,.tar,.gz,.tgz,.bz2,.xz,.zst"'),
        ('点图片放大、视频卡片上直接播放、点 APK 卡片下载，点复制按上面选的格式复制。视频和 APK 的直链发给别人，点开就能播/下载。',
         '点图片放大、视频卡片上直接播放、点 APK / 压缩包卡片下载，点复制按上面选的格式复制。视频、APK 和压缩包的直链发给别人，点开就能播/下载。'),
        ('上传需要 token，图片、视频和 APK 公开可见，有链接就能看。',
         '上传需要 token，图片、视频、APK 和压缩包公开可见，有链接就能看。'),
        ("function isVideoUrl(u){ return /\\.(mp4|webm|mov|m4v)$/i.test(u); }",
         "function isVideoUrl(u){ return /\\.(mp4|webm|mov|m4v)$/i.test(u); }\n"
         "function isArchiveUrl(u){ return /\\.(" + ARCH_JS + r")$/i.test(u); }"),
        ('  if(isApkUrl(it.url)){',
         '  if(isApkUrl(it.url) || isArchiveUrl(it.url)){'),
        (r"    if(/\.apk$/i.test(it.url)){",
         r"    if(/\.apk$/i.test(it.url) || isArchiveUrl(it.url)){"),
        ("      tile.textContent = 'APK';",
         "      tile.textContent = (it.url.split('.').pop() || '文件').toUpperCase();"),
        ("    var isVideo = /^(mp4|webm|mov|m4v)$/.test(ext);",
         "    var isVideo = /^(mp4|webm|mov|m4v)$/.test(ext);\n"
         "    var isArchive = /^(" + ARCH_JS + ")$/.test(ext);"),
        ('    var okType = isApk || isVideo || /^image\\/(png|jpe?g|gif|webp)$/.test(f.type);',
         '    var okType = isApk || isVideo || isArchive || /^image\\/(png|jpe?g|gif|webp)$/.test(f.type);'),
        ('    var limit = (isApk || isVideo) ? 500*1024*1024 : 20*1024*1024;',
         '    var limit = (isApk || isVideo || isArchive) ? 500*1024*1024 : 20*1024*1024;'),
        ("只收 png / jpg / gif / webp / mp4 / webm / mov / apk', 'err'); toast('“' + f.name + '”格式不对，只收图片、视频和 apk')",
         "只收 png / jpg / gif / webp / mp4 / webm / mov / apk / zip / 7z / rar / tar / gz', 'err'); toast('“' + f.name + '”格式不对，只收图片、视频、apk 和压缩包')"),
        ("超过' + (isApk ? ' APK 500MB' : (isVideo ? '视频 500MB' : '图片 20MB')) + '上限'",
         "超过' + (isApk ? ' APK 500MB' : (isVideo ? '视频 500MB' : (isArchive ? '压缩包 500MB' : '图片 20MB'))) + '上限'"),
        ('    if(isApk){\n      thumb = document.createElement(\'div\');',
         '    if(isApk || isArchive){\n      thumb = document.createElement(\'div\');'),
        ("      thumb.textContent = 'APK';",
         "      thumb.textContent = ext.toUpperCase();"),
        ("    var it = {url: j.url, markdown: j.markdown, name: f.name, size: (f.size/1024/1024).toFixed(2) + ' MB'};\n"
         "    saveHistory(it);\n"
         "    if($('autoCopy').checked) copyText(j.markdown, '已传好，Markdown 已自动复制');",
         "    var md = isArchiveUrl(j.url) ? '[' + f.name + '](' + j.url + ')' : j.markdown;\n"
         "    var it = {url: j.url, markdown: md, name: f.name, size: (f.size/1024/1024).toFixed(2) + ' MB'};\n"
         "    saveHistory(it);\n"
         "    if($('autoCopy').checked) copyText(md, '已传好，Markdown 已自动复制');"),
    ]
    for old, new in reps:
        if old not in html:
            die('前端原文对不上，没改任何文件。找不到这一段：' + old[:80])
        html = html.replace(old, new, 1)
    print('[补丁] 前端补丁已备好（等后端确认能改再一起写入）。')

# ===== 后端：把压缩包扩展名并入所有含 apk 的类型集合/限额表 =====
# 思路：压缩包和 APK 同档（能传、500MB、下载型链接），凡是后端按 apk 放行的地方都加上压缩包。
src = open(app_py, encoding='utf-8').read()
if "'zip'" in src or '"zip"' in src:
    print('[补丁] 后端已经有 zip，跳过后端修改。')
    if 'isArchiveUrl' not in open(index_html, encoding='utf-8').read():
        open(index_html, 'w', encoding='utf-8').write(html)
        print('[补丁] 前端已写入。')
    sys.exit(0)

MIME = {'zip': 'application/zip', '7z': 'application/x-7z-compressed',
        'rar': 'application/vnd.rar', 'tar': 'application/x-tar',
        'gz': 'application/gzip', 'tgz': 'application/gzip',
        'bz2': 'application/x-bzip2', 'xz': 'application/x-xz',
        'zst': 'application/zstd'}
patched = 0

# 1) 含 'apk' 的集合/列表/元组/字典字面量
coll_re = re.compile(r"[\{\[\(][^\{\}\[\]\(\)]*?['\"]apk['\"][^\{\}\[\]\(\)]*?[\}\]\)]", re.S)
out, last = [], 0
for m in coll_re.finditer(src):
    seg = m.group(0)
    add = [e for e in ARCH if ("'%s'" % e) not in seg and ('"%s"' % e) not in seg]
    if not add:
        continue
    if ':' in seg:
        # 字典：只处理限额表（apk 的值是数字/表达式）或 MIME 表（值是 application/...）
        vm = re.search(r"['\"]apk['\"]\s*:\s*([^,}\n]+)", seg)
        if not vm:
            continue
        val = vm.group(1).strip()
        if 'application/' in val:
            ins = ''.join(", '%s': '%s'" % (e, MIME[e]) for e in add)
        elif re.search(r'\d', val):
            ins = ''.join(", '%s': %s" % (e, val) for e in add)
        else:
            continue
    else:
        ins = ''.join(", '%s'" % e for e in add)
    # 插到闭合括号前（去掉已有的尾逗号再补，避免 ,,）
    body, close = seg[:-1].rstrip(), seg[-1]
    if body.endswith(','):
        body = body[:-1]
    out.append(src[last:m.start()])
    out.append(body + ins + close)
    last = m.end()
    patched += 1
out.append(src[last:])
src = ''.join(out)

# 2) ext == 'apk' / ext != 'apk' / 'apk' == ext（MIME 判断行除外）
arch_tuple = "('apk', " + ', '.join("'%s'" % e for e in ARCH) + ')'
lines = src.split('\n')
for i, line in enumerate(lines):
    if re.search(r'content[-_ ]?type|mime|ctype', line, re.I):
        continue
    new = re.sub(r"(\b\w*ext\w*)\s*==\s*(['\"])apk\2", r"\1 in " + arch_tuple, line)
    new = re.sub(r"(\b\w*ext\w*)\s*!=\s*(['\"])apk\2", r"\1 not in " + arch_tuple, new)
    new = re.sub(r"(['\"])apk\1\s*==\s*(\b\w*ext\w*)", r"\2 in " + arch_tuple, new)
    new = re.sub(r"(['\"])apk\1\s*!=\s*(\b\w*ext\w*)", r"\2 not in " + arch_tuple, new)
    new = re.sub(r"\.endswith\((['\"])\.apk\1\)",
                 ".endswith(('.apk', " + ', '.join("'.%s'" % e for e in ARCH) + '))', new)
    if new != line:
        lines[i] = new
        patched += 1
src = '\n'.join(lines)

# 3) 含 apk+图片/视频的扩展名字符串常量（如 ALLOWED = "png jpg ... apk"）
def str_repl(m):
    q, body = m.group(1), m.group(2)
    if 'apk' not in body or not re.search(r'\b(png|mp4)\b', body):
        return m.group(0)
    sep = ',' if ',' in body else ' '
    missing = [e for e in ARCH if not re.search(r'\b%s\b' % e, body)]
    if not missing:
        return m.group(0)
    return q + body.rstrip(' ,') + sep + sep.join(missing) + q
src2 = re.sub(r"(['\"])([^'\"]{0,200})\1", str_repl, src)
if src2 != src:
    patched += 1
    src = src2

if patched == 0:
    print('[补丁] 后端没找到能下手的地方（没有含 apk 的类型集合/判断），没改后端。', file=sys.stderr)
    print('[补丁] 后端相关行如下（已隐去 token/passkey 行），把这段发我就能对症改：', file=sys.stderr)
    for line in src.split('\n'):
        if re.search(r'apk|mp4|ALLOWED|EXT|ext\b', line) and not re.search(
                r'token|secret|passkey|credential|password', line, re.I):
            print('    ' + line.strip()[:200], file=sys.stderr)
    sys.exit(1)

try:
    ast.parse(src)
except SyntaxError as e:
    die('改完后端语法不对（%s），没写入。' % e)
open(app_py, 'w', encoding='utf-8').write(src)
if 'isArchiveUrl' not in open(index_html, encoding='utf-8').read():
    open(index_html, 'w', encoding='utf-8').write(html)
print('[补丁] 前后端已写入：压缩包和 APK 同档放行（类型 + 500MB 限额，卡片/Markdown 按下载文件处理）。')
PYEOF
[ $? -eq 0 ] || rollback "补丁没打上"

python3 -m py_compile "$APP_PY" || rollback "后端语法检查没过"

# ---------- nginx：直传上限至少 100m（分片每片 50MB、直传到 80MB 都要过它） ----------
if [ -f "$NGINX_SITE" ]; then
  CUR="$(grep -o 'client_max_body_size[[:space:]]*[0-9]*[mM]' "$NGINX_SITE" | grep -o '[0-9]*' | sort -n | head -1)"
  if [ -n "$CUR" ] && [ "$CUR" -lt 100 ]; then
    sed -i -E 's/client_max_body_size[[:space:]]*[0-9]+[mM]/client_max_body_size 100m/g' "$NGINX_SITE"
    if nginx -t >/dev/null 2>&1; then
      systemctl reload nginx && say "nginx 上传上限已提到 100m（原 ${CUR}m）。"
    else
      rollback "nginx 配置改完校验没过"
    fi
  else
    say "nginx 上传上限够用（${CUR:-未设}m），不动。"
  fi
fi

# ---------- 重启 + 自测：真传 zip，传不通就回滚 ----------
systemctl restart imgbed
sleep 2
curl -s --max-time 5 http://127.0.0.1:17235/health | grep -q ok \
  || rollback "重启后 /health 不通"

TOKEN="$(cat "$TOKEN_FILE")"
TEST_ZIP="/tmp/imgbed-archive-test.zip"
python3 - "$TEST_ZIP" <<'PYEOF'
import os, sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_STORED) as z:
    z.writestr('hello.txt', 'imgbed archive test\n')
PYEOF

upload_and_check() {
  # $1=文件 $2=上传地址 $3=说明；成功打印 URL，失败返回非零
  local resp url code
  resp="$(curl -s --max-time 120 -F "file=@$1" -F "token=$TOKEN" "$2")"
  url="$(printf '%s' "$resp" | python3 -c "import json,sys; print(json.load(sys.stdin).get('url',''))" 2>/dev/null)"
  if [ -z "$url" ]; then
    echo "  $3：上传被拒，服务器回：$(printf '%s' "$resp" | head -c 200)" >&2
    return 1
  fi
  case "$url" in
    *.zip) ;;
    *) echo "  $3：传上去了但直链不是 .zip 结尾：$url" >&2; return 1 ;;
  esac
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$url")"
  if [ "$code" != "200" ]; then
    echo "  $3：直链下载回 $code：$url" >&2
    return 1
  fi
  rm -f "$STORE/${url#https://$DOMAIN/}"
  echo "  $3：OK（$url，测试文件已删）"
}

say "自测 1/3：小 zip 走域名真传（过 Cloudflare + nginx + 后端）……"
upload_and_check "$TEST_ZIP" "https://$DOMAIN/upload" "小 zip" \
  || rollback "小 zip 自测没过"

say "自测 2/3：21MB zip 走本机后端（验证不是图片的 20MB 档）……"
python3 - "$TEST_ZIP" <<'PYEOF'
import os, sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_STORED) as z:
    z.writestr('big.bin', os.urandom(21 * 1024 * 1024))
PYEOF
upload_and_check "$TEST_ZIP" "http://127.0.0.1:17235/upload" "21MB zip" \
  || rollback "21MB zip 自测没过（后端限额可能还卡在 20MB）"

say "自测 3/3：分片接口收 zip（>80MB 的大包靠它；这项失败不回滚，只提醒）……"
python3 - "$TEST_ZIP" <<'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_STORED) as z:
    z.writestr('chunk.txt', 'chunk test\n' * 1000)
PYEOF
CHUNK_UID="archtest$(date +%s)"
split -b 4096 -d "$TEST_ZIP" /tmp/imgbed-chunk-
TOTAL="$(ls /tmp/imgbed-chunk-* | wc -l)"
IDX=0; CHUNK_OK=1; CHUNK_RESP=""
for part in /tmp/imgbed-chunk-*; do
  CHUNK_RESP="$(curl -s --max-time 60 -F "file=@$part;filename=chunk" -F "token=$TOKEN" \
    -F "upload_id=$CHUNK_UID" -F "index=$IDX" -F "total=$TOTAL" \
    -F "filename=imgbed-archive-test.zip" "http://127.0.0.1:17235/upload_chunk")"
  IDX=$((IDX + 1))
done
CHUNK_URL="$(printf '%s' "$CHUNK_RESP" | python3 -c "import json,sys; print(json.load(sys.stdin).get('url',''))" 2>/dev/null)"
if [ -n "$CHUNK_URL" ]; then
  rm -f "$STORE/${CHUNK_URL#https://$DOMAIN/}"
  echo "  分片 zip：OK（测试文件已删）"
else
  CHUNK_OK=0
  echo "  分片 zip：没过，服务器回：$(printf '%s' "$CHUNK_RESP" | head -c 200)"
  echo "  影响：≤80MB 的压缩包直传没问题，>80MB 分片可能传不了。把这行发我再补。"
fi
rm -f /tmp/imgbed-chunk-* "$TEST_ZIP"

echo ""
echo "================ 图床能传压缩包了 ================"
echo "地址：https://$DOMAIN/（刷新页面，选 zip/7z/rar/tar/gz 就能传）"
echo "限额：压缩包 ≤500MB，超过 80MB 自动分片，和视频/APK 一样。"
echo "直链点开就是下载，复制出来的是 [文件名](直链) 这种 Markdown。"
echo "备份在 $BACKUP，想退回就把里面的 app.py / index.html 拷回去再重启 imgbed。"
[ "$CHUNK_OK" = "1" ] || echo "注意：上面分片自测没过，>80MB 的包先别传，等我补一版。"
echo "提醒：压缩包和图片一样公开可见，有直链就能下，私人源码包别往这传。"
echo "=================================================="
