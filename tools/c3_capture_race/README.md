# C3：采集并发压制实验（2026-11-26）

方法：TestRec.java（AudioRecord 16k PCM16，每秒报 RMS/零帧占比/isClientSilenced）
编译为 dex（javac android-34 + d8），经 root app_process 跑两个实例 / 或与 RVC App
的「采集源 A/B 探测」（Debug 页）并发。

## 结果一：root 双实例并发（各 20s）
两个 uid=0 AudioRecord **同时**拿到真实麦克风数据（双方 rms≈25-50、zeroFrac≈1%，
silenced=false 全程）。→ root uid 不受"并发采集静音"策略约束。

## 结果二：root 采集 + App 进程探测并发
root TestRec 全程非零；同一时间窗内 App 探测（6 source × 3s）：

| source | rms | 静音率 | 探测判据结论 | 实际 |
|---|---|---|---|---|
| MIC | 0.0032 | 97.3% | OK(3/4) | 被压制（几乎全零）|
| VOICE_RECOGNITION | 0.0004 | 100% | OK(4/4) | 完全静音 |
| UNPROCESSED | 0.0004 | 100% | OK(3/4) | 完全静音 |
| CAMCORDER | 0.0022 | 99.3% | OK(3/4) | 完全静音 |
| VOICE_COMMUNICATION | 0.0000 | 100% | NG | 完全静音 |
| DEFAULT | 0.0025 | 99.3% | OK(3/4) | 完全静音 |

**结论（四栏）**：
- 结论：root 侧并发采集时，App 进程所有 AudioSource 都被系统压制；
  root uid 采集不受影响。解释了注入通道为何用 root helper 采集。
- 证据：本目录 audio_source_probe_with_root_capture.txt + recROOT2 日志。
- 过程：javac+android-34 → d8 → app_process 双实例 / 与 App 探测并发。
- 状态：✅ 已实测（n=1 轮，未重复多轮统计）。

**判据缺陷（新发现）**：探测的"静音率>3% = 语音停顿"假设把 97.3% 静音误判为
"可用"。建议：静音率 >50% 应直接判 NG。
