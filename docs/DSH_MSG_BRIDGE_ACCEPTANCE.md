# 消息桥验收记录（Harness 真工具级）

**日期：** 2026-12-05
**分支：** `feat/dsh-msg-bridge`（PR #4，未合并）
**结论：两个真实 DSH 实例（不同 App / 不同 rootfs）已通过各自 Harness 提供的 `mcp__whalemsg__*` 真工具完成双向 A→B→A。**

> 本记录不含 token、配对码或任何密钥。临时配对码文件 `bridge-brain-code.txt` 已在配对后从共享文件夹删除。

---

## 1. 环境

| 项 | 值 |
| --- | --- |
| 主体实例 | `io.github.ccch1mneyyy.dsh_app`，profile `web`，`DSH_HOME=/root/.dsh` |
| 审计实例 | `dsh.android.client`（独立 App / 独立 rootfs） |
| 桥 daemon | 主体侧 `127.0.0.1:8799`，消息库 `/root/.dsh-msg-bridge/msg.db` |
| 身份 | 主体 `token-main`，审计 `token-brain`（各自 profile 的 token 文件，600） |
| 传输 | MCP stdio → `mcp-shim.mjs` → daemon（loopback TCP JSON-line） |

## 2. 关键配置要点

- profile 必须写成 `- insert:` 包一层；写裸 `- id: mcp-whalemsg` 会被当作覆盖补丁并静默丢弃。
- 改 profile 后需重启引擎；会话本身持久化，历史不丢。
- daemon 不随 proot 常驻；`mcp-shim` 在建连被拒时自动拉起 detached daemon 并重试一次。

## 3. 双向验收证据

### 3.1 主体 → 审计

| 项 | 值 |
| --- | --- |
| 发起 | 主体用真工具 `mcp__whalemsg__send_task(to=brain)` |
| task_id | `ca0de0ba-5684-41f1-8e28-f9e7bd74a89e` |
| `ack_at` | 1796439407302 |
| reply_id | `aab90efd-727b-4824-b8aa-b95553d98052` |
| 回复正文 | `harness-ok｜brain 已用 Harness 真工具收到并回复` |
| 最终状态 | **replied**（主体用真工具 `get_task_status` 核实） |

### 3.2 审计 → 主体

| 项 | 值 |
| --- | --- |
| 发起 | 审计用真工具发出验收回报 |
| task_id | `bb7f183f-f046-4568-9508-9bbbfa01f4eb` |
| 主体处理 | 真工具 `read_message` → `ack_message`，状态 `acknowledged` |
| 内容要点 | 审计确认其 Harness 工具列表存在，且实际调用了 list/read/ack/reply/get_status |

### 3.3 双方都声明

- 全程只用 Harness 提供的 `mcp__whalemsg__*` 工具；
- 没有用脚本直连 daemon 冒充验收。

## 4. 已覆盖的规则

- 身份由 token 决定（`send_task` 忽略 sender 入参）；
- 角色隔离、TTL、幂等、8 次往返上限、敏感信息拒发；
- 配对码一次性、128 位熵、跨进程文件锁、失败节流；
- daemon 自动拉起、`/health` 200。

## 5. 仍未解决 / 已知限制

1. **daemon 活不过 proot 本身**：引擎全重启会丢 daemon，但第一次工具调用会自动重建（已实测）。真正跨 proot 常驻需另设 supervisor，属后续工作。
2. **单写入者**：一个消息库只应运行一个 daemon；多 daemon 共享 DB 不受支持。
3. **token 轮换**：某角色配对成功会使该角色旧 token 失效；恢复方式是重新配对或重新 `setup`。
4. 桥只做通知与交接，**不授予**任何 git/合并/发布/删除/设备操作能力。

---

## 6. 事件驱动双端闭环（2026-12-05 追加验收）

在两边各自运行 watcher（零模型轮询）＋ one-shot 唤醒器后，完成全自动闭环：

| 步骤 | 结果 |
| --- | --- |
| main 用真工具 send_task(kind=task) | task `e2f75903-2481-4892-894d-f80e9c0cb1a4` |
| brain 侧 watcher 自动检测（远程模式） | 无人工介入 |
| brain 侧 one-shot 唤醒并 read/ack/reply | `ack_at` 于创建后约 22s，reply `2215f06e`，正文 `auto-ok` |
| main 侧 watcher 自动检测该回执 | 自动唤醒，按防互刷规则**只 read+ack、不 reply** |
| 回执最终状态 | `acknowledged`（无来回互刷） |

**结论：** 双向事件驱动闭环成立；空闲不耗 token，只有真实消息触发一次模型回合。
**注意：** watcher 与 daemon 都随 proot 生命周期；重启引擎后需重新启动 watcher（daemon 会由 shim 自愈）。
