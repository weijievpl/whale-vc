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
ARCH=$(uname -m 2>/dev/null || echo unknown)

# 仅做「架构相关的自动探测」；显式 AAPT2_OVERRIDE 由下面的分支单独处理。
pick_aapt2_auto() {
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

AAPT2=""
if [ -n "${AAPT2_OVERRIDE:-}" ]; then
  # 显式指定了却不可执行 → 明确报错退出，绝不静默忽略（否则会退化成 Maven aapt2
  # 然后在 ARM64 上编到一半才炸，很难定位）。
  if [ ! -x "${AAPT2_OVERRIDE}" ]; then
    echo "[verify] 错误：AAPT2_OVERRIDE 已设置但不可执行：${AAPT2_OVERRIDE}" >&2
    exit 2
  fi
  AAPT2="${AAPT2_OVERRIDE}"
  echo "[verify] 使用显式 aapt2 覆盖：$AAPT2"
elif AAPT2=$(pick_aapt2_auto); then
  echo "[verify] 架构 $ARCH，使用 aapt2 覆盖：$AAPT2"
else
  AAPT2=""
  echo "[verify] 架构 $ARCH，使用 Maven 自带 aapt2"
fi

# 【POSIX 安全传参】用位置参数拼接，而不是拼一个字符串再不加引号展开：
# 后者会让含空格 / 通配符（* ?）的路径被 word splitting + pathname expansion 拆碎，
# Gradle 会收到半个路径。set -- 之后 "$@" 的每个元素都严格是一个完整参数。
if [ -n "$AAPT2" ]; then
  set -- "-Pandroid.aapt2FromMavenOverride=$AAPT2" "$@"
fi

./gradlew \
  :app:testProdDebugUnitTest \
  :app:assembleProdDebug \
  :app:assembleDesignDebug \
  --offline --max-workers=1 --no-daemon "$@"
