# WhaleVC 0.5.1 独立安全审计结果

## 总结

- 仓库：`https://github.com/weijievpl/whale-vc`，分支 `main`
- HEAD：`f5b87c7dab9a51e2ba289e6a5bda44439a52c6cd`（与交接包记录一致）
- 基线：`3301422`
- 审计范围：该基线到 HEAD 的安全改动；ZIP 导入/事务、下载器与更新器、Root helper 调用、Manifest/FileProvider 与外部 ZIP 入口
- 工作树：审计时干净；未修改源码、未提交或推送
- 工具/skills：源码人工审阅；两位独立只读子审阅者交叉检查。未安装额外审计技能
- Verdict：**PASS WITH FINDINGS**（静态审阅结论；未完成构建/测试验证）
- 是否建议进入正式 Release：**有条件／当前不建议直接据此宣称安全发布**。至少先决定并处理 F-01 与 F-02；F-03 应修复或给出资源上限论证，并在具备 Android 构建环境后补跑测试、双 flavor 构建及 release merged manifest 检查。现有 debug 签名不适合公开发行。

## Findings

| ID | 严重度 | 位置 | 摘要 |
|---|---|---|---|
| F-01 | P3（本地导入的可用性/数据保留风险，设计边界） | `RoleManager.kt:472–497,602–615`；`SafeZipInstaller.kt:235–263` | 用户导入同 ID 的不完整角色 ZIP 时，可用角色会被静默替换为不完整角色；包内哈希校验不等同于完整性准入。产品本身允许导入并标记不完整角色，因此不完整导入单独不构成缺陷。 |
| F-02 | P2（数据完整性/可用性，异常布局） | `SafeZipInstaller.kt:133–150,217–233` | shared 事务可把目录型目标移入备份；回滚只恢复 `backup.isFile`，失败时可能递归删除包含旧数据的事务备份。 |
| F-03 | P2（资源耗尽/可用性） | `SharedDownloader.kt:166–170,211–225` | 下载循环先把每个响应块写入 `.part`，EOF 后才与 expectedSize 比较；没有在写入前以声明大小/硬上限截断实际响应。 |

### F-01：不完整角色包可覆盖现有可用角色

- 严重度：P3（本地导入的可用性/数据保留风险，带有产品设计边界；不是路径逃逸或代码执行）。产品明确允许导入不完整角色并在列表中标记/禁用启用；本 finding 仅针对同 ID 覆盖完整角色时没有确认或保留旧版本的风险。若同 ID 覆盖本来就是预期操作，可将其记录为设计限制而非漏洞。
- 证据：`RoleManager.importZipFile` 读取并校验 `model_id`、哈希和内外 ID 后直接调用目录事务替换，未在替换前检查模型必需文件集合（`RoleManager.kt:472–497`）；`readExpected` 仅约束清单有 1..4096 条、相对路径及 SHA 格式（`RoleManager.kt:602–615`）。`promoteDirectoryTransactionally` 随后将旧目标移入备份并安装新目录（`SafeZipInstaller.kt:235–263`）。模型完整性目前另在扫描/UI 层报告，不构成导入准入。
- 最小复现：先安装一个包含有效推理所需模型文件的 `model_id=foo` 角色；生成根 manifest 指向 `foo` 的 ZIP，其 `files` 仅列出 `junk.bin` 且 SHA 正确；导入后会替换原 `foo` 目录，但新角色不具备可用模型文件。
- 影响：用户可用角色被同 ID 的错误/恶意 ZIP 覆盖，导致模型不可用；影响完整性和可用性。若旧备份后续清理，还可能失去便捷恢复路径。
- 建议：保留“导入不完整角色以供诊断”的能力；但同 ID 已有完整角色时，在覆盖前明确提示并要求确认，或保留可恢复备份/提供回滚。增加覆盖场景 JVM 回归测试。
- 验证状态：静态代码审阅及独立复核；本环境未运行 JVM 测试。

### F-02：shared 回滚对目录型目标的恢复不完整

- 严重度：P2（需已有异常/损坏文件布局；属于事务故障恢复边界）
- 证据：事务建立 `existed` 时检查目标 `exists()`，随后对这些路径调用 `renameTo(backup)`，没有要求目标为普通文件（`SafeZipInstaller.kt:133–150`）。回滚只在 `backup.isFile` 时恢复；之后无条件 `transactionDir.deleteRecursively()`（`SafeZipInstaller.kt:217–233`）。
- 最小复现：将某个受支持 shared 目标（例如 `models/hubert_mix_def_t4800.bin`）预置为含数据的目录；再使后续目标的父路径冲突（例如 `filesDir/periphery` 是普通文件），触发一个 otherwise-valid shared ZIP 导入。前序目录可被移到备份；后续安装失败时恢复跳过目录备份，事务目录清理会删除旧目录及其数据。
- 影响：异常布局下 shared 更新失败可能永久丢失原目录数据，并留下部分更新状态。
- 建议：导入前明确拒绝目标路径中非普通文件/符号链接及非目录父路径；或让 journal 记录对象类型并对文件、目录都进行安全恢复。事务清理前验证所有备份均已还原或明确保留。添加目录目标和故障注入测试。
- 验证状态：静态代码审阅及独立复核；未运行故障注入。

### F-03：模型下载在 EOF 前没有实际响应体大小上限

- 严重度：P2（需用户触发下载且网络源返回大流量响应）
- 证据：入口仅校验声明的 `expectedSize` 在 1..2 GiB（`SharedDownloader.kt:166–170`）；响应读取循环每次读取后立即写入 `.part` 并增加累计字节（`SharedDownloader.kt:211–220`）；仅在 EOF 后比较期望大小（`SharedDownloader.kt:224–225`）。没有在写入前拒绝 `downloaded + n > expectedSize` 或硬上限。
- 最小复现：对 `download` 提供合法 HTTPS 来源和 `expectedSize=1`，服务端以 chunked/未知长度或较大响应持续输出。观察 `.part` 在直到 EOF/连接结束之前持续增长；最终会因大小不符失败，但此前已消耗磁盘。
- 影响：恶意/异常可信源或被劫持镜像可消耗设备可用存储，引发下载失败或其他应用/系统功能受影响。目录 SHA 可以阻止错误内容最终通过校验，但不能防止传输阶段资源耗尽。
- 建议：读取响应时在每次写入前用溢出安全的累计检查，超过 `expectedSize` 或绝对上限立即断开并清理/隔离 `.part`；对恢复下载同样验证已有 part 不超过声明大小。增加未知长度和超长响应测试。
- 验证状态：静态代码审阅及独立复核；未运行 mock 网络测试。

## 按要求审计的五类边界

1. **ZIP/角色/shared 导入：** 已确认路径验证拒绝绝对路径、反斜杠、冒号、控制字符、空段、`.`/`..`，且以 canonical containment 约束路径（`ArchivePathSafety.kt:33–64`）；对 ZIP 条目数、压缩输入大小、展开单文件/总量设上限并检查重复项、SHA；角色包先 staging 再事务提升。发现 F-01、F-02。未在真机/Android 文件系统进行 symlink 或断电注入测试。
2. **应用内更新：** 静态看到元数据强制 HTTPS、有限大小、SHA、版本码；APK URL 限定为本仓库 GitHub Release `app-debug.apk`，下载后核对包名、当前 signer hash 和 versionCode（`Updater.kt`）。实现者披露自定义 HTTPS 更新源仍是用户信任边界，签名轮换可能被保守拒绝。未验证线上 Release APK 与 update.json 实物、真实 PackageManager 解析/安装器行为。
3. **Catalog / 角色下载 / 镜像：** Catalog 条目大小/SHA 与 HTTPS URL 校验、下载后 SHA/大小检查可见；HTTPS+同源 SHA 不是独立发布者认证，GitHub/目录源账号被攻破仍可替换清单和资产。SharedDownloader 有 F-03。未对 DNS rebinding、私网地址/重定向目标白名单做实际网络验证。
4. **Root helper / `su -c`：** `DeviceGuard.suExec` 与 `VirtualMicEngine.suExec` 的 shell 包装函数可接受字符串命令；静态复核见到的动态路径来自 App 私有路径并以单引号包裹，PID/端口/preset 来自系统或固定/枚举来源，未确认可由外部 ZIP 名称、URI 或显示名注入的可利用输入。仍建议未来将字符串 shell 命令替换为固定操作码/参数协议。未执行 Root 命令或设备测试。
5. **Manifest / FileProvider / 外部 URI：** 源 Manifest 的主 Activity 导出用于 launcher 与 ZIP 分享；ZIP 导入会做 URI 类型/头部/大小和内容校验。磁贴服务受 `BIND_QUICK_SETTINGS_TILE` 保护；服务/停止广播接收器 `exported=false`；FileProvider `exported=false` 且只授予 URI 权限，路径限定 `cache/diagnostics`、`cache/updates`、`cache/converted`。Debug instrumentation 与 benchmark Activity 位于 debug source set。未检查 merged `prodRelease` manifest/DEX，因为没有 Java/Gradle/Android SDK。

## 验证记录

- 远端 `main` 核对：`git ls-remote https://github.com/weijievpl/whale-vc.git refs/heads/main` 返回 `f5b87c7dab9a51e2ba289e6a5bda44439a52c6cd`。
- 本地工作树：clone 后干净，HEAD 与 `origin/main` 一致。
- 基线 diff：`3301422..origin/main`，19 个文件，约 1482 insertions / 211 deletions。
- `:app:testProdDebugUnitTest`：**未运行**。命令失败于环境检查：`JAVA_HOME is not set and no 'java' command could be found in your PATH.`
- `:app:assembleProdDebug` / `:app:assembleDesignDebug`：**未运行**，同样缺 Java/Gradle/Android SDK；未安装任何构建工具。
- merged `prodRelease` manifest：**未验证**，缺 Java/Android SDK。
- 设备/虚拟副屏：未安装 APK、未运行 Root/ADB 命令、未读取或操作手机模型数据；未使用实体主屏。虚拟副屏权限状态曾报告 active，但观察调用返回 `USER_CONFIRM_UNAVAILABLE`，本审计通过本地工作区完成。
- 线上更新清单与 Release 二进制、PackageManager APK 身份核验、真实外部 URI provider、真实 Root helper、真实通话：未验证。

## 已确认的剩余风险与发布限制

- Catalog / update metadata 没有固定公钥的独立数字签名；HTTPS/TLS 与同一信任源提供的 SHA 不能防止发布账号/仓库凭据失陷。
- 当前交接记录为 debug 签名/没有正式 release keystore；不可将本次代码审阅或未来 debug 构建成功等同于可公开分发 Release。
- signer 证书轮换可能被拒绝；没有设备端更新/安装验证。
- 本次未完成自动化测试与构建，不能宣称修复完整或 release-ready。

---

## 维护方复核与验证（2026-12-04）

三项 findings 均已复核为真实问题，并由合作伙伴在 `security/partner-fixes` 修复（`814f1f7`、`8c16a55`），
维护方在有 JDK 17 / Android SDK 的环境复验后合并入 `main`（合并提交 `a4cb97f`）。

复验结果：

| 项 | 结果 |
|---|---|
| `:app:testProdDebugUnitTest` | 30 项通过（ArchivePathSafety 3 / SafeZipInstaller 17 / SharedDownloaderSafety 5 / UpdaterSafety 5），0 失败 |
| `:app:assembleProdDebug` | 通过（离线） |
| `:app:assembleDesignDebug` | 通过（离线） |
| `git diff --check` | 通过 |

仍成立的范围限制：本复验只覆盖 JVM 测试与 debug 变体构建，**没有**安装 APK、没有真机/provider/Root 测试、
没有 release 签名验证；Catalog/update 清单仍无独立数字签名。
