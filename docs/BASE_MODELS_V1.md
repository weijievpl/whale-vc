# 基础模型自托管清单（base-v1）

App 按这个顺序找基础模型：鲸变自己的发布页 → 它的国内加速 → 原始地址。发布页还没建好时，前几个地址会失败，自动退回原始地址，不影响使用。

## 要上传的文件

放到 `weijievpl/whale-vc-models` 的 Release，标签必须是 `base-v1`，文件名一个字都不能改：

| 文件名 | 字节 | SHA-256 | 许可 |
| --- | ---: | --- | --- |
| `hubert_dyn8.onnx` | 123,262,434 | `a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0` | MIT |
| `rmvpe_q8.onnx` | 98,579,742 | `ef3d4ffedb4da891b5535c055211d39918fd45839159191e7588c847bbb84129` | Apache-2.0 |
| `fcpe_q8.onnx` | 14,787,314 | `46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6` | MIT |
| `silero_vad_16k_op15.onnx` | 1,250,932 | `59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b` | MIT |

源地址（上传前核对 SHA-256）：

- 前三个：`https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/<文件名>`
- Silero：`https://github.com/snakers4/silero-vad/raw/refs/heads/master/src/silero_vad/data/silero_vad_16k_op15.onnx`

同一个 Release 里还要附上许可全文，这是 MIT 和 Apache-2.0 允许再分发的条件：

- ContentVec、FCPE、Silero VAD 的 `LICENSE`（MIT）
- RMVPE 的 `LICENSE`（Apache-2.0）
- 一句改动说明：「由 MicMask 导出为 ONNX 并做 int8 量化，内容未再改动」

## 许可核实（2026-12-25）

| 模型 | 上游 | 结论 |
| --- | --- | --- |
| HuBERT | [ContentVec](https://github.com/auspicious3000/contentvec) 仓库 MIT；[RVC 权重仓](https://huggingface.co/lj1995/VoiceConversionWebUI) 标 MIT | 可再分发 |
| RMVPE | [Dream-High/RMVPE](https://github.com/Dream-High/RMVPE) 仓库 Apache-2.0 | 可再分发，须写明改动 |
| FCPE | [CNChTu/FCPE](https://github.com/CNChTu/FCPE) 仓库 MIT | 可再分发 |
| Silero VAD | [snakers4/silero-vad](https://github.com/snakers4/silero-vad) 仓库 MIT | 可再分发 |

没有查到的：上游都没有给权重单独写许可，这里按仓库整体的许可理解；MicMask 也没有对 HuBERT、RMVPE 的量化文件另写许可。

## base-v2（T-218 起）

放在同一个仓库的另一个 Release，标签 `base-v2`。这里的文件由鲸变自己导出，没有别人的原始地址可退，只有发布页和它的国内加速。

| 文件名 | 字节 | SHA-256 | 许可 | 用途 |
| --- | ---: | --- | --- | --- |
| `astraf0.onnx` | 4,388,234 | `914c3765b8bea770a9b4ea6ea5536b9f30f6e01a4d10ce45334211263b7566db` | MIT（`LICENSE-AstraF0-MIT.txt`、`NOTICE-AstraF0.txt` 在同一个 Release） | 识别音高，可选 |
| `speaker_gate_campplus_weightonly_int8.onnx`（手机上叫 `speaker_gate_campplus.onnx`） | 12,286,064 | `e2a2ec3670972e25a589dc1852c078b770414b9d7bd982dab21bab3ab7cac65d` | Apache-2.0（`LICENSE-CAMPP-Apache-2.0.txt`、`NOTICE-CAMPP.txt` 在同一个 Release） | 分辨是不是本人在说话（防串麦），可选 |
| `contentvec_stream_15f.onnx` | 122,281,711 | `29f3aa2663f33e3aff49721eee998cf440ed872fd532200da040d6a4e88a8d06` | CC BY-SA 4.0（`NOTICE-ContentVec-Stream-v6.txt`、`contentvec-stream-15f-manifest.json` 在同一个 Release） | 识别说话内容的流式新耳朵，可选，默认不用 |

- 上游 [KdaiP/AstraF0](https://github.com/KdaiP/AstraF0)，commit `f1b4d62dc9e71cae825133b83aad1dfa58d81478`。
- 接口固定：`mel float32[1,128,103]` 进，`logits float32[1,103,360]` 出，opset 17。频谱和解码在 App 里做（`AstraF0.kt`，前端版本 `astra-mel-v1`）。
- 下载和手动导入都要大小、SHA-256 都对，再在手机上真的算一遍，才放进正式位置；不过关不影响已有的模型。

### CAM++（T-220 起）

- 上游 [modelscope/3D-Speaker](https://github.com/modelscope/3D-Speaker) 的 CAM++，经 sherpa-onnx 导出，权重按通道量化成 INT8。
- 接口：`x float32[1,148,80]` 进，`embedding float32[1,192]` 出。频谱在 App 里算（`ownvoice/KaldiFbank.kt`，前端版本 `kaldi80-v1`）：16 kHz、25 毫秒一帧、每 10 毫秒一帧、80 个梅尔频带，每个频带减掉整窗的平均；1.5 秒正好 148 帧。
- 「像到什么程度算同一个人」写死在 `OwnerGateDesk.CALIBRATED`，取自发布清单里 20 人、1.5 秒片段的等错误率点（0.3184）。还没有用手机真录音标定；换模型或换前端必须一起换，旧声纹会自动作废、提示重录。

### 流式新耳朵（T-228 起）

- 鲸变 Stage B v6，以 [ContentVec](https://github.com/auspicious3000/contentvec)（MIT）为底，用 AISHELL-3（Apache-2.0）、AliMeeting（CC BY-SA 4.0）、FLEURS（CC BY 4.0）蒸馏，动态 INT8，opset 17。署名全文见 [`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md)。
- 接口：`source float32[1,4880]` 进，`feat float32[1,15,768]` 出，另有 27 对状态：`conv_cache [1,640]`、`pos_cache [1,64,768]`、`past_length int64[1]`、12 层的 `past_k_N` / `past_v_N [1,12,99,64]`，出来的名字把前缀换成 `next_`。状态一份 7.2 MB，App 里放两份轮着用。
- 在「设置 → 引擎与资源」最后一行下载，下好以后那一行变成开关。默认是关，也不算必备资源，一键下载不带它。没有在真机上听过之前不改默认。
- 「只对照」和导入自己练的模型在开发者选项里（T-229 起平时不显示，在「设置 → 关于」里连点 7 次版本号打开）：「算法与资源」里的「流式新耳朵」三选一和「可选资源」。两边是同一个值：开关打开就是「试用」，关上就是「关」。
- 只在标准档、768 维的音色（RVC v2）上用；哪一步算坏、太慢或打不开，都换回原来的 HuBERT。

**下载和导入不一样：**

| | 官方下载 | 从手机里导入 |
| --- | --- | --- |
| 大小和 SHA-256 | 都要和上表一样，差一个字节都不装 | 不比。自己练的结构一样时，字节数本来就会和官方的一样 |
| 是不是 ONNX 文件 | 查 | 查 |
| 下面五条约定 | 查 | 查 |
| 在这部手机上试算 | 要过 | 要过 |
| 没过 | 手机里原来那份不动 | 手机里原来那份不动 |

自己导入的那一行写着「自己导入」，旁边的「换成官方」随时能换回发布页上的这一份；诊断报告里也写明用的是哪一份，自己导入的写出 SHA-256 的前 8 位，几个版本分得清。每次开始变声前还会再试算一遍。

**自己练一份要守的五条约定：**

1. 有且只有一个 `float32 [1,4880]` 的输入。前 4,800 个是新的 16 kHz 样本，末尾 80 个只是借看，下一步开头会再来一遍，所以不能记进状态里。
2. 有且只有一个 `float32 [1,15,768]` 的输出。第 r 行从这一步的第 320 × r 个样本听起，往后 400 个。
3. 其余的输入输出都是状态，必须一进一出成对：去掉 `past` / `next` / `in` / `out` / `new` 这类表示方向的词以后名字相同，形状和类型也相同。不能有只进不出的（比如单独的掩码），也不能有只出不进的。
4. 所有形状写死，不能有 -1 或符号；类型只能是 `float32` 或 `int64`；状态加起来不超过 64 MB；至少要有一对状态。
5. 初始状态是全 0。停顿、换音色、断序以后 App 会把状态清零，清零以后的第一步要和刚打开时一样。

试算会听两段静音、四段杂音，再清零重听：每一步都要算得出来，特征不能全是一个数，前面听过什么要影响后面。一步超过 240 毫秒（「只对照」时 120 毫秒）的能装上，但开始变声时不会用它。
