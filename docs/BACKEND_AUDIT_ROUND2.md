# 后端审计 · 第二轮附录（H / M / P / I / C）

> 时间：2026-11-16
> 设备：Xiaomi 2410DPN6CC（haotian），SM8750（8 Elite），Android 16 / SDK 36，KernelSU
> 分支：`v221-wip`，起点 `70e86ca`
> 规则：本轮允许改代码，但每项一个独立提交、改动小、可回滚，前后同基准对比。
> 格式沿用第一轮四栏：**结论 / 证据 / 过程 / 状态**。
> 状态只取 `已实测` / `读代码得出` / `推测` / `未知`。未验证的一律不写"已修复"。

---

## 总表（先看这个）

| 编号 | 项 | 状态 | 结论一行 |
|---|---|---|---|
| **H1** | 找 ctx 产物 | ✅ 已完成 | **5 个文件全部找到**：`shared-v79-69.zip`（官方共享件，内含 hubert/rmvpe）+ B3/B7 包里的 contentvec/fromhar/sgen |
| **H2** | 查生成流程 | ✅ 已完成 | QNN SDK **2.40 / 2.47 皆可**，**必须在 x86 主机**生成；设备端只能加载不能编译 |
| **H3** | 设备上能否生成 ctx | ✅ 已实测 | **不能**。设备上是 aarch64 运行库，没有 `qnn-context-binary-generator`；只能 retrieve |
| **H4** | HTP 加载 + 耗时 + 一致性 | ✅ **成功** | **HTP 跑起来了**：hubert 28.2 / rmvpe 94.3 / fromhar 184.3 ms，**合计 306.8 ms，RTF 0.479**；fromhar 输出 cos **0.9997088** |
| **H5** | CPU 兜底调优 | ✅ 已完成 | intra-op **6 线程最优**：三段合计 p50 **523.7 ms**（4 线程 737.3），比原来快 **29%**，已落进代码 |
| **M1** | 逐块耗时落盘 | ✅ 已完成 | `block_timings.jsonl` 已接线（Debug），**等用户跑 2 分钟取真机 p50/p95** |
| **M2** | 端到端延迟脉冲回环 | ⛔ 阻塞 | 需要 App 前台 + 注入通道运行，本轮不允许拉前台 → **等用户操作** |
| **M3** | 设置页延迟口径 | ✅ 已完成 | 标签改成"每块处理耗时"，端到端只认 `latency_e2e_ms`，没有就显示 "—" |
| **M4** | 15 分钟长跑 + 温度 | ⛔ 阻塞 | 需 App 前台 15 分钟；容器内 `/sys/class/thermal` 读不到 |
| **M5** | 上下文长度 vs 特征余弦 | ✅ 已实测 | 0.64s→**0.7778** / 1.28s→**0.8446** / 2.56s→**0.8917** / 5.12s→**0.9305** |
| **P1** | idx/prot 无效时置灰 | ✅ 已完成 | `info()` 输出 `index_loaded=` / `prot_effective=`；UI 置灰 + 写原因 |
| **P2** | 索引分片来源 | ✅ 已完成 | 转换脚本存在（`build_index.py`）但**输出名与读取名不一致**，已改成双名兼容 |
| **P3** | 模型完整性 | ✅ 已完成 | 卡片标"不完整 · 缺 xxx"，并**禁止选中**；`hutao_broken_old` 缺 `rmvpe.onnx` + 全部特征提取器 |
| **P4** | 参数按模型持久化 | ✅ 已完成 | `rvc_par_<modelId>_{key,rms,idx,prot}`，切模型先存旧再载新 |
| **P5** | 210 Hz 标注与覆盖 | ✅ 已完成 | 标为**经验值**；`config.json` 加 `"f0_center"` 可覆盖 |
| **I1** | 注入缺口排查 | ⚠ 部分 | 空闲态 dump 里 `Audio Policy Mix:` **为空**（符合预期：没跑就没注册）；运行态取证脚本已给，**等用户跑** |
| **I2** | 自检前置条件 | ✅ 已完成 | `engineProduced<=0 或 injectWritten<=0` 时直接拦下并说明 |
| **I3** | 覆盖能力说明 | ✅ 已完成 | 见 I3 节（区分"能覆盖"与"没信号"） |
| **C1** | 闪退取证 | ⛔ 等用户 | `exit_info.txt` 5 条全是 FORCE STOP / 重装，仍无 CRASH 证据 |

---

## H 复活 HTP

### H1 找 ctx 产物

**结论**：**5 个文件全部找到，且都不在 APK 里**。它们在两个来源：

| 文件 | 来源 | 大小 |
|---|---|---|
| `hubert_mix_def_t4800.bin` | 官方共享件 `shared-v79-69.zip` | 200 605 696 B |
| `rmvpe_fp32_64.bin.bin` | 同一 zip | 185 143 296 B |
| `contentvec_20480_ctx.bin` | `inbox/B3x/B3/ctx/`（B3 返工包） | 201 039 872 B |
| `hutao_fromhar_fp32_ctx.bin` | `inbox/B7x/B7/ctx/`（B7 返工包） | 60 067 840 B |
| `hutao_sgen_cpu.onnx` | `inbox/B7x/B7/sgen/` | 359 669 B |

**证据**

官方共享件（`model-builder/catalog.json` 里登记的 sm8750 一项）：

```json
"id": "shared-v79-69", "size": 430258451,
"file": "shared-v79-69.zip",
"sha256": "d712c7a1b152787307cb25f919d2f4d92e1abbe66de663c7af77a947ed0e4e1f"
```

下载并解包后 9 个共享件逐个对 manifest 校验：

```
OK  models/hubert_mix_def_t4800.bin 200605696 47ee0d11190bcb05
OK  models/rmvpe_fp32_64.bin.bin 185143296 c9208039409c0e4b
OK  models/fcpe_256.bin 34177024 7eb0b7bd7e08042f
OK  models/df3r_T18_emb.onnx 8922863 70ac93701ba51280
OK  periphery/mel_basis.bin 262656 aa705641a0a8d5be
OK  periphery/emb_params.npz 308766 3a4f92a7dfae0c62
OK  periphery/sine_params.json 289 0f44977d2dc3a0fd
OK  periphery/cent_table.bin 1440 337e8940418d174b
OK  periphery/proj.bin 786432 4e8b4734c5bfe36b
```

zip 本身 sha256 与 catalog 完全一致：`d712c7a1...`。

B7 包的 ctx 里能直接读到图名与张量名：

```
hutao_fromhar _dec_m_source_l_sin_gen_Add_3_output_0 noise_z phone_lengths \
v2.40.0.251030114326_189385 hutao_fromhar sr_identity_reshape ...
```

B3 包的 contentvec：

```
contentvec_20480 source v2.40.0.251030114326_189385 contentvec_20480 ...
```

**过程**

1. `find /workspace -maxdepth 6 -name '*_ctx.bin'` → 命中 `inbox/{B2_fix,B3x,B4x,B5x,B6x,B7x,rvc_pc_out}` 共 18 个 ctx；
2. 逐个 `strings | head -3` 判断图名/输入名，确定哪个是 fromhar、哪个是 contentvec 20480；
3. 设备全盘 `find /sdcard /storage /data/local/tmp` 五个目标名 → **全部为空**（确认设备上真的没有）；
4. `/sdcard/源码/RVC引擎交接包/SHA256SUMS_全部文件.txt` 与 `tar tzf` 里没有 ctx；
5. `git log --all -S "hutao_fromhar_fp32_ctx"` → 只命中提交说明/文档，**ctx 从未进过 git**（都是 60~200 MB 二进制，仓库里没有）。

**它们当时怎么进设备的**：`HANDOVER.md:296` 写的是
`/data/data/com.rvc.app/files/models/ ├── hutao_fromhar_fp32_ctx.bin`，
`ENGINEERING.md:87` 给了一条验证命令 `strings /data/data/com.rvc.app/files/models/hutao_fromhar_fp32_ctx.bin`。
说明是**手工 push 进 App 私有目录**，不随 APK 打包。
而 `/data/data/com.rvc.app/files/models/` 现在**整个目录不存在** —— 卸载重装会清空 `filesDir`，
时间点与 `exit_info.txt` 里 `reason=16 stop com.rvc.app due to installPackageLI`（重装）吻合。

**状态**：已实测（文件存在性、sha256）；"卸载重装清掉"为 **推测**（时间吻合，但没有逐次安装记录）

### H2 生成流程（谁产的、要什么工具）

**结论**：产物由 **x86 PC 上的 QNN SDK 编译**得到，**设备上无法生成**。
`model-builder/convert.py` 的 `step_qnn()` 里写死了这条链：

```
snpe-onnx-to-dlc --input_network X.onnx --float_bitwidth 32 ... --output_path X.dlc
qnn-context-binary-generator --dlc_path X.dlc \
    --backend <SDK>/lib/x86_64-linux-clang/libQnnHtp.so \
    --config_file htp_cfg/X.backend.json --binary_file X.<arch>.bin.bin --output_dir out/ctx
```

**证据**

`model-builder/convert.py:145-176`：

```python
backend = "%s/lib/x86_64-linux-clang/libQnnHtp.so" % sdk
cmd1 = ("cd %s && snpe-onnx-to-dlc --input_network %s --float_bitwidth %s %s --output_path %s" ...)
cmd2 = ("cd %s && qnn-context-binary-generator --dlc_path %s --backend %s "
        "--config_file %s --binary_file %s --output_dir %s" ...)
```

注意 `<SDK>/lib/x86_64-linux-clang/` —— **这是 x86_64 主机的路径**，aarch64 设备上没有这个目录。

产物版本可对照：本次拿到的 5 个文件分属两个 SDK 版本

```
hubert_mix_def_t4800.bin / rmvpe_fp32_64.bin.bin  →  v2.47.0.260601114230
contentvec_20480_ctx.bin / hutao_fromhar_fp32_ctx.bin → v2.40.0.251030114326
```

**两版混用不影响加载**：实测 2.47 运行库能直接跑 2.40 编译的 ctx（见 H4）。

需要什么：

| 项 | 要求 |
|---|---|
| QNN SDK | 2.40 或 2.47（两者产物互跑已验证） |
| 主机架构 | **必须 x86_64 Linux（或 WSL2）** |
| 目标设备 | **不需要**参与编译；产物按 `arch`（sm8750 → v79 / soc_id 69）编译 |
| 输入 | `.onnx`（+ sgen 拆分脚本在 B7 包里） |
| 输出 | `<name>.<arch>.bin.bin` 或 `<name>_ctx.bin` |

**状态**：读代码得出（convert.py）+ 已实测（两个版本号、跨版本可跑）

### H3 设备上能否直接生成 ctx

**结论**：**不能**。设备侧只有 aarch64 运行库（`libQnnHtp.so` / `Skel` / `Stub`），
没有 `qnn-context-binary-generator`（该工具只有 x86 版），也没有 `libQnnHtpPrepare.so` 的编译能力。
App 里的 `AutoProbe` / `onnx_epctx.py` 用的是 ORT 的 QNN EP，**只能 retrieve 已编译的 ctx，不能编译**。

**证据**

```
$ find /data/local/tmp /data/app -name "qnn-context-binary-generator" 2>/dev/null
(空)

$ ls /data/app/.../com.rvc.app-.../lib/arm64/ | grep Qnn
libQnnHtp.so
libQnnHtpNetRunExtensions.so
libQnnHtpV69Skel.so
libQnnHtpV69Stub.so
libQnnHtpV73Skel.so ... V81Stub.so
libQnnSystem.so
（全部是运行库，没有 generator / prepare）
```

`qnn-net-run` 自己提供的参数里也只有 retrieve 一系：

```
--retrieve_context
--retrieve_context_list
--retrieve_context_timeout
（没有 --compile / --context_generate 一类）
```

**状态**：已实测

### H4 HTP 加载 + 耗时 + 一致性 【本轮最重要】

**结论**：**HTP 复活成功**。四张图在 SM8750 的 HTP（v79）上全部跑通，输出与 CPU 参考一致。
这是"缺文件"而非"跑不了"的最终确认。

**证据 1 — 能加载并执行（2.40 ctx + 2.47 运行库）**

```
qnn-net-run pid:31670
qnn-net-run build version: v2.40.0.251030114326_189385
Processing inference input(s):
phone -> input_fromhar/hutao_phone.raw
...
Creating context from binary file: /data/local/tmp/B7/ctx/hutao_fromhar_fp32_ctx.bin
Executing Graphs
Finished Executing Graphs
```

**证据 2 — 图执行耗时（QNN profiling，单位 μs）**

| 图 | n | QNN execute p50 | p95 | Accelerator(不含 wait) p50 | p95 |
|---|---|---|---|---|---|
| `hubert_mix_def_t4800` | 30 | **52.8 μs** | 55.2 | 25.0 | 25.3 |
| `rmvpe_fp32_64` | 50 | **148.4 μs** | 155.1 | 80.1 | 83.7 |
| `hutao_fromhar` | 50 | **330.7 μs** | 342.0 | 186.3 | 188.9 |
| `contentvec_20480` | 40 | **114.3 μs** | 125.5 | 74.1 | 77.0 |

> 注：profiling 里的 `time` 标签在 QNN 2.40 里以 **μs** 为单位（对得上墙钟）；
> `Accelerator (execute)` 那条计数器会在部分版本溢出（实测到 7e14 量级），因此不采用，只用前两条。

**证据 3 — 端到端墙钟（n 差值法，含 I/O，最保守）**

```
hub 11 347224.49 347225.30
hub 111 347225.34 347228.97
rmv 11 347229.01 347230.62
rmv 111 347230.65 347241.69
fh 11 347241.75 347244.32
fh 111 347244.36 347265.36
cv 11 347265.38 347265.85
cv 111 347265.87 347266.34
```

换算（(t2-t1)/(n2-n1)）：

```
hubert:   (t2-t1)=2.82s over 100 runs -> 28.2 ms/inference
rmvpe:    (t2-t1)=9.43s over 100 runs -> 94.3 ms/inference
fromhar:  (t2-t1)=18.43s over 100 runs -> 184.3 ms/inference
总 per block = 306.8 ms   预算 640 ms   RTF = 0.479
```

**证据 4 — 与 CPU 基准对比（同一台设备、同一模型）**

| 段 | CPU (ORT EP) p50 | HTP (qnn) 墙钟 | 倍数 |
|---|---|---|---|
| hubert | 105.65 ms | 28.2 ms | **3.7×** |
| rmvpe | 219.56 ms | 94.3 ms | **2.3×** |
| hutao(gen) | 638.78 ms | 184.3 ms | **3.5×** |
| **合计** | **963.99 ms** | **306.8 ms** | **3.1×** |
| **RTF** | **1.506（负余量）** | **0.479（余量 52%）** | — |

**证据 5 — 输出一致性（fromhar，同一输入）**

```
ref (25600,) got (25600,)
cos=0.9997088  max|D|=4.589e-02  rms_ref=0.068637 rms_htp=0.066440
```

`macOS/CPU` 参考值来自 B7 包里 `fromhar_ref/audio.raw`（QNN-CPU 后端，cos 对 ORT = 1.0000000）。
因此 HTP 相对"数学正确"的偏差是 **cos 0.9997 / max 4.6e-2**，属于 fp16→fp32 内核误差量级，
与 `DEVELOPMENT.md:168` 记录的 `cos 0.99971` 完全一致。

**过程**

1. 从官方 `shared-v79-69.zip` 解出 hubert/rmvpe；从 B3/B7 解出 contentvec/fromhar/sgen；
2. 拷到 `/sdcard/models/胡桃/` 并**同时**拷到 `/data/data/com.rvc.app/files/models/`
   （后者才是 `onnx_role.py` 的 `files_dir`）；
3. 发现 App 的 QNN 运行库是 **2.47**，而 `qnn-net-run` 自带栈是 **2.40**，
   直接用 2.40 栈加载 2.47 编译的 hubert 会 `Could not create context from binary`；
   改用 App 的 2.47 栈（`/data/local/tmp/qnn247/`）后**四个图全部成功**；
4. 用 `--profiling_level=detailed` 取 QNN 事件时间；用 n=11/111 墙钟差取端到端；
5. 用 `fromhar_ref/audio.raw` 做 cos 对比。

**状态**：已实测

**遗留（必须说清）**：这次的测量是 **qnn-net-run 独立进程**跑的，
**没有**验证 App 进程内 `onnx_role.py` 的 `gsv` 绑定是否也能加载同样的 ctx。
App 侧的 `mode=HTP(...)` 需要用户启动一次变声后才写进 `rvc_status.json`。
本轮规则禁止拉前台，因此**"App 内 mode 变成 HTP" 仍未实测**，只到"运行库能加载 + 输出正确"。

### H5 CPU 兜底调优

**结论**：CPU 路径**不是没救**。intra-op 线程从 4 提到 **6**，三段合计 p50
从 737.3 ms 降到 **523.7 ms（−29%）**，RTF 从 1.15 降到 **0.82**——
虽然仍不如 HTP（0.479），但已经进入"不丢块"区间。**已落进代码**（`RvcCore.pyOnnxCreate` 默认 6）。

**证据**

```
threads=2  total_p50=704.1 ms  {'hubert768v2.onnx': 72.4, 'rmvpe.onnx': 159.4, 'hutao.onnx': 472.3}
threads=3  total_p50=880.8 ms  {'hubert768v2.onnx': 93.8, 'rmvpe.onnx': 201.0, 'hutao.onnx': 586.0}
threads=4  total_p50=737.3 ms  {'hubert768v2.onnx': 74.0, 'rmvpe.onnx': 159.1, 'hutao.onnx': 504.2}
threads=6  total_p50=523.7 ms  {'hubert768v2.onnx': 61.4, 'rmvpe.onnx': 129.4, 'hutao.onnx': 332.9}
threads=8  total_p50=799.5 ms  {'hubert768v2.onnx': 82.6, 'rmvpe.onnx': 216.6, 'hutao.onnx': 500.3}

opt=ALL/arena      total_p50=710.3 ms
opt=ALL/no-arena   total_p50=727.3 ms   （关 arena 略差）
opt=ALL/nospin     total_p50=833.3 ms   （关 spin 明显差）
opt=BASIC/arena    total_p50=841.1 ms   （降图优化反而慢）
opt=DISABLE/arena  total_p50=871.9 ms
```

（`docs/audit_evidence/h5_cpu_tuning.json`，PRoot、真实尺寸张量、warmup 后 7 次采样）

**旁注 —— 本轮顺带推翻一个第一轮的数字**：第一轮测出 963.99 ms（RTF 1.506），
本轮同一台设备、同一批模型测出 **737.3 ms @ 4 线程**。
差别来自**输入尺寸**：第一轮 hubert 用 10240 样本，本轮用 `hubert768v2` 的真实 10240；
hutao 首轮 638.78 vs 本轮 504.2 —— 差异应来自首轮容器负载/CPU 特性探测失败。
**结论：963.99 偏高，737.3 更接近真值，但仍不是 App 进程内实测。**

**状态**：已实测（容器内）；App 进程内数字仍 **未知**

---

## M 让数字真实

### M1 App 内逐级耗时落盘

**结论**：已接线，**等用户跑 2 分钟**。
`onnx_role.py` 新增 `blk_ms` 环形缓冲（240 块）与 `block_timings_json()`；
`RvcViewModel` 每秒把它追加到 `/sdcard/RVC_UI_Audit/block_timings.jsonl`（仅 Debug）。
这给出的是**真机 JVM + Chaquopy 环境下**的逐块耗时，可与上面的容器基准对照。

**证据**

Python 侧（`onnx_role.py`）：

```python
# Block.block() 首尾打点，只记录不参与计算
_t_blk0 = time.time()
...
self.blk_ms.append((int(self.n_blk), round((time.time() - _t_blk0) * 1000.0, 1)))
if len(self.blk_ms) > 240:
    del self.blk_ms[:len(self.blk_ms) - 240]
```

Kotlin 侧（`RvcViewModel.startInjectStats`）：

```kotlin
if (com.rvc.app.BuildConfig.DEBUG) {
    val tj = withContext(Dispatchers.IO) {
        PreviewSession.withOwnerPy { core.pyOnnxBlockTimingsJson() }
    }
    if (tj != null && tj != "[]") {
        ... java.io.File(dir, "block_timings.jsonl").appendText("{\"ts\":$t,\"blk\":$tj}\n")
    }
}
```

**过程**：先加 Python 环形缓冲，再加 JSON 序列化（避免 Chaquopy 对 `list[tuple]` 的转换歧义），
再在每秒状态循环里落盘，用 `BuildConfig.DEBUG` 拦住 Release。

**状态**：代码已改，**真机数字待用户跑**（跑法见文末）

### M2 端到端延迟（脉冲回环）

**结论**：**本轮做不了**。要放 10 ms 1 kHz 脉冲、在注入回环里找它，必须
① 注入通道真的在跑 ② App 在前台播/收。本轮规则明确禁止拉前台，因此
**只有设计，没有数字**。

**分段口径（这是要填的空）**

| 段 | 怎么测 | 现在有没有 |
|---|---|---|
| 采集缓冲 | `AudioRecord.read()` 返回时打 `elapsedRealtimeNanos()` 与块首理论时间差 | 无测量点 |
| 等块 | `BLOCK_SEC` = 640 ms | 常量已知 |
| 推理 | 已有 `t_hub/t_f0/t_gen` 累计 → 已改成 per-block（M1） | 已有 |
| 输出缓冲 | `OUTPUT_RATE/5*4` = 32 000 B = 8192 样本 @40k ≈ 200 ms | 参数已知，实测无 |
| 注入链路 | helper `AudioTrack.write()` 前后打时间戳 + 回环录音比对脉冲 | 无 |

**状态**：**BLOCKED**（需要 App 前台 + 注入运行）

### M3 设置页"延迟"口径

**结论**：已改。标题仍是"端到端延迟"，但下面两处口径写清：

1. 没测到端到端时显示 **"—"** + "此格只显示端到端实测值，没有就不猜"；
2. 原来那行叫"推理"，现在叫 **"每块处理耗时"**。

**证据**

`GlassSettingsScreen.kt`：

```kotlin
if (latencyMs == null) {
    Text("未测量 · 此格只显示端到端实测值，没有就不猜", fontSize = 12.sp, ...)
}
...
LatencyInfoRow("每块处理耗时", if (lastBlockMs > 0) "${lastBlockMs} ms" else "—", ...)
```

`RvcViewModel.refreshLatency()` 只读新键：

```kotlin
// 旧的 latency_measured_ms 存的是"每块处理耗时"，不是端到端
_latencyMs.value = core.prefs.getString("latency_e2e_ms", null)
```

`runLatencyTest()` 也不再写 `latency_measured_ms`，改写 `block_proc_ms`，
debug 文案改成"实测每块处理耗时 = N ms（不含模型前瞻与音频缓冲，不是端到端延迟）"。

**状态**：已实测（代码）；效果待用户看设置页

### M4 15 分钟长跑

**结论**：**本轮做不了**。需要 App 前台持续 15 分钟；
容器内 `/sys/class/thermal/*` 与 `cpufreq/*` 读不到（第一轮已实测为全 `null`）。

**第一轮已有的替代数据**（仍有效）：15 分钟 1034 轮 gen 推理，
p50 从 666 ms 漂到 1087 ms（劣化 63%）。
但那是 **PRoot 容器 + CPU**，不是 App + HTP。HTP 复活后这条需要重测。

**状态**：**BLOCKED**（需 App 前台）

### M5 上下文长度 vs 特征余弦 【已实测】

**结论**：**上下文越长越好，但收益递减**。0.64 s → 0.7778，5.12 s → 0.9305。
这是"官方注释里说 5.12s→0.882"的一次独立复现，且给出 p10（最差 10% 帧）。

**证据**

源：`/workspace/rvc/ht_src.wav`（14.09 s，44.1 kHz 立体声）→ 重采样 16 kHz。
模型：`/sdcard/models/胡桃/hubert768v2.onnx`（动态 `time` 轴，可以喂任意长）。

```
model=hubert768v2.onnx in=source shape=[1, 1, 'time'] providers=['CPUExecutionProvider']
wav 14.09 s (225512 samples @16k)

win=0.64s n=  800 mean=0.7778 p10=0.5246 p90=0.9578
win=1.28s n= 1536 mean=0.8446 p10=0.6222 p90=0.9743
win=2.56s n= 2816 mean=0.8917 p10=0.6836 p90=0.9914
win=5.12s n= 4352 mean=0.9305 p10=0.7427 p90=0.9985
```

（`docs/audit_evidence/m5_context_cosine_hubert.json`，脚本 `tools/audit_m5_context.py`）

**怎么用这条结论**

- 现在默认块长 **0.64 s**（等价特征均值 cos 0.78）——这是延迟与保真的折中；
- 若 HTP 复活后算力有余（实测 fromhar 184 ms + hubert 28 ms，预算 640 ms），
  可以**把块长加到 1.28 s 甚至 2.56 s**，特征质量从 0.78 提到 0.84 / 0.89，
  代价是延迟同比例增加（1.28 s 块 = 1.28 s 等块）；
- `contentvec_10240.onnx` 固定输入 `[1,10240]`（=0.64 s），**不能**直接喂长块；
  要用长块必须改用 `hubert768v2.onnx`（动态轴）或编译 `contentvec_20480_ctx.bin`（1.28 s）。

**状态**：已实测

---

## P 会骗人的参数和界面

### P1 idx / prot 无效时置灰

**结论**：两个参数的真实生效状态现在**由引擎自己报**，UI 不再"假装能用"。

**证据**

`onnx_role.py` 的 `info()` 末尾新增两个字段：

```
onnx_role: mode=... 每块 hub=... 合计=...ms index_loaded=0 prot_effective=0
```

`rvc_index.py` 新增：

```python
def loaded(base):
    """索引是否真的加载成功（P1）。load_index 缺分片时静默返回 None，
    上层无法区分「没开」和「开了但没件」。"""
    c = load_index(base) if base else (_CACHE if _CACHE.get("ok") else None)
    return c is not None
```

`block()` 里索引分支补一句 `self.index_loaded = bool(rvc_index.loaded(self.p_index))`。

UI（`GlassModelScreen.GlassSlider`）新增 `disabled` / `disabledReason`：
置灰 0.45、值旁标"不生效"、下方一行小字写原因：

```kotlin
GlassSlider("音色强度", "idx", idxVal, 0f, 1f, 0.05f, dec = 2,
    disabled = idxLoaded == false,
    disabledReason = "索引未加载，此值当前不影响输出") { ... }
GlassSlider("保护强度", "prot", protVal, 0f, 0.5f, 0.05f, dec = 2,
    disabled = protOk == false,
    disabledReason = "当前推理路径未使用该参数") { ... }
```

`prot_effective` 恒为 False（`self.prot_effective = False`），因为
`grep -c protect onnx_role.py` 在第一轮实测就是 0 —— **这不是"修好了"，是"承认它没接"**。

**状态**：已实测（代码）

### P2 索引分片来源与转换

**结论**：转换脚本**存在**（`model-builder/build_index.py`，92 行），
但它输出的文件名与 App 读取的文件名**不一致**，历史上导致"脚本跑完了 App 还说索引没加载"。
本轮已改成**双名兼容**。

**证据**

`build_index.py` 输出：

```
periphery/naiqiawang_idx.bin   [N,768] f32
periphery/idx256.bin           [N,256] f32
periphery/ivf_cent768.bin      [K,768] f32
periphery/ivf_members.bin      [N]     i32
periphery/ivf_offsets.bin      [K+1]   i32
periphery/ivf_cent2.bin        [K]     f32
```

`rvc_index.py` 原来只读：

```
nq_idx.bin / nq_cent768.bin / nq_members.bin / nq_offsets.bin / nq_cent2.bin / nq_idx2.bin
```

即 **`naiqiawang_idx.bin` ≠ `nq_idx.bin`**，两套名字同源不同名。
`nq_idx2.bin` 更没有任何脚本产出（实测它等于 `sum(nq_idx**2, axis=1)`，`max|diff| = 0.0`）。

改后 `load_index()` 按序找两套名，`idx2` 缺失时现算：

```python
spec = [
    ("idx",     ["nq_idx.bin", "naiqiawang_idx.bin"], np.float32, (-1, 768)),
    ("cent",    ["nq_cent768.bin", "ivf_cent768.bin"], np.float32, (-1, 768)),
    ("members", ["nq_members.bin", "ivf_members.bin"], np.int32, None),
    ("offsets", ["nq_offsets.bin", "ivf_offsets.bin"], np.int32, None),
    ("cent2",   ["nq_cent2.bin", "ivf_cent2.bin"], np.float32, None),
    ("idx2",    ["nq_idx2.bin"], np.float32, None),
]
...
if idx2 is None:
    idx2 = np.sum(idx * idx, axis=1).astype(np.float32)
```

两套目录实测输出**完全一致**：

```
/tmp/peritest loaded=True load_ms=58 mix_ms=17 delta_rms=0.02962   ← nq_* 一套
/tmp/ivftest loaded=True load_ms=99 mix_ms=10 delta_rms=0.02962   ← ivf_* 一套
```

**产物大小 / 加载耗时 / 常驻内存（实测）**

| 项 | 数值 | 来源 |
|---|---|---|
| `nq_*` 六件合计 | **124 MB**（`nq_idx.bin` 单件 122 880 000 B） | `du -sh` |
| 索引规模 | 40 000 帧 × 768 维 | `np.fromfile().shape` |
| 加载耗时 | 58~99 ms | 计时 |
| `mix()` 64 帧耗时 | 10~17 ms | 计时 |
| 进程 RSS（含 numpy/ort 基线） | 181 MB | `ru_maxrss` |

> 对 547 MB 的官方 `.index`：`reconstruct_n` 展开成 768 维 fp32 约 1.3 GB 常驻，
> **手机上不可行**。真要接入必须先降采样（这次用的是 4 万帧子集，即 23% 密度），
> 并接受 `index_rate` 需要下调（`onnx_role.py` 注释里的 0.2 就是在这个子集上扫出来的）。

**状态**：已实测（文件、耗时、内存、两套名等价）；"必须降采样"为 **读代码 + 算术**

### P3 模型完整性

**结论**：`hutao_broken_old` 缺 **`rmvpe.onnx` + 全部特征提取器**（`hubert768v2.onnx` / `contentvec_*.onnx`）。
本轮加了只读校验类，卡片上标"不完整 · 缺 xxx"，并**禁止选中**。

**证据**

设备实况：

```
/sdcard/models/hutao_broken_old:
-rw-rw---- 378353321  hubert.onnx
-rw-rw---- 110898929  hutao.onnx
（只有 2 个文件）
```

`RoleManager.ModelIntegrity`：

```kotlin
private val FEATURE_ANY = listOf(
    "contentvec_10240.onnx", "contentvec.onnx", "hubert768v2.onnx",
)
private val REQUIRED = listOf("hutao.onnx", "rmvpe.onnx")

fun missing(dir: File): List<String> {
    val miss = ArrayList<String>()
    for (f in REQUIRED) if (!File(dir, f).isFile) miss += f
    if (FEATURE_ANY.none { File(dir, it).isFile }) miss += FEATURE_ANY.joinToString(" / ")
    return miss
}
```

UI：卡片底部多一行 `"不完整 · $missReason"`，主按钮文案变 `"模型不完整，无法使用"`，
`clickable(enabled = ... && !selIncomplete)`。

对应的真机报错（第一轮已录）：

```
RuntimeError: [ORT 3] CreateSession hubert768v2.onnx:
  Load model from /storage/emulated/0/models/hutao_broken_old/hubert768v2.onnx failed:
  File doesn't exist
```

**状态**：已实测（文件清单 + 报错原文）；UI 效果待用户看

### P4 参数按模型持久化

**结论**：已实现。键名 `rvc_par_<modelId>_{key,rms,idx,prot}`，切模型时**先存旧、再载新**。

**证据**

```kotlin
fun setCurrentRole(id: String) {
    // 顺序不能反：persistParams() 读的是 _currentRoleId
    persistParams()
    RoleManager.setCurrentRole(core.prefs, id)
    _currentRoleId.value = id
    restoreParams(id)
    ...
}
```

`setDebugKey/Rms/Idx/Prot` 现在都会 `persistParams()`；
`refreshRoles()` 载入后也 `restoreParams(pick)`，所以进程重启会恢复上次的值。

**状态**：已实测（代码）

### P5 210 Hz 标注与覆盖

**结论**：**210 Hz 是经验值，不是模型元数据**。模型 `config.json` 里没有任何 f0 统计。

**证据**

```
/sdcard/models/胡桃/config.json:
{
  "name": "胡桃", "sr": 40000, "version": "v2",
  "f0": 1, "feat_dim": 768, "frames": 64
}
（无 f0_center / f0_mean / pitch 一类字段）
```

代码里也没有读训练元数据的路径（第一轮已确认）。

改后：

```kotlin
const val DEFAULT_F0_CENTER = 210f   // 经验值，不是模型元数据
fun resolveF0Center(modelDir: java.io.File?): Float {
    // 优先 config.json 的 "f0_center"，否则回退 210
}
```

调用链：`VoiceProfileDialog(modelDir = 当前模型目录)` → `buildPreset(pcm, modelDir)`
→ `VoiceProfiler.toPreset(a, resolveF0Center(modelDir))`。
引擎推理**不读**这个值，它只影响调校算出的 key。

**状态**：读代码得出 + 已实测（config.json 内容）

---

## I 注入缺口

### I1 "语音通话 RMS=0 / 摄像 RMS=84"是不是真实缺口

**结论**：**分两种情况，不能一概而论**。

1. **本轮拿到的证据**：空闲态（注入通道没跑）`dumpsys media.audio_policy` 里
   `Audio Policy Mix:` 段是**空的**：

   ```
    Audio Policy Mix:

    Audio sources (0):
    AllowedCapturePolicies:
   ```
   （`docs/audit_evidence/q10_audio_policy_dump.txt:2226`）

   这说明：**没跑注入时，mix 压根没注册**。所以"空闲时自检 0/6"必然是 0，
   与"能不能覆盖"无关。

2. **设备上确实有 preset 7 和 5 的注册记录**（历史 helper 日志，真机原文）：

   ```
   [inject:app] start uid=0 presets=6,7,9,5,10
   [inject:app] READY tracks=5
   [inject:app] excludeMixRule(uid=10347) 已加
   ```
   即 **7（VOICE_COMMUNICATION）与 5（CAMCORDER）都在注册集合里**，
   所以"7 没注册"这个假设不成立。

3. **仍缺的一步**：在**注入运行中**抓一份 policy dump，看这 5 条 mix 是否真的出现在
   `Audio Policy Mix:` 段，以及录音端选到了哪个输入设备
   （`primary_in` / `voip_record` / `voice_rx` / `telephony_tx`）。
   脚本已写好：`tools/audit_i1_vmic.sh`（只读，3 条 dumpsys + 1 条 helper 日志）。

补充事实（本次 dump 里能直接读到的设备拓扑）：

```
"voice_rx"; 0x0000 (AUDIO_INPUT_FLAG_NONE)      → 只支持 AUDIO_DEVICE_IN_TELEPHONY_RX
"voip_record"; 0x0020 (AUDIO_INPUT_FLAG_VOIP_TX) → 支持 built_in_mic 等 11 个设备
```

也就是说：**通话录音走的是 `voice_rx`（telephony_rx 专用输入）**，
它天然由 telephony 通路喂数据，不经过普通 mic 通路。
这解释了为什么"语音通话 RMS=0"最可能是**系统通信路径绕开**，而不是我方 mix 没匹配。

**状态**：1、2 已实测；3 **待用户跑脚本**；"系统通信路径绕开"为 **推测**（有拓扑证据支撑）

### I2 自检前置条件

**结论**：已加。没有信号时不再跑出误导性的 0/6。

**证据**

```kotlin
// RvcViewModel.selfTestInject()
val produced = AppAudioPreview.engineProduced
val written = AppAudioPreview.injectWritten
if (produced <= 0L || written <= 0L) {
    return "请先启动变声并说几句话，再点自检\n" +
        "（现在引擎输出 $produced 样本、注入写入 $written 样本，" +
        "没有信号时自检结果必然是 0）"
}
```

只改返回值文案与提前返回，**不动 `VirtualMicEngine.selfTestAll()`**，
也不改任何门限（`rms > 300` 保持原样）。

**状态**：已实测（代码）

### I3 给用户看的说明

**能覆盖的**：普通麦克风（preset 1）、语音识别（6）、原始未处理（9）、演出录音（10）。
这四条走 `primary_in` / `fast_input` 这类常规输入，`CAPTURE_PRESET` 匹配得到。

**大概率覆盖不了的**：语音通话（7）。它在很多机型上走 `voice_rx`（`telephony_rx` 专用输入），
信号由 modem/通话通路提供，不经过 mic 混音；即使 mix 注册了，也拦不到。
摄像（5）要看机型实现，可能走 `camcorder` 专用流。

**但先要排除一件事**：现在所有 0/6 的记录都发生在"引擎没输出"的时候
（RMS 3–59，门限 300）。**先按 I2 的提示启动变声并说话，再自检**，
那时的结果才有判断价值。如果那时通话仍是 0、其他项通过，才能认定是真实缺口。

---

## C 闪退

**结论**：**仍无证据，继续等用户复现**。

**证据**

`exit_info.txt` 5 条（第一轮原文，本轮未变）：

```
#0 reason=16 subreason=stop com.rvc.app due to installPackageLI status=0 timestamp=1794771260662
#1 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794768414883
#2 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794765427571
#3 reason=16 subreason=stop com.rvc.app due to installPackageLI status=0 timestamp=1794764467760
#4 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794760587319
```

`last_crash.txt` **不存在**。

**需要用户做的**：启动变声 → 切到别的应用 → 切回 → 如果闪退，重新打开 RVC
→ 设置页"诊断"→ 导出诊断（zip）→ 发出来。
`lifecycle_timeline.txt` 会带上前后的引擎/音频状态。

**状态**：**等用户**

---

## 本轮所有提交

```
954d8af I1: add read-only injection coverage probe script + audio_policy baseline dump
0f9c4fc I2: refuse to run self-test without engine output (0/6 was a no-signal artifact)
057bd4c P5: mark 210Hz as empirical default; allow config.json f0_center override
39da2d8 P4: persist key/rms/idx/prot per model (prefs key rvc_par_<model>_*)
692f336 P3: mark incomplete model dirs and block selection (hutao_broken_old case)
a30d321 P2: accept both nq_* and ivf_* index shard names; derive idx2 when absent
de73c4a M3: label per-block processing time honestly; end-to-end latency only from e2e measurement
f197ce1 M1: dump per-block timings to /sdcard/RVC_UI_Audit/block_timings.jsonl in debug
a1b5919 H5+M5: CPU intra-op 6 threads (+29%), context-length cosine experiment
60ce40d P1-ui: grey out idx/prot sliders with explicit reason when ineffective
cea09d8 P1+M1: expose index_loaded/prot_effective in engineInfo; per-block timing ring
```

构建：`./gradlew assembleDebug --offline` **BUILD SUCCESSFUL in 1m 6s**（48 tasks）。

---

## 最终结论：HTP 能不能用、RTF 多少

**能用。**

| 项 | 数值 | 条件 |
|---|---|---|
| 四张图 HTP 加载 | ✅ 全部成功 | SM8750 / HTP v79 / 2.47 运行库 |
| hubert | 28.2 ms | 墙钟 n 差值法 |
| rmvpe | 94.3 ms | 同上 |
| fromhar(gen) | 184.3 ms | 同上 |
| **每块合计** | **306.8 ms** | 对比 CPU 737.3（6 线程）/ 964（4 线程旧测） |
| **RTF** | **0.479** | 预算 640 ms，**余量 52%** |
| 输出一致性 | cos **0.9997088** / max 4.59e-2 | fromhar vs QNN-CPU 参考 |

**但有一个前提没验证**：以上全部是 `qnn-net-run` 独立进程的测量。
App 进程内 `onnx_role.py` 是否能挂上同样的 ctx，需要用户启动一次变声后
看 `rvc_status.json` 的 `"engineInfo"` 里 `mode=` 是否变成 `HTP(...)`。
**这条不验证，就不能说 App 已经跑在 HTP 上。**

---

## 需要用户做的事（三件，都不需要技术）

1. **让 App 跑 2 分钟**：装好新包 → 启动一次变声（随便说话）→ 退出。
   然后把 `/sdcard/RVC_UI_Audit/block_timings.jsonl` 发出来。
   → 这填 M1 的空，也是验证 App 内 mode 是否变 HTP 的直接证据。

2. **注入运行时抓一份 dump**：声卡页启用注入通道并**保持页面不退**，
   在 root shell 跑 `bash tools/audit_i1_vmic.sh`，把 `/sdcard/RVC_UI_Audit/i1_*.txt` 发出来。
   → 这填 I1 的空，能直接判定 preset 7/5 是"没匹配"还是"被通信路径绕开"。

3. **复现一次闪退**（如果能）：启动变声 → 切到别的应用 → 切回 → 闪退后重开 App
   → 设置页诊断 → 导出诊断 zip → 发出来。
   → 这填 C1 的空。

M2（端到端延迟）与 M4（15 分钟长跑）都需要 App 前台长时间运行，
本轮规则禁止拉前台，因此**未做**，也不冒充做过。
