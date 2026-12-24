# 交接文档 · 鲸变 WhaleVC 0.5.0（2026-12-01 ~ 12-02 工作总结）

> 写给接手的 AI / 开发者。先读本文，再读 `README.md`、`CHANGELOG.md`、`docs/ROADMAP.md`。
> 更早期的历史交接见 [`archive/HANDOVER.md`](archive/HANDOVER.md)（里面的包名 `com.rvc.app` 已过时，以本文为准）。

## 0. 一句话
安卓本地实时 RVC 变声器：推理全在手机（高通 QNN HTP NPU），Root 注入 AudioPolicy 把变声送进微信/QQ/游戏。
仓库 `https://github.com/weijievpl/whale-vc`（`main`，GPL-3.0）。当前版本 **0.5.0 / versionCode 252**，Release `v0.5.0` 已发布。

## 1. 铁律（务必遵守）
1. **只用临时 Root（`su -c`）**，绝不碰系统分区：`/system /vendor /product /odm /system_ext /boot /dev/block/*`、`remount`、系统级 Magisk/KSU 模块。
2. **未备份绝不卸载 / 清数据**。模型体积约 640 MB（QNN ctx 编译件，PC 才能重编），丢了很麻烦。
3. 不为跑分改测试条件，不隐瞒失败数据；不收录未授权音源/模型。
4. 不 force-push `main`；**永不打印 GitHub token**。
5. 回复用户用**简洁、诚实的中文**。

## 2. 包名与 flavor
| flavor | applicationId | 用途 |
|---|---|---|
| prod | `com.whalevc.app` | 正式版「鲸变」（0.5.0 起；此前 `com.rvc.app`） |
| design | `com.whalevc.design` | UI 测试版「鲸变 UI」，可与正式版共存 |

- Kotlin `namespace` 仍是 `com.rvc.app`（包名/JNI 符号没动），只有 `applicationId` 变了。
- 所有运行时路径/广播/日志目录已改为动态：`ctx.packageName`、`BuildConfig.APPLICATION_ID`、Python 端 `_resolve_log_dir()`。**新增代码不要再写死包名。**
- 新旧包是两个应用，**数据不自动迁移**。手机上目前 `com.rvc.app`（旧）、`com.whalevc.app`（新，已迁移好模型）、`com.whalevc.design` 三个都在；**旧版尚未卸载，需用户确认后再卸（卸前先备份）**。

## 3. 这两天做了什么

### 3.1 UI 大改版（三种材质 × 浅/深）
- 材质：**霜玻璃 frost / 工程 eng / 黏土 clay**，每种有浅色与深色。代码在 `GlassBackdrop.kt`、`GlassPro.kt`、`GlassBusScreen.kt` 等 `Glass*.kt`。
- 细节打磨：总线页（波形、电平、信号链路、状态卡）、模型页、机架页、声卡页（虚拟麦）、设置页。
- 设置页精简：低频项收进二级；调试页入口 = 「版本」行连点 5 次。
- 模型页采用**方案 A「模型广场」**：内置音色下载 + 本地音色统一管理。

### 3.2 功能（Wave 1 / Wave 2）
- **离线工坊**：音频/视频整段变声，视频自动抽音轨；原声/变声 **A/B 试听**；一键分享 WAV。（`OfflineAudioConverter.kt`、`GlassOfflineConvert.kt`）
- **快捷设置磁贴** `WhaleVcTileService` + 通知栏「停止」`RvcStopReceiver`（组件名显式广播，无 intent-filter）。
- **`.zip` 音色包**：从文件管理器/聊天软件打开或分享即可导入。
- **文件名自动音调**：`xxx_p+12` 之类解析为 key。
- **镜像并行探测**：下载时多镜像并行测速择优。
- **ADPF `PerformanceHintManager` 会话** + 界面实时块耗时。
- **虚拟麦页**：按需注入（目标 App 开麦才注入）、舒适噪声开关。
- **Android 11+「所有文件访问」** 自检与一键授权提示（缺它读 `/sdcard/models` 会 EACCES，错误码 13）。
- **注入仲裁** `InjectArbiter`：过滤语音唤醒 `HOTWORD`；断流容忍 `STARVE_LIMIT` 8 → 250。

### 3.3 稳定性修复（都在真机复现并验证过）
- 运行中改参数的**热切换不生效** → 已修。
- 停止时虚拟麦残留音：`VirtualMicEngine` 拆除顺序修正 + submix **120 ms 冲刷**。
- **Android 15/16** 后台拉起麦克风前台服务抛 `SecurityException` 闪退 → `START_NOT_STICKY` + try/catch。
- 外部 zip 导入、智能转换（`wavOut?.write` 可空）等编译/运行细节。

### 3.4 工程与发布
- 包名改为 `com.whalevc.app`；版本 0.5.0。
- README / CHANGELOG 全面重写；仓库简介与 13 个 topics 已更新；Release `v0.5.0`（`app-debug.apk` + `update.json`）已发；仓库根 `update.json` 指向 0.5.0。
- 参考借鉴的开源仓库：`nasuiyile/mobile-rvc`（对拍方法论、防漏音）、`Taocrypt/MicMask`（断流软处理、热切换）、`uninitd/Sonic-Keyframe`（离线音视频、磁贴交互）、`Mavic-png/rvc-ui-`（模型管理与界面组织）。

## 4. 真机基线（已验证）
小米 15 Pro（SM8750 / QNN HTP V79 / Android 16 / KernelSU）。块长 0.64 s、步进 0.54 s；每块 **p50 ≈ 316 ms**（0.5.0 新包实测 ≈ 319 ms，丢帧 0）；RTF **0.46**；`ctxOk=3/3`（hubert / rmvpe / fromhar）。
新包 `com.whalevc.app` 在副屏上启动变声 → 状态「运行中」→ 通知栏停止广播有效，已验证。

## 5. 已知问题 / 未完成 / 建议下一步
1. **旧版 `com.rvc.app` 待卸载**（需用户点头，卸前备份 `files/models`、`periphery`、`shared_prefs/rvc_prefs.xml`）。
2. **构建是 debug 签名**，不适合正式分发；如要长期发布应建立 release keystore（注意换签名会导致已装用户必须卸载重装）。
3. 旧版内置更新器无法把用户「升级」到新包（包名不同），只能手动装一次。
4. **48k 音色**实时变声需要专属 fromhar QNN ctx（PC 上用 QNN SDK 编译）；否则走 ORT 慢路径会丢块。
5. 仅 SM8750 有完整真机验证，其他 SoC 未实测。
6. 虚拟麦依赖 Root。
7. 注入送达尚未在「真实第三方 App 通话」里做完整听感验收（本机只验证了引擎侧与界面）。
8. 路线图见 `docs/ROADMAP.md`。

## 6. 环境与操作手册（Antigravity Android / AGY，本机）
> 以下命令都以**绕过沙箱**方式运行；shell 里不要写 `export PATH`；共享存储 `noexec`，脚本用 `bash x.sh` 调用。

**路径**：仓库 `/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/whale-vc`；SDK/Gradle 在 `scratch/android-env/`。

**构建**（脚本已入库：`tools/agy-android/build_prod.sh`、`build_design.sh`、`local_init.gradle`，需把脚本里的 `-I` 路径改成你放 `local_init.gradle` 的位置）：
- design：`bash build_design.sh --offline`（约 30–60 s）→ `android/app/build/outputs/apk/design/debug/app-design-debug.apk`
- prod：`bash build_prod.sh --offline`（约 1–2 min）→ `.../apk/prod/debug/app-prod-debug.apk`
- Kotlin daemon 失败告警可忽略（会自动回退）。**不要用 `pkill -f` 匹配 gradle，会把自己的命令也杀掉。**

**安装到手机**：
```
su -c "cp <apk> /data/local/tmp/x.apk && chmod 644 /data/local/tmp/x.apk && pm install -r -d /data/local/tmp/x.apk && rm -f /data/local/tmp/x.apk"
pm grant <pkg> android.permission.RECORD_AUDIO
pm grant <pkg> android.permission.POST_NOTIFICATIONS
appops set <pkg> MANAGE_EXTERNAL_STORAGE allow
```
`pm install -r` 遇 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（签名不符）→ 必须先备份数据再卸载重装。

**数据迁移到新包的配方**（已验证可用）：root 拷到 `/data/local/tmp/<备份>` → 装新包 → `U=$(stat -c %u /data/user/0/<pkg>)` → `cp -a` → `chown -R U:G` → `restorecon -R` → 删除备份。需要迁的：`files/models`（~640 MB）、`files/periphery`、`files/shared_manifest.json`（若有）、`shared_prefs/rvc_prefs.xml`。

**副屏测试**（用户有一块虚拟副屏，可放心自测）：
- 信息：`curl http://127.0.0.1:8789/info`（displayId=49，720×1600）；截图：`curl http://127.0.0.1:8789/shot.png -o x.png` 再看图。
- 启动：`su -c "am start --display 49 -n <pkg>/com.rvc.app.RvcComposeActivity"`；点击：`su -c "input -d 49 tap X Y"`。
- 底部标签栏 y≈1515：总线 x=84、模型 228、机架 360、声卡 504、设置 636；「启动变声」按钮约 (360, 615)。
- 引擎状态：`/data/user/0/<pkg>/files/rvc_status.json`、`rvc_py.log`。
- 停止广播：`am broadcast -n <pkg>/com.rvc.app.RvcStopReceiver -a <pkg>.STOP_AUDIO`。

**Git / GitHub 推送**（credential helper 无法 exec，必须用 header 方式）：
- 身份：`weijievpl <weijievpl@users.noreply.github.com>`（仓库本地配置）；token 在 `~/.git-credentials`（600）。
- 推送：读取 `~/.git-credentials` 最后一条 github.com 记录 → `base64("user:token")` → `git -c "http.extraHeader=Authorization: Basic <b64>" push origin main`。
- REST API：`curl -H "Authorization: Bearer <token>" -H "Accept: application/vnd.github+json"`。上传大文件用 `https://uploads.github.com/...`。
- 若 token 失效：用设备流重新授权（client_id `178c6fc778ccc68e1d6a`，curl 手动走 device flow；`gh auth login` 在此环境会卡死）。

**发布流程**：改 `versionName`/`versionCode` → 构建 prod → 更新 CHANGELOG → 建 Release 并上传 `app-debug.apk`（名字固定，更新器按它拼地址）与 `update.json` → 提交仓库根 `update.json`（`tag/version/notes/apk_url/size/sha256/page_url`）。

## 7. 速查：关键文件
| 文件 | 作用 |
|---|---|
| `android/app/build.gradle.kts` | flavor、applicationId、版本号 |
| `android/app/src/main/java/com/rvc/app/RvcAudioService.kt` | 前台服务、停止广播 |
| `.../VirtualMicEngine.kt` | 虚拟麦 / AudioPolicy 注入 helper |
| `.../InjectArbiter*.kt` | 注入仲裁（HOTWORD、断流容忍） |
| `.../Glass*.kt` | 全部界面 |
| `.../OfflineAudioConverter.kt` | 离线转换 |
| `.../update/Updater.kt` | 应用内更新 |
| `android/app/src/main/python/onnx_role.py` | RVC 推理管线（HTP+ORT 混合） |
| `model-builder/` | 模型转换/打包工具 |
