#!/bin/sh
# 扫描**已跟踪文件**里是否混入了明显的密钥形态。命中即失败（退出码 1）。
# 只读 git 索引，不联网、不改文件。
set -e
cd "$(git rev-parse --show-toplevel)"
PATTERN='sk-[A-Za-z0-9_-]{24,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----'
# 排除本脚本自身（含模式串）与历史审计文档中的示例说明
FILES=$(git ls-files | grep -vE '^tools/check-no-secrets\.sh$' || true)
if [ -z "$FILES" ]; then echo "no tracked files"; exit 0; fi

if [ "${1:-}" = "--history" ]; then
  echo "check-no-secrets: 扫描 git 历史（可能较慢）…"
  HITS=$(git log -p --all -- . ':(exclude)tools/check-no-secrets.sh' 2>/dev/null | grep -E "^\+.*($PATTERN)" || true)
else
  HITS=$(printf '%s\n' "$FILES" | xargs -r grep -nIE "$PATTERN" 2>/dev/null || true)
fi
if [ -n "$HITS" ]; then
  echo "发现疑似密钥（请移除后再提交）："
  printf '%s\n' "$HITS"
  exit 1
fi
echo "check-no-secrets: 未发现明显密钥形态"
