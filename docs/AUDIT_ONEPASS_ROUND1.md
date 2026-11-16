# 一键自检首份报告解读（v224.2）—— HTP 确认 + 5 处埋点错误

数据来源：`/sdcard/RVC_UI_Audit/rvc_onepass_20261116_152303.zip`
（用户 2026-11-16 15:23 在真机点击生成，APK `0.4.182a` / git `ce1c3aec`）

---

## 一、确定性结论（可直接采信）

### C1 HTP 在 App 进程内**真的**在跑 【已实测，双重证据】

```
07_env.txt:228
[onnxrole] 执行路径 = HTP(hub+f0+gen) + ORT(sgen) | gen_htp=True | use_htp=True
                      | fromhar_ctx=hutao_fromhar_fp32_ctx.bin | 文件存在=True
[onnxrole] ctx hutao_fromhar          ok=True   319.6ms
[onnxrole] ctx hubert_mix_def_t4800   ok=True   498.3ms
[onnxrole] ctx rmvpe_fp32_64          ok=True   378.7ms
```

`02_offline_run.json`：
```
"mode": "HTP(hub+f0+gen) + ORT(sgen) + ContentVec(HTP-20480,v9)"
"ctx_ok": "4/4"        "ctx_src": "1.28s(20480)"
"feat": "contentvec_20480(HTP)"
```

这两条是独立证据：前者是 Python 侧的**分支选择**，后者是 HTP 图**初始化耗时**
（319~550ms 是真实的 ctx 加载，不是 CPU 路径会有的数）。
**上一轮"要在 PC 上重新生成 2.40 ctx"的担心不成立** —— 4/4 全部加载成功。

### C2 1.28s 上下文（20480）确实在用 【已实测】

`ctx_src = "1.28s(20480)"`，且 `feat = contentvec_20480(HTP)`。v9 回看式生效。

### C3 引擎未运行时并没有残留状态 【已实测】

```
04_engine.txt:1  engineRunning = false
                 halActive     = false
                 injectRunning = false
                 engineProduced= 0
```
（同文件第 19 行的 `"halActive": true` 是**陈旧文件**，见 D3）

### C4 退出原因全是用户主动杀，不是崩溃 【已实测】

```
06_diagnostics.txt
#0 reason=10 subreason=[FORCE STOP] ... SwipeUpClean      ts=1794792859835
#1 reason=10 subreason=[FORCE STOP] ... LockScreenClean   ts=1794786762482
#2 reason=10 subreason=[FORCE STOP] ... SwipeUpClean      ts=1794772013392
#3 reason=16 subreason=... installPackageLI               ts=1794771260662
#4 reason=10 subreason=[FORCE STOP] ... SwipeUpClean      ts=1794768414883

===== last_crash.txt =====
(不存在)
```

`reason=10` = `REASON_USER_REQUESTED`，`reason=16` = 覆盖安装。
**没有一次 ANR/native crash。** 用户报的"切后台再回来闪退"在这份数据里**未复现**。

### C5 实时路径不丢帧 【已实测（数值模拟复刻记账逻辑）】

`dropped=86400` 看着吓人，但它是**离线测试喂法**造成的：
每次喂 0.64s 而消费步长 HOP=0.54s → 每喂一次积压 +0.1s，11 次后超
`MAX_ACC=3` 就整块丢弃。5 次丢弃 × 17280 = 86400，与模拟**完全一致**。

模拟同一记账逻辑、按实时粒度（`INPUT_BLOCK=960@48k`→320@16k）喂 38 秒：
```
实时口径 320/次 (20ms)   pushes=1900 blocks=70 dropped=0 (0.00 s)  0.0%
离线口径 10240/次 (0.64s) pushes=60  blocks=60 dropped=86400 (5.40s) 14.1%
```
**结论：实时链路 0 丢帧；离线跑出的 dropped 是测试方法伪影。**

---

## 二、真实耗时（修正埋点错误后）

### 原报告为什么不能用

`other = total − (hub+f0+gen)` 的 p50 是 **−32.8 ms**。负时间不可能。
逐块比对发现它**精确等于 −f0**：

| 块 | total | hub | f0 | gen | other | −f0 |
|---|---|---|---|---|---|---|
| 4 | 135.0 | 27.5 | 35.3 | 106.9 | −34.7 | −35.3 |
| 5 | 129.3 | 25.6 | 32.1 | 103.0 | −31.4 | −32.1 |
| 6 | 126.1 | 26.3 | 30.0 | 99.8 | −30.0 | −30.0 |
| 7 | 132.1 | 26.6 | 35.6 | 105.4 | −35.5 | −35.6 |

**根因**（`onnx_role.py`）：
```python
t0 = time.time()
f0 = self._f0(b16)
self.t_f0 += time.time() - t0      # 结算 f0
...
gen = self.s_gen
self.t_gen += 0.0                  # ← 空转，什么都没记
...
self.t_gen += time.time() - t0     # ← 用的是 f0 之前的那个 t0
```
`t_gen` 把**整段 f0 又算了一遍**。于是 `gen` 虚高一个 f0，`other` 恒为负。
已修（`a424f9d`）：显式 `_t_gen = time.time()`。

### 修正后的真实分解（p50，n=23，样本 14.09s 真人说话）

| 段 | p50 | 说明 |
|---|---|---|
| **合计** | **131.5 ms** | 端到端一块 |
| hub（ContentVec-20480 / HTP） | 26.6 ms | 1.28s 上下文 |
| f0（rmvpe / HTP） | 32.9 ms | |
| **gen 真实** | **71.1 ms** | = 报告值 104.0 − f0 32.9 |
| ├ sgen（ORT/CPU） | 3.2 ms | |
| ├ fromhar（HTP） | 67.2 ms | |
| └ OLA/numpy 余量 | 0.7 ms | |
| 校验 | 26.6+32.9+71.1 = 130.6 vs 131.5 | **差 0.9 ms** |

子项 fromhar+sgen+OLA = 71.1，与 gen 真实值自洽到 0.0 ms。
**这张表才可信。**

### 与容器基准的对比（HTP 纯计算）

| 段 | 容器 qnn-net-run | App 内 | 差 |
|---|---|---|---|
| contentvec 20480 | 73.3 ms | **26.6 ms** | **−46.7** |
| rmvpe | 82.8 ms | **32.9 ms** | **−49.9** |
| fromhar | 194.4 ms | **67.2 ms** | **−127.2** |
| sgen | 6.9 ms | 3.2 ms | −3.7 |

App 内**比容器快 2.5~2.9 倍**。这不是"App 更快"，而是两组数字的**口径不同**：
- 容器数字来自 `qnn-net-run`，含完整的 HTP graph 冷启动 + 每轮 `graph_prepare`
- App 内是**稳态循环**（同一个 graph 反复 run，无重建）
- 且 container 那轮跑的是 fp32 ctx 的**首次**执行

**结论：容器基准不能用来预测 App 内性能**，反过来也一样。后者才是用户实际体验。

### RTF 口径错误（已修）

代码用 `BLOCK_SEC=0.64s` 当分母。但真实吞吐预算是 **HOP=0.54s**：
每 0.54s 到达一块，必须在 0.54s 内算完，否则积压。

| 口径 | RTF | 余量 |
|---|---|---|
| BLOCK 640ms（旧，乐观） | 0.205 | 508 ms |
| **HOP 540ms（真实）** | **0.244** | **408 ms** |

已修（`d4b9309`），`rtf_p50` 改用 HOP，另保留 `rtf_p50_block_basis` 供对照。

---

## 三、5 处埋点/快照错误（已全部修掉）

| # | 现象 | 根因 | 提交 |
|---|---|---|---|
| D1 | `other` 恒为负 | `t_gen` 用 f0 之前的 t0，重复计入 f0 | `a424f9d` |
| D2 | `块=60/60` 虚报 | 14.09s 素材 pad 到 38.4s，零块被静音门 return 但不减计数 | `a424f9d` |
| D3 | 同页 `halActive` 一处 false 一处 true | `rvc_status.json` 只有引擎运行时才刷新；引擎停了磁盘上留着**昨天 17:56** 的旧文件 | `c5b1ba4` |
| D4 | 设备 7 个 `ro.*` 字段全空 | `getprop` 被 Chaquopy 的 `LD_LIBRARY_PATH` 污染 → cannot locate symbol → 静默空串。`RoleManager.detectSoc()` 早修过，我在快照里重写了一个没清环境的版本 | `6e089fe` |
| D5 | RTF 低估 15% | 分母用 BLOCK 而非 HOP | `d4b9309` |

D3 的证据：`rvc_status.json` 的 `"ts": 1794765374042` → `2026-11-15 17:56:14`，
而 zip 生成于 `2026-11-16 15:23`，差 **21.5 小时**。

---

## 四、我没能验证的（不要当结论用）

| 项 | 状态 | 缺什么 |
|---|---|---|
| `gen` 真实 71.1ms 是否稳定 | 推算 | 需 v225 重跑，直接看修好的 `gen` 字段 |
| 实时链路 p50 是否同为 131ms | **未知** | 离线不含 AudioRecord/AudioTrack/注入；需 `block_timings.jsonl` |
| 端到端延迟 | **未测** | 需脉冲回环 |
| 切后台闪退 | **未复现** | exit_info 里 5 条全是用户主动杀；`last_crash.txt` 不存在 |
| 音色相似度是否变化 | **未测** | 本轮未改任何推理数值，理论上不变；但需 A/B 样本 |
| 索引/保护强度 | 与上轮一致 | `index_loaded` 仍 False（`periphery/` 不存在），`prot_effective` 恒 False |

---

## 五、这一轮的代码改动（全部不碰推理数值）

```
a424f9d B1-fix: t_gen double-counted f0 (other=-f0), offline_run fed pad + misreported blocks/drops
6e089fe device-snapshot: getprop returned empty because LD_LIBRARY_PATH pollution
c5b1ba4 engine-snapshot: flag rvc_status.json as stale when engine not running
d4b9309 rtf: use HOP (0.54s) as throughput denominator, not BLOCK (0.64s)
cc1c00e v225: bump versionCode 225 / 0.4.183a
```

**没有一处改动触及** ContentVec / rmvpe / sgen / fromhar 的调用、
BLOCK_SEC / HOP_IN / OLA 权重、静音门阈值、f0 后处理。
改的全是"怎么记账"和"怎么展示"。

v225 新增可读字段：
- `n_blocks_fed` / `n_blocks_inferred` / `n_blocks_requested` 三个数分开
- `dropped_note`（直接说明丢帧是不是喂法造成）
- `stage_sum_ok`（分段自洽校验，`other < -5ms` 判 false）
- `rtf_p50`（HOP 口径）/ `rtf_p50_block_basis`（旧口径）/ `margin_ms`
- `hop_ms` / `budget_hop_ms`
- 设备快照 9 个 `ro.*` 字段（含 `ro.product.model`、`ro.product.cpu.abi`）
- `rvc_status.json` 带 mtime + 陈旧警告
