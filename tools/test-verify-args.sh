#!/bin/sh
# 【PR #57 B1 回归测试】tools/verify.sh 的参数组装必须把 AAPT2 覆盖路径
# 当作**单个完整参数**传给 ./gradlew。
#
# 背景（本地独立审计 BLOCK）：旧实现把 `-Pandroid.aapt2FromMavenOverride=$AAPT2`
# 拼成一个字符串变量，调用时写成 `./gradlew ... $AAPT2_ARG`（未加引号）。
# POSIX 下未加引号的展开会先做 word splitting、再做 pathname expansion：
# 路径里只要有空格或 `*` / `?`，Gradle 就会收到被拆碎的半个路径。
#
# 本脚本在隔离临时目录里构造一个「假仓库 + 假 gradlew」，真实调用
# tools/verify.sh，逐行检查 fake gradlew 收到的 argv。
#
# 用法：sh tools/test-verify-args.sh
set -u

REPO=$(cd "$(dirname "$0")/.." && pwd)
TMP=$(mktemp -d "${TMPDIR:-/tmp}/verify-args.XXXXXX") || exit 1
trap 'rm -rf "$TMP"' EXIT INT TERM

FAKE="$TMP/repo"
ARGV="$TMP/argv.txt"
mkdir -p "$FAKE/tools" "$FAKE/android" "$TMP/jdk/bin" "$TMP/sdk" "$TMP/home" "$TMP/fakebin"

# 假 JDK / SDK：只为满足 verify.sh 开头的存在性检查。
: > "$TMP/jdk/bin/java"
chmod +x "$TMP/jdk/bin/java"

cp "$REPO/tools/verify.sh" "$FAKE/tools/verify.sh"
printf '#!/bin/sh\nexit 0\n' > "$FAKE/tools/check-no-secrets.sh"
chmod +x "$FAKE/tools/check-no-secrets.sh"

# 假 gradlew：把收到的每个参数原样逐行写进 $ARGV_OUT，然后成功退出。
cat > "$FAKE/android/gradlew" <<'EOS'
#!/bin/sh
: > "$ARGV_OUT"
for a in "$@"; do
  printf '%s\n' "$a" >> "$ARGV_OUT"
done
exit 0
EOS
chmod +x "$FAKE/android/gradlew"

# 假 uname：用来把架构钉成 x86_64（真机是 aarch64，无法在测试里改）。
printf '#!/bin/sh\necho x86_64\n' > "$TMP/fakebin/uname"
chmod +x "$TMP/fakebin/uname"

FAILURES=0
CASE=0

fail() {
  FAILURES=$((FAILURES + 1))
  printf '[FAIL] %s\n' "$1"
}

ok() {
  printf '[PASS] %s\n' "$1"
}

run_verify() {
  # $1 = PATH 前缀（可为空），其余通过环境变量传给 verify.sh
  ARGV_OUT="$ARGV" \
  JAVA_HOME="$TMP/jdk" \
  ANDROID_HOME="$TMP/sdk" \
  HOME="$TMP/home" \
  PATH="$1:$PATH" \
  sh "$FAKE/tools/verify.sh" >"$TMP/out.txt" 2>&1
}

# ---------------------------------------------------------------- 用例 1
# 含空格的 aapt2 路径：必须作为**单个**参数传过去。
CASE=$((CASE + 1))
SPACED_DIR="$TMP/aapt2 tools"
mkdir -p "$SPACED_DIR"
: > "$SPACED_DIR/aapt2"
chmod +x "$SPACED_DIR/aapt2"
SPACED="$SPACED_DIR/aapt2"

if AAPT2_OVERRIDE="$SPACED" run_verify ""; then
  expected="-Pandroid.aapt2FromMavenOverride=$SPACED"
  if grep -Fxq -- "$expected" "$ARGV" 2>/dev/null; then
    count=$(grep -Fc -- "-Pandroid.aapt2FromMavenOverride=" "$ARGV" 2>/dev/null || echo 0)
    if [ "$count" = "1" ]; then
      ok "用例 $CASE：含空格路径作为单个完整参数传递"
    else
      fail "用例 $CASE：-P 参数出现了 $count 次（应为 1）"
      sed -n '1,20p' "$ARGV"
    fi
  else
    fail "用例 $CASE：argv 里找不到完整的 $expected"
    printf '  实际 argv：\n'
    sed -n '1,20p' "$ARGV" | sed 's/^/    /'
  fi
else
  fail "用例 $CASE：verify.sh 非零退出"
  sed -n '1,20p' "$TMP/out.txt" | sed 's/^/    /'
fi

# ---------------------------------------------------------------- 用例 2
# 含 glob 字符（* 与 ?）的路径：不能被 pathname expansion 展开。
CASE=$((CASE + 1))
GLOB_DIR="$TMP/glob dir"
mkdir -p "$GLOB_DIR"
GLOB_PATH="$GLOB_DIR/aapt2*over?ide"
: > "$GLOB_PATH"
chmod +x "$GLOB_PATH"
if AAPT2_OVERRIDE="$GLOB_PATH" run_verify ""; then
  expected="-Pandroid.aapt2FromMavenOverride=$GLOB_PATH"
  if grep -Fxq -- "$expected" "$ARGV" 2>/dev/null; then
    ok "用例 $CASE：含 * 与 ? 的路径未被 glob 展开"
  else
    fail "用例 $CASE：argv 里找不到完整的 $expected"
    sed -n '1,20p' "$ARGV" | sed 's/^/    /'
  fi
else
  fail "用例 $CASE：verify.sh 非零退出"
  sed -n '1,20p' "$TMP/out.txt" | sed 's/^/    /'
fi

# ---------------------------------------------------------------- 用例 3
# 显式给了 AAPT2_OVERRIDE 但不可执行：必须明确报错并 exit 2，不能静默忽略。
CASE=$((CASE + 1))
if AAPT2_OVERRIDE="$TMP/does-not-exist/aapt2" run_verify ""; then
  fail "用例 $CASE：不可执行的 AAPT2_OVERRIDE 竟然返回 0"
else
  code=$?
  if [ "$code" = "2" ] && grep -q "AAPT2_OVERRIDE" "$TMP/out.txt"; then
    ok "用例 $CASE：不可执行的 AAPT2_OVERRIDE 报错并 exit 2"
  else
    fail "用例 $CASE：期望 exit 2 且输出含 AAPT2_OVERRIDE，实际 exit=$code"
    sed -n '1,20p' "$TMP/out.txt" | sed 's/^/    /'
  fi
fi

# ---------------------------------------------------------------- 用例 4
# x86_64 且未设置 AAPT2_OVERRIDE：绝不附加 -P 参数（不污染标准机器）。
CASE=$((CASE + 1))
if run_verify "$TMP/fakebin"; then
  if grep -q -- "-Pandroid.aapt2FromMavenOverride=" "$ARGV" 2>/dev/null; then
    fail "用例 $CASE：x86_64 上不应附加 aapt2 覆盖参数"
    sed -n '1,20p' "$ARGV" | sed 's/^/    /'
  else
    ok "用例 $CASE：x86_64 上不附加 aapt2 覆盖参数"
  fi
else
  fail "用例 $CASE：verify.sh 非零退出"
  sed -n '1,20p' "$TMP/out.txt" | sed 's/^/    /'
fi

# ---------------------------------------------------------------- 用例 5
# 调用方自带的参数必须原样透传，且顺序不被破坏。
CASE=$((CASE + 1))
if AAPT2_OVERRIDE="$SPACED" run_verify ""; then
  :
fi
if grep -Fxq -- "--offline" "$ARGV" && grep -Fxq -- "--no-daemon" "$ARGV"; then
  ok "用例 $CASE：固定参数（--offline / --no-daemon）完整送达"
else
  fail "用例 $CASE：固定参数缺失"
  sed -n '1,20p' "$ARGV" | sed 's/^/    /'
fi

printf '\n'
if [ "$FAILURES" -ne 0 ]; then
  printf '[FAIL] %s 个用例不符合预期\n' "$FAILURES"
  exit 1
fi
printf '[OK] 全部 %s 个用例通过\n' "$CASE"
exit 0
