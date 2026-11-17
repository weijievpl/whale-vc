# v243 正确参照审计（第十轮）

## 输入与范围

- 输入：`/sdcard/RVC_UI_Audit/stage_probe/input_real.wav`
- SHA-256：`c4ced57dacfcb047a5cea511bc49cd88188290d8c3be3ffe6eaedd0fdd4f4e6c`
- 格式：16 kHz mono，7.04 s；reference 使用前 6.48 s 输入，因动态 ContentVec/generator 的有效输出为 6.40 s。
- 流式数据：已存在的 App `stage_probe` 生产路径取证，来源同上；不是重新渲染或改参数。

## A：reference 与流式阶段

`/sdcard/RVC_UI_Audit/ab2/` 已生成可听文件；`analysis.json` 是完整原始指标。

| 文件 | 处理口径 | RMS | peak | 块边界尖峰 >3 数/总数 |
|---|---|---:|---:|---:|
| `01_ref_whole_key0_idx0_rms025_prot0.wav` | CPU 动态 ContentVec + CPU RMVPE 整段；动态 generator 64 帧、50% Hann OLA；无 App RMS/gamma/EQ/limiter | 0.0669498 | 0.6071111 | 1/11 |
| `02_stream_genOLA_noRMS_noGlobalOLA_noGamma_noEQ_noLimiter.wav` | 真实生产链 generator 子窗 OLA 后 | 0.1056193 | 0.7739258 | 1/14 |
| `03_stream_RMSonly_noGlobalOLA_noGamma_noEQ_noLimiter.wav` | 上项 + RMS 包络 | 0.1061203 | 0.9342325 | 1/14 |
| `04_stream_RMS_globalOLA_noGamma_noEQ_noLimiter.wav` | 上项 + 全局块 OLA | 0.1033992 | 0.9342325 | 0/12 |
| `05_stream_RMS_globalOLA_gamma_noEQ_noLimiter.wav` | 上项 + gamma | 0.1025764 | 0.9507123 | 10/12 |
| `06_stream_RMS_globalOLA_gamma_EQ_noLimiter.wav` | 上项 + EQ | 0.1026283 | 0.9352012 | 11/12 |
| `07_stream_full.wav` | App 最终阶段 | 0.1026283 | 0.9352012 | 11/12 |

### 限制

这些是**生产处理链的因果前缀**，不是 A3 所要求的“每次独立关闭一个处理器”的全排列。代码当前只有阶段采样，没有独立重建 `noRMS/noGamma/noEQ/noLimiter` 的开关；不能把上述阶段文件冒充成独立 A/B。下一轮如需严格 A3，应新增独立的 debug-only 重新渲染矩阵，并保持其他输入和状态一致。

## B：八度修复复核

对 v241 的 12 个窗口，比较 RMVPE 平滑前中位数、旧启发式改写后中位数和独立 YIN。

| 口径 | n | 相对 YIN 绝对误差 p50（cents） | p90 | max |
|---|---:|---:|---:|---:|
| RMVPE 平滑前 | 12 | 55.4526 | 553.2451 | 1215.6953 |
| 旧跨块改写后 | 12 | 194.2106 | 1172.7753 | 1579.0185 |

- b006：RMVPE 108.6 Hz，旧改写 217.3 Hz，YIN 219.2 Hz；旧改写在该块恰好改善。
- b007：RMVPE 109.3 Hz，旧改写 252.1 Hz，YIN 101.3 Hz；旧改写明显恶化。
- b008/b009/b010：旧改写均把与 YIN 接近的约 219/213/111 Hz 改为约 438/426/224 Hz。

结论：旧规则对部分块偶然正确、对其他块严重错误；仅依赖前一块比值不能可靠判定八度错误。删除该规则能阻断其错误改写，但不能证明 RMVPE 原始 F0 对所有语音块都正确。

YIN 实现：`tools/audit_e1_ref_f0.py`；每个 0.64 s 块取前半窗差分函数、搜索 60–600 Hz、CMND 阈值 0.15。20 种相位的 110 Hz 与 220 Hz 正弦标定均无 >25%（八度级）误差，最大相对误差分别为 0.00313480 / 0.00373599。该标定只说明纯正弦条件下实现稳定，不能替代真实人声标注。

## C：ContentVec HTP 复核

原先 `cvab` 比较了 HTP 20480 输入（63 帧）和 CPU 10240 输入（31 帧），其 0.7406086 余弦混入了上下文长度。该结论不应继续称为“已证伪”。

本轮使用同一个用户已 dump 的 20480 样本输入：

- HTP 输入：`input_htp_f16.raw`，转回 fp32 后与 `input_cpu_f32.raw` 最大差 `0.0001220703125`。
- CPU 同源动态模型：`/workspace/rvc/onnx/contentvec_fp32.onnx`。
- 同样 20480 输入，63 帧逐帧 cosine：mean `0.9502997`、p10 `0.9279189`、p50 `0.9710025`、p90 `0.9952326`。
- 同 CPU 模型但使用 fp16 量化后的输入：mean `0.9488983`。
- CPU fp16 导出模型：mean `0.8992997`。

结论：原 0.74 主要混入上下文长度差异；HTP vs CPU 同长度仍未达到此前设定的 0.99 阈值，但差异较原结论小得多。是否足以造成听感问题未知，不能据此继续断言“HTP ContentVec 已证伪”。正式路径当前仍是 ORT-10240；这意味着没有 v9 的 1.28 s 回看上下文，特征稳定性较短上下文方案差是读代码与历史 D2 实验共同支持的风险，而不是本轮听感结论。

## D：输入连续性与静音门

在同一 7.04 s 原始输入上：

- 20 ms 帧：352 帧；RMS p10/p50/p90 = `0.0126635 / 0.0278075 / 0.0694505`；低于 0.01 的占比 `0.0426136`；连续低于 0.01 的最长段 `120 ms`。
- 0.64 s、0.54 s hop 的 12 个块中，低于 `SILENCE_RMS=0.030` 的有 `5/12`，比例 `0.4166667`。

原始输入落盘位置是在 `OnnxRole.block()` 的 AGC 前；静音门在其后。故输入 WAV 本身的断续不由该门写入，但门会令低电平块不走模型（除非处于 `SPEAK_HOLD_BLOCKS=2` 的迟滞期）。当前证据足以说明 0.03 对这份真实输入覆盖面很大；不足以量化“被切掉的音节比例”，因为没有逐帧人工语音标注。

## 当前因果排序

1. **gamma/EQ 后的边界硬跳变**：已实测。全局 OLA 前缀为 0/12 >3；加 gamma 为 10/12；加 EQ 为 11/12。是否等价于用户每次听到的爆音仍需听感对照。
2. **输入静音门覆盖真实低电平块**：已实测；5/12 块低于门限。对断续的具体贡献未知。
3. **F0 原始错八度**：部分成立；RMVPE 与 YIN 在某些块有接近 2× 差，旧跨块启发式也会把一些正确块错误翻倍。
4. **HTP ContentVec 数值错误**：未知；旧对拍混杂窗口长度，新的同长度对拍 mean 0.9503，未达 0.99，但尚无听感因果。
5. **HTP fromhar 首发毛刺**：未知；仍需同一真实 `phone/pitch/nsff0/har` 的 HTP vs CPU fromhar 输出对拍。
