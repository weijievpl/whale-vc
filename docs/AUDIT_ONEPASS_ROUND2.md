# 一键自检第二份报告解读（v225 / 0.4.183a）—— 5 处埋点修复全部验证通过

数据来源：`/sdcard/RVC_UI_Audit/rvc_onepass_20261116_161313.zip`
（用户 2026-11-16 16:13 在真机点击生成，APK `0.4.183a` / git `cc1c00e1`）

对比基线：`rvc_onepass_20261116_152303.zip`（v224.2 / `ce1c3aec`）

---

## 一、5 处修复，逐条验证

### D1 `t_gen` 重复计 f0 —— ✅ 已修，证据是"余量为 0"

| | v224.2（修前） | v225（修后） |
|---|---|---|
| `gen` 报告值 | 104.0 ms（含 f0 32.9） | **80.1 ms** |
| `other` p50 | **−32.8 ms**（负时间，不可能） | **+0.5 ms** |
| `stage_sum_ok` | （字段不存在） | **true** |

最强证据：`gen − (sgen + fromhar) = 80.1 − (6.3 + 73.8) = 0.0 ms`。
`t_gen` 现在**精确等于**它内部两个子段之和，不再夹带 f0。
`other` 也从物理上不可能的负值回到 +0.5 ms（真实的前后处理开销）。

### D2 块数虚报 —— ✅ 已修

```
"n_blocks_requested": 60,   ← 用户点"跑 60 块"
"n_blocks_feedable":  25,   ← 14.09s 素材最多支撑 25 块
"n_blocks_fed":       25,   ← 实际喂入
"n_blocks_inferred":  23,   ← 真正走完完整推理（2 块静音被门挡掉）
```
上一版报的是 `块=60/60`，其中 35 块是 pad 出来的零。

### D3 `rvc_status.json` 陈旧 —— ✅ 已修，且警告真的出现了

```
=== rvc_status.json ===
(文件 mtime=11-15 18:56:14，距今 76619 s)
⚠ 引擎当前未运行：以下是**上次运行**留下的旧快照，不代表现在；
  当前真实状态见本文件开头几行。
```
同页开头 `halActive = false`（实时），下方 JSON 里 `"halActive": true`（21 小时前），
但读者现在一眼就能看出后者是旧的。**自相矛盾消除了。**

### D4 `getprop` 全空 —— ✅ 已修，9 个字段全部取到

```
ro.product.model                   = 2410DPN6CC
ro.product.manufacturer            = Xiaomi
ro.build.version.release           = 16
ro.build.version.sdk               = 36
ro.soc.model                       = SM8750
ro.board.platform                  = sun
ro.build.version.security_patch    = 2026-08-01
ro.build.version.incremental       = OS3.0.309.0.WOBCNXM
ro.product.cpu.abi                 = arm64-v8a
```
上一版这 7 个字段全是空串。

### D5 RTF 口径 —— ✅ 已修

```
"budget_ms": 640.0,          ← 保留旧口径供对照
"hop_ms": 540.0,
"budget_hop_ms": 540.0,      ← 新增，真实吞吐预算
"rtf_p50": 0.281,            ← 分母=540ms（真实）
"rtf_p50_block_basis": 0.237,← 分母=640ms（旧，乐观）
"margin_ms": 388.3
```

---

## 二、HTP 依然在跑，且本轮是第二次独立确认

```
[onnxrole] 执行路径 = HTP(hub+f0+gen) + ORT(sgen) | gen_htp=True | use_htp=True
"ctx_ok": "4/4"   "ctx_src": "1.28s(20480)"   "feat": "contentvec_20480(HTP)"
```

四次独立运行（v224.2 两次 + v225 两次）全部 `4/4`。
ctx 加载耗时 272.8 / 470.5 / 523.2 / 529.0 ms。

---

## 三、真实耗时（本轮，n=23，14.09s 真人说话）

| 段 | p50 | p95 | max |
|---|---|---|---|
| **合计** | **151.7** | 159.0 | 186.6 |
| hub（ContentVec-20480/HTP） | 30.4 | 32.2 | 32.4 |
| f0（rmvpe/HTP） | 39.7 | 44.1 | 44.5 |
| **gen**（= sgen + fromhar + OLA） | **80.1** | 83.2 | 83.4 |
| ├ sgen（ORT/CPU） | 6.3 | 8.4 | 8.6 |
| ├ fromhar（HTP） | 73.8 | 75.7 | 76.1 |
| └ OLA 余量 | 0.0 | — | — |
| other（前后处理） | 0.5 | 1.6 | — |

**RTF = 0.281（HOP 口径），余量 388 ms。**

### 与上一轮的差异：+15.4%，原因未确认

| 段 | v224.2 | v225 | 变化 |
|---|---|---|---|
| total | 131.5 | 151.7 | +15.4% |
| hub | 26.6 | 30.4 | +14.3% |
| f0 | 32.9 | 39.7 | +20.7% |
| gen | 71.1 | 80.1 | +12.7% |
| sgen | 3.2 | 6.3 | +96.9% |

【已实测】温度 46–53 °C，CPU 主频 cpu7=2.84 GHz / cpu0=2.75 GHz，**没有降频**。
【已实测】MemFree 624 MB（上轮 347 MB），**内存更空闲，不是压力导致**。
【推测】两轮都是"刚装完包 + 刚做完大规模 IO"后的状态，QNN graph 缓存与
CPU 调频策略可能不同。**不足以定论，需要连续多轮取中位数。**

> 结论：**单轮数字有 ±15% 的波动**，不要拿单次 p50 当绝对基准。
> 要谈"快了多少"，至少跑 3 轮取中位数。

---

## 四、`dropped` 仍未归零 —— 根因是喂入粒度，已精确复现

本轮 `dropped = 34560`（上轮 86400）。我按记账逻辑做了数值模拟，逐位吻合：

```
当前离线喂法（每次一整块 10240@16k，25 次）
  推理块=25  丢帧=34560  积压峰值=31360（MAX_ACC 上限=30720）
  每 push 净积压 = 10240-8640 = 1600；越限后每次丢 1 个 HOP=8640
  4 次丢弃 × 8640 = 34560  ← 与报告完全一致

真实路径（每次 320@16k = 20ms，704 次）
  推理块=25  丢帧=0       积压峰值=10240
```

**根因是粒度，不是步进**：v224.3 我只改了步进（0.64s→0.54s），但每次仍送
**一整块 10240**，而消费只推进 8640，净积压 1600 → 必然丢。
真实路径每次只送 20 ms，积压峰值 10240，永远不越限。

已在 v225.1 改为**与实时路径完全相同的 20 ms 粒度**（`feed_chunk_48k=960`），
下一轮 `dropped` 应恒为 0。若非 0，才是真正的"处理跟不上"。

---

## 五、其他观察

### 5.1 生命周期时间线这次真的有用

```
16:12:31.106 Activity.onPause
16:12:31.127 ViewModel.setSuspendedByBackground suspend=true
16:12:31.128 Activity.onSaveInstanceState
16:12:31.143 Application.onTrimMemory level=20
16:13:00.794 Activity.onStart        ← 隔了 29 秒回来
16:13:00.800 foreground reconcile uiEngine=false actualEngine=false ...
```
【已实测】切后台 → `suspend=true` + `onTrimMemory level=20`（20 = `TRIM_MEMORY_UI_HIDDEN`）。
【已实测】回前台 `foreground reconcile` 三方一致（ui/actual 都 false），**没有用旧句柄**。
**这次切后台没有闪退，`last_crash.txt` 仍不存在。**

### 5.2 退出原因依旧全是用户主动杀

```
#0 reason=16 ... installPackageLI   ts=1794841182514  (装 v225)
#1 reason=10 ... SwipeUpClean
#2 reason=10 ... LockScreenClean
#3 reason=10 ... SwipeUpClean
#4 reason=16 ... installPackageLI
```
`reason=10` 全为用户主动，`reason=16` 为覆盖安装。**零 ANR、零 native crash。**

### 5.3 仍未拿到的数据

| 项 | 状态 |
|---|---|
| 实时链路 p50（`block_timings.jsonl`） | **不存在** — 本次没启动变声 |
| 端到端延迟 | **未测** — 需脉冲回环 |
| `index_loaded` / `prot_effective` | 仍 False（`periphery/` 不存在；`protect` 在 ONNX 路径无实现） |
| 音色相似度 A/B | **未测** |

---

## 六、v225.1 本轮改动

```
a424f9d B1-fix: t_gen double-counted f0, offline_run fed pad + misreported blocks/drops
6e089fe device-snapshot: getprop LD_LIBRARY_PATH pollution
c5b1ba4 engine-snapshot: flag rvc_status.json as stale
d4b9309 rtf: HOP as throughput denominator
cc1c00e v225: bump versionCode 225 / 0.4.183a
<new>   offline_run: feed at 20ms granularity (same as realtime) so dropped is meaningful
```

v225.1 唯一改动：**离线喂入粒度 0.64s → 20ms**，与实时路径一致。
不改任何推理数值、不改任何阈值。
新增可读字段：`feed_chunk_48k` / `n_blocks_target` / `n_pushes` /
`push_wall_per_block_ms`；`dropped_note` 语义改为"非 0 才是真问题"。
