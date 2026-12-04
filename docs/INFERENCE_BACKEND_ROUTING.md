# 推理后端路由现状核验

**任务性质：** 诊断，不改推理算法、音频参数、模型架构。
**基线：** `main` @ `d1502d1bcb5ccb46a25f9ba74aafa36e3f562c75`（`git fetch gh` 后确认，与 `gh/main` 一致）。
**本文件所在分支：** `docs/backend-routing-audit`。
**可重复诊断：** `python3 tools/diag_backend_routing.py`（静态 AST 取证，不需要真机、不导入 onnx_role）。

> **修订记录**
> - 第 1 版：把「ctx 文件存在且加载成功」写成了「该阶段跑在 HTP」。错误。
> - 第 2 版：区分加载态与执行态，修正 ContentVec 后端（v239 起强制 ORT CPU）。
> - **第 3 版（本版）**：修正 `ctx_ok` 分母（最大 **3**，不是 4）；补充四种状态的分别判定；指出 hubert/RMVPE 加载失败时 `mode` 与实际执行路径**不一致**，并给出最小修复方案（**尚未实施**）。

---

## 1. 生产路径调用链与默认设置

### 1.1 Kotlin 侧

| 位置 | 事实 |
| --- | --- |
| `RvcCore.kt:237-247` | `pyOnnxCreate(...)` 默认 `useQnn = true`、`f0Backend = "cpu"`、`blockSec = "0.64"`、`threads = 6` |
| `RvcCore.kt:256` | `set_f0_backend(f0Backend)` 把 F0 后端传进 Python |
| `RvcCore.kt:265` | `onnx_role.create(dir, nativeLibDir, useQnn, threads, pitch, rmsMix, ...)` |
| `AppAudioPreview.kt:406` | App 内试听链路显式 `useQnn = true` |
| `HtpDeploy.kt:49,61-65` | ctx 部署到 `filesDir/models/`，并给出四个 ctx 的期望字节数 |
| `RoleManager.kt:130-131` | 引擎必需文件含 `hubert_mix_def_t4800.bin`、`rmvpe_fp32_64.bin.bin` |
| `RvcViewModel.kt:3436` | UI 解析状态串里的 `ctx_ok`。**该行注释举例写的是 `ctx_ok=3/4`，分母有误**（见 2.2） |

### 1.2 Python 侧

| 位置 | 事实 |
| --- | --- |
| `onnx_role.py:212-215` | `SOC_TO_HTP`：`sm8750→v79`、`sm8850→v81`、`sm8550→v73`、`sm8650→v75`、`sm8450/sm8475→v69` |
| `onnx_role.py:1070` | `soc` 缺省取 `RVC_SOC`，再缺省 `sm8750` |
| `onnx_role.py:1104-1123` | `_ctx_load()`：加载 ctx 并记 `{ok, ms, err, sdk}`；异常**记录后抛出** |
| `onnx_role.py:1146` | `_ctx_load(..., 'hutao_fromhar')` |
| `onnx_role.py:1191` | `_ctx_load(..., 'hubert_mix_def_t4800')` |
| `onnx_role.py:1193` | `_ctx_load(..., 'rmvpe_fp32_64')` |
| `onnx_role.py:1127-1131` | fromhar HTP 守卫：模型目录名含「胡桃」**或** ctx 文件存在 |
| `onnx_role.py:1132-1166` | fromhar HTP 尝试；异常 → `gen_htp=False`，完整 traceback 落盘 |
| `onnx_role.py:1168-1172` | 未走 HTP 时回落 `model_dir/hutao.onnx` |
| `onnx_role.py:1175-1205` | hubert / rmvpe ctx 加载；失败 → `gsv=None`、`use_htp=False`（**不重置 `gen_htp`**） |
| `onnx_role.py:1254` | `use_htp` 为真时 `s_hub=None` —— hubert ctx 加载成功也不会被调用 |
| `onnx_role.py:1257-1284` | ContentVec 强制 ORT CPU（v239）：`cv_htp=False`，用 `contentvec_10240.onnx` |
| `onnx_role.py:1233-1237` | `use_htp=False` 时 `mode='ORT(CPU) 全部'`、`f0_backend='cpu'` |
| `onnx_role.py:1291-1305` | F0 运行时守卫：HTP F0 与 CPU 做 220 Hz 对拍，超阈值强制 CPU |
| `onnx_role.py:2124,2158` | gen 执行只看 `gen_htp` 与 `gen_ctx`，**不看 `use_htp`** |
| `onnx_role.py:4394-4460` | `info()` 状态串（`mode`、`f0_backend`、`feat`、`ctx_ok`） |
| `onnx_role.py:3567-3576` | 状态 JSON 的 `ctx_ok` 与 `ctx_detail` |

---

## 2. 三种状态必须分开：尝试加载 / 加载成功 / 实际执行

### 2.1 ctx 加载态 ≠ 执行态

| 阶段 | ctx 是否**被尝试加载** | 是否**加载成功** | **实际执行后端（默认）** |
| --- | --- | --- | --- |
| ContentVec 特征 | hubert ctx 会尝试 | 通常成功 | **ORT CPU**（`contentvec_10240.onnx`） |
| F0 / RMVPE | rmvpe ctx 会尝试 | 通常成功 | **ORT CPU**（`rmvpe.onnx`） |
| SineGen | 无 ctx | — | **ORT CPU**（`hutao_sgen_cpu.onnx`） |
| fromhar | fromhar ctx 会尝试 | 通常成功 | **HTP**（唯一真正在 HTP 上执行的阶段） |

两条容易误读的事实：

1. **hubert ctx 加载成功但从不被调用**：`onnx_role.py:1254` 在 `use_htp` 为真时把 `s_hub` 置 `None`，`_hub()` 走 ContentVec 分支。状态串里的 `t_hub` 是 ContentVec 的耗时（`onnx_role.py:1055-1058` 注释已说明）。
2. **rmvpe ctx 加载成功但默认不被调用**：F0 默认 `cpu`，ctx 只被加载并计入 `ctx_ok`。

### 2.2 `ctx_ok` 的分母是 3，不是 4

`ctx_status` 只由 `_ctx_load()` 写入，而 `_ctx_load()` 全文**只有 3 个调用点**（1146 / 1191 / 1193，分别对应 fromhar / hubert / rmvpe）。因此：

- `ctx_ok` 分母最大 **3**，永远不会出现 `4/4`。
- 第 1、2 版文档写的 `4/4` 是错的；`RvcViewModel.kt:3436` 注释里的 `ctx_ok=3/4` 例子同样是错的（分母写成了 4）。
- 未部署时该 ctx 根本不进 `ctx_status`，分母会变小（可能 `0/0`），**`0/0` 与「全部缺失」在状态串里无法区分**。

验证方式（可重复）：

```
$ python3 tools/diag_backend_routing.py
[1] _ctx_load 调用点（决定 ctx_ok 的分母）
    line 1146  graph=hutao_fromhar
    line 1191  graph=hubert_mix_def_t4800
    line 1193  graph=rmvpe_fp32_64
    → ctx_ok 分母最大 = 3（不是 4）
```

### 2.3 四种状态的分别判定

| 状态 | ctx 尝试加载 | 加载结果 | 实际执行 | `mode` 串 | 用户可见后果 |
| --- | --- | --- | --- | --- | --- |
| **A. ctx 未部署** | 否（文件不存在，直接跳过） | 无记录 | 全 ORT | `ORT(CPU) 全部 + ContentVec(ORT-10240)` | `ctx_ok=0/0`；无任何「为什么没走 HTP」的日志 |
| **B. fromhar 加载失败** | 是 | 失败（记 err + traceback） | ContentVec/F0/SineGen ORT，gen 回落 ORT `hutao.onnx` | `HTP(hub+f0) + ORT(gen)` 或全 ORT | `ctx_detail.fromhar{ok:false}`；`gen_htp=0` |
| **C. hubert / RMVPE 加载失败** | 是 | 失败 | ContentVec/F0/SineGen 走 ORT，**gen 仍走 fromhar HTP** | **`ORT(CPU) 全部`（与实际不符）** | 见 2.4 |
| **D. F0 guard 失败** | 是 | 成功 | F0 强制 CPU，其余不变 | `HTP(hub+gen)+ORT(f0) + ...` | `[f0-guard]` 日志；`f0_backend=CPU（原因）` |

### 2.4 状态 C 的 `mode` 与实际执行不一致（已确认）

`onnx_role.py:1199-1204` 的异常处理只重置 `gsv` 与 `use_htp`：

```python
except Exception as e:
    if verbose: print("[onnxrole] gsv HTP 失败，回落 ORT: %s" % e, flush=True)
    self.gsv = None
    self.use_htp = False
```

但 gen 的执行路径（`onnx_role.py:2124` 判 `self.gen_htp`、`:2158` 取 `self.gen_ctx`）**完全不看 `use_htp` 和 `gsv`**。而 `gen_htp` 在 fromhar 加载成功时已被置 `True`，`gen_ctx` 仍持有那个 gs 实例（`self.gsv = None` 只是解除一个引用，对象仍被 `gen_ctx` 引用而存活）。

于是 `onnx_role.py:1233-1237` 把 `mode` 写成 `'ORT(CPU) 全部'`，实际却仍有 fromhar 在 HTP 上跑。

**影响：** `mode` 是给人和 UI 看的执行路径证据（`onnx_role.py:1206-1212` 注释明确说它就是为了避免误读）。状态 C 下它会给出错误结论。不改变音频结果，属于诊断可信度问题。

**本版未改产品代码**，见第 5 节方案。

---

## 3. 证据来源与可信度分级

### 3.1 代码事实（本次核验，可复现）

- 第 1、2 节全部结论由源码读出，行号已给；`ctx_ok` 分母与状态 C 的不一致由 `tools/diag_backend_routing.py` 静态取证确认。
- F0 默认 CPU 有三重保障：`RvcCore.kt:243`、`onnx_role.py:1237`、运行时守卫 `1291-1305`。
- ContentVec 走 ORT 有单一硬编码点：`onnx_role.py:1277` `self.cv_htp = False`，无运行时开关。

### 3.2 历史记录（仓库注释里的既往实测，本次未重测）

- `onnx_role.py:5-6`：HTP 共享件 hubert 9 ms / rmvpe 31 ms；ORT 路径 hubert 80 ms / rmvpe 48 ms。
- `onnx_role.py:1083`：fromhar 在 HTP 上 19~22 ms。
- `onnx_role.py:1262-1266`：ContentVec HTP vs ORT 的 cosine 0.7406 / p10 0.6234 / p50 0.7952。
- `onnx_role.py:1636-1640`：HTP rmvpe 失真对拍（CPU 119 Hz vs HTP 450~1010 Hz）。

### 3.3 尚未验证

- **真机运行时路由未确认**：所有「实际执行后端」均由代码路径推导，没有一条来自当前 main 构建的真机 `mode` 串。
- 未验证状态 C 在真机上是否真的可达（取决于 hubert/rmvpe ctx 是否会加载失败）。
- 未验证 `sm8750` 之外 SoC 的 ctx 加载。
- **JVM 测试：NOT RUN**（本次只改文档与新增只读诊断脚本，未改动任何被测代码路径；如需回归证据请另行批准执行构建）。

---

## 4. 最小测试方案（需负责人批准设备操作）

1. **`AutoProbe.kt:32-63`**（DebugScreen「QNN探针」）：库存在性、模型目录、`OrtQnnProbe.sweep`。
2. **`AutoProbe.kt:69+`**：麦克风端到端自检。
3. 创建引擎后读 `onnx_role.info()`，核对：`mode`（是否出现 `+ ContentVec(ORT-10240)`）、`f0_backend`（应为 `CPU`）、`feat`（应为 `contentvec_10240(ORT)`）、`ctx_ok=n/3`、`ctx_detail`。

**需要负责人批准：** 安装 debug APK 到真机运行探针（会安装应用）。**本任务未执行。**

---

## 5. 拟修改方案（尚未实施，等决策）

### 5.1 产品代码最小修复（针对 2.4）

**范围：** 仅 `onnx_role.py` 的 hubert/rmvpe 异常分支与其后的 `mode` 赋值，约 3~6 行。

**做法：** 状态 C 下，若 `gen_htp` 仍为真，则把 `mode` 写成反映真实执行路径的字符串（例如 `ORT(hub+f0) + HTP(fromhar) + ORT(sgen)`），而不是 `ORT(CPU) 全部`；或在 `info()` 里增加 `exec=` 摘要，避免依赖 `mode` 反推。

**不改：** 不重置 `gen_htp`（那会改变音频行为），不调整任何后端选择、阈值、参数。

**回滚方式：** 单文件单提交，`git revert <sha>` 即可；无状态迁移、无数据格式变化。

### 5.2 文档修正（本版已做）

- `ctx_ok` 分母改为 3，并说明 `0/0` 的歧义。
- 补齐四种状态的分别判定。
- 标注状态 C 的 `mode` 不一致。
- 标注真机路由未验证、JVM 测试 NOT RUN。

---

## 6. 本次核验的边界

- 未安装 APK、未跑真机、未改动产品代码（仅文档 + 只读诊断脚本）。
- 未逐行审计 `echidna_jni.cpp` / `rnnoise_jni.c` 与预编译 QNN/ORT 库。
- 未调整任何性能测试条件，未引用未标注来源的性能数字。
