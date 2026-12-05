# 鲸变 0.5.x 安全复核（2026-12-03）

范围：0.5.0 `main`（基线 `3301422`），审阅应用代码、Manifest 与构建配置；不安装 APK、不卸载应用、不访问或改动手机模型数据。测试在仓库本地 JVM 单元测试运行，双变体仅构建未安装。

## 修复项

### 1. 外部角色 ZIP / shared ZIP
- `model_id` 限制为单层目录名，UTF-8 长度不超过 178 字节，确保 `.backup-<id>-<13 位时间戳>` 不超过 200 字节文件名限制。
- 清单文件限制 256 KiB / 4096 文件；manifest 之前的条目也计入 ZIP entry/解压上限；导入压缩源限制 2 GiB；展开后单文件 1 GiB、总展开 2 GiB、ZIP 条目 8192。
- entry 与清单路径拒绝绝对路径、`..`、空路径段、反斜线和控制字符；用 canonical containment 解析；角色 ID 与目录名必须一致；扫描跳过点目录。
- 角色包先写入 `.import-*`，验哈希与内外 manifest ID 后才换入旧目录。启动/扫描/导入时恢复未完成 `.backup-*`，再清理失效暂存目录；若恢复失败保留备份，不删除唯一旧数据。
- shared.zip 只允许且要求完整的 `REQUIRED_SHARED` 文件集合；先暂存验全哈希（大小写规范化），写 journal，逐文件备份后替换，异常或下次启动按 journal 回滚。启动、角色扫描、导入时恢复共享事务，并清理残留导入暂存。

### 2. 在线目录与模型下载
- Catalog 响应限 2 MiB，shared/role/file 条目和镜像数受限；所有镜像 URL 必须是无 userinfo 的 HTTPS 地址；每个下载条目要求正格式 SHA-256 和 1 B–2 GiB 大小。Catalog 与 model builder 仓库仍由 HTTPS/TLS + 文件哈希信任，未做独立签名。
- 下载器逐跳处理 HTTPS redirect，拒绝降级到 HTTP；续传 `.part` 仅当最终来源 URL 相同、Content-Range 与偏移匹配时追加；完成后必须匹配目录给定大小和 SHA-256，再替换正式目标。
- 在线 role ID 在用于临时路径前校验，安装时强制 ZIP manifest `model_id` 等于目录授权条目的 ID。

### 3. 应用内更新器
- 更新元数据优先从 GitHub Release / raw GitHub 直连读取，移除“同一个镜像同时提供 APK 与其 SHA”的内置元数据镜像路径；自定义源仍允许用户明确配置为 HTTPS，**因此自定义源可自定义其更新内容**，只适用于用户主动信任的自托管服务器。重定向逐跳保持 HTTPS。
- 必须提供 SHA-256、有限正数 size、`version_code` 且不得低于当前 BuildConfig；APK URL 限制为 GitHub 本仓库 release 的 `app-debug.apk`。
- 下载后先验 SHA-256，再用 PackageManager 解析 APK 并核对 applicationId、当前已安装签名证书 SHA-256、APK versionCode 与清单一致且不低于当前版，之后才交给系统安装器。
- 发布脚本开始生成 `version_code` 字段。

## 按用户要求审查的其他边界

### Root helper / `su -c`
检查 `DeviceGuard.suExec` 的调用：当前仅 `id`、固定 `/data/adb/ksu` 探测、固定 `dumpsys audio`/`grep` 诊断字符串；`VirtualMicEngine` 拼接项来自 App 私有 `filesDir`、固定 asset 文件名/端口、系统 PID 和枚举 preset 列表，路径已用单引号括住，不含 UI 自由文本。当前未发现可由音色名、URI 或用户输入注入 shell 的路径。约束：新调用不要拼接 URI、显示名或未经校验的外部字符串；更长期可把 helper 改为参数数组/固定操作码协议。

### AndroidManifest / FileProvider
- `RvcComposeActivity` exported 是必要的 launcher 与外部 ZIP 分享入口；入参仍经过 URI scheme/MIME/ZIP header、字节数、manifest、路径和哈希检查。
- `WhaleVcTileService` exported 但受系统签名级 `BIND_QUICK_SETTINGS_TILE` 保护，是 Android 磁贴要求；启动动作由系统 tile 点击触发，仅调用本 App Activity，不提供外部 intent-filter。
- `RvcAudioService`、`RvcStopReceiver` 为 not exported；`FileProvider` 为 not exported 且仅 grant URI permission。provider roots 只包含 `cache/diagnostics`、`cache/updates`、`cache/converted`，未暴露 files/root。
- Debug instrumentation 与 BenchmarkDiagnosticActivity 位于 `src/debug`，release APK 不合并该 debug source set；当前检查的是 prodDebug/designDebug 测试构建，未产出或安装 release APK。

### 外部 ZIP URI
- VIEW/SEND URI scheme 限 `content`/`file`；如有 MIME 则只接受 ZIP 常见类型或 `.zip` 名；URI provider 查询可能抛异常时有安全兜底；导入阶段复制限制 2 GiB 且验 ZIP 根 manifest。权限/URI 失效会显示导入失败而不崩溃。
- URI 被重复打开（header 预检一次、受限导入再打开一次）；少数一次性 provider 可能拒绝第二次读取，但表现是可见失败，不导致越界写入。后续可以合并成单次缓存流以兼容一次性 provider。

## 测试与复现

执行：

```sh
cd android
./gradlew :app:testProdDebugUnitTest --offline --max-workers=1 --no-daemon
```

本环境使用 Gradle 8.14.4 / JDK 17、本地依赖缓存和 JUnit 4.13.2、`org.json:json:20160810` 测试实现；不是手机 instrumentation 测试。最终 `:app:testProdDebugUnitTest`、`:app:assembleProdDebug`、`:app:assembleDesignDebug` 均以 `--offline --max-workers=1 --no-daemon` 成功。测试结果：该轮为 4 个测试类、合计 22 个 JVM 单元测试通过（**截至 2026-12-05，后续新增安全测试使总数增至 57；本条保留原始记录，不表示当前数量**）。`SafeZipInstallerTest` 构造真实 ZIP local/central records，验证 entry 路径穿越、`model_id=../victim`、清单哈希篡改、重复 ZIP entry、超过 1 GiB 的 entry、超出配置总展开量、共享件旧文件保留、角色备份恢复、共享事务恢复、内外 ID 不一致。`UpdaterSafetyTest` 覆盖无 SHA/无 versionCode、HTTP、非 GitHub APK URL 和 versionCode 回退；`SharedDownloaderSafetyTest` 覆盖 HTTP/userinfo 镜像 URL 与 HTTPS→HTTP 重定向拒绝。

## 暂未完成 / 风险

1. **签名仍是 debug 签名**，当前交接/本地构建不能宣称为面向公众的安全 Release。引入 release keystore 会造成签名不匹配，按交接铁律不得擅自替换；需负责人提供稳定 keystore/迁移决策。
2. Catalog 和 update.json 仍以 HTTPS/GitHub 仓库信任根为依据，没有离线签名的清单签名方案。APK SHA 可抵御单个镜像篡改，但 GitHub 账号/仓库凭据被攻破时仍可发布一致的恶意清单与 APK；建议后续设计 Ed25519 签名并把公钥固定在 App。
3. APK 签名匹配当前安装证书；证书轮换将被保守拒绝，除非加入 Android signing lineage 验证。
4. 本轮未做真实第三方 App 通话验收，也未在手机安装任何构建产物；验证只包含本地 JVM 测试和 offline 双 flavor 构建。
5. shared 多文件替换不是文件系统单操作原子提交；journal + 备份让进程中断后可恢复。突发断电时应在下次启动回滚；恶意/损坏 journal 为避免丢唯一数据会保留现场并停止清理。

---

后续自主安全硬化与新增测试的完整索引见 [`SECURITY_HARDENING_LOG.md`](SECURITY_HARDENING_LOG.md)。
