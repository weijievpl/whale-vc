# 推理后端路由现状核验

**任务性质：** 诊断，不改代码、不改推理算法、不改音频参数、不改模型架构。
**基线：** `main` @ `d1502d1bcb5ccb46a25f9ba74aafa36e3f562c75`（已 `git fetch gh` 后确认，与 `gh/main` 一致）。
**方法：** 只读代码审阅 + 仓库内已有证据核对。本文所有结论都标注为「代码事实」或「历史记录」，二者不混用。

> **修订（第 2 版）：** 第 1 版把「ctx 文件存在且加载成功」直接写成了「该阶段跑在 HTP」，这是错的。本版把 **ctx 加载状态** 与 **阶段实际执行后端** 严格分开，并修正了 ContentVec 的后端（它在 v239 已被强制切到 ORT CPU，第 1 版写错了）。真机实际路由仍待探针确认。

---

## 1. 生产路径调用链与默认设置

### 1.1 Kotlin 侧

| 位置 | 事实 |
| --- | --- |
| `RvcCore.kt:237-247` | `pyOnnxCreate(...)` 签名。默认值：`useQnn = true`、`f0Backend = "cpu"`、`blockSec = "0.64"`、`threads = 6`、`rmsMix = 0.75f` |
| `RvcCore.kt:256` | 通过 `set_f0_backend(f0Backend)` 把 F0 后端选择传进 Python（Android 不能可靠改 `System.getenv`） |
| `RvcCore.kt:265` | `onnx_role.create(dir, nativeLibDir, useQnn, threads, pitch, rmsMix, ...)` |
| `AppAudioPreview.kt:406` | App 内试听链路显式传 `useQnn = true` |
| `RvcCore.kt:371-379` | 离线转换入口，同样 `useQnn = true` |
| `HtpDeploy.kt:49,61-65` | ctx 部署目标目录 = `filesDir/models/`，并给出四个 ctx 的期望字节数 |
| `RoleManager.kt:130-131` | 引擎必需文件清单含 `models/hubert_mix_def_t4800.bin`、`models/rmvpe_fp32_64.bin.bin` |
| `RvcViewModel.kt:3436` | UI 从引擎状态串里解析 `ctx_ok=3/4 [...]` 用于展示 |

**结论（代码事实）：** 生产路径默认**请求** QNN（`useQnn = true`），但「请求 QNN」不等于「阶段在 HTP 上执行」——见第 2 节。F0 的默认后端是 CPU。

### 1.2 Python 侧

| 位置 | 事实 |
| --- | --- |
| `onnx_role.py:212-215` | `SOC_TO_HTP`：`sm8750→v79`、`sm8850→v81`、`sm8550→v73`、`sm8650→v75`、`sm8450/sm8475→v69` |
| `onnx_role.py:1070` | `soc` 缺省取 `RVC_SOC`，再缺省 `sm8750` |
| `onnx_role.py:1109-1123` | `_ctx_load()`：加载 ctx 并记录 `{ok, ms, err, sdk}`，异常记录后**抛出**，不吞 |
| `onnx_role.py:1127-1131` | fromhar HTP 守卫：仅当模型目录名含「胡桃」**或** ctx 文件存在时允许 gen 走 HTP |
| `onnx_role.py:1132-1166` | fromhar HTP 尝试；异常 → `gen_htp=False`，打印并落盘完整 traceback |
| `onnx_role.py:1168-1172` | 未走 HTP 时回落 `model_dir/hutao.onnx`（ORT） |
| `onnx_role.py:1175-1205` | hubert / rmvpe ctx 加载；任一失败 → `use_htp=False`，整体回落 ORT |
| `onnx_role.py:1208-1216` | 打印并落盘最终执行路径 `mode / gen_htp / use_htp / fromhar_ctx / 文件存在` |
| `onnx_role.py:1232-1251` | `use_htp=False` 时建 ORT 的 `hubert768v2.onnx` + `rmvpe.onnx`；`use_htp=True` 时仍建 `rmvpe.onnx`（F0 走 CPU） |
| `onnx_role.py:1254` | **`s_hub = None`（`use_htp` 为真时）** —— hubert ctx 即使加载成功也不会被调用 |
| `onnx_role.py:1257-1284` | **ContentVec 强制 ORT CPU**（v239）：`cv_htp = False`，用 `contentvec_10240.onnx`，`mode += ' + ContentVec(ORT-10240)'` |
| `onnx_role.py:1291-1305` | F0 运行时守卫：HTP F0 先与 CPU 做固定 220 Hz 对拍，超 8% Hz 或 20% 有声帧差 → 强制 CPU |
| `onnx_role.py:1636-1700` | `_f0()` 按 `f0_backend` 分派（HTP ctx / CPU onnx） |
| `onnx_role.py:2496,2637-2669` | `_F0_GUARD_REASON`：守卫结论文本 |
| `onnx_role.py:4394-4460` | `info()` 汇总状态串（含 `mode`、`f0_backend`、`feat`、`ctx_ok`） |
| `onnx_role.py:3567-3576` | 状态 JSON 输出 `ctx_ok` 与逐项 `ctx_detail{ok,ms,sdk,err}` |

---

## 2. 关键区分：ctx 已加载 ≠ 阶段在 HTP 上执行

这是本版最重要的修正。`ctx_ok=4/4` 只能证明**四个 ctx 文件都加载成功了**，不能证明任何阶段实际跑在 HTP 上。

| 阶段 | ctx 是否加载 | **实际执行后端（默认）** | 依据 |
| --- | --- | --- | --- |
| ContentVec 特征 | `hubert_mix_def_t4800.bin` 会被加载（若文件存在） | **ORT CPU**（`contentvec_10240.onnx`） | `onnx_role.py:1257-1284`：v238 真机 raw 对拍 cosine mean=0.7406 / p10=0.6234，远低于合格线 0.99，v239 起强制 CPU |
| F0 / RMVPE | `rmvpe_fp32_64.bin.bin` 会被加载（若文件存在） | **ORT CPU**（`rmvpe.onnx`） | `onnx_role.py:1237-1247`：默认 `cpu`；`1636-1640` 记录 HTP rmvpe 失真（CPU 119 Hz vs HTP 450~1010 Hz） |
| SineGen | 无 ctx | **ORT CPU**（`hutao_sgen_cpu.onnx`） | `onnx_role.py:1168-1172` 及 gen 段拆分注释 |
| fromhar（生成器） | `hutao_fromhar_fp32_ctx.bin` 会被加载 | **HTP**（唯一真正走 HTP 的阶段） | `onnx_role.py:1132-1166`；守卫要求胡桃目录或 ctx 存在 |

**由此得出两条容易误读的事实：**

1. **hubert ctx 加载成功但从不被调用**：`onnx_role.py:1254` 在 `use_htp` 为真时把 `s_hub` 置 `None`，`_hub()` 走 ContentVec 分支。状态串里的 `t_hub` 因此是 **ContentVec 的耗时**，不是 hubert 的（`onnx_role.py:1055-1058` 注释已明确）。
2. **rmvpe ctx 加载成功但默认不被调用**：F0 默认 `cpu`，ctx 只是被加载并计入 `ctx_ok`。

因此 `ctx_ok=4/4` 与「四段都在 HTP」完全是两件事；当前默认配置下，**只有 fromhar 一段真正在 HTP 上执行**。

### 2.1 fallback 描述（修正版）

| 触发条件 | 实际行为 | 可观察证据 |
| --- | --- | --- |
| fromhar ctx 缺失，或模型目录不含「胡桃」 | 不尝试 HTP，gen 直接用 ORT `hutao.onnx`；**不打任何原因日志** | `gen_htp=0`；`mode` 里无 `HTP(...gen...)` |
| fromhar ctx 存在但加载抛异常 | `gen_htp=False`，回落 ORT，**完整 traceback 落盘** | `rvc_py.log` 的「fromhar HTP 失败，回落 ORT」；`ctx_detail.fromhar{ok:false,err}` |
| hubert 或 rmvpe ctx 加载抛异常 | `use_htp=False`，**整体回落 ORT**（连 fromhar 一起回退） | `mode='ORT(CPU) 全部'`；`ctx_ok` 小于 4 |
| ctx 文件根本不存在 | 该 ctx 不进入 `ctx_status`，`ctx_ok` 分母变小（可能 0/0）；**静默** | `ctx_ok=0/0` 与「四个全缺」无法区分 |
| F0 显式请求 HTP 但 220 Hz 守卫不通过 | `f0_backend='cpu'`，`mode` 被替换成 `HTP(hub+gen)+ORT(f0)` | `[f0-guard]` 日志；`info()` 的 `f0_backend=CPU（原因）` |
| ContentVec 缺失 | 回落到 `hubert768v2.onnx`（ORT），特征空间偏差大 | `feat_name` 变为 `hubert(ORT)`；日志「警告: 未找到 ContentVec」 |

---

## 3. 证据来源与可信度分级

### 3.1 代码事实（本次核验，可复现）

- 第 1、2 节所有「默认 / 加载 / 实际执行 / 失败行为 / 观察点」均由源码直接读出，行号已给。
- ctx 部署目录与期望大小来自 `HtpDeploy.kt`，非推断。
- F0 默认 CPU 有**三重保障**：Kotlin 默认参数（`RvcCore.kt:243`）+ Python 默认值（`onnx_role.py:1237`）+ 运行时守卫（`1291-1305`）。
- ContentVec 走 ORT 有**单一硬编码点**：`onnx_role.py:1277` `self.cv_htp = False`，无运行时开关可切回 HTP。

### 3.2 历史记录（仓库注释/文档中的既往结论，本次**未重测**）

- `onnx_role.py:5-6`：HTP 共享件 hubert 9 ms / rmvpe 31 ms；ORT 路径 hubert 80 ms / rmvpe 48 ms。
- `onnx_role.py:1083`：fromhar 在 HTP 上 19~22 ms。
- `onnx_role.py:1262-1266`：ContentVec HTP vs ORT 的 cosine 0.7406 / p10 0.6234 / p50 0.7952。
- `onnx_role.py:1636-1640`：HTP rmvpe 失真对拍（CPU 119 Hz vs HTP 450~1010 Hz）。

以上都是**注释里记录的历史实测**，不是本次在 `d1502d1` 上复现的结果。

### 3.3 尚未验证（重要）

- **真机运行时的实际路由尚未确认**。本文所有「实际执行后端」都是从代码路径推导出来的，**没有一条来自当前 main 构建的真机 `mode` 串**。
- 未在真机确认 `info()` 输出的 `mode`、`f0_backend`、`feat`、`ctx_ok` 与本文推导一致。
- 未验证 `sm8750` 之外的 SoC 上 ctx 加载是否成功。
- 未验证「用户未部署 HTP 资产」时的真实运行表现（只有代码推断）。

---

## 4. 最小测试方案（需负责人批准设备操作）

仓库内已有现成探针，不需要新写工具：

1. **`AutoProbe.kt:32-63`**（`runQnnProbe`，DebugScreen 的「QNN探针」）：输出库存在性、模型目录、`OrtQnnProbe.sweep` 结果。
2. **`AutoProbe.kt:69+`**：真实麦克风端到端自检 `AudioRecord → onnx_role.push → AudioTrack`。
3. 创建引擎后读 `onnx_role.info()`，逐项核对：`mode`（含是否出现 `+ ContentVec(ORT-10240)`）、`f0_backend`（应为 `CPU`）、`feat`（应为 `contentvec_10240(ORT)`）、`ctx_ok=n/m`、`ctx_detail` 每项 ok/ms/err。

**判定标准：** 只有真机 `info()` 里同时出现 `f0_backend=CPU` 与 `feat=contentvec_10240(ORT)`、且 `gen_htp=1`，才能确认「只有 fromhar 在 HTP」。

**需要负责人批准的操作：** 安装 debug APK 到真机并运行上述探针（**会安装应用**）。
**本任务不做，也不把方案写成结果。**

---

## 5. 可观察性评估与最小改动建议（先等技术决策，不开发）

**结论：核心状态可观察，但存在「加载态」与「执行态」混同的固有盲区。**

`info()` + `rvc_py.log` + `rvc_status.json` 能回答大部分问题，`mode` 串里也带了 `+ ContentVec(ORT-10240)` 这类执行态后缀。问题在于 `ctx_ok` 这个最显眼的数字表达的是**加载态**，很容易被当成执行态引用（第 1 版就犯了这个错）。

建议（均为诊断可观测性，不改推理行为）：

1. **执行态显式化**：在状态串里补一段 `exec=` 摘要，例如 `exec=cv:ORT,f0:CPU,gen:fromhar@HTP,sgen:ORT`，让「实际在哪跑」不需要读者从 `mode` 字符串里反推。
2. **区分 0/0 与全缺**：`_ctx_load` 之外，把「因文件不存在而跳过」也登记为 `skipped/missing` 条目。
3. **gen 静默回落补日志**：`hutao_fromhar_fp32_ctx.bin` / `hutao_sgen_cpu.onnx` 不存在时，补一行跳过原因，避免只剩 `mode=HTP(hub+f0)+ORT(gen)` 无法判断成因。

---

## 6. 本次核验的边界

- 未安装 APK、未跑真机、未改动任何代码或配置；本版仅修正文档描述。
- 未逐行审计 `echidna_jni.cpp` / `rnnoise_jni.c` 与预编译 QNN/ORT 库，不声称原生层已验证。
- 未调整任何性能测试条件，未引用未标注来源的性能数字。
