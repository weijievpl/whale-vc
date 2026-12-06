#!/bin/sh
# 停止消息桥 daemon。用法：./stop-bridge.sh [目录]
DIR=${1:-/root/.dsh-msg-bridge}
PIDFILE="$DIR/daemon.pid"
if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
  kill "$(cat "$PIDFILE")" && echo "stopped pid=$(cat "$PIDFILE")"
  rm -f "$PIDFILE"
else
  echo "未在运行"
fi
