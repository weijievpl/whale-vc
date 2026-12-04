# 同机双 Harness 消息桥 · 第一阶段报告（只读探查 + 方案）

**状态：** 第一阶段已确认方案；第二阶段最小实现见 `tools/dsh-msg-bridge/`。
**验证状态：本地原型 + 模拟客户端集成通过；双 App 真实 A→B→A 未验证。**
**确认记录：** 负责人已确认第二个实例就是 `dsh.android.client`；真实双 App 联调仍待该 App 启动并配置。
**日期：** 2026-12-04
**基线：** `main` @ `d1502d1`（本文件所在分支 `feat/dsh-msg-bridge`）

---

## 0. 结论先说：有一个 DSH 在跑，另一个 DSH App 已安装但未运行

实测：本机**只有一个 DSH 运行实例**（我们这侧）；但 PackageManager 里还查到**另一个独立的 DSH 应用**（`dsh.android.client`），当前**未运行**。

这不是「前提不成立」，而是**第二个实例需要先被启动并配置**。关键结论：

- 两个 App 各自有独立的 proot / rootfs / DSH_HOME，**不能共享文件系统**；
- 但 proot **共享 Android 网络命名空间**，所以**设备级 `127.0.0.1` 是共用的**——桥可以只在一个实例里跑，另一个实例用 loopback 连它；
- 因此「同机双 Harness 桥」**技术上可行**，前提是第二个 App 被拉起并允许配置 MCP。

---

## 1. 实际配置证据（只读采集）

### 1.1 Android 侧

| 检查 | 结果 |
| --- | --- |
| 正在运行的 DSH 应用（进程证据） | `io.github.ccch1mneyyy.dsh_app`（本实例，proot pid 20280） |
| PackageManager 可启动的 DSH 应用 | `DSHA · dsh.android.client`（**另一个包，当前未见运行进程**） |
| 结论 | 本机存在**两个不同包名**的 DSH 应用；一个在跑，另一个已安装未启动 |
| adb 状态 | 回环未就绪（adbd 不在 5555），**未连接**，无法进一步枚举宿主进程 |

### 1.2 运行时进程树（proot 内可见）

```
libproot.so (pid 20280)  ← DSH App 起的 proot
└─ node …/dsh/lib/bin.js web --patch … --host 127.0.0.1 --port 3080 --no-open   (pid 20291)
   ├─ node /opt/dsh-app/phone/relay.cjs   (pid 20652)
   └─ node /opt/dsh-app/phone/relay.cjs   (pid 23302)
```

- **只有一条 DSH web 进程链**，没有第二个 node/DSH 实例。
- `/proc/*/exe` 里也只有这一个 proot + 它的 node 子进程。

### 1.3 DSH_HOME 与 profile

| 项 | 值 |
| --- | --- |
| 本实例 `DSH_HOME` | `/root/.dsh`（在本 App 的 proot rootfs 内；**另一个 App 有它自己的 rootfs，不共享这里**） |
| profile 目录 | `/root/.dsh/profiles/` 下**只有 `web` 一个** |
| 会话存储 | `/root/.dsh/storages/session_projcache/sessions/` 共 14 个会话（同一实例内的会话，不是独立实例） |
| 其它 DSH_HOME | 未发现（`/var/lib/dsh-app` 仅 `empty/phone/shm`） |

### 1.4 网络

| 检查 | 结果 |
| --- | --- |
| `127.0.0.1:3080` | **open**（本实例的 Web/API） |
| `127.0.0.1:3081` | closed（无第二个实例） |
| 其它监听端口 | 未发现（`/proc/net/tcp` 读取受限，用 socket 探测交叉确认） |

### 1.5 MCP 能力（决定方案可行性）

| 检查 | 结果 |
| --- | --- |
| `@deepseek-ai/dsh-mcp-client` | **已随运行时存在**（版本 `0.2.2-rc.1`），位于 `/opt/dsh/node_modules/@deepseek-ai/dsh-mcp-client` |
| 支持的传输 | `stdio` 与 `streamable-http`（README 明确） |
| 当前是否配置 MCP server | **没有**（`profiles/web/cordis.patch.yml` 中无 `mcp` 条目） |
| 配置位置 | profile 的 `cordis.patch.yml`，一条 `id: mcp-…` 的 `@deepseek-ai/dsh-mcp-client` 条目 |

### 1.6 模型/凭据（决定第二个本地 profile 能否起）

| 项 | 结果 |
| --- | --- |
| provider | 2 个：`custom-nb`（本地 127.0.0.1:8317）、`custom-nb2-0`（apifuli.com） |
| 凭据键 | `CUSTOM_NB_API_KEY`、`CUSTOM_NB2_0_API_KEY`（值不打印） |

即：**若在本机再起一个 profile，可以复用同一套 provider 凭据**（同一进程环境），技术上可行。

---

## 2. 推荐架构（两套，取决于「另一个 DSH」在哪）

### 方案 A（首选：第二个 App 通过设备 loopback 连过来）

```
┌───────────── DSH 实例 1（主体开发, profile=web, 127.0.0.1:3080）─────────────┐
│  dsh-mcp-client  streamable-http  →  http://127.0.0.1:8799/mcp              │
│  header: Authorization: Bearer <token-main>                                │
└────────────────────────────────────────────────────────────────────────────┘
                                   │
                    ┌──────────────▼──────────────┐
                    │  dsh-msg-bridge (单进程)     │
                    │  bind 127.0.0.1:8799         │
                    │  消息箱: SQLite/JSONL        │
                    │  token→role 映射（服务端）   │
                    └──────────────▲──────────────┘
                                   │
┌───────────── DSH 实例 2（大脑/审计, profile=brain, 127.0.0.1:3081）──────────┐
│  dsh-mcp-client  streamable-http  →  http://127.0.0.1:8799/mcp              │
│  header: Authorization: Bearer <token-brain>                               │
└────────────────────────────────────────────────────────────────────────────┘
```

要点：

- **消息箱是唯一共享状态**，放在**桥所在实例**的专用目录（建议 `/root/.dsh-msg-bridge/`），只存消息与 GitHub 引用。**另一个 App 不需要读这个目录**——它只通过 HTTP 访问桥。
- 桥只需绑 `127.0.0.1:8799`；proot 共享网络命名空间，另一个 App 的 loopback 能连到（**跨 App 可达性需在验收中实测**）。
- 两个实例都**只连 loopback**，不监听外网地址（`--host 127.0.0.1`）。
- **不能用 stdio 传输做共享桥**：stdio 每个实例会各起一个子进程，消息箱就不共享了。必须用 `streamable-http` 指向同一个常驻进程。

### 方案 B（若第二个 DSH 在另一台设备）

- 同机 loopback 不成立，超出本任务边界；需负责人另行授权，本文不展开。

### 方案 C（本机自测兜底）

若暂时无法拉起第二个 App，可在本机再起一个 `dsh --profile brain web --port 3081`（同一 proot，独立 profile）**只用于验证桥逻辑**。它不代表真正的大脑模型，且不是两个 App 实例——**这种自测不能冒充「两个实际实例已连通」**。

---

## 3. MCP 工具 Schema（最小集）

服务端 `serverName = whalemsg`，工具名如 `mcp__whalemsg__send_task`。

| 工具 | 入参 | 出参 | 说明 |
| --- | --- | --- | --- |
| `send_task` | `to`(role: brain/main/auditor), `kind`(task/question/notice), `body`(≤8KB), `github_ref?`(URL), `ttl_sec?`(默认 86400), `reply_to?`(task id) | `task_id`, `status=queued` | 生成唯一 ID（ULID/随机 UUID），**发送方由 token 决定，不由入参决定** |
| `list_inbox` | `status?`(default `delivered`), `limit?`(≤50) | 消息摘要数组 | 只列**发给当前 token 角色**的消息 |
| `read_message` | `task_id` | 全文 + 元数据 | 只能读自己收件箱的 |
| `ack_message` | `task_id` | `status=acknowledged` | 幂等；重复 ack 不报错 |
| `reply_message` | `task_id`, `body`, `github_ref?` | `status=replied`, `reply_id` | 关联原 task_id；原任务标记 replied |
| `get_task_status` | `task_id` | `queued/delivered/acknowledged/replied/expired` + 时间线 | 双方均可查自己参与的任务 |

**消息记录字段**：`task_id, sender_role, recipient_role, kind, body, github_ref, created_at, expires_at, status, ack_at, reply_id, round_trip_count`。

---

## 4. 消息流（A→B→A）

```
A: send_task(to=brain, kind=task)         → task_id=T1, status=queued
B: list_inbox()                            → 看到 T1, status=delivered
B: read_message(T1)                        → 全文
B: ack_message(T1)                         → acknowledged
B: reply_message(T1, body=结果)            → replied, reply_id=R1
A: get_task_status(T1) 或 list_inbox 看回复 → 读到 R1
```

强制：同一 `task_id` 的往返最多 **N=8 次**（`round_trip_count`），超过转 `expired` 并要求人工接管。

---

## 5. 身份验证（不靠模型自报）

**核心：sender 身份由服务端根据 Bearer token 判定，模型无法通过入参伪造。**

- 每个 profile 在 `cordis.patch.yml` 里配置自己的 token（**从环境变量读取，不写明文**）：
  ```yaml
  - id: mcp-whalemsg
    name: '@deepseek-ai/dsh-mcp-client'
    config:
      serverName: whalemsg
      transport: streamable-http
      url: http://127.0.0.1:8799/mcp
      headers:
        Authorization: !!js '`Bearer ${process.env.DSH_MSG_TOKEN}`'
  ```
- 服务端维护 `token_hash → role` 映射（`token_hash` 用 SHA-256，不存明文）；**`send_task` 忽略请求里的任何 sender 字段**。
- token 文件放在专用目录、权限 `600`，**不进仓库、不进消息、不进日志**。
- 角色：`main`（主体开发，可写代码）、`brain`（派任务/决策）、`auditor`（只读）。**桥本身不授予写权限**，写权限仍由 GitHub/负责人控制。

### 5.1 Harness 的 MCP 调用能否可靠提供 session/profile 身份？

**不能依赖。** MCP client 是「Harness → 外部服务」的出站连接，协议里**没有保证**会带上可靠的 session/profile 身份字段；模型自行填写的 `sender` 完全不可信。因此本方案**把身份绑定在连接凭据（token）上**，这是唯一可靠的隔离方式。是否为每个 profile 注入不同 token（`DSH_MSG_TOKEN`）需在各自启动环境里设置——这部分要用「每实例独立配置」，不能靠模型填写。

---

## 6. 权限与威胁分析

| 威胁 | 缓解 |
| --- | --- |
| 模型伪造 `sender` | 服务端只认 token→role，忽略入参 sender |
| token 泄漏 | 仅环境变量注入；文件 `600`；日志脱敏；轮换方法：改 token 文件并重启 bridge |
| 消息含密钥 | 服务端**拒绝**匹配 `sk-…`/`Bearer …`/`PRIVATE KEY`/`.git-credentials`/keystore 关键字的 body；返回错误 |
| 无限互聊 | TTL + 最大往返 N=8 + 同 `task_id` 去重（idempotency key） |
| 重复投递 | `task_id` 主键 + 客户端 `ack` 幂等 |
| 离线接收 | 消息持久化，`queued` 直到对端上线 `list_inbox` |
| 越权写操作 | 桥**只传消息**，无任何 git/PR/发布/删除/设备操作工具 |
| 数据外泄 | 消息箱只存消息与 GitHub 引用；不复制会话全文、仓库内容、凭据 |
| 端口暴露 | 只绑 `127.0.0.1`；拒绝非 loopback 连接 |

---

## 7. 本地验收方案

1. **单元/集成测试**（模拟客户端）：唯一 ID、幂等 ack、TTL 过期、token 角色隔离、敏感词拒绝、往返上限。
2. **两个实际实例联调**：
   - 起 bridge（127.0.0.1:8799）；
   - 主体实例（`web`）与第二实例（`brain`，若批准）各配 MCP；
   - 实测 A→B→A 一轮，截取双方 `list_inbox`/`get_task_status` 输出；
   - 验证「伪造 sender 无效」：用 main 的 token 发 `sender=brain`，服务端应记为 `main`。
3. **故障演练**：B 离线时 A 发消息 → `queued`；B 上线后收到；kill bridge 后客户端重连。
4. **明确区分**：模拟客户端测试 ≠ 两个实际实例连通，两者都要有证据。

---

## 8. 需要负责人决定（阻塞点）

1. **第二个实例是不是 `dsh.android.client` 这个 App？**
   - (a) 是：请把它启动起来，并确认它能否配置 MCP client（它自己的 profile 路径）；
   - (b) 不是 / 在另一台设备：请说明，则本任务「同机 loopback」不成立，需另行授权；
   - (c) 暂时无法拉起第二个 App：是否允许我先用本机第二个 profile 做逻辑自测（明确标注「非双 App 实测」）。
2. 是否批准第二阶段实现（新目录 `/root/.dsh-msg-bridge/`，MCP 服务 + 消息箱）。
3. `DSH_MSG_TOKEN` 的注入方式：由负责人设置环境变量，还是允许我在各 profile 配置里读取一个专用文件（文件 `600`）。

**在未确认 1 之前，不进入第二阶段实现。** 本报告只做只读探查与设计。
