# 安全硬化与测试记录（可追溯索引）

本文件汇总 2026-12-05 的自主安全优化循环，供审计/维护者按 commit 与 PR 复核。
**范围约束：** 未安装 APK、未做真机/设备操作、未碰 `/sdcard/models`、未改推理算法/音频参数/模型架构。

## 修复类

| 项 | 内容 | PR / commit | 证据 |
| --- | --- | --- | --- |
| mode 字段污染 | `modeField` 在 ` f0_backend=` 处截断，纯解析抽 `EngineInfoFields` | #5 / ff64803 | 7 个 JVM 测试 |
| 符号链接测试假通过 | 两处静默 `return` → `Assume.assumeTrue`（可见 skip） | #6 / 6b0c1ef | SafeZipInstallerTest 17 tests |
| 头像导入无上限 | 32 MiB 上限，抽 `BoundedStreams.copyBounded` | #7 / ab6c538 | 44 tests + assembleProdDebug |
| 缺 journal 误删备份 | 备份非空/不可读→保留；仅空备份清理（含 I/O null fail-open 修正） | #27 / cd650e8 | 21 tests，审计 PASS |
| 预设读取无上限 | `PresetFiles.read` 64 KiB 上限 + 坏 JSON/缺文件返回 null | #19 / 21befd0 | 4 tests |

## 测试补强类

| 项 | 覆盖 | PR / commit |
| --- | --- | --- |
| MAX_ARCHIVE_BYTES 2 GiB 上限 | 稀疏文件超限/恰好边界/空包 | #8 / d319d1c |
| MAX_ARCHIVE_ENTRIES 8192 | 8193 空条目被拒 | #10 / 054a0fb |
| Manifest 导出组件守卫 | launcher 或 permission、仅 zip MIME、FileProvider 不导出 | #11 / 7dc7b61 |
| Manifest 大小/条目上限 | 256 KiB 超限拒绝、4097 条拒绝 | #12 / ba6301c |
| Updater 边界 | 当前版本号/asset 回退/大小/页面/资产名 | #13 / d2a14be |
| Updater URL 白名单 | 主机/端口/路径/点段/编码点段 | #22 / a3d2167 |
| 下载续传绑定 | 206 & Content-Range 起点=已下载量；全新 206 从 0 | #14 / 565a345 |
| 重定向协议边界 | 相对解析、file/js/ftp/无主机拒绝、大写 HTTPS | #21 / 920a4ef |
| Archive 路径边界 | UTF-8 178/179 字节、控制字符、空段、包含性 | #16 / a4331be |
| 符号链接逃逸 | resolveContained 拒绝外部 symlink | #25 / b67e97d |
| Catalog 解析/选择 | 大小+sha 必填、明文镜像丢弃、soc/authorized 匹配 | #23, #24 / af92225, ba994ae |
| 坏 journal 保留备份 | corrupt journal 时不删除 | #20 / 44ac451 |

| 项 | 覆盖 | PR / commit |
| --- | --- | --- |
| 保留事务诊断入口 | 只读列出无 journal 非空备份 | #29 / 39f4ba4 |
| 仓库密钥扫描 | `tools/check-no-secrets.sh`，无命中 | #31 / 4ea5769 |
| 角色目录助手 | isSharedReady / rolesDir | #32 / 6c64bae |
| benchmark active 有界读取 | 64 KiB，坏 JSON→null | #33 / 48430db |
| 读取上限非法值 | zero/negative 抛异常 | #34 / e69c759 |
| verify 纳入密钥扫描 | 一条命令跑 扫描+单测+双构建 | #35 / 509f239 |

| 预设读失败可观测 | PresetFiles 回调原因 + Log.w | #39 / 07c2614 |
| verify.sh 可移植 | 自动定位 JDK/SDK，去硬编码路径 | #40 / adb71ff |
| 密钥扫描支持历史 | 可选 --history；sk- 阈值 24 降噪 | #41 / 734c873 |
| 诊断 trace 有界读取 | readUpTo 4 KiB 替代整份读入 | #42 / 98b123c |
| 进程输出有界读取 | su/getprop 输出 readUpTo 4 KiB | #43 / 7ad7d8c |

| 索引更新（109） | 文档 | #44 / 36d2bc9 |
| readUpTo 边界 | 恰好/超一字节截断 | #45 / a84e5a4 |
| ZIP 限额一致性 | entry≤total≤archive、DEFAULT_LIMITS | #46 / 335e622 |
| copy 非法限额 | zero/negative 抛异常 | #47 / c70d1ac |

| suExec 输出上限可配 | 默认 4 KiB；dumpsys 录音事件 1 MiB | #49 / 4edad9f |
| dumpsys 上限源码护栏 | 断言 1 MiB 调用 + suExec 默认 4096 | #50 / 5dd8d57 |
| **deleteRole 误删外部模型** | 删除不再复用 `resolveRoleDir`；五层纵深（禁 `disk:`／ID 校验／`resolveContained`／父目录==rolesDir／manifest 自证）；两处弹窗收起 `disk:` 删除入口 | #52 / 待合并 |

## 验证方式

- 一键复现（本机）：`sh tools/verify.sh`（JVM 单测 + prod/design debug 构建，离线、不安装）
- 一键复现（官方机器）：`.github/workflows/verify.yml` —— 每个 PR / push 到 `main` 时由 GitHub Actions 自动跑
  密钥扫描 + 全量 JVM 单测 + prod/design debug 构建，结果直接显示在 PR 页面，**不依赖任何一方口头声明**
- 防造假护栏：`python3 tools/ci-assert-tests.py` —— 严格 XML 解析 + 逐 `<testcase>` 交叉核对，
  断言「用例数 == 源码 `@Test` 注解数」「`failures == errors == skipped == 0`」「用例数 >= 棘轮下限」，
  防止删测试 / `@Ignore` 静默跳过 / 伪造或截断测试报告凑绿
- 当前基线：**160 个 JVM 单测通过（149 + 路线 A3 的 11）；assembleProdDebug / assembleDesignDebug 成功**
- 回归用例自证：把 `deleteRole` 回退成旧实现后 `DeleteRoleSafetyTest` 有 3 个用例失败（`disk id must not delete the onnx directory it resolves to` / `disk fallback directory is not deleted by a non-matching id` / `deleteRole must not reuse resolveRoleDir`），恢复修复后 13/13 通过
- **能力边界**：以上只覆盖 JVM 单测 + debug 构建，**不覆盖**真机 QNN/HTP、ContentProvider 一次性流、弱网断点续传、release 签名
- 未运行：真机、设备、Root、真实 provider/更新服务器测试（NOT RUN）

## 已知残留（需负责人/真机决策）

- ~~无 journal 的非空共享事务会被保留，但当前无日志/清理入口（可能占数百 MB）~~：已由路线 A3（PR #56）补齐——设置页在**确有残留时**才显示「异常残留备份」行（含数量/占用与二次确认），只删无 journal 的孤立备份；含 `journal.json` 的未提交事务与 `models/`/`periphery/`/`roles/`/`shared_manifest.json` 一律保留，且**不跟随符号链接**。
- 更新清单/Catalog 无离线签名，信任根仍是 GitHub 账户（见 `SECURITY_REVIEW_0.5.1.md`）。
- Debug 签名不适合公开发布；正式签名/迁移策略待负责人决定。
- 单机型（SM8750/V79）验证，其他 SoC 未验证。
- 密钥扫描只覆盖**已跟踪文本文件**（`git ls-files` + `grep -I`），不扫 git 历史、二进制或未跟踪文件。
- `docs/ai/WORKLOG.md` 原先只在 `feat/dsh-msg-bridge` 分支；本文件同批已将其并入 `main`。
- 32 MiB 头像上限只测了通用 `BoundedStreams`，没有直接测头像导入路径（需要 SAF/Android 环境）。
- ~~`PresetFiles.read` 移除原 `Log.w` 后静默~~：已由 #39 用回调 + `Log.w` 恢复。
- `suExec` 默认 4 KiB 截断对普通调用无影响；dumpsys 录音事件已单独放宽到 1 MiB，但**未在真机验证**（不允许设备操作）。
- `deleteRole` 新增的 `recoveryLock` 与两处弹窗文案的界面效果**未在真机目视验证**（本轮不允许装机）；仅保证编译通过 + 源码级护栏。
- ~~`renameRole` 仍走 `resolveRoleDir`，因此对 `disk:` 角色仍会改写外部目录里的 `manifest.json`~~：已由路线 A3（PR #56）收口——`renameRole` 与 `deleteRole` 共用 `resolveOwnedRoleDirLocked()`（5 层防线），持 `recoveryLock`，写回改**同目录临时文件 + 原子替换**（`fd.sync()` → `ATOMIC_MOVE`），`disk:` 一律拒绝。
