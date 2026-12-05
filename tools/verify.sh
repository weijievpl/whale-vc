#!/bin/sh
# 一键验证：JVM 单测 + prod/design 双 flavor 离线构建。
# 只读构建，不安装 APK、不碰设备数据。
set -e
REPO=$(cd "$(dirname "$0")/.." && pwd)

# 可移植地定位 JDK17 与 Android SDK：环境变量优先，其次常见路径。
if [ -z "${JAVA_HOME:-}" ]; then
  for c in "$HOME/toolchains/temurin-17" /home/coomi/toolchains/temurin-17 /usr/lib/jvm/temurin-17* /usr/lib/jvm/java-17*; do
    if [ -x "$c/bin/java" ]; then JAVA_HOME="$c"; break; fi
  done
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  for c in /opt/mini-sdk "$HOME/Android/Sdk" "$HOME/mini-sdk"; do
    if [ -d "$c/platforms" ] || [ -d "$c/build-tools" ]; then ANDROID_HOME="$c"; break; fi
  done
fi
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] || { echo "找不到 JDK17，请设置 JAVA_HOME"; exit 2; }
[ -n "${ANDROID_HOME:-}" ] || { echo "找不到 Android SDK，请设置 ANDROID_HOME"; exit 2; }
export JAVA_HOME ANDROID_HOME
export ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$ANDROID_HOME}
cd "$REPO/android"
[ -x ./gradlew ] || chmod +x ./gradlew
sh "$REPO/tools/check-no-secrets.sh"
./gradlew \
  :app:testProdDebugUnitTest \
  :app:assembleProdDebug \
  :app:assembleDesignDebug \
  --offline --max-workers=1 --no-daemon "$@"
