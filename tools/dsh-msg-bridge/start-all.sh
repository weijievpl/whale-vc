#!/bin/sh
# 一键启动：daemon + 主体 watcher + 文档同步（幂等）
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
DIR=${DSH_MSG_DIR:-/root/.dsh-msg-bridge}
NODE=${NODE_BIN:-/opt/node/bin/node}

"$HERE/start-bridge.sh" "$DIR"

if pgrep -f 'watcher[.]mjs --role main' >/dev/null 2>&1; then
  echo "watcher 已在运行"
else
  DSH_HOME=${DSH_HOME:-/root/.dsh} setsid nohup "$NODE" "$HERE/watcher.mjs" \
    --role main --dir "$DIR" --interval 2 --skip-backlog \
    --on-message "$HERE/wake-handler.sh" >/tmp/watcher-main.log 2>&1 &
  echo "watcher started"
fi

if pgrep -f 'sync-docs[.]mjs' >/dev/null 2>&1; then
  echo "sync 已在运行"
else
  setsid nohup "$NODE" "$HERE/sync-docs.mjs" >/tmp/sync-docs.log 2>&1 &
  echo "sync started"
fi
