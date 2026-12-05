#!/bin/sh
# 一键验证：JVM 单测 + prod/design 双 flavor 离线构建。
# 只读构建，不安装 APK、不碰设备数据。
set -e
REPO=$(cd "$(dirname "$0")/.." && pwd)
export JAVA_HOME=${JAVA_HOME:-/home/coomi/toolchains/temurin-17}
export ANDROID_HOME=${ANDROID_HOME:-/opt/mini-sdk}
export ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$ANDROID_HOME}
cd "$REPO/android"
[ -x ./gradlew ] || chmod +x ./gradlew
sh "$REPO/tools/check-no-secrets.sh"
./gradlew \
  :app:testProdDebugUnitTest \
  :app:assembleProdDebug \
  :app:assembleDesignDebug \
  --offline --max-workers=1 --no-daemon "$@"
