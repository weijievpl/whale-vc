# 工作日志（WORKLOG）

每轮自动化优化追加一条。格式固定，便于主人快速扫。

| 时间 | 任务 | 改动 | 测试 | PR | 结果 |
| --- | --- | --- | --- | --- | --- |
| 2026-12-05 | 消息桥打通 | 新增 tools/dsh-msg-bridge/*、docs/DSH_MSG_BRIDGE_* | 16/16 单测；双端事件闭环实测 | #4 | 验收通过，未合并 |
| 2026-12-05 | 可见性约定 | AUTOMATION_LOOP §9 + WORKLOG 骨架 | 审计经桥自动确认 | #4 | 生效 |

## 记录规则

- 每完成一轮（或每轮合并后）追加一行，不删旧行。
- 「测试」写真实结果；未跑写 `NOT RUN` 并注明原因。
- 「PR」写编号；「结果」写 merged / 待审计 / CHANGES / blocked。
- 关键事件（合并成功、失败回滚、待发布）另外发手机通知。
| 2026-12-05 | 实时同步验证 | sync-docs 3s 镜像到 DSH-Go | 手机副本 mtime 更新 | — | 生效 |
| 2026-12-05 | 修复 mode 字段被 f0_backend 污染 | EngineInfoFields.kt + RvcViewModel 委托 + 5→7 测试 | testProdDebugUnitTest 35 tests 0 fail | #5 | 审计 PASS（补边界用例后） |
| 2026-12-05 | 审计临时替代 | 外部审计 503，改用会话内 auditor 只读复核 | — | — | 已出 PASS + A–D 分级 |
| 2026-12-05 | 文档行号修正 | AutoProbe 引用 19-63→19-66 | — | #2 | 已修正 |
| 2026-12-05 | 符号链接测试假通过修复 | SafeZipInstallerTest 两处 return/runCatching → Assume | 17 tests 0 skipped/fail | #6 | 审计 PASS（含同文件第二处） |
| 2026-12-05 | 合并 PR #5/#6 | 自主合并（main d1502d1→6b0c1ef） | 35/17 tests 均过 | #5 #6 | merged |
| 2026-12-05 | 头像导入 32MiB 上限 | BoundedStreams + RoleManager + 7 测试 | 44 tests 0 fail；assembleProdDebug OK | #7 | merged ab6c538 |
| 2026-12-05 | MAX_ARCHIVE_BYTES 覆盖 | MaxArchiveBytesTest 3 用例（稀疏文件/边界/空包） | 3 tests 0 fail | #8 | merged d319d1c |
| 2026-12-05 | 性能口径说明 | README 注明端到端 vs 纯计算 | 文档改动 | #9 | merged 35c4220 |
| 2026-12-05 | MAX_ARCHIVE_ENTRIES 覆盖 | 8193 空条目 zip 拒绝测试 | 全量 48 tests 0 fail | #10 | merged 054a0fb |
| 2026-12-05 | Manifest 导出组件守卫 | 3 个只读 XML 测试 | 全量 51 tests 0 fail | #11 | merged 7dc7b61 |
| 2026-12-05 | Manifest 上限覆盖 | 256KiB 超限拒绝 + 4097 条拒绝（说明字节上限先触发） | 全量 53 tests 0 fail | #12 | merged ba6301c |
| 2026-12-05 | Updater 边界测试 | 当前版本号/asset 回退/大小/页面/资产名拒绝 | 全量 55 tests 0 fail | #13 | merged d2a14be |
| 2026-12-05 | 下载续传绑定 | 抽出 acceptsResume/acceptsFresh206 纯函数 + 2 测试 | 全量 57 tests 0 fail | #14 | merged 565a345 |
| 2026-12-05 | 指标口径/测试数一致性 | ROADMAP 口径说明 + SECURITY_REVIEW 测试数标注（22→57） | 文档改动 | #15 | merged 7030611 |
| 2026-12-05 | Archive 路径边界测试 | UTF-8 字节界/控制字符/空段/包含性 | 全量 62 tests 0 fail | #16 | merged a4331be |
| 2026-12-05 | 变调提示解析边界 | p/pitch/st、disk 前缀、±24、技术词拒绝 | 全量 68 tests 0 fail | #17 | merged c48fff6 |
| 2026-12-05 | 有界读取抽取 | BoundedStreams.readBounded + RoleManager 委托 + 4 测试 | 全量 72 tests 0 fail | #18 | merged 9a29492 |
| 2026-12-05 | 预设读取 64KiB 上限 | PresetFiles.read + PresetStore 委托 + 4 测试 | 全量 76 tests 0 fail | #19 | merged 21befd0 |
| 2026-12-05 | 坏 journal 保留备份 | 共享事务 corrupt journal 回归测试 | 全量 77 tests 0 fail | #20 | merged 44ac451 |
| 2026-12-05 | 重定向协议边界 | 相对解析 + file/js/ftp/无主机拒绝 + 大写 HTTPS | 全量 80 tests 0 fail | #21 | merged 920a4ef |
| 2026-12-05 | 更新 URL 白名单边界 | 主机/端口/路径/资产名/点段/编码点段 | 全量 84 tests 0 fail | #22 | merged a3d2167 |
| 2026-12-05 | Catalog 解析安全 | 空目录/大小SHA/明文镜像丢弃/镜像数上限 + 单测默认值配置 | 全量 89 tests 0 fail | #23 | merged af92225 |
| 2026-12-05 | Catalog 选择逻辑 | soc 大小写匹配 + authorized/v-socId 分组 | 全量 92 tests 0 fail | #24 | merged ba994ae |
| 2026-12-05 | 符号链接逃逸拒绝 | resolveContained 拒绝外部 symlink + 可见 skip | 全量 93 tests 0 fail | #25 | merged b67e97d |
| 2026-12-05 | 一键验证脚本 + 全量复核 | tools/verify.sh；93 单测 + prod/design 构建 | test 93/0、assembleProdDebug + assembleDesignDebug 均成功 | #26 | merged a4c0635 |
| 2026-12-05 | 缺 journal 不再误删备份 | 备份非空/不可读则保留；空备份清理 + 3 测试 | 全量 96 tests 0 fail；assembleProdDebug OK | #27 | merged cd650e8（审计 PASS） |
| 2026-12-05 | 安全硬化追溯索引 | docs/SECURITY_HARDENING_LOG.md（全部修复/测试+PR/commit） | 文档；基线 96 tests | #28 | merged 8a91d85 |
| 2026-12-05 | 保留事务诊断入口 | retainedSharedTransactions 只读列出待人工处理目录 + 测试 | 全量 97 tests 0 fail | #29 | merged 39f4ba4 |
| 2026-12-05 | 硬化索引可发现性 | README/ROADMAP/SECURITY_REVIEW 链接索引 | 文档改动 | #30 | merged 9a888ef |
| 2026-12-05 | 仓库密钥扫描 + 全量复核 | tools/check-no-secrets.sh；verify.sh 全跑 | 无密钥命中；97 tests；prod+design 构建成功 | #31 | merged 4ea5769 |
| 2026-12-05 | 角色目录助手测试 | isSharedReady 全文件要求 + rolesDir 创建 | 全量 99 tests 0 fail | #32 | merged |
| 2026-12-05 | benchmark active 有界读取 | BenchmarkActiveFile 64KiB + ViewModel 委托 + 2 测试 | 101 tests 0 fail；assembleProdDebug OK | #33 | merged |
| 2026-12-05 | 读取上限非法值 | zero/negative max 抛异常 2 测试 | 全量 103 tests 0 fail | #34 | merged |
| 2026-12-05 | verify 纳入密钥扫描 + 全量复核 | verify.sh 先跑 check-no-secrets | 扫描通过；103 tests；prod+design 构建成功 | #35 | merged |
| 2026-12-05 | 硬化索引更新 | 基线 103 tests + PR #29/#31-#35 条目 | 文档改动 | #36 | merged |
| 2026-12-05 | 批次终审 + 条件修复 | PR #37 补表头/5 条残留/WORKLOG 并入 main | 审计最终 PASS；main 110fb63 | #37 | merged 110fb63 |
| 2026-12-05 | 最终全量复核 | tools/verify.sh（密钥扫描+103 单测+prod/design 构建） | 扫描通过；103 tests 0 fail；双构建成功 | — | 验证完成 |
| 2026-12-05 | 预设读失败可观测 | PresetFiles.read 回调原因 + PresetStore Log.w + 2 测试 | 全量 105 tests 0 fail | #39 | 待合并 |
| 2026-12-05 | verify.sh 可移植 | 自动定位 JDK17/SDK，去掉硬编码用户路径 | verify.sh 全跑通过（105 tests + 双构建） | #40 | 待合并 |
| 2026-12-05 | 密钥扫描支持历史 + 降噪 | --history 可选扫描 git 历史；sk- 阈值 24 避免测试夹具误报 | 默认与历史扫描均通过 | #41 | 待合并 |
| 2026-12-05 | 诊断 trace 有界读取 | readUpTo 4096 替换 readText().take | 109 tests 0 fail（4 新） | #42 | 待合并 |
| 2026-12-05 | 进程输出有界读取 | su/getprop 输出 readUpTo 4KiB | 109 tests 0 fail；assembleProdDebug OK | #43 | 待合并 |
| 2026-12-05 | 索引更新到 109 | 基线 109 + PR #39–#43，移除已修残留 | 文档改动 | #44 | 待合并 |
| 2026-12-05 | readUpTo 边界 | 恰好 4096 全取；4097 截断不抛 | 111 tests 0 fail | #45 | 待合并 |
| 2026-12-05 | ZIP 限额一致性 | 常量关系 + DEFAULT_LIMITS 对齐 | 113 tests 0 fail | #46 | 待合并 |
| 2026-12-05 | copy 非法限额 | zero/negative 抛异常 2 测试 | 115 tests 0 fail | #47 | 待合并 |
| 2026-12-05 | 第二批自复核 | 抽查 #39/#40/#42/#43 commit 与 diff；#39 回调+Log.w 落实；#43 正常 su 输出远小于 4KiB | 未发现新增风险；会话内 auditor 两次运行失败，已如实记录 | — | 自复核完成 |
| 2026-12-05 | 第二批最终 verify | 密钥扫描 + 115 单测 + prod/design 构建 | 全部通过 | — | 验证完成 |
| 2026-12-05 | suExec 输出上限可配 | 默认 4KiB，dumpsys 录音事件用 1MiB | 115 tests 0 fail；prod 构建 OK | #49 | 待合并 |
| 2026-12-05 | dumpsys 上限源码护栏 | 断言 1MiB 调用与 suExec 默认 4KiB | 117 tests 0 fail | #50 | 待合并 |
| 2026-12-06 | 审计条件 (a)(b) 落实 | #49 放宽 dumpsys 上限 + #50 源码护栏 | 117 tests 0 fail | #49 #50 | merged 4edad9f / 5dd8d57 |
| 2026-12-06 | 索引更新到 117 | 补 #49/#50，更新残留（PresetFiles 已修、suExec 真机未验） | 文档改动 | #51 | 待合并 |
| 2026-12-06 | **P0：deleteRole 误删外部模型** | 删除路径与 `resolveRoleDir` 彻底解耦；五层防线（禁 `disk:`／校验单级 ID／`resolveContained`／父目录严格等于 rolesDir／manifest `model_id` 一致）；两处弹窗收起 `disk:` 删除入口 | 130 tests 0 fail（+13）；旧实现回灌实测 3 个用例失败；prod+design 构建成功 | #52 | 已合并 |
| 2026-12-06 | **路线 A1：续传遇 CDN 签名重定向失效** | 续传绑定键改为「规范源 URL + expectedSize + 归一化 SHA-256」（不再比对瞬态 `effectiveUrl`）；`.part-source` 有界读取 4096B；已下满待校验走本地短路（不再发必然 416 的 Range）；落盘抽 `finalizePart` | 126 tests 0 fail（+9）；密钥扫描 0 命中；prod+design 构建成功 | #53 | 已合并 |
| 2026-12-06 | **路线 A2：外部 ZIP 单次流导入** | `copyZipStreamBounded` 循环读满 4 字节校验 `PK\x03\x04` + 单次流 2 GiB 有界拷贝；`importUri` 的 SIZE 元查询加 `runCatching` 降级；`importExternalZip` 删除重复 `openInputStream` | 127 tests 0 fail（+10）；密钥扫描 0 命中；prod+design 构建成功 | #54 | 已合并 |
| 2026-12-06 | **GitHub Actions 自动 CI + 防造假护栏** | `.github/workflows/verify.yml`（密钥扫描 + 单测 + prod/design 构建，public repo 免分钟）+ `tools/ci-assert-tests.py`（严格 XML 解析、逐 testcase 核对、拒绝 skipped、≥149 棘轮下限）+ `tools/test-ci-assert-tests.py` 正反自测 | 本机自测全过；GitHub Actions 实跑全绿 | #55 | 已合并 |
| 2026-12-06 | **路线 A3：重命名收口 + IO 化 + 残留备份清理** | `renameRole` 与 `deleteRole` 共用 `resolveOwnedRoleDirLocked()` 并持锁、原子写回 manifest；`RvcViewModel` 角色删/改迁到 `Dispatchers.IO`；新增 `retainedSharedSummary` / `purgeRetainedSharedTransactions`（只删无 journal 孤立备份、不跟随软链）+ 设置页按需显隐入口与二次确认 | 160 tests 0 fail 0 skip（+11）；变异自证 2 例失败；密钥扫描 0 命中；prod+design 构建成功 | #56 | 已合并 |
| 2026-12-06 | **0.5.1 热修：Notice 全局提示 + 停机终态快照 + 世代/生命周期串行化（#58 共 11 轮审计返工）** | `GlassAppShell` 顶层渲染 `vm.notice` 胶囊（底栏上方、3 行上限、4s 自动消退、点击关闭、`navigationBarsPadding`、z-order 在底栏之后）；新增 `StatusSnapshot` 原子写停机终态，`writeLock` + 会话世代号 + `lifecycleLock` 串行化停机清理与快速重启；`importExternalZip` 失败补 `Log.w`/`RvcDiagnostics` 且 URI 截断脱敏 | 182 tests 0 fail 0 skip（+13 本轮新增用例）；变异自证 4 处；verify.sh 与 GitHub Actions 双绿 | #58 | 已合并 |
| 2026-12-06 | **构建配置可移植化：清 3 处本机硬编码**（含审计 B1：verify.sh 改 POSIX 安全传参 + 5 例 shell 回归） | `gradle-wrapper.properties` 改官方 https + `distributionSha256Sum` + `validateDistributionUrl=true`；`gradle.properties` 删 `org.gradle.java.home` / `android.aapt2FromMavenOverride`；`tools/verify.sh` 仅在非 x86_64 或设了 `AAPT2_OVERRIDE` 时自动追加 aapt2 覆盖；CI 删掉临时 `sed` 补丁；新增 `BuildConfigPortabilityTest` 防回退护栏；README 补构建可移植说明 | 本机离线 verify.sh 全绿（164 tests 0 fail）；CI 无 sed 原样跑 | #57 | 已合并 |
| 2026-12-07 | **v0.5.1 Step 1 发版准备** | 版本升至 0.5.1/253；归档 CHANGELOG；#52–#58 WORKLOG 清账；release.sh ARM64 aapt2 Bash 数组安全参数支持 | verify.sh 全绿（182 tests 0 fail 0 skip，双变体构建成功，密钥扫描 0 命中）；CI Run 47814429045 三 Job 全绿；签名核对：本机 debug 证书与 v0.5.0 Release 不同（需 Step 2 决策）；未打 tag/未建 Release/未装机 | #59 | 已合并 3637c90 |
| 2026-12-07 | **正式 Release 签名 + Updater 放行 app-release.apk + 云端自动发版流水线（PR #60）** | `build.gradle.kts` 新增 `signingConfigs`：仅 4 个 `WHALEVC_KEYSTORE_*` 环境变量注入，三态 fail-closed（4 个全齐才绑定 release 签名、1–3 个即 `error(...)` 中止、4 个全空保持未签名且**绝不**回退 debug 签名）；`Updater.requireGithubReleaseApkUrl` 改为 `ALLOWED_APK_ASSETS = setOf("app-release.apk", "app-debug.apk")` + 严格两段 `<tag>/<asset>` 解析（拒多级子路径、`..`、`%2F..`）；新增 `.github/workflows/release.yml`（`workflow_dispatch` 手填 tag + `vX.Y.Z` tag push；版本一致性与干净工作区闸门；同名 Release 防覆盖；质量闸门复用 verify 配方；Secrets 临时解码 `chmod 600` + `always()` 清理；apksigner/aapt2 自检；生成 `update.json` 并 `gh release create`）；CHANGELOG 补 0.5.1 升级提示；单测棘轮 182→185 | `verify.sh` 全绿（185 tests 0 fail 0 skip，prod/design 双变体构建成功，密钥扫描 0 命中）；变异自证：删掉 `app-release.apk` 白名单后 `accepts release apk url and asset fallback` 立即失败，恢复后 185/0/0；`test-ci-assert-tests.py` 15/15、`test-verify-args.sh` 5/5 | #60 | 已合并 98fef7d |
| 2026-12-07 | **正式发布 v0.5.1 + 根 update.json 同步（PR #61）** | 云端正式签名 Release `v0.5.1` 已发布（app-release.apk + update.json）；将发布资产 update.json 原样同步到仓库根目录，备用 raw 通道与 Release 元数据字节一致 | release.yml Run 47842534186（build-and-sign / publish 两 Job success）；Release APK 89,308,615 bytes，SHA-256 `1e409676ddd1999ef70a3898c083e737c5c41f6e314c9a55c810fc49bef86afd`；证书 SHA-256 与授权锚点匹配；PR #61 CI 结果待跑 | #61 | 待合并 |
