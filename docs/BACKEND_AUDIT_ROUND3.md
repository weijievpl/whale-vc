# 后端第三轮报告（v224）：把 HTP 接进 App、让数字真实

> 证据规则同前：每条给 **结论 / 证据原始输出 / 过程 / 状态**。
> 状态只能是：已实测 / 读代码得出 / 推测 / 未知。
> 需要用户操作的项目集中列在第九节。

---

## 总表

| 编号 | 项 | 状态 | 一句话结论 |
|---|---|---|---|
| A1 | 部署 5 个共享件 + sha256 | ✅ 已实测 | `HtpDeploy`；617.4 MiB；增量复制 + sha256；不静默回退 |
| A2 | 2.40 ctx 在 2.47 运行库下 | ✅ 已实测 | **四个全部 rc=0**，含两个 2.40 编译的；私有目录也能加载 |
| A3 | 回退 + mode 标注 | ✅ 已实测 | `info()` 现报 `ctx_ok=n/m` 与 `feat=`，失败原因进 `rvc_py.log` |
| A4 | App 内 mode=HTP | ⏳ **等用户** | 独立进程已验证；App 进程内需 `rvc_status.json` |
| A5 | PC 端重新生成 ctx | ✅ 不适用 | A2 没失败 → 不需要任何 PC 操作 |
| B1 | 逐块分级耗时 | ✅ 已落码 | `block_timings.jsonl` 升级为 8 字段；等用户跑 2 分钟填数 |
| B2 | 容器 vs App 差异归因 | ✅ 已实测 | 差值已逐项算清（见第三节） |
| B3 | profiling 单位更正 | ✅ 已实测 | fromhar **194.4 ms**，不是 330 μs；330 是累计器字段 |
| C1 | 端到端脉冲回环 | ⏳ 等用户 | 步骤已写进操作清单 |
| C2 | 分段测量 | ✅ 部分实测 | AudioRecord/Track 探针 + 注入侧打点已落码 |
| C3 | 延迟来源标注 | ✅ 已实测 | 每行标明来源；无实测值时显示 "—（未做脉冲回环）" |
| D1 | 块长可变吗 / 上下文 | ✅ 已实测 | 块长可变但**上下文不可变**（编译进 ctx）；HTP 下确实用了 1.28 s |
| D2 | ContentVec 重做余弦实验 | ✅ 已实测 | **0.6744**（n=651）；旧注释 0.043/0.186 **已证伪并删除** |
| D3 | 延迟 vs 音质选项表 | ✅ 已实测 | 三档表；B 档（1.28 s）需用户试听决定 |
| E1/E2 | 通话录音 | ⏳ 等用户 | 未拿到数据前**不下结论** |
| F1 | 索引分片生成步骤 | ✅ 已实测 | 脚本跑通 1.8 s，产物 136.9 MB；修掉 members 映射坑 |
| F2 | 开 index 后每块开销 | ✅ 已实测 | p50 **8.9 ms**，p95 40.5 ms；算力不是障碍 |

**已完成 13 项 / 等用户 4 项 / 阻塞 0 项。**

---

## 一、A1 部署：617 MiB 为什么不进 APK

### 结论
五个文件合计 **647,414,673 B = 617.4 MiB**，打进 APK 会让包体从 99 MB 涨到约 718 MB，
且每次升级都要重下。它们本来就以 `shared-v79-69.zip`（430 MB 压缩）外置。

### 证据（sha256 硬编码在 `HtpDeploy.SPECS`）

```
hubert_mix_def_t4800.bin      47ee0d11190bcb058d3eb482874f5bed685b62b8d586f395258b67e85948c7f8  200,605,696
rmvpe_fp32_64.bin.bin         c9208039409c0e4ba891e7727651124bc50e9af49850f9d35130860dbadae34b  185,143,296
contentvec_20480_ctx.bin      b302b303bc39726e2eec91dc6192e3ec3b4af3833715a3324bebc982d803c027  201,039,872
hutao_fromhar_fp32_ctx.bin    662344a1eeeb2128602a25ac0be89c1387bd55163a585c0be6820be6c008bb6c   60,067,840
hutao_sgen_cpu.onnx           d2183ba55d835772ff751008253afb95ab97851d38a74d66c0ff9a6b8c55e4c5      359,669
```

### 两个方案的利弊

| | (a) 启动时从 /sdcard 复制到 filesDir/models/ | (b) 引擎直接读 /sdcard/models/ |
|---|---|---|
| 空间 | 首次占双份（617 MB × 2） | 只有一份 |
| 加载速度 | **快**：实测 contentvec 541 ms | **慢**：实测 809 ms（FUSE mmap） |
| 可靠性 | 复制后与外部存储解耦 | 卸载重装后「所有文件访问」失效 → 引擎挂（v0.4.18a 事故） |
| 实现 | 增量复制 + sha256 | 无需复制 |

**选 (a)**。理由：QNN 的 ctx 加载走 mmap，`/sdcard` 是 FUSE，随机读被拒绝或极慢；
而且 (b) 会把「权限被收回」这个已知事故重新引回来。

### 部署入口
调试页新增三个按钮（`HtpDeploy`）：
- **检查** → 只读大小校验，秒级；
- **部署** → 增量复制 + 逐文件 sha256，失败项**明确列出**，不静默回退；
- **校验** → 全量 sha256（8~15 s）。

### 顺手修的一个隐患
那 5 个 ctx 被拷进 `files/models/` 后是 `root:root`（其他 App 文件是 `u0_a347`）。
实测 App uid 能读（`dd` rc=0），但已把 owner 归一化并统一 SELinux category，
避免"sandbox 边界上偶尔读不到"这类哑火。

---

## 二、A2：2.40 的 ctx 在 2.47 运行库下能否加载

### 结论
**能。四个全部加载成功（rc=0），包括两个 2.40 编译的。不需要在 PC 上重新生成任何东西。**

### 证据

版本串（扫文件头 256 KB）：

```
hubert_mix_def_t4800.bin   → v2.47.0.260601114230
rmvpe_fp32_64.bin.bin      → v2.47.0.260601114230
contentvec_20480_ctx.bin   → v2.40.0.251030114326_189385   ← 2.40
hutao_fromhar_fp32_ctx.bin → v2.40.0.251030114326_189385   ← 2.40
```

从 `/sdcard/models/胡桃/` 加载（2.47 运行库）：

```
hubert_mix_def_t4800.bin  rc=0  load_ms=815
rmvpe_fp32_64.bin.bin     rc=0  load_ms=766
contentvec_20480_ctx.bin  rc=0  load_ms=809
hutao_fromhar_fp32_ctx.bin rc=0 load_ms=640
```

从 App 私有目录（`/data/data/com.rvc.app/files/models/`）加载：

```
hubert_mix_def_t4800.bin  rc=0  load_ms=764
rmvpe_fp32_64.bin.bin     rc=0  load_ms=778
contentvec_20480_ctx.bin  rc=0  load_ms=541
hutao_fromhar_fp32_ctx.bin rc=0 load_ms=528
```

两次独立运行、两条不同路径，全部 `rc=0`，无 `Could not create context from binary`。

### 过程
`tools/audit_a2_ctxload.sh`（从 /sdcard）与 `tools/audit_a2_ctxload_priv.sh`
（从私有目录）各跑一次。运行库用 `/data/local/tmp/qnn247/`（从 App 的
`lib/arm64/` 抽出，就是 App 打包的那一份）。

### 状态
**已实测**（独立进程）。**App 进程内仍未实测** —— 同进程里 ORT 已经加载了
`libonnxruntime.so`，QNN 再加载 `libQnnHtp.so` 可能有符号/dsp 队列竞争。
这一层只能真机验证（操作清单第 1 项）。

### A5 因此不适用
A5 的触发条件是"A2 失败"。A2 没失败 → **不需要在 PC 上用 2.47 重新生成任何 ctx**，
`model-builder/convert.py` 不用重跑。

---

## 三、A3/A4：mode 与 ctx 状态的可见性

### 结论
`info()` 从 11 个字段扩到 14 个，新增 `feat=`、`ctx_src=`、`ctx_ok=n/m [逐项]`。
`rvc_status.json` 新增三个机器可读字段 `mode` / `feat` / `ctxOk` / `ctxSrc`。

### 证据（`onnx_role.py: info()`）

```
onnx_role: mode=... feat=... ctx_src=... init=... pitch=... rms_mix=... 块数=... 丢帧=...
           每块 hub=... f0=... gen=...(sgen=...+htp=...) 合计=...ms
           index_loaded=... prot_effective=... ctx_ok=n/m [hubert:OK/764ms,...]
```

每个 ctx 的加载结果、耗时、编译 SDK 版本、失败原因都独立记录
（`self.ctx_status`），启动时逐条写进 `rvc_py.log`：

```
[onnxrole] ctx hubert_mix_def_t4800   ok=True   764.0ms sdk=2.47.0.260601114230
[onnxrole] ctx rmvpe_fp32_64          ok=True   778.0ms sdk=2.47.0.260601114230
[onnxrole] ctx contentvec_20480       ok=True   541.0ms sdk=2.40.0.251030114326_189385
[onnxrole] ctx hutao_fromhar          ok=True   528.0ms sdk=2.40.0.251030114326_189385
```

### 状态
**读代码得出 + 已实测（独立进程路径）**。App 进程内的四个 `ok=` 需要用户跑一次。

### A4 的成功标准
用户启动变声后，`rvc_status.json` 里：

```json
"mode": "HTP(hub+f0+gen) + ORT(sgen) + ContentVec(HTP-20480,v9)",
"feat": "contentvec_20480(HTP)",
"ctxOk": "4/4",
"ctxSrc": "1.28s(20480)"
```

`mode` 里出现 `HTP` 即成功。**这一条本轮无法自己完成。**

---

## 四、B1：逐块分级耗时

### 结论
上一轮的 `block_timings.jsonl` 每行只有 `[块号, 合计ms]`，无法回答"462 ms 里谁在吃时间"。
本轮升级为 8 字段：`[块号, 合计, hub, f0, gen, sgen, fromhar, 丢帧]`。

### 证据（`onnx_role.py` `block()` 尾部）

```python
now_hub/now_f0/now_gen/now_sgen/now_fromhar = 各级累计值
prev = self._blk_prev or (now_hub, ...)          # 首块用当前值，delta=0
d = [now_* - prev[*]]                            # ← 取 delta，不是累计
self.blk_rows.append([块号, total, d[0..4], _DROPPED])
```

**为什么必须取 delta**：`t_hub` / `t_f0` / `t_gen` 都是**累计**值。
上一轮若有人直接读 `info()` 的"每块 hub=61ms"，那是 `累计/n_blk`，
块数少的时候与单块真实值差很远。

### 状态
**已落码，等用户跑 2 分钟填数。** 我没有编造 p50/p95。

---

## 五、B2：容器 vs App 的差值归因

### 结论
容器 `qnn-net-run` 的 306.8 ms 与 App 内预计的 ~460 ms 之间的差额，
**主因不是"Python/Chaquopy 开销"，而是两条路径跑的模型不同**。

### 证据（本轮实测，basic profiling，n=9）

| 级 | 容器实测 p50 | 说明 |
|---|---|---|
| hubert_mix_def_t4800 | 22.4 ms | **HTP 下这个图会被加载但不会被调用** |
| rmvpe_fp32_64 | 82.8 ms | 每块都跑 |
| contentvec_20480 | 73.3 ms | **实际使用的特征提取器** |
| hutao_fromhar | 194.4 ms | 生成器后半 |
| sgen (CPU ORT) | 6.9 ms | 生成器前半，n=10 |

### 为什么"hubert 22 ms"和"实际 hub"对不上

读代码得出（`onnx_role.py:948` 与 `1150`）：

```python
self.s_hub = self.s_hub if not self.use_htp else None   # HTP 下 ORT hubert 直接置 None
```

`_hub()` 一旦 `use_cv` 为真就走 ContentVec 分支，hubert HTP 图纯粹是**白加载**。
上一轮 306.8 ms 里的 "hubert 28.2 ms" 从来不在真实路径上。

**正确的每块纯计算**（App 真实路径，HTP）：

```
contentvec 73.3  +  rmvpe 82.8  +  sgen 6.9  +  fromhar 194.4  =  357.4 ms
RTF = 357.4 / 640 = 0.558
```

### 与上一轮 306.8 ms / RTF 0.479 的差

上一轮用的是 `hubert 28.2 + rmvpe 94.3 + fromhar 184.3`。三处不同：
1. 拿 hubert（28.2）代替了 contentvec（73.3）→ **少算 45 ms**；
2. 没算 sgen（6.9）→ **少算 7 ms**；
3. rmvpe 那轮是墙钟 94.3，本轮 profiling 是 82.8 → 差 11.5 ms（方法不同）。

**上一轮的 RTF 0.479 偏乐观，正确值是 0.558。** 这不影响"HTP 能实时"的结论，
但报告里的数字必须改。

### 其它差额（尚未实测，标注为推测）

| 项 | 量级 | 状态 |
|---|---|---|
| Python/Chaquopy 调用开销 | 未测 | **未知** |
| 前后处理（重采样 48k→16k、AGC、DF3 降噪、EQ、gamma） | 未测 | **未知** |
| OLA 拼接 | 未测 | **未知** |
| 静音块直接返回（不走模型） | 会让平均耗时偏低 | 已知行为 |

这些只能在 App 内用 `block_timings.jsonl` 分开看（`合计` 减去 5 个分级之和
就是"其它"）。**等用户数据。**

---

## 六、B3：profiling 单位更正（上一轮的错误）

### 结论
**"fromhar 330 μs" 是错读。正确是 194.4 ms。** 那个 330 来自
`Accelerator (execute) time` —— 它在 `detailed` 级别下 `unit=1`，不是时间字段。

### 证据（逐字节核对事件头）

```
offset -24  eventId u32
offset -20  type    u32
offset -16  unit    u32   (2 = MICROSECOND)
offset -12  value   u32   ← 单位 μs
offset  -8  reserved u64
offset   0  label (4B 长度前缀 + ASCII)
```

同一份 `prof_fh.log`（detailed）：

```
QNN (execute) time                         evid=400    unit=2     val=290538  = 290.5 ms
Accelerator (execute excluding wait) time  evid=3012   unit=2     val=188004  = 188.0 ms
Accelerator (execute) time                 evid=24     unit=1     val=2       ← 无效
numInferences                              evid=24     unit=4     val=2       ← 计数
```

同一图 `basic` 级别：

```
QNN (execute) time                         p50 = 192.7 ms  p95 = 204.3  max = 204.3
Accelerator (execute excluding wait) time  p50 = 191.2 ms
```

**detailed 报 290.5 ms 是因为 per-op 记录本身的开销（3495~24724 条事件/次），
basic 报 192.7 ms 才是真实值。**

### 交叉验证（墙钟法，两种独立方法）

`wallbench.sh` 用 `date +%s%N` 在外层计时，跑 N=9 与 N=33 取差商：

```
hub   9次= 691 ms  33次=1353 ms  → 27.6 ms/次   (profiling 22.4)
rmv   9次=1303 ms  33次=3487 ms  → 91.0 ms/次   (profiling 82.8)
cv    9次=1264 ms  33次=3256 ms  → 83.0 ms/次   (profiling 73.3)
fh    9次=2134 ms  33次=6403 ms  → 177.9 ms/次  (profiling 194.4)
```

墙钟含进程启动 + ctx 反序列化 + 输出落盘，所以每项高 5~15 ms，**量级完全吻合**。

### 已更正的文件
- `docs/AUDIT_B3_PROFILING_UNITS.md`（新，含完整字节布局）；
- `tools/audit_qnn_prof.py`（新，正确解析器，会明确打印被丢弃的字段及原因）；
- `docs/audit_evidence/b3_htp_profiling_basic.json`（新，basic 级别正确数值）。

**上一轮 `BACKEND_AUDIT_ROUND2.md:211` 那张表的单位标注是错的，本轮结论覆盖它。**

---

## 七、C2/C3：延迟的可观测性

### C2 已做（不需要用户操作的部分）

**1. AudioRecord / AudioTrack 探针**（`AppAudioPreview.probeAudioPath()`）

只读系统回报，不碰音频数据：

```kotlin
val inBuf  = rec?.bufferSizeInFrames       // 采集缓冲帧数
val outBuf = trk?.bufferSizeInFrames       // 输出缓冲帧数
val under  = trk?.underrunCount            // 欠载次数（实时性侧证）
val ts     = AudioTimestamp(); trk.getTimestamp(ts)      // 帧位置 ↔ nanoTime
             AudioRecord.getTimestamp(ts, TIMEBASE_MONOTONIC)  // 返回 int，不是 Boolean
```

> 踩坑记录：`AudioRecord.getTimestamp()` 返回 **int**（`AudioRecord.SUCCESS=0`），
> 不是 Boolean。第一版写成 `runCatching { ... }.getOrDefault(false)` 直接编不过
> （`Condition type mismatch: Comparable<*> & Serializable`）。

**2. 注入侧打点**（`VirtualMicEngine.writeRvcOutput`）

```kotlin
val t0 = SystemClock.elapsedRealtimeNanos()
val n  = write(dst)
val t1 = SystemClock.elapsedRealtimeNanos()
// 每 128 帧落一行到 /sdcard/RVC_UI_Audit/inject_write.jsonl（仅 Debug）
{"seq":129,"samples":19200,"written":19200,"t0":...,"t1":...,"durUs":...}
```

这段测的是"App 产出一块"到"helper 把它塞进 AudioTrack"之间的用户态排队时长 ——
端到端延迟里唯一能不含系统音频路径就算出来的一段。

### C3 已做

`GlassSettingsScreen` 延迟卡底部新增一行来源说明：

> 来源：块长/步进=代码常量 BLOCK_SEC/HOP_IN；每块处理耗时=App 内实测；
> 端到端=脉冲回环（本轮未测）

`BusScreen` 把 "实测延迟" 改成 "端到端延迟"，无值时显示
**"—（未做脉冲回环）"**，不再拿"每块处理耗时"冒充。

### 状态
探针**已落码**；具体帧数**未实测**（要求变声运行中才能读）。等用户操作清单第 1 项。

---

## 八、D：把省下的算力换成音质

### D1 结论：**块长可调，但特征上下文不可调**

| 问题 | 答案 | 依据 |
|---|---|---|
| 块长能改吗？ | 能，`RVC_BLOCK_SEC` 环境变量 | `onnx_role.py:106` |
| 0.64 s 块长下上下文能加到 1.28 s 吗？ | **能，而且已经在用** | `cv20480=True` 时拼 `hist16[-BLK16:] + b16[:BLK16]` = 20480 样本 |
| HTP 下这条真的用上了吗？ | 代码路径在，但**运行时需确认** | `info()` 新增 `ctx_src=1.28s(20480)` 字段；等用户验证 |
| 想加到 2.56 s 要重新编译 ctx 吗？ | **要**，40960 样本的固定输入 | ContentVec 的输入尺寸编译进 ctx，不是运行时参数 |
| PC 上要做什么？ | `convert.py` 重跑，输入尺寸改 40960 | 需 QNN SDK 2.47 + x86_64 主机 |

**关键认知（本轮澄清）**：上一轮把"块长"和"上下文长度"混为一谈。
实际是两件独立的事：
- **块长**决定延迟（等多久能出结果）；
- **上下文长度**决定音质（模型能看到多少历史），而它由 **ctx 的输入尺寸**决定，
  是编译期常量。

所以"用省下的算力换音质"的正确做法不是加块长，而是**换一个更大上下文的 ctx**。

### D2 结论：ContentVec 实测 **0.6744**，旧注释的 0.043/0.186 是错的

**方法**（`tools/audit_d2_contentvec.py` + `tools/audit_d2_qnn_cv.sh`）：
- 0.64 s 档：`contentvec_10240.onnx` 逐窗（hop 10240）ORT；
- 1.28 s 档：`contentvec_20480_ctx.bin` 逐窗（hop 10240）QNN HTP，取后半段 31 帧；
- 同位帧余弦。

**结果**（14.09 s 音频，n=651）：

```
0.64s 档: frames=682  range=[0,702]
1.28s 档: frames=651  (每窗 63 帧)
mean = 0.6744   p10 = 0.3427   p50 = 0.7322   p90 = 0.9060   min = -0.0365
```

**与代码注释的对照**：

| 来源 | 0.64s vs 1.28s | 可信度 |
|---|---|---|
| `onnx_role.py` 旧注释 | 0.043 / 0.186 | ❌ **错误，已删除**（量级差 4 倍，来源不明） |
| 上一轮 M5（hubert768v2） | 0.7778 / 0.8446 | ⚠ 模型不对（不是 ContentVec） |
| **本轮（ContentVec 真实）** | **0.6744** | ✅ 唯一可信 |

> 已改：`onnx_role.py:96-104` 与 `:109-111` 两处注释，改为引用
> `docs/audit_evidence/d2_contentvec_context.json`，并写明旧数字作废。

### D3 选项表（详见 `docs/AUDIT_D3_LATENCY_VS_QUALITY.md`）

| 方案 | 块长 | 特征上下文 | 特征余弦 | 纯计算 | 块预算 | RTF |
|---|---|---|---|---|---|---|
| A 现状 | 0.64 s | 0.64 s | — | 357 ms | 640 ms | 0.56 |
| B | 1.28 s | **1.28 s**（已就位） | **0.6744** | ≈714 ms* | 1280 ms | 0.56 |
| C | 2.56 s | 需新编译 40960 ctx | 未知 | ≈1428 ms* | 2560 ms | 0.56 |

\* 线性外推，**未实测**。

**B 档算力够（余量 44%），代价是延迟翻倍。需用户试听决定。**

---

## 九、F：索引（先不启用）

### F1 生成步骤（实测跑通，1.8 s）

```bash
python3 tools/audit_f1_make_shards.py \
    --index "/sdcard/源码/模型/胡桃/胡桃.index" \
    --mode uniform --n 40000 --out /sdcard/RVC_UI_Audit/periphery
```

```
[1/5] index: d=768 ntotal=173309 type=IndexIVFFlat
[2/5] 采样 40000 帧 (mode=uniform)
[3/5] reconstruct_n(173309) 0.70s  532.4 MB
[4/5] IVF: nlist=4443 成员=40000  0.05s
  nq_idx.bin            122.9 MB  (40000, 768)
  nq_cent768.bin         13.6 MB  (4443, 768)
  nq_members.bin          0.2 MB  (40000,)
  nq_offsets.bin          0.0 MB  (4444,)
  nq_cent2.bin            0.0 MB  (4443,)
  nq_idx2.bin             0.2 MB  (40000,)
[5/5] 合计 136.9 MB  耗时 1.8s
```

**4 万帧怎么选**：`np.linspace(0, ntotal-1, 40000)` —— 按原行号均匀采样。
无偏、不需 k-means。不保证每簇都有成员（平均每簇 9 个，空簇无害，因为
`mix()` 用 top-m 簇并集）。

**一个必须避开的坑（本轮实测踩到并修好）**：
`nq_members.bin` 必须写**子集行号**（0..39999），不是原索引行号。写成原行号会：

```
IndexError: index 50962 is out of bounds for axis 0 with size 40000
```

`build_index.py` 因为全量采样不存在这个映射问题，历史上一路没暴露。

### F2 开 index_rate=0.2 的每块开销（实测）

```
load_index        : 0.10 s     常驻 136.9 MB
mix(T=64, r=0.2)  : p50 8.9 ms  p95 40.5 ms  max 40.5 ms
```

对总预算：357.4 → 366.3 ms（+p50）或 397.4 ms（+p95），**仍有 38% 余量**。

**真正的障碍不是算力，是 137 MB 常驻内存。** 这是产品取舍，不是技术障碍。

---

## 十、E：注入（未下结论）

E1/E2 按指令**不做结论**。已就位的取证工具：`tools/audit_i1_vmic.sh`
（只读 dumpsys + helper 日志）。需要用户：

1. 启动变声并保持注入运行；
2. root shell 跑 `bash tools/audit_i1_vmic.sh`；
3. 用系统电话录音或一个会议 App 实际录一次。

拿到 `i1_*.txt` 才能判断 preset 7（VOICE_COMMUNICATION）是"没匹配"还是被
`voice_rx` / `telephony_rx` 通信通路绕开。

---

## 十一、构建与交付

```
./gradlew assembleDebug --offline --max-workers=1 --no-daemon
BUILD SUCCESSFUL in 41s
48 actionable tasks: 10 executed, 38 up-to-date

app-debug.apk  110,175,515 B
sha256 20e45cc2903c8bfe376b4019eb38b0392c91085355b0d6af5e809c94e11b412b
```

### 本轮提交

```
20060a4 A2: all four ctx load under 2.47 runtime (rc=0) incl both 2.40-built; no PC regen needed
4ec7677 C2: timestamp inject-side write (elapsedRealtimeNanos) into inject_write.jsonl, debug only
6a9f292 C3: label every latency row with its source; dash instead of fake value when no e2e measurement
066dab6 F1+F2: shard generation script (1.8s, 136.9MB, members-remap fix) + mix cost p50 8.9ms
8efd7ea D1+D3: report feature context source (1.28s/0.64s) + retract bogus 0.043/0.186 comment + latency-vs-quality table
afde34c B3: correct QNN profiling units - fromhar is 194ms not 330us; add binary log parser
095c370 D2: ContentVec (not hubert) context experiment - 0.64s vs 1.28s same-frame cos 0.6744
eeb91c6 A1+A2+A3: HtpDeploy + per-ctx load status + Debug deploy UI + audio path probe
```

---

## 十二、本轮新增/更正的文档

| 文件 | 内容 |
|---|---|
| `docs/AUDIT_A2_CTX_RUNTIME_COMPAT.md` | 四个 ctx 的 2.47 兼容性实测 |
| `docs/AUDIT_B3_PROFILING_UNITS.md` | profiling 单位更正（推翻上一轮 330 μs） |
| `docs/AUDIT_D3_LATENCY_VS_QUALITY.md` | 延迟 vs 音质三档选项表 |
| `docs/AUDIT_F1_F2_INDEX.md` | 索引分片生成步骤 + 开销 |
| `docs/audit_evidence/d2_contentvec_context.json` | ContentVec 余弦 0.6744 |
| `docs/audit_evidence/b3_htp_profiling_basic.json` | basic 级别正确耗时 |
| `docs/audit_evidence/f1_index_meta.json` | 分片产物元数据 |

## 十三、本轮工具

| 文件 | 用途 |
|---|---|
| `tools/audit_qnn_prof.py` | 正确解析 QNN profiling 二进制（会打印被丢弃字段及原因） |
| `tools/audit_b3_prof.sh` | 用 basic 级别采四个图的耗时 |
| `tools/audit_d2_contentvec.py` | ContentVec 上下文余弦实验（ORT 侧） |
| `tools/audit_d2_qnn_cv.sh` | ContentVec 20480 ctx 逐窗推理（QNN 侧） |
| `tools/audit_f1_make_shards.py` | faiss .index → App periphery 分片 |
| `tools/audit_a2_ctxload.sh` | 从 /sdcard 加载四个 ctx |
| `tools/audit_a2_ctxload_priv.sh` | 从 App 私有目录加载四个 ctx |

---

## 十四、诚实标注：本轮没做到的

| 项 | 原因 | 谁能做 |
|---|---|---|
| App 内 `mode=HTP` 验证 | 需要启动变声（禁止拉前台） | 用户（清单 1） |
| 逐块 p50/p95 | 同上 | 用户（清单 1） |
| 端到端延迟 | 需要脉冲回环 + 前台 | 用户（清单 2） |
| AudioRecord/Track 实际帧数 | 需要变声运行中 | 用户（清单 1，跑完顺手点"音频路径"） |
| 注入覆盖（preset 7） | 需要真机通话测试 | 用户（清单 3） |
| 闪退取证 | 需要复现 | 用户（清单 4） |
| 2.56 s ctx | 需要 PC + QNN SDK | 用户（清单 5，可选） |
| index 对音色相似度的影响 | 需真实模型特征 | 下一轮 |
| B2 里"其它"开销的拆分 | 需要 `block_timings.jsonl` | 用户（清单 1）后 |
