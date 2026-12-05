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
#    生成 tokens.json（仅哈希）+ token-main / token-brain / token-auditor（各 600）

# 2) 启动 daemon（后台，幂等）
./start-bridge.sh /root/.dsh-msg-bridge
#    重启后同样执行这一句即可恢复；停止用 ./stop-bridge.sh
```

## 两个 profile 的 MCP 配置

在**每个实例自己**的 profile `cordis.patch.yml` 里加入（`serverName` 可不同，但都要指向本机 daemon）：

```yaml
# 必须用 - insert: 包一层。直接写 "- id: mcp-whalemsg" 会被 dsh 当成
# 「覆盖已存在条目」，找不到就报 patch: entry "mcp-whalemsg" not found，
# 整条静默丢弃，任何会话都不会出现工具（2026-12-05 实测踩过）。
- insert:
    - id: mcp-whalemsg
      name: '@deepseek-ai/dsh-mcp-client'
      config:
        serverName: whalemsg
        transport: stdio
        command: /opt/node/bin/node
        args: ['/root/workspace/rvc-mobile/rvc-mobile/tools/dsh-msg-bridge/mcp-shim.mjs']
        env:
          # 指向**本 profile 自己**的 token 文件（600），不把明文写进 patch
          DSH_MSG_TOKEN_FILE: /root/.dsh-msg-bridge/token-main
          DSH_MSG_DAEMON: 127.0.0.1:8799
```

> 注意：stdio 传输下每个实例各自拉起一个 shim 进程；**消息箱在 daemon 里，所以仍然是共享的**。
> 两个 App 有各自 rootfs，但 proot 共享 Android 网络命名空间，`127.0.0.1:8799` 跨 App 可达（需实测确认）。

### 一次性配对码（推荐：另一个 App 不用收 token 文件）

`setup.mjs` 会生成 `pair-codes.json` / `pair-codes.txt`（600，24h 有效，用后即焚）。让另一个 App 的 shim 直接用它换自己的 token：

```yaml
    env:
      DSH_MSG_PAIR_CODE: '<该角色那一行的配对码>'
      DSH_MSG_TOKEN_FILE: /root/.dsh-msg-bridge/token-brain   # 换到后写这里
      DSH_MSG_DAEMON: 127.0.0.1:8799
```

- shim 启动时若无 token，会调用 `pair` 换取该角色 token，写入 `DSH_MSG_TOKEN_FILE`，之后可去掉 `DSH_MSG_PAIR_CODE`。
- 配对码一次性：换成功后同码再用会失败；24h 过期；**128 位随机熵**。
- 验证并消费配对码、轮换 token 在**跨进程文件锁**内完成，同一码并发最多成功一次。
- 失败节流：每分钟最多 5 次失败，超过则拒绝（防猜码）。
- **轮换即失效**：同一角色配对成功后，该角色的旧 token 立即失效；需要时重新配对或重新 `setup` 恢复。
- **同一消息库只应运行一个 daemon**（单写入者）；多 daemon 共享 DB 不是受支持部署。
- **只把对应角色那一行给对方**，不要整份 `pair-codes.txt` 发过去。
- 配对会轮换该角色的 token：旧的同角色 token 立即失效（本机其他使用同角色的地方需同步更新）。

### token 注入（按 profile 隔离、可持久、不进 patch/仓库/日志）

- `setup.mjs` 为每个角色生成**独立文件**：`token-main` / `token-brain` / `token-auditor`，权限 600。
- 每个 profile **只引用自己那一个文件**（`DSH_MSG_TOKEN_FILE`），**不要三个文件一起复制**，否则两个实例会拿到同一份全集、身份无法区分。
- 另一个 App 的 shim 需要**自己角色的 token 文件**：由负责人通过安全渠道把对应文件放到该 App 可读取的路径（不要走聊天/仓库/日志）。
- 也支持 `DSH_MSG_TOKEN` 环境变量作为备选，但**优先用文件**，避免明文出现在进程环境或日志里。
- 若怀疑泄露：删除 `tokens.json` 与三个 token 文件后重跑 `setup.mjs` 并重启 daemon（会使旧 token 立即失效）。

## 工具

`send_task` · `list_inbox`（默认 `pending` = `queued` + `delivered`，新消息可见） · `read_message` · `ack_message` · `reply_message` · `get_task_status`

## 探活

- `GET http://127.0.0.1:8799/health` 返回 `200` + `{"ok":true,"service":"dsh-msg-bridge",...}`（仅本机 loopback）。
- 主协议仍是 TCP JSON-line；`/health` 只是给探活/运维用。

## MCP 生命周期说明

- **重启恢复**：daemon 不随 proot 常驻。`start-bridge.sh` 优先用 `setsid` 脱离进程组；并且 `mcp-shim` 在连接被拒时会**自动拉起 daemon 并重试一次**（设 `DSH_MSG_NO_AUTOSTART=1` 可关闭），所以重启引擎后第一次调用工具通常即可自愈。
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


## 事件看门狗（零模型成本）

`watcher.mjs` 只读消息库，发现发给本角色的新 `queued` 消息时，**触发一次外部命令**；看门狗本身不调用模型。

```sh
node watcher.mjs --role main --dir /root/.dsh-msg-bridge --interval 2 \
     --on-message '/path/to/wake-handler.sh'
```

- 环境变量：`DSH_MSG_TASK_ID` / `DSH_MSG_FROM` / `DSH_MSG_PREVIEW`。
- 已触发过的 task_id 记在 `watcher-<role>.state`，不会重复唤醒。
- **重启 watcher 建议加 `--skip-backlog`**：第一次轮询只登记现有消息、不触发，避免把积压的旧消息一次性全部唤醒（实测踩过：5 条旧消息同时触发 5 个 one-shot agent）。
- 唤醒命令可接一个 one-shot agent（例如 `dsh --profile headless "处理消息桥里的 task …"`），
  这样 token 成本只与真实消息条数成正比，而不是与运行时长成正比。
- 若暂不接 one-shot agent，也可先只做日志/通知，等唤醒侧就绪再打开。


## 事件唤醒闭环（已验证）

`wake-handler.sh` 把 watcher 的触发接到一次 one-shot agent（`dsh --profile headless`），实现「有消息才跑、跑完就停」：

**两种模式：**

- 消息库所在 App（主体）：本地读库
  ```sh
  node watcher.mjs --role main --dir /root/.dsh-msg-bridge --interval 2 --on-message "$PWD/wake-handler.sh"
  ```
- 另一个 App（看不到对方消息库）：**远程模式，通过 daemon 查询，不需要 msg.db**
  ```sh
  node watcher.mjs --role brain --daemon 127.0.0.1:8799 \
       --token-file <你自己的 token-brain> --interval 2 --on-message "$PWD/wake-handler.sh"
  ```

> 远程模式实测：新消息只触发一次（同一 task 不会重复）。

- `headless.patch.yml` 提供 provider、默认模型与 `mcp-whalemsg` 工具配置（供 headless profile 用 `--patch` 加载）。
- `wake-handler.sh` 从 `$DSH_HOME/.credentials.yaml` 取 API key（不打印），以 `--approval-policy never` 运行。
- 实测：auditor → main 一条消息，watcher 零模型检测 → 唤醒一次 headless → read/ack/reply 全部完成，task 最终 `replied`。
- 成本：**空闲 0 token**，只有真实消息触发一次模型回合。


## 文档实时同步（零 token）

`sync-docs.mjs` 每 3 秒检查 `docs/ai/WORKLOG.md`、`AUTOMATION_LOOP.md`，变化就覆盖到
`/sdcard/Download/DSH-Go/`（WhaleVC-工作日志.md / WhaleVC-自动化流程.md）。不调用模型。

```sh
setsid nohup /opt/node/bin/node sync-docs.mjs >/tmp/sync-docs.log 2>&1 &
```
