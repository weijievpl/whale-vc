# 鲸变 · WhaleVC

**安卓端本地实时 AI 变声器。** 说话的同时，手机把你的声音实时换成任意 RVC 音色——推理全部在本机完成（高通 NPU / QNN HTP 加速，不联网、不上传），再通过 Root 注入把变声后的声音送进微信 / QQ / 游戏 / 直播等任意录音应用：对方听到的就是变声后的你。

也能当离线工坊用：选一段音频或视频，整段转换成目标音色，A/B 对比后直接分享。

> 状态：**开发中，单机型深度验证**（小米 15 Pro）。仓库为 App 工程 + 模型转换工具，不包含任何未授权音源。

| 包名 | 用途 |
|---|---|
| `com.whalevc.app` | 正式版「鲸变」（0.5.0 起；此前为 `com.rvc.app`） |
| `com.whalevc.design` | UI 测试版「鲸变 UI」，可与正式版共存 |

---

## 功能一览

### 实时变声
- **实时 RVC 流式推理**：ContentVec / 生成器走 HTP，f0（RMVPE）走 HTP/ORT 混合调度，首块后稳态输出
- **多音色热切换**：引擎运行中切角色、改音调**零中断**（块边界原子换入 + 交叉淡化）
- **任意标准 RVC 模型**：32k/40k/48k、v1/v2、多说话人；**文件名自动识别音调**（如 `xxx_p+12`）
- **FAISS index 检索**：自研转换工具，实测可达 87% 密度
- **ADPF 性能提示**：向系统申报每块目标耗时，减少降频导致的卡顿；界面实时显示块耗时

### 虚拟麦克风（Root）
- AudioPolicy LOOP_BACK 注入，单次覆盖 6 类录音源，自动避开语音唤醒（HOTWORD）
- **按需注入**：只在目标应用开麦时注入；可选**舒适噪声**，避免对方听到"死寂"
- 防漏音：启动填满缓冲 / 待命垫静音 / 断开清残留；停止时冲刷 120ms 残留
- 孤儿 helper 自愈：App 被回收后 2 秒内自检退出并释放音频策略

### 离线工坊
- 音频 / 视频文件整段变声（视频自动抽音轨），原声 / 变声 **A/B 试听**，一键分享 WAV

### 使用体验
- 全新界面：**霜玻璃 / 工程 / 黏土**三种材质 × 浅色 / 深色
- **模型广场**：内置音色一键下载（多镜像并行探测择优），本地音色统一管理
- 从文件管理器 / 聊天软件 **打开或分享 `.zip` 音色包即可导入**
- **快捷设置磁贴**：下拉通知栏一键开关变声；通知栏「停止」按钮
- **应用内更新**：GitHub 多镜像回退下载 → SHA-256 校验 → 拉起安装器
- Android 11+ 「所有文件访问」权限自检与一键授权引导

---

## 已验证基线（真机实测）

| 项目 | 实测值 |
|---|---|
| 机型 | 小米 15 Pro（2410DPN6CC） |
| SoC / NPU | 骁龙 8 Elite（SM8750）/ QNN HTP **V79** |
| 系统 / Root | Android 16 / SukiSU（KernelSU） |
| 块长 / 步进 | **0.64 s / 0.54 s**（0.32 / 0.48 / 0.25 已实测或结构验证，0.64 为最优） |
| 每块处理耗时 | **p50 315.6 ms / p95 341.6 ms**（FLEURS 真音频） |
| 实时率 RTF | **0.46** |
| HTP 状态 | ctxOk 3/3（hubert / rmvpe / fromhar） |

> **口径说明：** 本表 315.6 ms / RTF 0.46 为**含链路**的端到端块耗时口径；`docs/BACKEND_AUDIT_ROUND3.md` 的 357.4 ms / RTF 0.558 为**四段纯计算相加**口径（contentvec+rmvpe+sgen+fromhar）。两者测量对象不同，不可直接比较或混用。

### 音质判据（不靠主观试听）

| 层 | 判据 | 通过线 |
|---|---|---|
| ① 模型导出 | torch ↔ ONNX 逐位对拍（LSD / 相关系数） | LSD < 0.021、corr > 0.9996 |
| ② 运行时 | 本引擎 vs **torch 原版整段推理**（"模型本声"锚点）的谱距离 / SNR | 越小越忠实，用于配置取舍 |
| ③ 回归 | 同噪声约定下的新旧渲染相关性 | 不低于同代码两次运行的噪声底 |

> 第 ② 层是音质决策的**唯一权威**：`gamma/EQ` 去留、参数默认值都以此裁决。
> 参考渲染必须**独立进程单次 create**——同进程连跑多个配置会产生跨 create 污染。

---

## 已知限制

- **48k 音色的实时变声**需要该音色专属的 fromhar QNN ctx（PC 用 QNN SDK 编译）；未编译前走 ORT 慢路径：音色正确，但实时会丢块。
- 目前仅 **SM8750 / V79** 有完整真机验证；其他 SoC 的共享件已编译但未实测。
- 构建产物为 **debug 签名**，不适合直接分发。
- 虚拟麦克风依赖 Root；不 Root 时只能本地监听 / 离线转换。
- 0.5.0 改了包名：旧版 `com.rvc.app` 的数据**不会自动迁移**，需要重新导入音色（或手动拷贝 `files/models`）。

---

## 安装与使用

1. 安装 APK，授予麦克风、通知权限；按提示开启「所有文件访问」（读取 `/sdcard/models`）
2. Root 授权（SukiSU / KernelSU / Magisk 均可）
3. 「模型」页导入音色：模型广场下载，或把 `.zip` 音色包分享给鲸变，或把标准 RVC 目录放到 `/sdcard/models/<音色名>/`
4. 「总线」页点「启动变声」→「虚拟麦」页打开注入，目标应用即可收到变声后的声音
5. 也可以下拉通知栏，用「鲸变」磁贴一键开关
6. 调试页：设置页「版本」行连点 5 次进入（块长实验档、流引擎参数、公开基准入口）

## 版本与更新日志

见 [CHANGELOG.md](CHANGELOG.md)；已知问题与下一步见 [docs/ROADMAP.md](docs/ROADMAP.md)。
安全硬化与测试索引（每项修复/测试的 PR、commit 与证据）：[`docs/SECURITY_HARDENING_LOG.md`](docs/SECURITY_HARDENING_LOG.md)

发布流程：改 `versionName`/`versionCode` → 构建 → 建 Release 并上传 APK 与 `update.json` → 更新仓库根 `update.json`。

---

## 仓库结构

```
android/                    Android App 工程
  app/src/main/java/...      Kotlin：Compose 界面、音频采集、注入仲裁、引擎桥接
  app/src/main/python/       Python：RVC 推理管线（onnx_role.py）、索引、后处理
  app/src/main/assets/       APK 内置资源（注入 helper DEX、测试素材）
  app/src/main/jniLibs/      预编译原生库（ORT / QNN）
model-builder/              RVC 模型转换 / 打包工具
tools/                      开发与验证工具（对拍、基准、部署脚本）
docs/                       审计与实验记录
```

## 构建

| 依赖 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK | compileSdk 37 |
| Gradle / AGP | 8.14 / 8.13（仓库自带 wrapper） |
| Chaquopy Python | 3.12 |

```bash
cd android
./gradlew clean :app:assembleProdDebug     # 正式版 com.whalevc.app
./gradlew :app:assembleDesignDebug         # UI 测试版 com.whalevc.design
```

> **Gradle 跟踪配置零本机硬编码**：`android/gradle.properties` 与 `android/gradle/wrapper/gradle-wrapper.properties` 里没有任何个人机器路径，标准 PC / Linux（x86_64）clone 后直接 `./gradlew` 即可。
> **`tools/verify.sh` 保留旧环境可选 fallback**：它会在 `AAPT2_OVERRIDE` 显式设置（或非 x86_64 架构且本机探测到可用覆盖件）时，用 POSIX 位置参数把 `-Pandroid.aapt2FromMavenOverride=<路径>` 作为**单个参数**追加给 Gradle；x86_64 上绝不附加。这是给 ARM64 / 离线老环境的便利，不是仓库配置的一部分。
> 需要长期生效的个人设置请写进 `~/.gradle/gradle.properties`（`org.gradle.java.home`、`android.aapt2FromMavenOverride`）或用 `JAVA_HOME` / `ANDROID_HOME` 环境变量，**不要改仓库里的跟踪文件**。
> Gradle 发行版固定为官方 8.14.4 并带 `distributionSha256Sum` 校验；离线环境只要 `~/.gradle/wrapper/dists/` 里已有该版本缓存即可 `--offline` 构建。

> 代码命名空间仍为 `com.rvc.app`（Kotlin 包 / JNI 符号不变），只有 `applicationId` 是 `com.whalevc.*`。
> 删除或变更 assets 里的大文件后必须 `clean` 重建，否则 APK 会虚胖。
> QNN 头文件因 QTI 许可不随仓库分发；只编 APK（不改 native 层）不需要。

---

## 致谢

- 感谢**蓝色大肥鱼（DeepSeek）**的辛勤付出——本项目大量代码、调试与验证工作由其协助完成。
- RVC 推理/训练代码来自 [RVC-Project](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI)（MIT），完整第三方许可见 `THIRD_PARTY_NOTICES.md`。
- 参考与借鉴：
  - [mobile-rvc](https://github.com/nasuiyile/mobile-rvc)：对拍方法论、防漏音策略（MIT）
  - [MicMask](https://github.com/Taocrypt/MicMask)：断流软处理、热切换思路
  - [Sonic-Keyframe](https://github.com/uninitd/Sonic-Keyframe)：离线音视频转换、快捷磁贴等交互思路
  - [rvc-ui-](https://github.com/Mavic-png/rvc-ui-)：模型管理与界面组织

## 许可

- App 代码：**GPL-3.0**（见 `LICENSE`）
- 共享件：MIT + Apache-2.0 混合（详见 `THIRD_PARTY_NOTICES.md`）
- 角色包：仅收录有明确授权、版权干净的模型。

## 红线

- 不收录、不传播任何未经授权的音源训练或编译好的模型。
- 不修改系统分区 / 内核 / Boot；不破坏现有 Root 环境。
- 不为跑分修改测试条件，不隐瞒失败数据。
- 请勿用于冒充他人、诈骗等违法用途。
