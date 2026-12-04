# 推理后端路由现状核验

**任务性质：** 诊断，不改代码、不改推理算法、不改音频参数、不改模型架构。
**基线：** `main` @ `d1502d1bcb5ccb46a25f9ba74aafa36e3f562c75`（已 `git fetch gh` 后确认，与 `gh/main` 一致）。
**方法：** 只读代码审阅 + 仓库内已有证据核对。本文所有结论都标注为「代码事实」或「历史记录」，二者不混用。

---

## 1. 生产路径调用链与默认设置

### 1.1 Kotlin 侧

| 位置 | 事实 |
| --- | --- |
| `RvcCore.kt:237-247` | `pyOnnxCreate(...)` 签名。默认值：`useQnn = true`、`f0Backend = "cpu"`、`blockSec = "0.64"`、`threads = 6`、`rmsMix = 0.75f` |
| `RvcCore.kt:256` | 通过 `set_f0_backend(f0Backend)` 把 F0 后端选择传进 Python（注释说明：Android 不能可靠改 `System.getenv`） |
| `RvcCore.kt:265` | `onnx_role.create(dir, nativeLibDir, useQnn, threads, pitch, rmsMix, ...)` |
| `AppAudioPreview.kt:406` | App 内试听链路显式传 `useQnn = true` |
| `RvcCore.kt:371-379` | 离线转换入口，同样 `useQnn = true` |
| `HtpDeploy.kt:49,61-65` | ctx 部署目标目录 = `filesDir/models/`（即 `onnx_role` 的 `files_dir/models`）；并给出四个 ctx 的期望字节数 |
| `RoleManager.kt:130-131` | 引擎必需文件清单包含 `models/hubert_mix_def_t4800.bin`、`models/rmvpe_fp32_64.bin.bin` |
| `RvcViewModel.kt:3436` | UI 从引擎状态串里解析 `ctx_ok=3/4 [...]` 用于展示 |

**结论（代码事实）：** 生产路径默认请求 QNN，但 **F0 的默认后端是 CPU**，不是 HTP。

### 1.2 Python 侧

| 位置 | 事实 |
| --- | --- |
| `onnx_role.py:212-215` | `SOC_TO_HTP`：`sm8750→v79`、`sm8850→v81`、`sm8550→v73`、`sm8650→v75`、`sm8450/sm8475→v69` |
| `onnx_role.py:1070` | `soc` 缺省取环境变量 `RVC_SOC`，再缺省为 `sm8750` |
| `onnx_role.py:1109-1123` | `_ctx_load()`：加载每个 ctx 并记录 `{ok, ms, err, sdk}`，异常**不吞**，记录后抛出 |
| `onnx_role.py:1127-1131` | fromhar HTP 守卫：仅当模型目录名含「胡桃」**或** `hutao_fromhar_fp32_ctx.bin` 存在时允许 gen 走 HTP |
| `onnx_role.py:1132-1166` | fromhar HTP 尝试；异常 → `gen_htp=False`，打印并落盘完整 traceback |
| `onnx_role.py:1168-1172` | 未走 HTP 时回落到 `model_dir/hutao.onnx`（ORT） |
| `onnx_role.py:1175-1205` | hubert/rmvpe ctx 加载；任一失败 → `use_htp=False`，整体回落 ORT |
| `onnx_role.py:1208-1216` | 把最终执行路径 `mode / gen_htp / use_htp / fromhar_ctx / 文件存在` 打印并落盘 |
| `onnx_role.py:1237-1247` | `f0_backend` 默认 `cpu`；只有显式请求且合法值才可能是 `htp` |
| `onnx_role.py:1291-1305` | F0 运行时守卫：HTP F0 先与 CPU 做固定 220 Hz 对拍，超 8% Hz 或 20% 有声帧差 → 强制 CPU |
| `onnx_role.py:1636-1700` | `_f0()` 双路径实现（HTP ctx / CPU onnx），按 `f0_backend` 分派 |
| `onnx_role.py:2496,2637-2669` | `_F0_GUARD_REASON`：守卫结论文本（PASS / FAIL / ctx 不可用 / 异常） |
| `onnx_role.py:4394-4460` | `info()` 汇总状态串 |
| `onnx_role.py:3567-3576` | 状态 JSON 输出 `ctx_ok` 与逐项 `ctx_detail{ok,ms,sdk,err}` |

---

## 2. 后端判定表

| 阶段 | 默认后端 | 需要的 ctx / 文件 | 缺失或失败时的行为 | 运行时可观察证据 |
| --- | --- | --- | --- | --- |
| ContentVec（hubert） | **HTP**（gsv 共享件） | `models/hubert_mix_def_t4800.bin`（约 200.6 MB） | 文件缺失 → 静默跳过 HTP；加载异常 → `use_htp=False`，整体回落 ORT | `mode=` 串；`ctx_ok=n/m`；`rvc_py.log` 的「执行路径」行 |
| F0 / RMVPE | **CPU**（默认） | `models/rmvpe_fp32_64.bin.bin`（约 185 MB，仅 HTP 路径需要） | 默认就不走 HTP；若显式请求 HTP 且守卫失败 → 强制 CPU | `f0_backend=CPU（原因）`；`[f0-guard]` 日志行 |
| SineGen | **ORT CPU** | `models/hutao_sgen_cpu.onnx` | 无回落路径（HTP gen 与 ORT gen 共用此件）；缺失时创建失败 | `gen=xx(sgen=xx+htp=xx)` |
| fromhar（生成器 HTP 段） | **HTP，仅限胡桃** | `models/hutao_fromhar_fp32_ctx.bin`（约 60 MB） | 目录名不含「胡桃」且 ctx 缺失 → 直接走 ORT；加载异常 → 回落 `model_dir/hutao.onnx`，traceback 落盘 | `gen_htp=0/1`；`mode` 串；`ctx_detail` 里 `fromhar:FAIL/xxms` |

补充（代码事实）：`mode` 串只有四种形态——`HTP(hub+f0+gen) + ORT(sgen)`、`HTP(hub+f0) + ORT(gen)`、`HTP(hub+gen)+ORT(f0)`（守卫降级后替换而来）、以及全 ORT。

---

## 3. 证据来源与可信度分级

### 3.1 代码事实（本次核验，可复现）

- 上表所有「默认后端 / 失败行为 / 观察点」均由源码直接读出，行号已给。
- ctx 部署目录、期望大小来自 `HtpDeploy.kt`，不是推断。
- F0 默认 CPU 有**双重保障**：Kotlin 默认参数（`RvcCore.kt:243`）+ Python 默认值（`onnx_role.py:1237`）+ 运行时守卫（`:1291-1305`）。

### 3.2 历史记录（仓库注释/文档中的既往结论，本次**未重测**）

- `onnx_role.py:5-6` 注释：设备自带 QNN 共享件在 HTP 上 hubert 9 ms / rmvpe 31 ms；ORT 路径 hubert 80 ms / rmvpe 48 ms。→ **历史实测，未在本 commit 复现**。
- `onnx_role.py:1083` 注释：fromhar 在 HTP 上 19~22 ms。→ 同上。
- `onnx_role.py:1636-1640` 注释：HTP rmvpe 在真实男声同输入对拍中失真（CPU=119 Hz，HTP=450~1010 Hz），故默认固定 CPU。→ 这是 F0 默认 CPU 的**原因记录**，非本次复现。

### 3.3 尚未验证

- 未在真机确认当前 `main` 构建的实际 `mode` 串（未安装 APK）。
- 未验证 `sm8750` 之外的 SoC 上 ctx 加载是否成功。
- 未验证 ctx 缺失时（例如用户未部署 HTP 资产）的真实运行表现，只有代码推断。

---

## 4. 最小测试方案（需负责人批准设备操作）

仓库内已有现成探针，不需要新写工具：

1. **`AutoProbe.kt:32-63`**（`runQnnProbe`，DebugScreen 里的「QNN探针」）会输出库存在性、模型目录、`OrtQnnProbe.sweep` 结果。
2. **`AutoProbe.kt:69+`** 真实麦克风端到端自检：`AudioRecord → onnx_role.push → AudioTrack`。
3. 创建引擎后读取 `onnx_role.info()`，核对四件事：`mode`、`f0_backend`、`ctx_ok=n/m`、逐项 `ctx_detail` 的 ok/ms/err。

**需要负责人批准的操作：** 安装 debug APK 到真机并运行上述探针（**会安装应用**）。
**本任务不做，也不把方案写成结果。**

---

## 5. 可观察性评估与最小改动建议（先等技术决策，不开发）

**结论：核心状态是可观察的**，`info()` + `rvc_py.log` + `rvc_status.json` 已经能回答「现在到底走的哪条后端」。但存在三处盲区：

1. **缺文件不落记录**：`ctx_ok=0/0` 与「四个 ctx 全部缺失」在状态串里无法区分（`_ctx_load` 只在真正尝试加载时才登记）。建议：把「因文件不存在而跳过」也登记为一条 `skipped/missing` 条目。
2. **gen 静默回落**：当 `hutao_fromhar_fp32_ctx.bin` 或 `hutao_sgen_cpu.onnx` 不存在时，`if` 条件直接不成立，**不打印任何原因**，日志里只剩 `mode=HTP(hub+f0)+ORT(gen)`，看不出是「文件缺失」还是「加载失败」。建议：补一行「跳过原因」日志。
3. **守卫原因只在日志**：`_F0_GUARD_REASON` 已经进 `info()` 的 `_f0why`，但仅当 `f0_backend=='CPU'` 且 `use_htp` 为真时才展示；全 ORT 场景下显示为固定文本 `CPU fallback`，无法区分「本来就走 CPU」与「HTP 不可用而回落」。

以上三条都属诊断可观测性，不改推理行为。**按任务要求，本文只提出方案，未开发。**

---

## 6. 本次核验的边界

- 未安装 APK、未跑真机、未改动任何代码或配置。
- 未逐行审计 `echidna_jni.cpp` / `rnnoise_jni.c` 与预编译 QNN/ORT 库，不声称原生层已验证。
- 未调整任何性能测试条件，未引用未标注来源的性能数字。
