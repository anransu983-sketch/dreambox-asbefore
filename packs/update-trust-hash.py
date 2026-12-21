#!/usr/bin/env python3
"""把 CI 实算的功能包哈希回填进宿主信任表（审计 C-02）。

用法（在仓库根目录）：
    python3 packs/update-trust-hash.py <pack_id> <pack.zip>

从 zip 内 pack.json 读 build-pack.sh 注入的 dexSha256（对实算 dex
生成），并实算 zip 本身的 SHA-256，写回
core/src/core/pack/PackTrust.kt 对应条目的 dexSha256/zipSha256。
哈希只能由本脚本从实际产物生成，禁止手填。包 id/version 与信任表
不一致时报错退出，不写任何东西。
"""
import hashlib
import json
import pathlib
import re
import sys
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
TRUST = ROOT / "core/src/core/pack/PackTrust.kt"
HEX64 = re.compile(r"^[0-9a-f]{64}$")


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    pack_id, zip_path = sys.argv[1], pathlib.Path(sys.argv[2])
    if not zip_path.is_file():
        print(f"ERROR: 找不到 {zip_path}", file=sys.stderr)
        return 1

    with zipfile.ZipFile(zip_path) as zf:
        try:
            marker = json.loads(zf.read("pack.json").decode("utf-8"))
        except KeyError:
            print("ERROR: zip 内没有 pack.json", file=sys.stderr)
            return 1
        dex_sha = str(marker.get("dexSha256", "")).strip().lower()
        # 复算 zip 内 plugins.dex，确认 pack.json 里的 dexSha256 不是手填假值。
        try:
            dex_bytes = zf.read("plugins.dex")
        except KeyError:
            print("ERROR: zip 内没有 plugins.dex", file=sys.stderr)
            return 1
    actual_dex_sha = hashlib.sha256(dex_bytes).hexdigest()
    if not HEX64.match(dex_sha) or dex_sha != actual_dex_sha:
        print(
            f"ERROR: pack.json dexSha256 与实算不符（声明 {dex_sha}，实算 {actual_dex_sha}）",
            file=sys.stderr,
        )
        return 1
    if marker.get("id") != pack_id:
        print(f"ERROR: pack.json id={marker.get('id')} 与参数 {pack_id} 不符", file=sys.stderr)
        return 1

    zip_sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()

    text = TRUST.read_text(encoding="utf-8")
    entry = re.search(
        r'(id = "' + re.escape(pack_id) + r'",.*?version = "([^"]+)",.*?'
        r'dexSha256 = ")[0-9a-f]*(".*?zipSha256 = ")[0-9a-f]*(")',
        text,
        re.DOTALL,
    )
    if entry is None:
        print(f"ERROR: PackTrust.kt 里没有 {pack_id} 条目或哈希字段", file=sys.stderr)
        return 1
    if entry.group(2) != str(marker.get("version")):
        print(
            f"ERROR: 版本不符：信任表 v{entry.group(2)}，包 v{marker.get('version')}；"
            "升包版本时先同步 PackTrust 与注册表再发包",
            file=sys.stderr,
        )
        return 1
    new_text = (
        text[: entry.start()]
        + entry.group(1) + dex_sha + entry.group(3) + zip_sha + entry.group(4)
        + text[entry.end():]
    )
    if new_text == text:
        print(f"{pack_id}: 哈希未变化 dex={dex_sha} zip={zip_sha}")
        return 0
    TRUST.write_text(new_text, encoding="utf-8")
    print(f"{pack_id}: 已回填 dex={dex_sha} zip={zip_sha}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
