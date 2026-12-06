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

# 标准 x86_64 机器直接用 Maven 自带 aapt2；只有「显式设了 AAPT2_OVERRIDE」或
# 「非 x86_64 架构且本机探测到可用的 aapt2 覆盖件」时才追加覆盖参数。
# 这样 ARM64 离线本机仍能编，同时不会把本机路径写进仓库、也不污染 CI。
AAPT2_ARG=""
ARCH=$(uname -m 2>/dev/null || echo unknown)
pick_aapt2() {
  if [ -n "${AAPT2_OVERRIDE:-}" ]; then
    [ -x "${AAPT2_OVERRIDE}" ] && { printf '%s\n' "${AAPT2_OVERRIDE}"; return 0; }
    return 1
  fi
  case "$ARCH" in
    x86_64|amd64|i386|i686) return 1 ;;
  esac
  for c in "$HOME/toolchains/qemu-user/aapt2-override/aapt2" \
           "/home/coomi/toolchains/qemu-user/aapt2-override/aapt2" \
           "${PREFIX:-/usr}/bin/aapt2"; do
    [ -x "$c" ] && { printf '%s\n' "$c"; return 0; }
  done
  return 1
}
if AAPT2=$(pick_aapt2); then
  AAPT2_ARG="-Pandroid.aapt2FromMavenOverride=$AAPT2"
  echo "[verify] 架构 $ARCH，使用 aapt2 覆盖：$AAPT2"
else
  echo "[verify] 架构 $ARCH，使用 Maven 自带 aapt2"
fi

# 注意：$AAPT2_ARG 故意不加引号（要么为空、要么是单个 -P 参数），路径含空格时请改用
# ~/.gradle/gradle.properties 里的 android.aapt2FromMavenOverride 配置。
./gradlew \
  :app:testProdDebugUnitTest \
  :app:assembleProdDebug \
  :app:assembleDesignDebug \
  --offline --max-workers=1 --no-daemon "$@" $AAPT2_ARG
