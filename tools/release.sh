#!/usr/bin/env bash
# 一键发布鲸变 WhaleVC
#
# 用法：
#   GH_TOKEN=xxx tools/release.sh 0.4.202 "标题" [--dry-run]
#
# 做的事：
#   1. 改 android/app/build.gradle.kts 的 versionName / versionCode(+1)
#   2. 构建 debug APK
#   3. 计算 SHA-256 / 大小，生成 update.json
#   4. 建 GitHub Release（tag v<版本>），上传 APK 与 update.json
#   5. 提交 update.json + 版本号，推到 origin
#
# 前置：GH_TOKEN 需 repo 权限；git remote 已指向目标仓库。
set -euo pipefail

VER="${1:?用法: GH_TOKEN=xxx $0 <版本号，如 0.4.202> [标题] [--dry-run]}"
TITLE="${2:-鲸变 WhaleVC $VER}"
DRY=0
[ "${3:-}" = "--dry-run" ] && DRY=1

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
GRADLE="$REPO_DIR/android/app/build.gradle.kts"
APK="$REPO_DIR/android/app/build/outputs/apk/prod/debug/app-prod-debug.apk"
OWNER_REPO="weijievpl/whale-vc"
TAG="v$VER"

cd "$REPO_DIR"

echo "== 1/5 版本号 =="
CUR_CODE=$(grep -oP 'versionCode\s*=\s*\K\d+' "$GRADLE" | head -1)
if [ "$DRY" = "1" ]; then
  TARGET_CODE="$CUR_CODE"
  echo "   （--dry-run：不改版本号，用当前 $CUR_CODE）"
else
  TARGET_CODE=$((CUR_CODE + 1))
  sed -i "s/versionCode = $CUR_CODE/versionCode = $TARGET_CODE/" "$GRADLE"
  sed -i "s/versionName = \"[^\"]*\"/versionName = \"$VER\"/" "$GRADLE"
  echo "   versionName=$VER  versionCode=$TARGET_CODE"
fi

echo "== 2/5 构建 =="
# 与 tools/verify.sh 一致：标准 x86_64 使用 Maven 自带 aapt2；只有显式设置
# AAPT2_OVERRIDE，或非 x86_64 且探测到可执行覆盖件时才覆盖。
ARCH=$(uname -m 2>/dev/null || echo unknown)
AAPT2=""
if [ -n "${AAPT2_OVERRIDE:-}" ]; then
  if [ ! -x "$AAPT2_OVERRIDE" ]; then
    echo "AAPT2_OVERRIDE 已设置但不可执行：$AAPT2_OVERRIDE" >&2
    exit 2
  fi
  AAPT2="$AAPT2_OVERRIDE"
else
  case "$ARCH" in
    x86_64|amd64|i386|i686) ;;
    *)
      for c in "$HOME/toolchains/qemu-user/aapt2-override/aapt2" \
               "/home/coomi/toolchains/qemu-user/aapt2-override/aapt2" \
               "${PREFIX:-/usr}/bin/aapt2"; do
        if [ -x "$c" ]; then AAPT2="$c"; break; fi
      done
      ;;
  esac
fi
GRADLE_ARGS=()
if [ -n "$AAPT2" ]; then
  GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=$AAPT2")
  echo "   架构 $ARCH，使用 aapt2 覆盖：$AAPT2"
else
  echo "   架构 $ARCH，使用 Maven 自带 aapt2"
fi
( cd android && ./gradlew :app:assembleProdDebug --offline --max-workers=1 --no-daemon -q "${GRADLE_ARGS[@]}" )
[ -f "$APK" ] || { echo "构建产物不存在: $APK"; exit 1; }
SIZE=$(stat -c%s "$APK")
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
echo "   APK $((SIZE/1048576)) MB  sha256=${SHA:0:16}…"

echo "== 3/5 生成 update.json =="
NOTES=$(awk -v v="## \\[$VER\\]" 'index($0,v)==1{f=1;next} f&&/^## /{exit} f' CHANGELOG.md 2>/dev/null | sed '/^$/d' | head -20 || true)
python3 - "$SIZE" "$SHA" "$VER" "$TAG" "$TARGET_CODE" <<'PY' > update.json
import json, sys
size, sha, ver, tag, version_code = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5])
notes = ""
try:
    import re
    txt = open("CHANGELOG.md", encoding="utf-8").read()
    m = re.search(r"## \[" + re.escape(ver) + r"\].*?\n(.*?)(?=\n## |\Z)", txt, re.S)
    if m:
        notes = m.group(1).strip()[:1500]
except Exception:
    pass
print(json.dumps({
    "tag": tag,
    "version": ver,
    "version_code": version_code,
    "notes": notes or f"鲸变 WhaleVC {ver}",
    "apk_url": f"https://github.com/weijievpl/whale-vc/releases/download/{tag}/app-debug.apk",
    "size": int(size),
    "sha256": sha,
    "page_url": "https://github.com/weijievpl/whale-vc/releases",
}, ensure_ascii=False, indent=2))
PY
echo "   update.json 已生成"

if [ "$DRY" = "1" ]; then
  echo "== --dry-run：跳过发布与推送（已改版本号并构建）=="
  cat update.json
  exit 0
fi

: "${GH_TOKEN:?需要 GH_TOKEN（repo 权限）}"
echo "== 4/5 建 Release 并上传 =="
python3 - "$GH_TOKEN" "$OWNER_REPO" "$TAG" "$TITLE" "$APK" <<'PY'
import json, os, sys, urllib.request
tok, repo, tag, title, apk = sys.argv[1:6]
H = {"Authorization": "Bearer " + tok, "Accept": "application/vnd.github+json"}
notes = open("update.json", encoding="utf-8").read()
notes = json.loads(notes)["notes"]
body = json.dumps({"tag_name": tag, "target_commitish": "main",
                   "name": title, "body": notes, "draft": False, "prerelease": False}).encode()
req = urllib.request.Request(f"https://api.github.com/repos/{repo}/releases", data=body, method="POST")
for k, v in H.items(): req.add_header(k, v)
try:
    rel = json.loads(urllib.request.urlopen(req, timeout=60).read().decode())
except urllib.error.HTTPError as e:
    print("建 Release 失败:", e.code, e.read()[:300]); sys.exit(1)
up = rel["upload_url"].split("{")[0]
for path, name, ctype in [(apk, "app-debug.apk", "application/vnd.android.package-archive"),
                          ("update.json", "update.json", "application/json")]:
    data = open(path, "rb").read()
    r = urllib.request.Request(f"{up}?name={name}", data=data, method="POST")
    r.add_header("Authorization", "Bearer " + tok)
    r.add_header("Content-Type", ctype)
    j = json.loads(urllib.request.urlopen(r, timeout=900).read().decode())
    print(f"   上传 {name}: {j['state']} {j['size']} B")
PY

echo "== 5/5 提交并推送 =="
git add update.json android/app/build.gradle.kts CHANGELOG.md 2>/dev/null || true
git commit -q -m "release: $TAG" || echo "   （无变更可提交）"
REMOTE="${GH_REMOTE:-gh}"   # 默认推到 gh（origin 可能是历史上游）
git push "$REMOTE" HEAD 2>&1 | tail -1
echo "== 完成：$TAG =="
