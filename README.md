# 鲸变 · WhaleVC

[![Release: v0.9.5](https://img.shields.io/badge/Release-v0.9.5-brightgreen.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Platform: Android 10+](https://img.shields.io/badge/Platform-Android%2010%2B-green.svg)](https://developer.android.com)
[![Tests: 1661 @Test](https://img.shields.io/badge/Tests-1661%20%40Test-green.svg)](tools/ci-assert-tests.py)
[![16KB ELF](https://img.shields.io/badge/arm64-16KB%20ELF%20aligned-purple.svg)](tools/check-16kb-elf.py)
[![English README](https://img.shields.io/badge/README-English-blue.svg)](README_EN.md)

**安卓端本地实时 AI 变声器（GPL-3.0 开源免费）。**
说话的同时，手机在本地把你的声音实时转换成任意 RVC 音色：**不上传音频、不设账号**。变声后的声音通过 **Shizuku 免 Root** 或 **Root** 虚拟麦克风注入，实时送进微信 / QQ / 游戏 / 连麦 / 直播等录音应用；两者都不可用时，自动回退为本机试听。

> [!NOTE]
> 本 README 以 `main` 分支源码为准（`main` 版本号为 `0.9.5` / `versionCode 258`）。
> 最新正式发行版是 **[v0.9.5](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5)**，已包含 v0.9.0 之后合入的模型库改版、灵动岛修复、零无障碍盲操、注入代际防护、声学去电音与内置音色等功能；更新内容见 [CHANGELOG](CHANGELOG.md)。

---

## 1 分钟 Quick Start

1. **安装**
   - 正式版：从 [v0.9.5 Release](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5) 下载官方签名 `app-release.apk`（包名 `com.whalevc.app`，支持应用内 OTA）。
   - 尝鲜 main：打开任意一次成功的 [`verify` 工作流运行](https://github.com/weijievpl/whale-vc/actions/workflows/verify.yml)，下载 `design-preview-apk` 产物（包名 `com.whalevc.design`，可与正式版共存，保留 7 天）。
2. **授权**：按首次引导授予麦克风、通知、后台电池无限制等权限；免 Root 注入需要先运行官方 [Shizuku](https://github.com/RikkaApps/Shizuku)。
3. **基础模型**：「设置 → 原生引擎」下载或本地导入 `HuBERT` 与 `RMVPE`（只在你主动点击时联网）。
4. **选音色**：底栏「音色」→ 在 `我的模型 | 内置模型 | 魔搭社区` 中挑一个，或点虚线 **`+ 导入模型`** 卡导入 `.pth`（可附 `.index`）/ `.zip`。
5. **开变声**：「总线」页点 **一键变声**。引擎依次尝试 Shizuku → Root 注入，都不可用时保留本机试听；耳返监听可在首页 / 灵动岛独立开关。

---

## 状态速览

| 模块 | 状态 | 说明 |
|---|:---:|---|
| 48 kHz 本地实时 RVC 变声 | ✅ v0.9.0 | 全程端上推理，零云端音频上传，零账号 |
| Shizuku → Root → 本机试听自动回退 | ✅ v0.9.0 | 免 Root 注入含微信并发不抢麦（`sysA11yUids` / `a11yBoost`） |
| PR-B2.7 稳态注入节拍 | ✅ main | 单调绝对节拍 + 积压裁旧留新，输出环约 50 ms |
| PR-D3-A 注入代际防护 | ✅ main | `WhaleInjectorService` 独立 `genLock`，迟到旧操作不再误伤新会话 |
| 三源模型库（我的 / 内置 / 魔搭社区） | ✅ main | 双列大封面网格、分类标签与「最近使用」、当前音色迷你条、实时参数弹层 |
| 120 Hz 液态玻璃 UI + 黑曜石灵动岛 | ✅ main | 零全屏离屏模糊；灵动岛展开 / 收起重建窗口防裁切 |
| 零无障碍音量键盲操（Shizuku 双引擎 / Root） | ✅ main | 已清除全部 `AccessibilityService` |
| 命令协调器 `WhaleCommandCoordinator` + `EngineMode` | ✅ main | 进程级单一状态源，共享低优先级 `specialUse` 控制通知 |
| PR-D3-B 试听会话 owner CAS + 输入路由热恢复 | 🚧 进行中 | 见[当前边界](#当前边界) |
| PR-D3-C 实时线程进一步隔离 | 🚧 计划中 | |
| PR-D3-D RNNoise v0.2 可复现重编 | 🚧 计划中 | 见[当前边界](#当前边界) |

---

## 核心特性

### 1. 48 kHz 本地实时 AI RVC 变声

- **端上推理，零上传**：HuBERT / ContentVec 特征 + RMVPE 基频 + FAISS `.index` 检索 + `stream-qdq` 生成器，全部在手机本地运行（ONNX Runtime 1.22.0，默认 CPU；高通 QNN 组件默认关闭、同意许可后按需下载）。
- **注入链路自动回退**：Shizuku 免 Root 注入（shell 身份的 `AudioPolicy` 回环注入）→ Root 注入 → 本机试听。新配置默认覆盖 6 类录音源（含普通 MIC）。
- **微信并发不抢麦**：Shizuku 注入进程通过 `sysA11yUids()` / `a11yBoost()` 让微信等应用在并发录音时仍能取到注入声音。
- **稳态节拍（PR-B2.7）**：注入推流采用单调绝对节拍，开麦时裁掉旧积压、只保留最新数据；输出环稳态约 `outRingMs = 50 ms`。小米 15 Pro / Android 17 真机实测连续 7,446 拍稳态 **0 欠载**，超预算块约 **0.2%**。
- **注入代际防护（PR-D3-A）**：`WhaleInjectorService` 的 cycle / 轨道重建 / 推流线程都带 `armGen` 令牌。共享 `AudioPolicy` / `AudioTrack` 只能在独立 `genLock` 内按令牌摘取或发布；迟到的旧操作只回收自己的局部对象，不会拆掉新会话的轨道，也不会出现两个线程同时写。

### 2. 三源模型库：`我的模型 | 内置模型 | 魔搭社区`（main）

- **双列大封面卡片网格**：方形圆角封面、选中描边 + 对勾 + 「使用中」；末尾内嵌虚线 **`+ 导入模型`** 卡。
- **卡片操作**：`⋯` 菜单支持换封面、重命名、编辑分类标签、删除（含删除当前模型的确认）；右下角 `▶ / ■` 是真实试听：先切换到该音色，再启动实时变声。
- **筛选**：`全部 / 男声 / 女声 / 角色 / 最近使用`，加上名称搜索；标签与最近使用时间存在本机 `model_library/role_meta.json`。
- **当前音色迷你条 + 参数弹层**：悬浮在底栏上方，「音色参数」弹层里有 4 个滑块：**变调**、**RMS 音量包络混合**、**检索率 `indexRate`**、**辅音保护**。拖动实时生效，不停机。
- **内置模型**：官方目录仓 [`weijievpl/whale-vc-models`](https://github.com/weijievpl/whale-vc-models) 的 `catalog.json`（`schema = 2`，可选 `tags` 字段，下载时作为初始分类标签）。
- **魔搭社区**：调用 ModelScope 公开搜索接口找 RVC 模型，下载后在端上把 `.pth` / `.index` 转换为本地角色，转换过程可取消。
- **端上 `.pth` 直导**：支持 32k / 40k / 48k、v1 / v2，可附 `.index`，也可只建单档快编。

### 3. 120 Hz 液态玻璃 UI 与黑曜石灵动岛（main）

- **零全屏离屏模糊**：已移除全屏实时 backdrop / Haze 模糊与边缘渐隐层，改为轻量玻璃渐变 + 高光描边。小米 15 Pro 120 Hz 真机实测帧耗时 `p50 = 7.64 ms`，低于单帧预算 8.33 ms。
- **滑动底栏**：松手当帧胶囊即开始滑动；图标 / 文字高亮按胶囊**实际位置**在 `graphicsLayer` 中渐变，滑动过程不触发重组。
- **3 套皮肤**：工程（`eng`）/ 液态玻璃（`frost`）/ 哑光（`clay`），各有浅色 / 深色；强调色单一真相源（PR-D2a）；支持自定义照片背景取色。新色值一律收口在 `GlassPalette.kt`。
- **黑曜石灵动岛**：展开 / 收起时重建悬浮窗口，防止内容被裁切；定位在状态栏下方安全区；持久状态与瞬态通知分离；四格音效板落盘持久化；关键控件带 TalkBack 语义。

### 4. 零无障碍盲操与命令协调器（main）

- **零 `AccessibilityService`**：清单与源码中已不存在任何无障碍服务，由 CI 源码守卫锁定。
- **物理音量键盲操**：
  - **Shizuku 免 Root 双引擎**：一路是系统长按权限授权，一路是 UserService（shell）直读输入事件；双击切换后用真实音量做一致性校验，不一致即回滚。
  - **Root 通道**：作为另一条可选路径。
- **`WhaleCommandCoordinator`**：进程级命令协调器。`EngineMode`（`OFF / STARTING / RUNNING / PREVIEW / INJECTING / BYPASS / STOPPING / FAILED`）作为单一状态源，首页、灵动岛、快捷磁贴与通知共用一份状态；控制通知为共享的低优先级 `specialUse` 前台通知。

### 5. 音频处理（v0.9.0）

- 自研 C++17 **Whale DSP 机架**（`libwhale_dsp.so`）：噪声门 / 5 段 EQ / 高通 / 压缩 / 16 线 FDN 混响（混响默认关闭）。
- 降噪三选一：RNNoise（默认）/ GTCRN（按需验签下载）/ DPDFNet（Debug 实验）。
- 四格音效板、本地黑胶伴奏、耳返监听；Oboe AAudio 输出为实验选项（默认关闭，失败回退 AudioTrack）。

### 6. 工程与合规护栏

- **1,238 条源码 `@Test`**，CI 棘轮门禁（`tools/ci-assert-tests.py` 的 `DEFAULT_MIN_TESTS`）**只升不降**，并校验 JUnit 实际执行数等于源码 `@Test` 数。
- **arm64 全量 `.so` 16 KB ELF 页对齐**校验（`tools/check-16kb-elf.py`），覆盖两个构建变体。
- CI 密钥扫描（`tools/check-no-secrets.sh`）、护栏脚本正反例自测、永久调试签名。
- 源码守卫：禁止恢复全屏模糊、禁止在 `GlassPalette.kt` 之外新增裸色值、禁止无障碍服务、禁止点击无效果的装饰按钮或假试听。

---

## 架构一览

```mermaid
flowchart LR
    subgraph Capture["采集 (48 kHz)"]
        MIC["AudioRecord / Shell 并发麦"]
        DN["RNNoise / GTCRN / DPDFNet<br/>三选一降噪"]
        RACK["Whale DSP 机架"]
    end
    subgraph Engine["端上流式推理 (Kotlin + ORT)"]
        CV["HuBERT / ContentVec"]
        F0["RMVPE 基频"]
        IDX["FAISS .index 检索"]
        GEN["stream-qdq 生成器"]
    end
    subgraph Output["单写者输出"]
        AT["本机试听 / 耳返"]
        INJ["虚拟麦注入<br/>Shizuku (genLock 代际防护) / Root"]
    end
    COORD["WhaleCommandCoordinator<br/>EngineMode 单一状态源"]
    MIC --> DN --> RACK --> CV
    RACK --> F0
    CV --> IDX --> GEN
    F0 --> GEN
    GEN --> AT
    GEN --> INJ
    COORD -. 启停 / 状态 .-> Engine
    COORD -. 启停 / 状态 .-> Output
```

- 推理与模型转换全部在手机本地完成，零云端音频上传。
- 输出侧单写者：本机播放与注入推流各自只有一个写线程。注入推流线程按 `armGen` 绑定代际，旧线程不会与新线程同时写。

---

## 当前边界

> [!IMPORTANT]
> 以下是已知未完成或未充分验证的部分。
> - **RNNoise 二进制**：当前 `jniLibs/arm64-v8a/librnnoise.so` 为预编译库，计划在 **PR-D3-D** 改为基于官方 Xiph RNNoise v0.2 的 CMake 可复现重编。
> - **PR-D3-B 进行中**：`AppAudioPreview` 试听会话 owner 代际保护（防迟到旧会话释放新会话的全局资源），以及蓝牙 / 耳机拔出后输入路由的自动恢复。目前输出侧只处理 `ACTION_AUDIO_BECOMING_NOISY` 静音，输入设备移除尚未自动切回内置麦。
> - **PR-D3-C 计划中**：实时音频线程进一步隔离。
> - **机型覆盖**：文中真机数据均来自 **小米 15 Pro / Android 17**；其他机型、ROM 与灵动岛挖孔定位待更多设备验证，欢迎在 Issues 反馈。
> - **内置模型封面**：目录中的 `coverUrl` 暂未加载（项目未引入图片加载库），统一显示渐变 + 首字占位。
> - **实验功能**：Oboe 输出、DPDFNet、CpuPin / ADPF 自动分档的设备表现仍待真机校准；QNN NPU 除 V75 档外为实验状态。

---

## 仓库结构

```text
android/app/src/main/java/com/rvc/app/
  Glass*.kt                 Compose 液态玻璃 UI（总线 / 音色 / 机架 / 设置）与 GlassPalette 设计令牌
  ModelLibraryState.kt      模型库筛选、RoleMeta 落盘、几何与试听决策（纯 JVM 可测）
  WhaleCommandCoordinator.kt  进程级命令协调器与 EngineMode
  AppAudioPreview.kt        本机试听 / 实时变声会话
  inject/                   Shizuku 注入服务（WhaleInjectorService）、代际策略、Root helper
  island/                   黑曜石灵动岛悬浮窗
  hotkey/                   音量键盲操（Shizuku 双引擎 / Root）
  soundboard/               音效板解码、混音与持久化
  pthimport/                端上 .pth → 本地角色转换
android/app/src/main/cpp/   Whale DSP 机架、Oboe 引擎、CpuPin、RNNoise JNI
android/app/src/main/jniLibs/  ONNX Runtime / RNNoise 预编译库（arm64-v8a）
tools/                      CI 护栏：单测棘轮、16KB ELF、密钥扫描、verify.sh
docs/                       审计记录、实验报告与路线图
model-builder/              RVC 模型转换 / 打包辅助工具
```

---

## 构建与校验

| 依赖 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 37 · minSdk 29（Android 10）· targetSdk 35 |
| Kotlin | 2.4.20 |
| Gradle / AGP | 8.14.4 / 8.13 |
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
> 不想在本地安装 Android SDK？直接提 PR 到 `main`：`.github/workflows/verify.yml` 会自动跑密钥扫描、护栏自测、全部单测、双变体构建与 16 KB ELF 校验，并上传 `design-preview-apk`。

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
- 交互参考：[Sonic-Keyframe](https://github.com/uninitd/Sonic-Keyframe)、[rvc-ui-](https://github.com/Mavic-png/rvc-ui-)、[SukiSU-Nova](https://github.com/SukiSU-Nova/SukiSU-Nova)（GPL-3.0）、[AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)（Apache-2.0）；组件库 Miuix（Apache-2.0）。
- Whale DSP 混响仅以 [Airwindows Galactic](https://github.com/airwindows/airwindows) 为拓扑参考，未移植上游代码。

完整版本演进见 [`CHANGELOG.md`](CHANGELOG.md)。
