# CLAUDE.md — 鲸变 WhaleVC 工程约定

安卓端本地实时 AI RVC 变声器（GPL-3.0）。本文件是给 AI 协作者的**长期记忆**：架构边界、红线与提交流程。
与用户沟通一律用**中文**，汇报简洁。

## 工作方式（铁律）

- **本机不装 Android Studio / SDK / NDK / Gradle 缓存 / 模拟器**（开发机磁盘紧张、核显）。只用 `git` 阅读与编辑；
  编译、单测、16KB ELF 校验、永久签名 APK 全部交给 GitHub Actions（`.github/workflows/verify.yml`，PR 到 `main` 自动触发）。
- **小 PR 推进，禁止一把大重构**：从最新 `origin/main` 开分支，直接向 `main` 提 PR；CI **3/3 全绿**后汇报
  PR 链接、修改摘要、实测单测总数与**真机验证清单**，等用户验收合并再做下一棒。
- 真机基准：**小米 15 Pro（Android 17 / API 37，120Hz，Shizuku 免 Root）**。无法本地实测的内容必须在汇报里列为“待真机验证”，不得虚标。
- 提交信息结尾：`Co-Authored-By: Claude …`；PR 描述结尾：`🤖 Generated with [Claude Code](https://claude.com/claude-code)`。

## 永久红线

1. **单测棘轮只升不降**：`tools/ci-assert-tests.py` 的 `DEFAULT_MIN_TESTS`。CI 要求 JUnit 实际执行数 == 源码 `^\s*@Test\b` 数且 ≥ 下限。
   新增测试后**同 PR 内**把下限上调到新的实数，并在上方追加一行注释说明来源。
2. **不改 `.github/workflows/verify.yml`** 的永久签名（`CI_DEBUG_KEYSTORE_B64`）与 16KB ELF 门禁（`tools/check-16kb-elf.py`）。
   新增原生库必须带 `-Wl,-z,max-page-size=16384`。
3. **颜色只能在 `GlassPalette.kt` 定义**：其他文件禁止新增裸 `Color(0x…)`（`GlassPaletteColorGuardTest` 基线只降不升），新色值须同时给浅 / 深色。
4. **零无障碍**：严禁引入任何 `AccessibilityService`；但**必须保留** `inject/WhaleInjectorService.kt` 的 `sysA11yUids()` 与 `a11yBoost()`（微信并发麦核心）。
5. **120Hz 零全屏离屏模糊**：禁止 `.layerBackdrop` / `Haze` / `.fadeVerticalEdges()`；底栏等动画只在 `graphicsLayer` 中读状态，避免逐帧重组。
   唯一例外（老板 2026-12-27 点名，T-152）：底部悬浮胶囊和里面的选中水滴用真折射，全部写在 `ui/liquid/BarLens.kt`，只采样底栏那么大的一块、不模糊；
   只在 Android 13+、液态玻璃（非纯平档）、未开减弱动效时启用，否则回到微透胶囊。别的文件不得 import `com.kyant.backdrop`（`MaterialTierGuardTest` 守着）。
6. **音频稳态基线（PR-B2.7）**：`outRingMs≈50ms`、稳态 0 欠载、单写者、generation gate；实时线程（rvc-capture / rvc-playback / 注入 liveLoop）
   **零分配、零阻塞 IPC、零文件 IO、不与配置线程争长锁**。
7. **零假功能**：页面不得出现点击无效果的装饰按钮、假云端样例或假试听（`NoFakeButtonGuardTest`）。

## 目录速览

```text
android/app/src/main/java/com/rvc/app/
  Glass*.kt / GlassPalette.kt     Compose 液态玻璃 UI 与设计令牌（总线 / 音色 / 机架 / 设置四页 + Shell）
  AppAudioPreview.kt              试听 / 实时变声会话：rvc-capture、推理、rvc-playback 三线程 SPSC 管线
  PreviewSession.kt               会话 owner 代际（publishIfOwner / endIfOwner）
  PreviewHandoffPolicies.kt       全局采集资源 owner、输入路由恢复策略（纯 JVM）
  RealtimeIsolation.kt            QuiescentSlot（RCU 句柄槽）、ResetRequest、无锁 trace 环
  VirtualMicEngine.kt             注入模式（SHIZUKU / ROOT）生命周期与 writeRvcOutput
  AudioMixBus.kt / EchidnaRack.kt 降噪 / VAD / 机架句柄（RCU，实时线程无锁）
  WhaleCommandCoordinator.kt      进程级命令协调器 + EngineMode 单一状态源
  ModelLibraryState.kt            模型库筛选、RoleMeta 落盘、试听决策（纯 JVM）
  inject/                         Shizuku 注入服务（WhaleInjectorService，genLock 代际防护）、ShizukuPushWriter、Root helper
  island/                         黑曜石灵动岛悬浮窗
  hotkey/                         音量键盲操（Shizuku 双引擎 / Root）
  nativeengine/                   端上 ORT 推理引擎、GTCRN / DPDF / Silero VAD
android/app/src/main/cpp/         Whale DSP 机架、Oboe 引擎、CpuPin、RNNoise JNI（CMakeLists.txt）
android/app/src/main/jniLibs/     预编译 ORT 等（arm64-v8a）
android/app/src/test/java/        JVM 单测与源码守卫
tools/                            CI 护栏：ci-assert-tests.py、check-16kb-elf.py、check-no-secrets.sh、verify.sh
```

## 代码约定

- **并发**：跨线程的“重置 / 释放”一律走代际令牌或请求标志，由状态的唯一写者在块边界应用；共享句柄用
  `QuiescentSlot`（借用中不关闭）；发布到全局字段前用 `PreviewSession.publishIfOwner` 之类的 owner CAS。
  迟到的旧代际操作只能回收自己的局部对象，绝不触碰新会话的共享状态。
- **可测性**：并发 / 策略逻辑抽成纯 JVM 类（不 import android.*）再写单测；Android 胶水层用**源码守卫测试**
  锁定关键结构（读取 `src/main/java/...` 文本断言）。JVM 单测的工作目录是 `android/app`。
- 源码守卫匹配注解 / 调用时用行首或精确调用串，避免被注释文字误伤。
- 官方内置模型目录仓：`weijievpl/whale-vc-models`（`catalog.json`，`schema=2`，可选 `tags`）。
- 工作区文件为 CRLF；提交信息用无 BOM 的文件 + `git commit -F`。Windows PowerShell 5.1 下 `gh --jq` 引号会被拆坏，改用 Git Bash。

## CI 流程（verify.yml，三个 job）

1. 密钥扫描 → 2. 护栏脚本正反自测 → 3. 单测 + prod / design 双变体构建 + 单测棘轮 + 16KB ELF 校验，并上传 `design-preview-apk`（`com.whalevc.design`，可与正式版共存）。
