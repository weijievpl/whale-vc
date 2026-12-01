# 鲸变 · WhaleVC

安卓端本地实时 AI 变声器。RVC 推理全部在本机完成，经高通 NPU（QNN HTP）加速，通过 Root 注入把变声后的声音送进微信 / QQ / 游戏等任意录音应用——对方听到的就是变声后的你。

> 状态：**开发中，单机型深度验证**。当前仓库为 App 工程 + 模型转换工具，不包含任何未授权音源。

---

## 当前状态（2026-11-30）

### 已验证基线（真机实测）

| 项目 | 实测值 |
|---|---|
| 机型 | 小米 15 Pro（2410DPN6CC） |
| SoC / NPU | 骁龙 8 Elite（SM8750）/ QNN HTP **V79** |
| 系统 / Root | Android 16 / SukiSU |
| 块长 / 步进 | **0.64 s / 0.54 s**（0.32 / 0.48 / 0.25 已实测或结构验证，0.64 为最优） |
| 每块处理耗时 | **p50 315.6 ms / p95 341.6 ms**（FLEURS 真音频） |
| 实时率 RTF | **0.46** |
| HTP 状态 | ctxOk 3/3（hubert / rmvpe / fromhar） |
| 注入 | AudioPolicy LOOP_BACK，单次覆盖 6 类录音源 |

### 已落地能力

- **实时 RVC 流式推理**：HTP（ContentVec / 生成器）+ ORT（f0）混合调度，首块后稳态输出
- **多音色热切换**：引擎运行中切角色**零中断**（块边界原子换入 + 交叉淡化掩盖接缝）
- **任意标准 RVC `.pth` 接入**：32k/40k/48k、v1/v2、多说话人；生成器输出率按图自适应
- **FAISS index 检索**：自研转换工具，实测可达 87% 密度
- **注入防漏音三板斧**：启动填满缓冲 / 待命垫静音 / 断开清残留（防首句漏本音）
- **孤儿 helper 自愈**：App 被系统回收后，Root helper 2 秒内自检退出并释放音频策略
- **AGC 增益斜坡**：块内逐样本平滑过渡，消除块级增益跳变（真机实测宽带毛刺 −24%）
- **应用内更新**：设置页「检查更新」→ 下载（GitHub 多镜像回退）→ SHA-256 校验 → 拉起安装器
- **对拍体系**：见下节

### 音质判据（不需要人耳试听）

音质是否变差，用数字判定，不靠主观试听：

| 层 | 判据 | 通过线 |
|---|---|---|
| ① 模型导出 | torch ↔ ONNX 逐位对拍（LSD / 相关系数） | LSD < 0.021、corr > 0.9996 |
| ② 运行时 | 本引擎 vs **torch 原版整段推理**（"模型本声"锚点）的谱距离 / SNR | 越小越忠实，用于配置取舍 |
| ③ 回归 | 同噪声约定下的新旧渲染相关性 | 不低于同代码两次运行的噪声底 |

> 第 ② 层是本项目音质决策的**唯一权威**：`gamma/EQ` 去留、参数默认值都以此裁决。
> 规则：参考渲染必须**独立进程单次 create**——同进程连跑多个配置会产生跨 create 污染。

---

## 已知限制

- **48k 音色（如 48k v2 模型）的实时变声**需要该音色专属的 fromhar QNN ctx（PC 用 QNN SDK 编译）。未编译前该音色走 ORT 慢路径：音色正确，但实时会丢块。
- 目前仅 **SM8750 / V79** 有完整真机验证；其他 SoC 的共享件已编译但未实测。
- 构建产物为 **debug 签名**，不适合直接分发。
- 虚拟麦克风依赖 Root（AudioPolicy 注入）；不 Root 时只能本地监听 / 文件转换。

---

## 安装与使用

1. 安装 APK，授予麦克风权限
2. Root 授权（SukiSU / KernelSU / Magisk 均可）
3. 「模型」页导入音色：把标准 RVC 目录（`hutao.onnx` + `hubert768v2.onnx` + `rmvpe.onnx` + `contentvec_10240.onnx` + 可选 `periphery/` 索引）放到 `/sdcard/models/<音色名>/`
4. 回到「总线」页点「启动变声」→ 「注入」开关打开，目标应用即可收到变声后的声音
5. 调试页：设置页「版本」行连点 5 次进入（块长实验档、流引擎参数、公开基准入口）
6. 更新：设置页「检查更新」（读仓库根 `update.json` / Release 资产；仓库需公开，
   或在 prefs 里设 `update_url` 指向自建源）

## 版本与更新日志

见 [CHANGELOG.md](CHANGELOG.md)；已知问题与下一步见 [docs/ROADMAP.md](docs/ROADMAP.md)。发布流程：改 `versionName`/`versionCode` →
构建 → 建 Release 并上传 APK 与 `update.json` → 更新仓库根 `update.json`。

---

## 仓库结构

```
android/                    Android App 工程
  app/src/main/java/...      Kotlin：界面、音频采集、注入仲裁、引擎桥接
  app/src/main/python/       Python：RVC 推理管线（onnx_role.py）、索引、后处理
  app/src/main/assets/       APK 内置资源（注入 helper DEX、测试素材）
  app/src/main/jniLibs/      预编译原生库（ORT / QNN）
model-builder/              RVC 模型转换 / 打包工具
tools/                      开发与验证工具（对拍、基准、部署脚本、技能脚本）
docs/                       审计与实验记录
```

## 构建

| 依赖 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 37 |
| Gradle / AGP | 8.14 / 8.13（仓库自带 wrapper） |
| Chaquopy Python | 3.12 |

```bash
cd android
./gradlew clean :app:assembleProdDebug
```

> 删除或变更 assets 里的大文件后必须 `clean` 重建，否则 APK 会虚胖。

QNN 头文件因 QTI 许可不随仓库分发；只编 APK（不改 native 层）不需要。

---

## 致谢

- 感谢**蓝色大肥鱼（DeepSeek）**的辛勤付出——本项目大量代码、调试与验证工作由其协助完成。
- RVC 推理/训练代码来自 [RVC-Project](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI)（MIT），完整第三方许可见 `THIRD_PARTY_NOTICES.md`。
- 参考与借鉴：[mobile-rvc](https://github.com/nasuiyile/mobile-rvc)（对拍方法论、防漏音策略，MIT）、[MicMask](https://github.com/Taocrypt/MicMask)（断流软处理、热切换思路）。

## 许可

- App 代码：**GPL-3.0**（见 `LICENSE`）
- 共享件：MIT + Apache-2.0 混合（详见 `THIRD_PARTY_NOTICES.md`）
- 角色包：仅收录有明确授权、版权干净的模型。

## 红线

- 不收录、不传播任何未经授权的音源训练或编译好的模型。
- 不修改系统分区 / 内核 / Boot；不破坏现有 Root 环境。
- 不为跑分修改测试条件，不隐瞒失败数据。
