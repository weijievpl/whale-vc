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

- 上游 [KdaiP/AstraF0](https://github.com/KdaiP/AstraF0)，commit `f1b4d62dc9e71cae825133b83aad1dfa58d81478`。
- 接口固定：`mel float32[1,128,103]` 进，`logits float32[1,103,360]` 出，opset 17。频谱和解码在 App 里做（`AstraF0.kt`，前端版本 `astra-mel-v1`）。
- 下载和手动导入都要大小、SHA-256 都对，再在手机上真的算一遍，才放进正式位置；不过关不影响已有的模型。

### CAM++（T-220 起）

- 上游 [modelscope/3D-Speaker](https://github.com/modelscope/3D-Speaker) 的 CAM++，经 sherpa-onnx 导出，权重按通道量化成 INT8。
- 接口：`x float32[1,148,80]` 进，`embedding float32[1,192]` 出。频谱在 App 里算（`ownvoice/KaldiFbank.kt`，前端版本 `kaldi80-v1`）：16 kHz、25 毫秒一帧、每 10 毫秒一帧、80 个梅尔频带，每个频带减掉整窗的平均；1.5 秒正好 148 帧。
- 「像到什么程度算同一个人」写死在 `OwnerGateDesk.CALIBRATED`，取自发布清单里 20 人、1.5 秒片段的等错误率点（0.3184）。还没有用手机真录音标定；换模型或换前端必须一起换，旧声纹会自动作废、提示重录。
