#!/bin/sh
# 消息桥事件唤醒器：有新的待处理消息时，运行一次 one-shot agent。
# 由 watcher.mjs 触发，环境变量：
#   DSH_MSG_TASK_ID / DSH_MSG_FROM / DSH_MSG_PREVIEW
#
# 设计：只在真的收到消息时启动一次 dsh headless；空闲不耗 token。
set -eu

TASK_ID="${DSH_MSG_TASK_ID:?缺少 DSH_MSG_TASK_ID}"
FROM="${DSH_MSG_FROM:-?}"
HERE=$(cd "$(dirname "$0")" && pwd)
DSH_HOME="${DSH_HOME:-/root/.dsh}"
PATCH="$HERE/headless.patch.yml"

# 从凭据库取 API key（不打印）
KEY=$(node -e "const Y=require('/opt/dsh/node_modules/yaml');const d=Y.parse(require('fs').readFileSync('$DSH_HOME/.credentials.yaml','utf8'));process.stdout.write(d.refs.CUSTOM_NB_API_KEY||'')")
if [ -z "$KEY" ]; then echo "[wake] 缺少 API key" >&2; exit 1; fi

PROMPT="你是主体开发（main）的唤醒代理。消息桥里有一条新消息 task_id=${TASK_ID}，来自 ${FROM}。
请依次：
1) mcp__whalemsg__read_message 读取它；
2) mcp__whalemsg__ack_message 确认；
3) 判断类型：
   - 如果是 kind=notice，或它本身就是对某条消息的回复（是回复/回执），**只 read+ack，不要 reply**，避免两个自动代理来回互刷；
   - 如果是 kind=task 或 question 且不是回复，才用 mcp__whalemsg__reply_message 回复一句简短处理说明。
不要修改任何文件，不要执行设备操作。"

DSH_HOME="$DSH_HOME" CUSTOM_NB_API_KEY="$KEY" \
  exec /opt/node/bin/node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js \
    --profile headless --patch "$PATCH" --approval-policy never "$PROMPT"
