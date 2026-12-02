#!/bin/sh
# build_apk.sh — 一条命令：离线构建 → 拷贝 → 安装 → 核对版本
# 用法：tools/skills/build_apk.sh [--clean]
set -e
REPO=/workspace/rvc-mobile/rvc-mobile
. /workspace/handover/HANDOVER_BUNDLE/docs/env.sh
cd "$REPO/android"

[ -x ./gradlew ] || chmod +x ./gradlew
./gradlew :app:assembleProdDebug --offline --max-workers=1 --no-daemon

APK="$REPO/android/app/build/outputs/apk/prod/debug/app-prod-debug.apk"
ls -l "$APK"

# 经 root ssh 通道安装（system_server 读不了 /sdcard，必须 /data/local/tmp）
scp -q -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -P 2222 \
    "$APK" localhost:/data/local/tmp/rvc.apk
ssh -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -p 2222 localhost '
chmod 644 /data/local/tmp/rvc.apk
pm install -r -d /data/local/tmp/rvc.apk
PKG=com.whalevc.app
PKG_INFO=$(dumpsys package "$PKG" | grep -E "versionName|versionCode" || true)
if [ -z "$PKG_INFO" ]; then
    echo "ERROR: production package $PKG is not installed or has no version metadata" >&2
    exit 1
fi
printf "%s\\n" "$PKG_INFO" | head -2
md5sum /data/local/tmp/rvc.apk'
echo "== 版本哈希（应与 git rev-parse --short=8 HEAD 一致）=="
cd "$REPO" && git rev-parse --short=8 HEAD
