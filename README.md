# 鲸变 · WhaleVC

[![Release: v0.9.6](https://img.shields.io/badge/Release-v0.9.6-brightgreen.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Platform: Android 10+](https://img.shields.io/badge/Platform-Android%2010%2B-green.svg)](https://developer.android.com)
[![Tests: 1965 @Test](https://img.shields.io/badge/Tests-1965%20%40Test-green.svg)](tools/ci-assert-tests.py)
[![16KB ELF: 8/8](https://img.shields.io/badge/arm64%2016KB%20ELF-8%2F8%20PASS-purple.svg)](tools/check-16kb-elf.py)
[![APK: 15.7 MiB](https://img.shields.io/badge/APK-15.7%20MiB-blue.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)
[![English README](https://img.shields.io/badge/README-English-blue.svg)](README_EN.md)

**安卓端本地实时 AI 变声器（GPL-3.0 开源免费）。**
说话的同时，手机在本地把你的声音实时转换成任意 RVC 音色：**不上传音频、不设账号**。变声后的声音通过 **Shizuku 免 Root** 或 **Root** 虚拟麦克风注入，实时送进微信 / QQ / 抖音 / 游戏 / 连麦 / 直播等录音应用；两者都不可用时，自动回退为本机试听。

> [!NOTE]
> 最新正式版 **[v0.9.6](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)**（`versionCode 259`）。本 README 以 `main` 分支源码为准，逐版变化见 [CHANGELOG](CHANGELOG.md)。
> 文中真机数据均来自 **小米 15 Pro（骁龙 8 至尊版）/ Android 17**，不代表所有机型。

---

## 1 分钟上手

1. **安装**
   - 正式版：从 [v0.9.6 Release](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6) 下载官方签名 `app-release.apk`（包名 `com.whalevc.app`，约 15.7 MiB，支持应用内 OTA 并校验 SHA-256）。
   - 尝鲜 `main`：打开任意一次成功的 [`verify` 工作流运行](https://github.com/weijievpl/whale-vc/actions/workflows/verify.yml)，下载 `design-preview-apk` 产物（包名 `com.whalevc.design`，可与正式版共存，保留 7 天）。
2. **授权**：按首次引导授予麦克风、通知、后台电池无限制等权限；免 Root 注入需要先运行官方 [Shizuku](https://github.com/RikkaApps/Shizuku)。
3. **基础模型**：「设置 → 原生引擎」下载或本地导入 `HuBERT` 与 `RMVPE`（只在你主动点击时联网）。
4. **选音色**：底栏「音色」→ 在 `我的模型 | 内置模型 | 魔搭社区` 中挑一个。内置模型均带封面，11/11 均可在下载前试听；也可以点虚线 **`+ 导入模型`** 卡导入 `.zip` 或 `.pth`（可附 `.index`）；网上下载的压缩包不用解开，直接选就行。
5. **建声纹（推荐）**：「机架」页顶部点「录 5 秒你的声音」，跟着提词念 5 秒，自动算好移调；之后在「场景预设」卡里一点就能同时套用机架和移调参数。
6. **开变声**：「总线」页点 **一键变声**。依次尝试 Shizuku → Root 注入，都不可用时保留本机试听；耳返监听可在首页 / 灵动岛独立开关，首页还能单独调耳返音量（不影响对方听到的）。

---

## 状态速览

| 模块 | 状态 | 说明 |
|---|:---:|---|
| 48 kHz 本地实时 RVC 变声 | ✅ | 全程端上推理，零云端音频上传，零账号 |
| Shizuku → Root → 本机试听自动回退 | ✅ | 免 Root 注入含微信并发不抢麦（`sysA11yUids` / `a11yBoost`） |
| Root 托管的 Shizuku（`su 2000` 降权） | ✅ v0.9.5 | 注入进程以 shell 身份并发采集物理麦，附注入黑匣子 |
| 注入代际防护 + 事件驱动仲裁 | ✅ v0.9.5 | `genLock` / `armGen` 防迟到旧操作；录音状态变化时才仲裁 |
| 声学去电音（A1–D3） | ✅ v0.9.5 | 拐点限幅、F0 后处理、相位锁定拼接、按帧检索与保护、气声 / 瞬态保留 |
| 前后两级机架 + 去齿音 + 场景预设 | ✅ v0.9.5 | EQ / 压缩 / 混响作用在变声后；9 个场景预设一点生效 |
| 个人声纹与切模型自动移调 | ✅ v0.9.5 | 5 秒快标 / 25 秒精调，录音机式沉浸弹层 |
| 内置合规音色库 | ✅ v0.9.5 | 11 个许可明确的音色均带封面，11/11 均可下载前试听 |
| 我的模型自选封面 + 批量导入 | 🧪 待真机验证 | 从系统相册选图、居中裁方存 WebP，可恢复默认；多个 `.pth` / `.zip` 排队逐个转换，一起选上的 `.index` 按名字配给对应的 `.pth` |
| 自定义模型仓库订阅 | 🧪 待真机验证 | 默认只有官方源；可自行添加公网 HTTPS `catalog.json`，下载同样校验 SHA-256；自定义源内容由源维护者负责 |
| 多核并行推理与 120 Hz UI | ✅ v0.9.5 | HuBERT 与音高并行；零全屏离屏模糊 |
| RNNoise v0.2 源码可复现构建 | ✅ v0.9.5 | 官方 Xiph 源码经 CMake 编译，不再用预编译库 |
| 零无障碍音量键盲操 | ✅ | Shizuku 双引擎 / Root；已清除全部 `AccessibilityService` |
| 共振峰滑杆（声道粗细） | 🧪 待真机验证 | 每个音色单独调，−2.0～+2.0 半音，默认 0 = 不处理；与音高无关，变声中拖动即时生效，文件变声同样有效 |
| 高音质档（400 ms） | 🧪 待真机验证 | 只在骁龙 8 Elite、天玑 9400 及更新的旗舰芯片上出现；每段两头多解 50 ms 再丢掉，HuBERT 多听前面半秒，接缝更干净。代价：比标准档再晚约 0.3 秒（估算）、更费电；手机跟不上时自动少听那半秒 |
| 试衣间 | 🧪 待真机验证 | 「音色」页和「工坊」页都能进：录 3～8 秒原声，点头像换音色、拖滑杆调参数，听的都是同一段，不用反复开口；原声和变声一点就能对比，最近算过的再点马上就响。挑中了一键选用，整套参数记到这个音色上。录音只放在内存里，关掉就没了 |
| 3 秒调参建议 | 🧪 待真机验证 | 「声纹标定」里的第一项：先听一秒房间，再听你说 3 秒，给出移调、共振峰和噪声门，配成三种风味，点一下整套套用，可以撤回。共振峰和三种风味是经验值，不是量出来的 |
| 音频文件离线变声 | 🧪 待真机验证 | 原生引擎整段转换：复用当前模型、调参与机架，原声 / 变声对比，导出 48 kHz WAV，最长 5 分钟 |

---

## 核心特性

### 1. 48 kHz 本地实时 AI RVC 变声

- **端上推理，零上传**：HuBERT / ContentVec 特征 + RMVPE / FCPE 基频 + FAISS `.index` 检索 + `stream-qdq` 生成器，全部在手机本地运行（ONNX Runtime 1.22.0，默认 CPU）。高通 QNN NPU 组件默认关闭，同意许可后才从官方源按需下载，APK 不内置任何专有库。
- **多核并行**：HuBERT 与音高提取真正并行，推理线程优先级归位，合成阶段可选避开超大核。`c42c97f` 基线时小米 15 Pro 实测单块耗时 p50 **154 ms** / p95 **202 ms**，超预算块 **2.1%**，AudioTrack 硬件欠载 0。
- **端上 `.pth` / `.zip` 直导**：支持 32k / 40k / 48k、v1 / v2，带不带音高都行，可附 `.index`；导入时按当前档位转一张图，以后换到别的档位，缺的那张在手机上几秒补好，不用重新导入。压缩包会逐层翻找（含包里套的 ZIP、中文文件名），一次装完里面所有音色，并给每个配上自己的索引；索引是空的、和模型不是同一代，或看不出是谁的，就只装模型并说明原因。Applio 导出的单说话人模型和 MRF HiFi-GAN 声码器同样能导，换成其他声码器（RefineGAN、RingFormer 等）或特征的会在转换前说明原因。导入后给出「模型体检身份证」：版本、采样率、有没有音高、声码器、说话人和索引条数；对这个音色不起作用的滑杆直接标「不适用」。

### 2. 注入：Shizuku 免 Root / Root / 本机试听

- **自动回退**：Shizuku 免 Root 注入（shell 身份的 `AudioPolicy` 回环注入）→ Root 注入 → 本机试听。新配置默认覆盖 6 类录音源（含普通 MIC）。
- **Root 托管的 Shizuku**：Shizuku 以 uid 0 运行时，注入进程经 `su 2000` 降权自启，按 shell 身份并发采集物理麦；注入黑匣子记录每一步，失败时能看到卡在哪。
- **微信并发不抢麦**：注入进程通过 `sysA11yUids()` / `a11yBoost()` 让微信等应用在并发录音时仍能取到注入声音；修复了抖音按住说话被拆、5 秒全零麦等问题。
- **稳态节拍**：单调绝对节拍，开麦时裁掉旧积压只留最新数据，输出环稳态约 50 ms。真机实测连续 7,446 拍稳态 **0 欠载**。
- **代际防护**：注入 cycle / 轨道重建 / 推流线程都带 `armGen` 令牌，共享 `AudioPolicy` / `AudioTrack` 只能在 `genLock` 内按令牌摘取或发布；迟到的旧操作只回收自己的局部对象。
- **事件驱动仲裁**：只在系统录音状态变化时重新判断注入目标，不再每秒轮询。
- **连发语音不打断**：按需接管分得清同一个 App 的每一次录音，连发时一直留着，最后一条停下 10 秒后才收回；目标刚录完又进入通话模式时，先缓一缓再接管。
- **蓝牙占住麦克风时自动找回**：连着蓝牙、不在通话却收不到声音时，自动重新打开手机麦克风，找不回就说明原因和办法。

### 3. 声学：去电音与个人声纹

- **去电音**：播放端拐点限幅取代恒开的 tanh 软削；F0 后处理与可配置 FCPE 阈值；拼接按相位锁定自动选择；RMS 包络与输出块时间对齐；按帧检索与保护。
- **保留说话的味道**：慢降调不被平滑、耳语气声保留原声、气泡音判清音、爆破音 / 清辅音瞬态保护；前级高通不再切掉男低音基频。
- **前后两级机架**（自研 C++17 `libwhale_dsp.so`）：前级只留高通 + 噪声门清理底噪；后级的 5 段 EQ、压缩、分频动态去齿音、16 线 FDN 混响（默认关）与 −1 dBFS 软限作用在变声后。
- **场景预设**：不加效果、男变女 · 清亮、女变男 · 增厚、降电音 · 干净底声、播音磁性、老人 · 沧桑、童声 · 稚嫩、游戏抗噪、深夜轻声。一点同时套用机架参数与按个人声纹算出的移调；降电音、播音这类不移调的场景保留你当前的移调。
- **个人声纹**：录音机式沉浸弹层，跟读提词 + 分段倒计时，5 秒快标或 25 秒四段精调。切换模型时按「模型声学名片」自动移调，对数域音域软映射。
- **降噪三档**：关闭 / 轻度（内置 RNNoise v0.2，官方 Xiph 源码 CMake 可复现构建）/ AI（默认，GTCRN 523 KB，随「一键下载全部必备资源」取回并验签；没下载时先用轻度）。说完话自动把尾音收到静音；可选 Silero VAD；DPDFNet 仍是 Debug 实验。

### 4. 三源模型库：`我的模型 | 内置模型 | 魔搭社区`

- **双列大封面网格**：选中描边 + 对勾 + 「使用中」；末尾内嵌虚线 **`+ 导入模型`** 卡；`⋯` 菜单可看体检身份证、换封面、重命名、编辑标签、删除。
- **内置模型**：官方目录仓 [`weijievpl/whale-vc-models`](https://github.com/weijievpl/whale-vc-models)（`catalog.json`，`schema = 2`）共 11 个音色，许可为 Apache-2.0 / CC-BY-4.0 / MIT，均带封面，11/11 均支持下载前试听（公网 HTTPS、1 MiB 缓存，与实时变声互斥）。
- **封面**：HTTPS 加载经严格校验（仅公网 HTTPS、手动跳转、2 MiB 上限、格式嗅探），内存 + 磁盘双级缓存；内置封面同步显示在「我的模型」、当前音色迷你条与总线首页。没有封面的本地导入模型显示渐变占位。
- **筛选与搜索**：`全部 / 男声 / 女声 / 角色 / 最近使用` + 三个 Tab 共用的搜索词；下载有进度环和可取消的任务条。
- **魔搭社区**：调用 ModelScope 公开搜索接口，下载后在端上把 `.pth` / `.index` 转成本地角色，可取消。
- **音色参数弹层**：变调、RMS 音量包络混合、检索率 `indexRate`、辅音保护，拖动实时生效，不停机。

### 5. 120 Hz 液态玻璃 UI 与黑曜石灵动岛

- **零全屏离屏模糊**：液态玻璃多彩雾面预烘焙成 96 px 小位图，示波器与电平只在绘制阶段读数。小米 15 Pro 120 Hz 实测帧耗时 p50 **7.64 ms**（单帧预算 8.33 ms），最近一次掉帧率约 **2.8%**。
- **三套界面材质**：工程（`eng`）/ 液态玻璃（`frost`）/ 哑光（`clay`），各有浅色 / 深色；支持自定义照片背景取色。新色值一律收口在 `GlassPalette.kt`。
- **统一的界面语言**：四页统一页头、分组列表、弹窗骨架与顶部提示胶囊；真正镂空的悬浮底栏，页面全屏穿透滚动；文案去技术腔，运维信息只在开发者选项里出现。
- **黑曜石灵动岛**：贴合物理挖孔，收起态左右分栏 + 实时电平，展开 / 收起平滑过渡；四格音效板落盘持久化；关键控件带 TalkBack 语义。

### 6. 零无障碍盲操、快捷磁贴与命令协调器

- **零 `AccessibilityService`**：清单与源码中不存在任何无障碍服务，由 CI 源码守卫锁定。
- **物理音量键盲操**：Shizuku 免 Root 双引擎（系统长按授权 + UserService 直读输入事件，双击后用真实音量校验、不一致即回滚）；Root 通道可选。接不接管只看灵动岛的「打开方式」：默认「仅手点」不监听按键，选「混合」或「仅音量键」自动接上。
- **快捷设置磁贴**：下拉控制中心一点就停、一点就开，面板开着时状态实时更新；「设置 → 悬浮与快捷」里可以直接添加（Android 13 起）。
- **`WhaleCommandCoordinator`**：进程级命令协调器，`EngineMode` 作为单一状态源，首页、灵动岛、快捷设置磁贴与通知共用一份状态。

### 7. 工程与合规护栏

- **1,965 条源码 `@Test`**，CI 棘轮门禁（`tools/ci-assert-tests.py` 的 `DEFAULT_MIN_TESTS`）**只升不降**，并校验 JUnit 实际执行数等于源码 `@Test` 数。
- **arm64 全部 8 个 `.so` 16 KB ELF 页对齐**（`tools/check-16kb-elf.py`），两个构建变体与正式包都校验。
- 正式包由 `release.yml` 云端签名：可信提交校验 → 版本一致性闸门 → 单测 → 签名 → `apksigner` / 包信息 / 16 KB ELF 自检 → 发布；构建与发布分 Job 隔离。
- CI 密钥扫描、护栏脚本正反例自测；源码守卫禁止恢复全屏模糊、禁止在 `GlassPalette.kt` 之外新增裸色值、禁止无障碍服务、禁止点击无效果的装饰按钮或假试听。

---

## 架构一览

```mermaid
flowchart LR
    subgraph Capture["采集与前级 (48 kHz)"]
        MIC["AudioRecord / Shell 并发麦"]
        DN["RNNoise / GTCRN / DPDFNet<br/>三选一降噪"]
        PRE["前级机架<br/>高通 / 噪声门"]
    end
    subgraph Engine["端上流式推理 (Kotlin + ORT)"]
        CV["HuBERT / ContentVec"]
        F0["RMVPE / FCPE<br/>+ F0 后处理"]
        IDX["FAISS .index 按帧检索"]
        GEN["stream-qdq 生成器<br/>相位锁定拼接"]
    end
    subgraph Post["后级 (变声后)"]
        RACK["EQ / 压缩 / 去齿音 / 混响<br/>−1 dBFS 软限"]
    end
    subgraph Output["单写者输出"]
        AT["本机试听 / 耳返<br/>拐点限幅"]
        INJ["虚拟麦注入<br/>Shizuku (genLock) / Root"]
    end
    COORD["WhaleCommandCoordinator<br/>EngineMode 单一状态源"]
    MIC --> DN --> PRE --> CV
    PRE --> F0
    CV --> IDX --> GEN
    F0 --> GEN
    GEN --> RACK
    RACK --> AT
    RACK --> INJ
    COORD -. 启停 / 状态 .-> Engine
    COORD -. 启停 / 状态 .-> Output
```

- 推理与模型转换全部在手机本地完成，零云端音频上传。
- 实时线程（采集 / 播放 / 注入推流）不做文件 IO；播放与注入推流线程复用缓冲、不直接发起 Binder 调用；共享句柄经 `QuiescentSlot`（RCU 式句柄槽）无锁借用。
- 已知待优化（如实列出）：shell 麦克风模式下采集线程经 Binder 拉取音频，单次最多等待约 18 ms；推理管线仍有逐块数组分配。
- 输出侧单写者：本机播放与注入推流各自只有一个写线程，注入推流线程按 `armGen` 绑定代际。

---

## 当前边界

> [!IMPORTANT]
> 以下是已知未完成或未充分验证的部分。
> - **音频文件离线变声刚迁移到原生引擎**：总线页「音频文件变声」入口已恢复（独立引擎实例，与实时变声互斥，最长 5 分钟）；转换速度与听感仍待真机验证。离线转换不经过采集侧 RNNoise / GTCRN 降噪。
> - **机型覆盖**：真机验证主要在小米 15 Pro / Android 17 上完成；其他机型、ROM、Root 方案与灵动岛挖孔定位未逐一覆盖，欢迎在 Issues 反馈。
> - **默认关闭或实验中**：共振峰自动补偿（在音色自己的滑杆之外，再按移调的 30% 偏移）、辅音与呼吸用真声（清辅音和换气声的高频换成自己的声音，元音不动）、Oboe AAudio 低延迟输出（失败回退 AudioTrack）、DPDFNet 降噪、Root 音量键通道；CpuPin / ADPF 自动分档与 QNN NPU（V75 以外档位）的设备表现仍待校准。
> - **第三方 App 兼容**：各 App 的录音策略可能随版本变化，注入兼容性以实际为准。
> - **性能数字**：上文推理耗时是 `c42c97f`（声学专项之前）的基线，帧耗时与掉帧率是单台设备的最近一次测量，不是跨机型承诺。

---

## 仓库结构

```text
android/app/src/main/java/com/rvc/app/
  Glass*.kt / GlassPalette.kt   Compose 液态玻璃 UI（总线 / 音色 / 机架 / 设置）与设计令牌
  AppAudioPreview.kt            试听 / 实时变声会话：采集、推理、播放三线程管线
  WhaleCommandCoordinator.kt    进程级命令协调器与 EngineMode
  EchidnaRack*.kt / RackGuide.kt  机架句柄、场景预设与上手策略
  ModelLibraryState.kt          模型库筛选、RoleMeta 落盘与试听决策（纯 JVM 可测）
  audio/                        声学模块：限幅、声纹档案、模型声学名片、音域映射、共振峰偏移
  inject/                       Shizuku 注入服务（WhaleInjectorService）、代际策略、Root helper
  nativeengine/                 端上 ORT 推理引擎、GTCRN / DPDFNet / Silero VAD
  island/  hotkey/              黑曜石灵动岛、音量键盲操（Shizuku 双引擎 / Root）
  soundboard/  vinyl/           音效板、本地黑胶伴奏
  pthimport/  update/           端上 .pth → 本地角色转换、应用内 OTA
android/app/src/main/cpp/       Whale DSP 机架、Oboe 引擎、CpuPin、RNNoise v0.2 源码与 JNI
android/app/src/main/jniLibs/   ONNX Runtime 预编译库（arm64-v8a）
tools/                          CI 护栏：单测棘轮、16KB ELF、密钥扫描、verify.sh
docs/                           审计记录、实验报告与路线图；早期过程文件在 docs/archive/
model-builder/                  RVC 模型转换 / 打包辅助工具
```

---

## 构建与校验

| 依赖 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 37 · minSdk 29（Android 10）· targetSdk 35 |
| Kotlin | 2.4.20 |
| Gradle / AGP | 8.14.4 / 8.13.0 |
| ONNX Runtime | 1.22.0 |
| Shizuku API | 13.1.5 |
| Miuix | 0.9.3 |

```bash
# 完整 JVM 单测 + 双变体构建（与 CI 同一入口）
bash tools/verify.sh

# 单独构建
cd android
./gradlew :app:assembleProdDebug     # com.whalevc.app
./gradlew :app:assembleDesignDebug   # com.whalevc.design（可共存的预览包）
```

> [!TIP]
> 不想在本地安装 Android SDK？直接提 PR 到 `main`：`.github/workflows/verify.yml` 会自动跑密钥扫描、护栏自测、全部单测、双变体构建与 16 KB ELF 校验，并上传 `design-preview-apk`。推送 `v*.*.*` tag 会触发 `release.yml` 云端签名发版。

---

## 开源协议与红线

- App 源码以 **GPL-3.0** 开源（[`LICENSE`](LICENSE)）；第三方组件保留各自许可，详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 [`NOTICE`](NOTICE)。
- 项目不收录、不传播任何未经授权的音源或模型；音色模型由用户自行提供，或来自明确标注许可的官方目录 / 公开社区。
- 不修改系统分区 / 内核 / Boot；不内置第三方平台账号登录；不虚标未验证的延迟或性能数据。
- 请勿用于冒充他人、诈骗等违法用途。

## 致谢

- **蓝色大肥鱼（DeepSeek）**：早期大量代码、调试与验证工作。
- [RVC-Project](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI)（MIT）：RVC 推理 / 训练架构。
- [MicMask](https://github.com/Taocrypt/MicMask)（GPL-3.0）：Shizuku 免 Root `TX_LIVE_PUSH` 注入子集与端上 `.pth` 直导链的移植来源；[Shizuku](https://github.com/RikkaApps/Shizuku)（Apache-2.0）提供免 Root shell 身份；直导思路借鉴 [mobile-rvc](https://github.com/nasuiyile/mobile-rvc)（MIT）。
- [Xiph.Org RNNoise](https://github.com/xiph/rnnoise)（BSD-3-Clause）：v0.2 源码经 CMake 编译。
- 交互参考：[Sonic-Keyframe](https://github.com/uninitd/Sonic-Keyframe)、[rvc-ui-](https://github.com/Mavic-png/rvc-ui-)、[SukiSU-Nova](https://github.com/SukiSU-Nova/SukiSU-Nova)（GPL-3.0）、[AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)（Apache-2.0）；组件库 Miuix（Apache-2.0）。
- Whale DSP 混响仅以 [Airwindows Galactic](https://github.com/airwindows/airwindows) 为拓扑参考，未移植上游代码。

完整版本演进见 [`CHANGELOG.md`](CHANGELOG.md)。
