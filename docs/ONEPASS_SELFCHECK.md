# 一键自检（v224.2）—— 一个按钮跑完全部取证

> 动机：此前拿全数据要分别点 6 个入口（检查 / 部署 / 离线跑 N 块 / 音频路径 /
> 设备检测 / 导出诊断）。少点任何一个就少一块证据，就得再来一轮。用户明确说"有点懒"。

## 入口

设置页 → 版本行连点 5 次 → 调试页 → 最上方「一键自检（推荐）」→ 点
`一键自检 + 打包 zip`。

不需要说话、不需要 App 在前台、不需要注入通道、不需要 root。

## 7 步流水线（顺序有依赖）

| # | 步骤 | 产出 | 失败时 |
|---|---|---|---|
| ① | 共享件检查 → 缺则自动部署 | `01_shared_files.txt`（含 5 个 spec 的 sha256/字节数/SDK 版本） | 记录并继续 |
| ② | 离线跑 60 块 | `02_offline_run.json` + `02_offline_summary.txt` | 记录 JSON 错误并继续 |
| ③ | 设备 / SoC / 权限 / 内存 / 已装模型 | `03_device.txt` | 记录并继续 |
| ④ | 引擎实时状态 + `rvc_status.json` + `block_timings.jsonl` 尾部 | `04_engine.txt` | 记录并继续 |
| ⑤ | 音频路径（AudioRecord/AudioTrack 缓冲帧、underrun、时间戳） | `05_audio_path.txt` | 记录并继续 |
| ⑥ | 诊断三件套（exit_info / last_crash / lifecycle_timeline） | `06_diagnostics.txt` | 记录并继续 |
| ⑦ | 环境（rvc_py.log 尾 300 行 / rvc_debug.log 尾 150 行 / inject_write / 目录清单） | `07_env.txt` | 记录并继续 |

最后追加 `00_SUMMARY.txt`（版本 + git hash + 离线摘要 + 文件清单），打包成

```
/sdcard/RVC_UI_Audit/rvc_onepass_<yyyyMMdd_HHmmss>.zip
```

并自动拉起系统分享（FileProvider，`cachePath=diagnostics/`）。

## 两条安全约束（写死在代码里）

1. **变声运行中不允许离线跑**（`runOfflineBlocks` / 一键自检第 ② 步都检查）。
   `onnx_role` 的推理状态是**模块级全局**（`_ROLE` / `_ACC` / `_OUT` …），
   离线跑要 `create()`/`reset()` 同一份全局 —— 与正式推理并行会把正在用的
   `_ROLE` 拆掉，对方听到静音或崩溃。所以引擎在跑时第 ② 步直接写
   `engine running - skipped`，其余 6 步照做。
2. **不碰推理数值**。全程只读 + 只写诊断文件；不启动 AudioRecord/AudioTrack
   （第 ⑤ 步只读已有句柄）；不把 App 拉到前台（本来就是用户点的按钮）。

## `02_offline_run.json` 里读什么

```json
{
  "ok": true,
  "mode": "HTP(hub+f0+gen) + ORT(sgen) + ContentVec(HTP-20480,v9)",
  "feat": "contentvec_20480(HTP)",
  "ctx_ok": "4/4",
  "ctx_src": "1.28s(20480)",
  "n_blocks_requested": 60, "n_blocks_done": 60, "dropped": 0,
  "blocks": [[块号, 合计ms, hub, f0, gen, sgen, fromhar, 丢帧], ...],
  "stats": {
    "total": {"p50":..,"p95":..,"max":..,"n":..},
    "hub": {...}, "f0": {...}, "gen": {...}, "sgen": {...}, "fromhar": {...},
    "other": {...}          // ← 合计 − (hub+f0+gen)，即 Python/Chaquopy/前后处理
  },
  "budget_ms": 640.0,
  "rtf_p50": 0.56
}
```

- **`mode` 里出现 `HTP`** = App 进程内真的走了 HTP（不是容器里 qnn-net-run 的旁证）。
- **`ctx_ok = 4/4`** = 四个 ctx 全部加载成功。
- **`stats.other`** 是 B2 一直想拆却拆不出来的那部分开销，现在有了。
- 走的是与正式启动**完全相同**的链路（`create()` + `push()`），
  所以 Chaquopy 跨界开销与前后处理都在里面；唯一不含的是音频设备 I/O 与注入。

## 离线样本来源（按优先级，全在设备上）

1. `/sdcard/源码/RVC音质修复/4_输入原声.wav` —— 实测存在（2,486,316 B / 14.09 s / 44.1k 双声道）
2. `filesDir/offline_sample.wav` —— 首次运行从上面拷入，之后复用
3. 都没有 → 合成一段 10 s 浊音（基频滑动 120→180 Hz + 6 次谐波 + 周期性静音）

不把 wav 塞进 APK 的理由：2.4 MB 只为一次自检不值，设备上已有多份同源素材。
