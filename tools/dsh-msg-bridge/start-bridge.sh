#!/bin/sh
# 启动消息桥 daemon（幂等）。用法：./start-bridge.sh [目录]
set -e
DIR=${1:-/root/.dsh-msg-bridge}
PORT=${DSH_MSG_PORT:-8799}
NODE_BIN=${NODE_BIN:-node}
PIDFILE="$DIR/daemon.pid"
HERE=$(cd "$(dirname "$0")" && pwd)

if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
  echo "已在运行 pid=$(cat "$PIDFILE")"
  exit 0
fi

mkdir -p "$DIR"
if command -v setsid >/dev/null 2>&1; then
  setsid "$NODE_BIN" "$HERE/bridge-daemon.mjs" --port "$PORT" \
    --db "$DIR/msg.db" --tokens "$DIR/tokens.json" >>"$DIR/daemon.log" 2>&1 < /dev/null &
else
  nohup "$NODE_BIN" "$HERE/bridge-daemon.mjs" --port "$PORT" \
    --db "$DIR/msg.db" --tokens "$DIR/tokens.json" >>"$DIR/daemon.log" 2>&1 &
fi
echo $! > "$PIDFILE"
sleep 1
echo "started pid=$(cat "$PIDFILE") port=$PORT"
