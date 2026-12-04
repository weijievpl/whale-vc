# WhaleVC 同机双 Harness 消息桥（dsh-msg-bridge）

让同一台手机上的两个 DSH App 互相发任务、确认、回复。**只做通知与交接**，GitHub 仍是正式事实源。

- 设计依据：[`../../docs/DSH_MSG_BRIDGE_PHASE1.md`](../../docs/DSH_MSG_BRIDGE_PHASE1.md)
- 仅依赖 Node 24 内置模块（`node:net` / `node:sqlite` / `node:crypto`），无第三方依赖。

## 组成

| 文件 | 作用 |
| --- | --- |
| `bridge-daemon.mjs` | 常驻守护进程，绑 `127.0.0.1:8799`，持有唯一消息箱（SQLite），负责 token→角色与全部规则 |
| `mcp-shim.mjs` | MCP stdio 适配器，由每个 DSH 实例的 `dsh-mcp-client` 拉起，把工具调用转发给 daemon |
| `setup.mjs` | 初始化目录与角色 token |
| `tests/bridge.test.mjs` | 单元 + 协议级集成测试 |

## 部署（单机）· 先弄清「桥属于哪个 DSH_HOME」

- **消息库与 token 只在「桥所在的那个 App」的 DSH_HOME / rootfs 里**（本机主体实例是 `/root/.dsh-msg-bridge/`）。
- **另一个 App 看不到这个目录**（各自独立 rootfs），它**只需要网络 + 自己的 token** 去连 `127.0.0.1:8799`。
- 若在另一个 App 里执行 `ls /root/.dsh-msg-bridge` 看不到文件是**正常现象**，不代表桥没起。
- 每个 profile 用**独立身份**：主体 `main`、大脑 `brain`、审计 `auditor`，token 各不相同。
- **token 不进仓库、不进日志、不进聊天正文**；只放在 `tokens.env`（600）并注入到各实例环境。

## 部署（单机）

```sh
cd tools/dsh-msg-bridge

# 1) 初始化（只做一次）
node setup.mjs --dir /root/.dsh-msg-bridge
#    生成 tokens.json（哈希）与 tokens.env（明文，勿外传）

# 2) 启动 daemon（后台）
node bridge-daemon.mjs --port 8799 \
     --db /root/.dsh-msg-bridge/msg.db \
     --tokens /root/.dsh-msg-bridge/tokens.json
```

## 两个 profile 的 MCP 配置

在**每个实例自己**的 profile `cordis.patch.yml` 里加入（`serverName` 可不同，但都要指向本机 daemon）：

```yaml
- id: mcp-whalemsg
  name: '@deepseek-ai/dsh-mcp-client'
  config:
    serverName: whalemsg
    transport: stdio
    command: /opt/node/bin/node
    args: ['/root/workspace/rvc-mobile/rvc-mobile/tools/dsh-msg-bridge/mcp-shim.mjs']
    env:
      DSH_MSG_TOKEN: !!js process.env.DSH_MSG_TOKEN
      DSH_MSG_DAEMON: 127.0.0.1:8799
```

> 注意：stdio 传输下每个实例各自拉起一个 shim 进程；**消息箱在 daemon 里，所以仍然是共享的**。
> 两个 App 有各自 rootfs，但 proot 共享 Android 网络命名空间，`127.0.0.1:8799` 跨 App 可达（需实测确认）。

各实例启动时注入自己的 token（对应 `tokens.env` 里的角色）：

- 主体开发：`DSH_MSG_TOKEN_MAIN`
- 临时大脑：`DSH_MSG_TOKEN_BRAIN`
- 独立审计：`DSH_MSG_TOKEN_AUDITOR`

## 工具

`send_task` · `list_inbox`（默认 `pending` = `queued` + `delivered`，新消息可见） · `read_message` · `ack_message` · `reply_message` · `get_task_status`

## 探活

- `GET http://127.0.0.1:8799/health` 返回 `200` + `{"ok":true,"service":"dsh-msg-bridge",...}`（仅本机 loopback）。
- 主协议仍是 TCP JSON-line；`/health` 只是给探活/运维用。

## MCP 生命周期说明

- `mcp-shim` 实现 `initialize` / `tools/list` / `tools/call` / `ping`，并对 `resources/list`、`prompts/list`、`logging/setLevel` 返回空结果。
- `tools/call` 为**同步阻塞**调用（daemon 侧 15s 超时）；若客户端带 `_meta.progressToken`，会发 `notifications/progress`（0 → 1）。
- 支持 `notifications/cancelled`：已取消的请求不再回写 result。
- 字符串/数字请求 id 原样回传；未知 method 返回 `-32601`。

## 安全边界

- 身份由 **token** 决定，`send_task` 忽略任何 `sender` 入参。
- 只绑 `127.0.0.1`，拒绝非 loopback。
- 消息体命中密钥模式（`sk-…` / `Bearer …` / `PRIVATE KEY` / `.git-credentials` / `keystore` / `password=`）直接拒发。
- 每任务 TTL（默认 24h，最长 7 天）+ 最大往返 8 次，超出转人工。
- 桥**没有任何** git/PR/发布/删除/设备操作工具。

## 测试

```sh
node --test tools/dsh-msg-bridge/tests/bridge.test.mjs
```

覆盖：A→B→A、伪造 sender、角色隔离、敏感信息拒绝、无效 token、TTL 过期、幂等、循环上限、协议级双客户端集成。

> 协议级集成测试用的是**模拟客户端**，不等于「两个实际 DSH App 已连通」。真实双实例验收见 Phase 1 文档 §7，需在第二个 App 启动并配置后单独执行。
