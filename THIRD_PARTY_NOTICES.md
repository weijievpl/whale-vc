# Third-Party Notices

本文件列出 RVC Mobile 分发物中涉及的主要第三方组件与许可。完整许可证原文见 `model-builder/LICENSES/`。

> 本文档由项目维护者整理,不构成法律意见。

## App 代码

| 组件 | 来源 | 许可证 | 版权 |
|---|---|---|---|
| RVC 推理/训练代码 | RVC-Project/Retrieval-based-Voice-Conversion-WebUI | MIT | Copyright (c) 2023 liujing04, 源文雨, Ftps |
| RVC Mobile 自有代码 | 本项目 | GPL-3.0 | RVC Mobile 作者 |

## 共享件(shared.zip)

| 组件 | 来源 | 许可证 | 版权 |
|---|---|---|---|
| models/hubert_mix_def_t4800.bin | RVC-Project / fairseq HuBERT | MIT | Copyright (c) 2023 liujing04, 源文雨, Ftps; fairseq (c) 2019 Facebook |
| models/rmvpe_fp32_64.bin.bin | Dream-High/RMVPE | Apache-2.0 | 见 Apache-2.0.txt |
| models/fcpe_256.bin | CNChTu/FCPE | MIT | Copyright (c) 2023 CN_ChiTu |
| models/df3r_T18_emb.onnx | Rikorose/DeepFilterNet | MIT | Copyright (c) 2021 Hendrik Schröter |
| periphery/* | RVC-Project/Retrieval-based-Voice-Conversion-WebUI | MIT | Copyright (c) 2023 liujing04, 源文雨, Ftps |

## v0.8.0 UI implementation references

The WhaleVC liquid-glass navigation and floating-island UI are independently implemented in Jetpack Compose. Visual and interaction concepts were reviewed against:

- **SukiSU-Nova** (https://github.com/SukiSU-Nova/SukiSU-Nova, GPL-3.0): attribution for spring-driven floating navigation and liquid-glass interaction concepts; no source code is redistributed here.
- **AndroidLiquidGlass** (https://github.com/Kyant0/AndroidLiquidGlass, Apache-2.0): attribution for AGSL glass/refraction visual concepts; `io.github.kyant0:backdrop-android:2.0.0` is separately included under Apache-2.0.
- **SmartIsland** (https://github.com/agupta07505/SmartIsland, GPL-3.0): attribution for display-cutout positioning and expanded/collapsed anchoring concepts; no source code is redistributed here.

## v0.8.0 PR #72 audio/media additions

- **Silero VAD 6.3** — https://github.com/snakers4/silero-vad, MIT License. The optional `silero_vad_16k_op15.onnx` is user-requested download/import only; SHA-256 is verified before installation. It is not bundled in the APK. No attribution to upstream is implied for WhaleVC's independent adapter code.
- **Android MediaSession / MediaCodec / MediaExtractor** — Android platform APIs, Apache-2.0/AOSP; used for optional system-player controls and local audio decoding. No third-party music login or account API is used.
- **GTCRN denoiser** — https://github.com/Xiaobin-Rong/gtcrn, MIT License. The optional `gtcrn_simple.onnx` model is fetched from the sherpa-onnx release project (https://github.com/k2-fsa/sherpa-onnx) only on request or imported by the user; SHA-256 is verified before use and the model is not bundled in the APK.
- **WhaleRack** — 独立自研实时 DSP（C++17，GPL-3.0），包括 RBJ EQ/滤波、噪声门、压缩和软限幅；WhaleVC 项目自有实现，不含第三方 Echidna 代码。
- **Airwindows Galactic** — https://github.com/airwindows/airwindows, MIT License；仅作混响拓扑参考，未移植或复制上游代码。
- **Echidna DSP** — https://github.com/supermarsx/echidna；上游 `libech_dsp.so` 及全部 Echidna C++ 源文件/头文件已 100% 从 WhaleVC 源码、构建输入和 APK 产物移除。仓库仅保留兼容 Kotlin 包装类名 `EchidnaRack` / `EchidnaRackPresets` 与 JNI 符号名；底层实现 100% 为 WhaleVC 自研 C++17 `libwhale_dsp.so`，不包含 Echidna C++ 实现。
- **音來 YinLai RVC voices** — https://modelscope.cn/models/YinLai/yinlai-rvc-voices ，MIT License。内置的两个试机音色「温柔女声」「沉稳男声」来自这里；模型不随 APK 分发，由用户点下载后按 SHA-256 校验。APK 里带有用这两个模型转换出来的两段试听录音（`assets/starter_previews/`）。上游说明：训练素材由 Qwen3-TTS-12Hz-1.7B-CustomVoice 的预置音色生成（Apache-2.0）。
- **Nekochu/RVC-VCTK_Voice-sample** — 作者/发布者：Nekochu；模型来源与许可声明：https://huggingface.co/Nekochu/RVC-VCTK_Voice-sample 。模型卡声明 Apache-2.0，许可证：https://www.apache.org/licenses/LICENSE-2.0 （随仓库完整文本：`model-builder/LICENSES/Apache-2.0.txt`）。通用音色目录引用其 `.pth` / `.index` 和试听样本，模型不随 APK 分发；下载文件按 SHA-256 校验，本机导入会生成转换/量化后的派生产物。须保留上游作者、许可证及适用的署名声明；本声明不表示上游为 WhaleVC 背书。
- **CSTR VCTK Corpus 0.92** — 训练语料正式署名：Yamagishi, Junichi; Veaux, Christophe; MacDonald, Kirsten. (2019). *CSTR VCTK Corpus: English Multi-speaker Corpus for CSTR Voice Cloning Toolkit (version 0.92)* [sound]. University of Edinburgh, Centre for Speech Technology Research (CSTR). https://doi.org/10.7488/ds/2645 。许可：Creative Commons Attribution 4.0 International（CC-BY-4.0），https://creativecommons.org/licenses/by/4.0/ 。上述 Nekochu 模型是基于该语料训练的派生权重；WhaleVC 本机导入可进一步转换/量化权重，原始语料不随 APK 分发。再分发样本或派生产物时须保留作者、语料来源及许可链接，并标注训练、转换等变更；不得暗示语料作者或机构为产品背书。
- **Oboe** — https://github.com/google/oboe, Apache-2.0；可选、默认关闭的 Android 低延迟音频 API 适配器；失败时回退平台音频路径。
- **DPDFNet** — https://github.com/ceva-ip/DPDFNet, Apache-2.0；dpdfnet2_48khz_hr.onnx 由用户请求时从 sherpa-onnx 发布页下载并执行 SHA-256 校验，不随 APK 分发。



以下组件**不包含在本仓库/APK/catalog 中**,仅供用户本地自行处理时知悉:

| 组件 | 说明 |
|---|---|
| RVC 预训练底模(G/D) | 来自 lj1995/VoiceConversionWebUI,其 LICENSE 含「仅供研究使用」条款。基于它全量微调的模型被视为衍生作品,不建议再分发/商用 |
| 游戏厂/未授权音源 | 米哈游、NEXON、库洛、鹰角、SHIFT UP 等一律不收录 |
| CC-BY-NC 模型 | 语雀作者那批(CC-BY-NC + 禁二次配布)只允许本地导入 |

## APK 运行依赖

| 组件 | 来源 | 许可证 | 说明 |
|---|---|---|---|
| Miuix(ui / preference / icons) | yukonga/Miuix | Apache-2.0 | HyperOS 风格 Compose 组件库(0.9.3,UI 全部基于它) |
| MicMask 注入链（Shizuku 免 Root 注入与 Shell 并发物理麦采集移植） | Taocrypt/MicMask | GPL-3.0 | `com.rvc.app.inject` 内 WhaleInjectorService / ShellAudioRecord / WhaleShellMain / WhaleShellBinderProvider / WhaleInjectorGuard / ShellRouteGate / ShizukuCompatGate / ShortRing；移植自 `705e5505a9edf8bf9796493b2a8a914689ae496d`，各文件头注明来源 |
| Shizuku API / Provider | RikkaApps/Shizuku | Apache-2.0 | `dev.rikka.shizuku:api:13.1.5` 与 `provider:13.1.5`；完整文本见 `model-builder/LICENSES/Apache-2.0.txt` |
| androidx.activity:activity-compose | AndroidX | Apache-2.0 | Compose Activity 集成 |
| androidx.lifecycle:lifecycle-viewmodel-compose | AndroidX | Apache-2.0 | ViewModel + Compose 集成 |
| androidx.navigationevent:navigationevent-compose | AndroidX | Apache-2.0 | Overlay 组件返回事件分发 |
| io.github.kyant0:backdrop-android:2.0.0 | Kyant0/AndroidLiquidGlass | Apache-2.0 | 原版Backdrop Compose运行库；本项目锁定2.0.0，不包含2.0.2；v0.9.8 起只用于底部导航胶囊的背景采样（`ui/liquid/BarLens.kt`），折射着色器为本项目自写 |
| io.github.kyant0:capsule:2.1.3 | Kyant0/Capsule (https://github.com/Kyant0/Capsule) | Apache-2.0 | 依赖 POM 声明 Apache-2.0 |
| dev.chrisbanes.haze:haze:1.5.3 | Chris Banes/Haze (https://github.com/chrisbanes/haze) | Apache-2.0 | 依赖 POM 声明 Apache-2.0 |
| com.materialkolor:material-kolor:2.1.1 | Jordond/MaterialKolor (https://github.com/jordond/materialkolor) | MIT | 依赖 POM 声明 MIT |
| androidx.compose.material3:material3-window-size-class:1.4.0 | AndroidX / Google | Apache-2.0 | 依赖 POM 声明 Apache-2.0 |
| Compose Multiplatform(org.jetbrains.compose) | JetBrains | Apache-2.0 | Compose 运行时/基础组件(1.11.1) |
| AndroidX Graphics Path | androidx.graphics:graphics-path (https://developer.android.com/jetpack/androidx/releases/graphics) | Apache-2.0 | APK native asset `libandroidx.graphics.path.so` |
| ONNX Runtime | microsoft/onnxruntime (https://github.com/microsoft/onnxruntime) | MIT | `libonnxruntime.so`、`libonnxruntime4j_jni.so`（应用使用 ONNX Runtime 1.22.0） |
| RNNoise v0.2 | Xiph.Org Foundation / Jean-Marc Valin / Mozilla / Amazon (https://github.com/xiph/rnnoise) | BSD-3-Clause | 源码收录于 `android/app/src/main/cpp/third_party/rnnoise/`（官方 release `rnnoise-0.2.tar.gz`，commit `904a876dce1f9ab8860c0a5000ed151f9f6eef58`，包 SHA-256 `90fce4b00b9ff24c08dbfe31b82ffd43bae383d85c5535676d28b0a2b11c0d37`，含内置模型权重；另叠加上游次日的编译修复提交 `372f7b4b76cde4ca1ec4605353dd17898a99de38` 中的 5 个头文件，未做任何本地修改），由 CMake 构建为 APK 内 `librnnoise.so`；许可全文见同目录 `COPYING`，二进制再分发须保留版权、条件与免责声明 |
| LLVM libc++ | LLVM 项目 (https://github.com/llvm/llvm-project/tree/main/libcxx) | Apache-2.0 + LLVM 例外 | NDK r28 提供的 16KB 对齐 `libc++_shared.so` |
| WhaleRack native DSP | WhaleVC 自有实现 | GPL-3.0 | CMake 构建的 `libwhale_dsp.so`，不含 Echidna 上游实现 |
| Oboe native audio engine | google/oboe (https://github.com/google/oboe) | Apache-2.0 | APK 内 `liboboe.so` 与 CMake 构建的 `liboboe_audio_engine.so`；Oboe 1.9.3 |
| Kotlin 标准库 | JetBrains | Apache-2.0 | 随 APK（已彻底移除早期遗留的 14 个 4KB AOSP 系统 shim 与 `log_bridge.so`，`liblog.so`/`libc.so`/`libm.so`/`libdl.so`/`libOpenSLES.so` 均直接链接 Android 平台公共库） |

## Qualcomm QNN 运行时（Qualcomm AI Stack License，按需外部下载）

- M3 从 APK 移除了 14 个 Qualcomm QNN 专有 `.so`（HTP、System 与各架构 skel/stub）；另移除 WhaleVC 自有 GPL `libgsv_qnn.so`。Release 包均不应包含这些库。
- QNN 2.42.0 仅在用户明确同意 Qualcomm AI Stack License 后，通过 `QnnPack` 从官方 Maven Central 坐标或公开镜像按需下载，并逐文件 SHA-256 校验；QNN 二进制不由 WhaleVC 仓库托管。
- 用户未同意或未下载时，原生推理使用 ONNX Runtime CPU。许可证：https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf。
- 本 APK 保留 `libonnxruntime.so`、`libonnxruntime4j_jni.so`、`librnnoise.so` 与运行所需支持库；RNNoise 是原有组件，M3 不改变其实现。PR-D3-D 起 `librnnoise.so` 不再使用预编译二进制，改由上表所列官方 v0.2 源码在 CI 中可复现构建。

## M3 按需下载的基础模型（不随 APK 分发）

下面三个文件的权重都来自允许再分发的上游。MicMask 把它们导出成 ONNX 并做了 int8 量化（这就是 Apache-2.0 第 4(b) 条要求写明的改动），鲸变不再改动，下载后逐个核对 SHA-256。上游没有给权重单独写许可，这里按仓库整体的许可理解。托管清单见 [`docs/BASE_MODELS_V1.md`](docs/BASE_MODELS_V1.md)。

- `hubert_dyn8.onnx`（SHA-256 `a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0`）：RVC 用的 HuBERT 特征模型，即 [ContentVec](https://github.com/auspicious3000/contentvec)（MIT）；RVC 官方权重仓 [lj1995/VoiceConversionWebUI](https://huggingface.co/lj1995/VoiceConversionWebUI) 分发的 `hubert_base.pt` 同样标 MIT。
- `rmvpe_q8.onnx`（SHA-256 `ef3d4ffedb4da891b5535c055211d39918fd45839159191e7588c847bbb84129`）：[Dream-High/RMVPE](https://github.com/Dream-High/RMVPE)（Apache-2.0）。以前写成 MIT，那是 RVC 权重仓的标注，现按原作者仓库更正。
- `fcpe_q8.onnx`（SHA-256 `46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6`）：[CNChTu/FCPE](https://github.com/CNChTu/FCPE)（MIT，Copyright (c) 2023 CN_ChiTu）。
- `astraf0.onnx`（SHA-256 `914c3765b8bea770a9b4ea6ea5536b9f30f6e01a4d10ce45334211263b7566db`）：[KdaiP/AstraF0](https://github.com/KdaiP/AstraF0)（MIT，Copyright (c) 2026 AstraF0 contributors，commit `f1b4d62dc9e71cae825133b83aad1dfa58d81478`）。鲸变把它的 `PitchNetwork` 导出成固定大小的 ONNX，权重没有量化；`AstraF0.kt` 里的频谱和解码按上游 `mel.py`、`model.py` 改写。许可全文见下，也附在托管它的发布页上。
- `speaker_gate_campplus_weightonly_int8.onnx`（SHA-256 `e2a2ec3670972e25a589dc1852c078b770414b9d7bd982dab21bab3ab7cac65d`，手机上叫 `speaker_gate_campplus.onnx`）：阿里巴巴 [3D-Speaker](https://github.com/modelscope/3D-Speaker) 的 CAM++ 说话人模型（Apache-2.0），由 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 导出为 `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`。改动：权重按通道量化成 INT8，运算仍是浮点。许可全文 `LICENSE-CAMPP-Apache-2.0.txt` 和 `NOTICE-CAMPP.txt` 附在托管它的发布页上。只有打开「防串麦」才需要下载。
- `contentvec_stream_15f.onnx`（122,281,711 字节，SHA-256 `29f3aa2663f33e3aff49721eee998cf440ed872fd532200da040d6a4e88a8d06`）：流式新耳朵，鲸变 Stage B v6，按 **CC BY-SA 4.0** 提供。以 [ContentVec](https://github.com/auspicious3000/contentvec)（MIT）为底重新训练，不是原样转换。来源、语料署名和许可见下面「流式新耳朵的来源与署名」。
- `hubert-feat9-v1.onnx`（SHA-256 `8b7b62da634853c0ece834336509aa549070ddec1f9c1a53bceb7008f47cf53c`）：目前无公开下载地址；v1 角色缺失该特征头时给出友好错误并拒绝启动，该权重不随 APK 分发。

### AstraF0 许可全文

```text
MIT License

Copyright (c) 2026 AstraF0 contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### 流式新耳朵的来源与署名

`contentvec_stream_15f.onnx`（Stage B v6），Copyright (C) 2026-2027 WhaleVC contributors，按 [Creative Commons Attribution-ShareAlike 4.0 International（CC BY-SA 4.0）](https://creativecommons.org/licenses/by-sa/4.0/) 提供。拿它改出来的模型要再分发，也得用 CC BY-SA 4.0 或它认可的兼容许可（GPL-3.0 是其中之一），并保留下面的署名。

做了哪些改动：把 ContentVec 改成一次听 300 毫秒、带着状态接着往下听的结构，用下面三份语料蒸馏，再把矩阵乘法的权重按通道量化成 INT8。

| 来源 | 作者或提供方 | 许可 |
|---|---|---|
| [ContentVec](https://github.com/auspicious3000/contentvec)，网络结构和教师模型；权重取自转换版 [lengyue233/content-vec-best](https://huggingface.co/lengyue233/content-vec-best)，版本 `ab04aa7067b99ee05cc82499bc64916b980a1967` | Kaizhi Qian 等 | MIT，全文见下 |
| [AISHELL-3（OpenSLR 93）](https://www.openslr.org/93/) | 北京希尔贝壳科技有限公司（Beijing Shell Shell Technology Co., Ltd.） | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| [AliMeeting（OpenSLR 119）](https://www.openslr.org/119/)，只用头戴麦近讲的部分 | 阿里巴巴集团（Alibaba Group） | [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/) |
| [FLEURS](https://huggingface.co/datasets/google/fleurs)，`en_us` 和 `ja_jp` | Google | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |

AliMeeting 要求同样许可共享，所以整个模型用 CC BY-SA 4.0。应用和模型都不含这些语料的录音。发布页上另附 `NOTICE-ContentVec-Stream-v6.txt` 和 `contentvec-stream-15f-manifest.json`。

自己导入的流式耳朵不是鲸变提供的，许可由导入的人自己负责。

ContentVec 许可全文（版权行照抄上游，上游没有写名字）：

```text
MIT License

Copyright (c) 2019

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

本功能基于以下开源项目（均为 GPL-3.0 或 MIT，见各文件头部的来源标注）：

- **MicMask**（https://github.com/Taocrypt/MicMask，commit
  `705e5505a9edf8bf9796493b2a8a914689ae496d`，GNU General Public License v3.0）：
  `.pth` 直导链移植自该仓库的 `core/src/main/kotlin/micmask/core/PthImport.kt`、
  `core/src/main/kotlin/micmask/core/MiniZip.kt`、`core/src/main/kotlin/micmask/core/FaissImport.kt`、
  `app/src/main/kotlin/com/taocrypt/micmask/PthConvert.kt`、`PthInstall.kt`、`ModelCheck.kt`，
  目录校验规则移植自 `ModelRepo.kt` 的 `checkText`，转换模板资产取自 `app/src/main/assets/pthkit.zip`。
  上述源码文件无逐文件版权头（仓库级 LICENSE 为 GPL-3.0）；本项目文件头为按仓库级 LICENSE 新写的合规声明。
  M2 的 deliberate 偏离：权重读取改为分块流式处理，最终 QDQ 产物增加 ORT Java 干跑校验。
- **mobile-rvc**（https://github.com/nasuiyile/mobile-rvc，MIT）：总体思路借鉴，未复制源码。
- **RVC**（https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI，MIT）：模型格式定义方，未复制其源码。
- **ONNX Runtime**（https://github.com/microsoft/onnxruntime，MIT）：复用已内置 QNN Java 绑定及原生库，M2 未新增原生依赖。

第三方 `.pth` / `.index` 模型的著作权与授权归原作者所有；使用前请确认授权（默认提示：“第三方模型，使用前请确认授权”）。
