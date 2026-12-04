# 推理后端路由现状核验

**任务性质：** 文档修正 + 只读静态诊断。不改推理行为、不改音频参数、不改模型架构。
**基线：** `main` @ `d1502d1bcb5ccb46a25f9ba74aafa36e3f562c75`（`git fetch gh` 后确认，与 `gh/main` 一致）。
**对应 Issue：** #1 · Clarify backend-routing diagnostics and fallback documentation
**可重复诊断：** `python3 tools/diag_backend_routing.py`（AST 静态取证）、`--selftest`（fixture 自检）、`--json`

> **范围声明（贯穿全文）：** 本文所有「实际执行后端」均为**源码路径推导**。除标注为「历史实测」的注释外，没有任何一条来自当前 commit 的真机观测。**静态路径成立 ≠ 设备上必然执行。**

---

## 1. 生产路径调用链与默认设置

### 1.1 Kotlin 侧

| 位置 | 事实 |
| --- | --- |
| `RvcCore.kt:237-247` | `pyOnnxCreate(...)` 默认 `useQnn = true`、`f0Backend = "cpu"`、`blockSec = "0.64"`、`threads = 6` |
| `RvcCore.kt:256` | `set_f0_backend(f0Backend)` 把 F0 后端传进 Python |
| `RvcCore.kt:265` | `onnx_role.create(dir, nativeLibDir, useQnn, threads, pitch, rmsMix, ...)` |
| `AppAudioPreview.kt:406` | App 内试听链路显式 `useQnn = true` |
| `HtpDeploy.kt:49,61-70` | ctx 部署到 `filesDir/models/`，含四个 ctx 的期望字节数 |
| `RoleManager.kt:130-131` | 引擎必需文件含 `hubert_mix_def_t4800.bin`、`rmvpe_fp32_64.bin.bin` |
| `RvcViewModel.kt:3436` | UI 解析状态串的 `ctx_ok`。**该行注释举例 `ctx_ok=3/4` 的分母有误**，见 §2.2 |

### 1.2 Python 侧

| 位置 | 事实 |
| --- | --- |
| `onnx_role.py:212-215` | `SOC_TO_HTP`：`sm8750→v79`、`sm8850→v81`、`sm8550→v73`、`sm8650→v75`、`sm8450/sm8475→v69` |
| `onnx_role.py:1070` | `soc` 缺省取 `RVC_SOC`，再缺省 `sm8750` |
| `onnx_role.py:1104-1123` | `_ctx_load()`：加载并记 `{ok, ms, err, sdk}`；异常**记录后抛出** |
| `onnx_role.py:1146` | `_ctx_load(..., 'hutao_fromhar')` |
| `onnx_role.py:1191` | `_ctx_load(..., 'hubert_mix_def_t4800')` |
| `onnx_role.py:1193` | `_ctx_load(..., 'rmvpe_fp32_64')` |
| `onnx_role.py:1208-1212` | 启动期 `_diag` 日志：`执行路径 = <mode> \| gen_htp= \| use_htp= \| fromhar_ctx= \| 文件存在=` |
| `onnx_role.py:1236` | `use_htp=False` 时 `mode = 'ORT(CPU) 全部'` |
| `onnx_role.py:1254` | `use_htp` 为真时 `s_hub = None` |
| `onnx_role.py:1257-1284` | ContentVec 强制 ORT CPU（v239）：`cv_htp=False`，用 `contentvec_10240.onnx` |
| `onnx_role.py:1291-1305` | F0 运行时守卫：HTP F0 与 CPU 做 220 Hz 对拍，超阈值强制 CPU |
| `onnx_role.py:2124,2158` | gen 执行只判 `gen_htp`、只取 `gen_ctx`，**不看 `use_htp`/`gsv`** |
| `onnx_role.py:4394-4452` | `info()` 状态串 |

---

## 2. 三种状态必须分开

### 2.1 尝试加载 / 加载成功 / 实际执行

| 阶段 | 是否**被尝试加载** | 是否**加载成功** | **实际执行后端（默认路径）** |
| --- | --- | --- | --- |
| ContentVec 特征 | hubert ctx 会尝试 | 通常成功 | **ORT CPU**（`contentvec_10240.onnx`，`cv_htp=False` 硬编码） |
| F0 / RMVPE | rmvpe ctx 会尝试 | 通常成功 | **ORT CPU**（`rmvpe.onnx`） |
| SineGen | 无 ctx | — | **ORT CPU**（`hutao_sgen_cpu.onnx`） |
| fromhar | fromhar ctx 会尝试 | 通常成功 | **HTP**（默认路径下唯一在 HTP 上执行的阶段） |

两条易误读事实：

1. **hubert ctx 加载成功但默认不被调用**：`onnx_role.py:1254` 在 `use_htp` 为真时把 `s_hub` 置 `None`，`_hub()` 走 ContentVec 分支；状态串里的 `t_hub` 实为 ContentVec 耗时（`onnx_role.py:1055-1058` 注释已说明）。
2. **rmvpe ctx 加载成功但默认不被调用**：F0 默认 `cpu`，ctx 仅被加载并计入 `ctx_ok`。

### 2.2 `ctx_ok` 分母是 3

`ctx_status` 只由 `_ctx_load()` 写入，而它全文**只有 3 个调用点**（1146 / 1191 / 1193）。因此：

- 分母最大 **3**，`ctx_ok=4/4` 不可能出现。
- 未部署的 ctx **根本不进 `ctx_status`**，分母随之变小（可能 `0/0`）。
- **`0/0` 与「四个都缺失」在状态串里无法区分**——这是已知歧义，未修。
- `RvcViewModel.kt:3436` 注释里的 `3/4` 例子分母同样错误。

### 2.3 ContentVec 缺失时的两条分支

ContentVec 文件找不到时（`onnx_role.py:1287-1289` 的 `if not self.use_cv` 分支只打印警告），特征提取按 `use_htp` 分岔（`_hub()`）：

| 条件 | 走哪条 | 证据 |
| --- | --- | --- |
| `use_cv` 为真且非 `cv_htp` | ORT ContentVec（`s_cv`） | `onnx_role.py:1405` |
| `use_htp` 为真 | **HuBERT HTP**（gsv，`hubert_mix_def_t4800`） | `onnx_role.py:1551-1568` |
| 否则 | **HuBERT ORT**（`s_hub`，`hubert768v2.onnx`） | `onnx_role.py:1570-1571` |

即：ContentVec 缺失**不等于**一定回落 ORT——若 HTP 可用，会走 HuBERT HTP，特征空间与 ContentVec 不同（`onnx_role.py:1251` 记录余弦仅 0.0169）。

**已知标签缺陷（只记录，未修）：** `feat_name` 只在两处赋值——初始化时写死 `'hubert(ORT)'`（`onnx_role.py:1060`），仅在 ContentVec 加载成功时改写为 `'contentvec_10240(ORT)'`（`onnx_role.py:1279`）。因此当 ContentVec 缺失、而 `use_htp` 为真、实际走的是 **HuBERT HTP**（`onnx_role.py:1551-1568`）时，`feat_name` 仍显示 `'hubert(ORT)'`，**把 HTP 误标成 ORT**。`info()` 里的 `feat=` 字段因此不可单独作为特征后端证据。

### 2.4 fromhar 上 HTP 的全部门控

`onnx_role.py:1132` 一个 `if` 里串了四个条件，缺一不可：

| 门控 | 代码 | 说明 |
| --- | --- | --- |
| 1. `use_qnn` | `onnx_role.py:1132` | Kotlin 默认 `true`（`RvcCore.kt:238`） |
| 2. 角色名或 ctx 守卫 | `onnx_role.py:1129-1131` `_gen_htp_allowed` | 模型目录名含「胡桃」**或** `hutao_fromhar_fp32_ctx.bin` 存在 |
| 3. ctx 文件存在 | `onnx_role.py:1132` `os.path.isfile(gen_ctx_path)` | `files_dir/models/hutao_fromhar_fp32_ctx.bin` |
| 4. sgen 文件存在 | `onnx_role.py:1132` `os.path.isfile(gen_sgen_path)` | `files_dir/models/hutao_sgen_cpu.onnx`（SineGen 始终 ORT，但文件缺失会连带关闭整条 HTP gen） |
| 附加开关 | `onnx_role.py:1131,2541,2563-2564` `_GEN_HTP_OVERRIDE` | `None`=按守卫；`False`=强制 gen 走 ORT（诊断用） |

四个门控任一不满足 → **直接跳过 HTP，不打任何原因日志**（`gen_htp` 保持 `False`）。

**这里要区分两件事**，很容易混为一谈：

- **「缺文件没有原因归因」**：文件不存在时，代码只是让 `if` 条件不成立，不打印任何说明，所以事后无法从日志判断「是因为缺 ctx」还是「因为缺 sgen」还是「因为角色名不含胡桃」。
- **「整个过程没有诊断信息」**：不成立。引擎创建期仍会打印 `_diag` 行（`onnx_role.py:1208-1212`），`ctx_status` 也会记录被尝试加载的那些 ctx。**有诊断，但缺归因**。

---

## 3. 五种状态的分别判定

| 状态 | ctx 尝试加载 | 加载结果 | 实际执行（默认路径） | `mode` 串 | 可观察证据 |
| --- | --- | --- | --- | --- | --- |
| **A. ctx 未部署** | 否（文件不存在直接跳过） | 无登记 | 全 ORT | `ORT(CPU) 全部 + ContentVec(ORT-10240)` | `ctx_ok=0/0`；`_diag` 行里有 fromhar ctx 的**文件存在性**与 `gen_htp=False`，但**没有说明具体为何跳过 HTP**（缺 ctx / 缺 sgen / 角色名不符，三者不可区分） |
| **B. fromhar 加载失败** | 是 | 失败（记 err + traceback） | ContentVec/F0/SineGen ORT，gen 回落 `hutao.onnx` | `HTP(hub+f0) + ORT(gen)` 或全 ORT | `ctx_detail.fromhar{ok:false}`；`gen_htp=False`；`[onnxrole] fromhar HTP 失败，回落 ORT` |
| **C. hubert / RMVPE 加载失败** | 是 | 失败 | ContentVec/F0/SineGen ORT，**gen 仍按 `gen_htp`/`gen_ctx` 走 fromhar HTP** | **`ORT(CPU) 全部`（与执行态不符）** | 见 §4.1 |
| **D. sgen 会话创建失败** | 是（fromhar 已加载成功） | **fromhar 记 `ok=True`**，sgen 抛异常 | gen 整体回落 ORT | 取决于后续分支 | **`ctx_ok` 把 fromhar 计为成功，但 gen 实际没走 HTP**，见 §4.2 |
| **E. F0 guard 失败** | 是 | 成功 | F0 强制 CPU，其余不变 | `HTP(hub+gen)+ORT(f0) ...` | `[f0-guard]` 日志；`f0_backend=CPU（原因）` |

---

## 4. 状态 C：Python 侧标志与实际执行

### 4.1 已知（代码事实）

`onnx_role.py:1199-1204`：

```python
except Exception as e:
    if verbose:
        print("[onnxrole] gsv HTP 失败，回落 ORT: %s" % e, flush=True)
    self.gsv = None
    self.use_htp = False
```

- 只重置 `gsv`、`use_htp`；**`gen_htp` 与 `gen_ctx` 不动**。
- gen 执行路径（`onnx_role.py:2124` 判 `gen_htp`、`:2158` 取 `gen_ctx`）不读 `use_htp`/`gsv`。
- `self.gsv = None` 只是解除一个 Python 引用；`gen_ctx` 仍持有该对象，**Python 层对象不会被回收**。
- 随后 `onnx_role.py:1236` 把 `mode` 写成 `'ORT(CPU) 全部'`。

**因此：`mode` 在此状态下会声称「全部 ORT」，而 Python 侧的生成器分支仍指向 fromhar HTP。**

### 4.2 sgen 会话创建失败：ctx 记录与最终回退不一致

`onnx_role.py:1146-1151` 的执行顺序是：

```python
_ctx_load(gs, gen_ctx_path, 'hutao_fromhar')   # ① 先登记 ctx 成功
self.gen_ctx = gs
self._gen_ctx_path = gen_ctx_path
self.gen_htp = True
self.s_sgen = self.o.session(gen_sgen_path, threads)   # ② 再建 sgen 会话
```

`s_sgen` 的创建在同一 `try` 内、且**在 `_ctx_load` 之后**。若第 ② 步抛异常，异常处理器（`onnx_role.py:1152-1156`）会把 `gen_htp=False`、`gen_ctx=None`、`s_sgen=None`，但 **`ctx_status['hutao_fromhar']` 已被登记为 `ok=True`，不会回滚**。

结果：`ctx_ok` 会把这个 ctx 算作成功，而生成器实际上已经回落到 ORT。**`ctx_ok` 的分母与分子都不反映最终的 gen 路由。**

这与 §4.1 的状态 C 是两类不同的不一致：

| 维度 | 状态 C（hubert/rmvpe 失败） | 状态 D（sgen 失败） |
| --- | --- | --- |
| `ctx_ok` 是否反映真实 | 是（记 FAIL） | **否**（fromhar 记 OK，但 gen 已回落） |
| `gen_htp` | 仍为 `True` | 被置 `False` |
| `mode` 是否与执行态一致 | 不一致（称全 ORT） | 取决于后续分支，未逐一验证 |

### 4.3 未知（不得当作事实）

- **原生层（gsv/QNN）对象在 `gsv=None` 之后的真实存活状态未验证。** Python 引用还在，不代表 HTP 图仍可 `run()`，也不代表 QNN 上下文没被释放。
- 该状态在真机上**是否可达**未验证（取决于 hubert/rmvpe ctx 是否真的会初始化失败）。
- 因此：**不能断言「设备上一定还在 HTP 上跑」**，只能说「Python 路径没有切换，`mode` 与实际路径可能不一致」。

### 4.4 `mode` 字符串本身的脆弱点

- `.replace()` 是**字面量匹配**：`onnx_role.py:1248` 与 `:1299` 都把 `'HTP(hub+f0+gen)'` 替换成 `'HTP(hub+gen)+ORT(f0)'`。若当前 `mode` 是 `'HTP(hub+f0) + ORT(gen)'`（`gen_htp=False` 时的写法，`onnx_role.py:1197-1198`），**该替换是空操作**，`mode` 不会体现 F0 已降到 CPU。
- 状态 C 下 `mode` 被整体覆盖成 `'ORT(CPU) 全部'`，原串丢失。
- 结论：**`mode` 不能当作唯一执行态证据**；需要结合 `_diag` 日志的 `gen_htp=`、`use_htp=` 以及 `info()` 的 `f0_backend`、`feat` 一起读。

---

## 5. 观测手段的正确用法

### 5.1 `info()` 里有什么、没有什么

`info()`（`onnx_role.py:4394-4452`）包含：`mode`、`f0_backend`（含原因）、`feat`、`ctx_src`、`init`、逐段耗时（`hub/f0/gen(sgen+htp)`）、`ctx_ok=n/m`、`ctx_detail` 摘要、`gate`、`audio_err`。

**`info()` 中没有 `gen_htp`。** 想确认生成器到底走没走 HTP，只能看启动期 `_diag` 日志（`onnx_role.py:1208-1212`）或 `rvc_py.log` 里的「执行路径 = … | gen_htp=…」。

两条读取时的注意事项：

1. **`gen_htp` 打印的是 Python 布尔值 `True` / `False`**（`%s` 格式化），不是 `0/1`。日志里写成 `gen_htp=1` 的记录与当前代码不符，应以 `gen_htp=True` 为准。
2. **`_diag` 是引擎创建期间的一次快照，不是最终态。** 它打印于 `onnx_role.py:1208-1212`，而 `mode` 的后续改写发生在更后面：`onnx_role.py:1236`（`use_htp=False` 时覆盖成 `'ORT(CPU) 全部'`）、`onnx_role.py:1278`（追加 `+ ContentVec(ORT-10240)`）。因此 `_diag` 里的 `mode` 可能是初始值 `'unknown'` 或中间值，**不能当作最终执行路径**；`gen_htp`/`use_htp` 两个布尔字段在同一快照里同样只代表那一刻。

### 5.2 `ctx_ok` / `ctx_detail` 的可见粒度

| 渠道 | 提供什么 | 局限 |
| --- | --- | --- |
| `info()`（`onnx_role.py:4419-4422`） | 只有摘要 `_ctx_brief`：`名称:OK/耗时ms` 或 `名称:FAIL/耗时ms` | **不含 `err`、`sdk` 字段**；无法看到失败原因 |
| 离线状态 JSON（`onnx_role.py:3570-3572`） | 完整 `ctx_detail`：`{ok, ms, sdk, err}` | 只在离线采样流程里产出，不是实时路径 |
| `rvc_py.log` | `_ctx_load` 抛出的异常文本 + `_diag` 行 | 只保留尾部，可能被冲掉 |

结论：要拿到某个 ctx 的**完整失败原因**，必须看日志或离线 JSON；`info()` 只能告诉你是哪个 ctx 挂了、挂了多久。

### 5.3 现有探针的能力边界

- `AutoProbe.kt:32-63`（DebugScreen「QNN探针」）：输出运行库存在性、模型目录、`OrtQnnProbe.sweep` 结果。
- `AutoProbe.kt:69+`：麦克风端到端自检。
- 两者**都只观察当前已部署状态**：ctx 在就报 OK，不在就报缺失。**不会自动构造 fallback 矩阵**（不会伪造 ctx 缺失、不会注入加载失败）。
- 要复现状态 B/C，必须人为制造条件（临时改名/移走 ctx 文件），那属于**设备操作**，需负责人批准，本任务未做。

### 5.4 最小真机验证步骤（未执行）

1. 安装 debug APK（**需批准**）。
2. 创建引擎后读启动日志的 `执行路径` 行，核对 `gen_htp`。
3. 读 `info()`，核对 `f0_backend=CPU`、`feat=contentvec_10240(ORT)`、`ctx_ok=n/3`。
4. 若要复现 fallback：移走单个 ctx 文件后重启引擎，记录 `ctx_detail` 与 `mode`——**该步骤会改动设备文件，需单独批准**。

---

## 6. 静态诊断工具的定位

`tools/diag_backend_routing.py` 是 **AST 静态结构取证**，不是运行时模拟：

| 能做 | 不能做 |
| --- | --- |
| 统计 `_ctx_load()` 调用点与 graph 名 | 证明某分支在设备上必然发生 |
| 找出「重置了 gsv/use_htp 但没重置 gen_htp」的异常处理器 | 观察原生层对象存活状态 |
| 找出 `mode.replace()` 的字面量改写点 | 验证 QNN/ORT 会话是否真的能跑 |
| 用 fixture 自检检测规则本身是否可靠 | 替代真机或单元测试 |

`--selftest` 用 5 个固定源码 fixture 检验检测逻辑（三调用点、四调用点、部分回退、完全回退、`mode.replace` 识别）。

**自测的能力边界（必须一起读）：**

- `--selftest` 是**诊断器自身的 fixture 自测**，检验的是「解析规则能否按预期识别那几种写法」（例如「4 个调用点 → 报 4，不写死 3」）。
- 它**不是产品路由测试**：不执行 `onnx_role`、不创建会话、不证明任何 fallback 分支在设备上可达。
- fixture 是手写的最小 AST 片段，不含真实控制流、异常来源和原生调用。
- 因此 `--selftest` 全绿只说明「工具没写错」，**不能**作为「产品后端路由正确」的证据。

**结论钉到 revision：** 脚本在报告头部输出 `仓库 revision`（`git rev-parse HEAD`）与被测源码的 `sha256` 前 16 位；`--json` 里是完整字段 `repo_revision` 与 `source_sha256`。**引用结论时必须连同这两个值一起引用**——否则不同 checkout 上的结果会被混用，而 `onnx_role.py` 的 sha256 一旦变化，本文所有行号都会漂移。

---

## 7. 证据分级

### 7.1 代码事实（可复现）

本文 §1–§5 的结构性结论均由源码读出，行号已给；§2.2、§4.1、§4.3 由 `tools/diag_backend_routing.py` 静态取证复核。

### 7.2 历史记录（仓库注释里的既往实测，本次未重测）

- `onnx_role.py:5-6`：HTP 共享件 hubert 9 ms / rmvpe 31 ms；ORT hubert 80 ms / rmvpe 48 ms。
- `onnx_role.py:1083`：fromhar 在 HTP 上 19~22 ms。
- `onnx_role.py:1262-1266`：ContentVec HTP vs ORT 的 cosine 0.7406 / p10 0.6234 / p50 0.7952。
- `onnx_role.py:1636-1640`：HTP rmvpe 失真对拍（CPU 119 Hz vs HTP 450~1010 Hz）。
- `onnx_role.py:1251`：hubert768v2 与 ContentVec 特征余弦仅 0.0169。

### 7.3 尚未验证

- **真机运行时路由未确认**：无一条来自当前 commit 的真机 `mode`/`_diag` 观测。
- 状态 B/C 在真机上是否可达未验证。
- 原生层在 `gsv=None` 后的真实状态未知。
- `sm8750` 之外 SoC 的 ctx 加载未验证。
- **JVM 测试：NOT RUN**（本次仅改文档与只读脚本，未触及被测代码路径）。
- **构建：NOT RUN**（同上，无 Kotlin/Java 变更）。

---

## 8. 已执行的命令与结果

```
$ git fetch gh && git rev-parse gh/main
d1502d1bcb5ccb46a25f9ba74aafa36e3f562c75

$ python3 tools/diag_backend_routing.py --selftest
  [PASS] 三个 ctx 调用 → 分母 3
  [PASS] 四个 ctx 调用 → 分母 4（检测器不写死 3）
  [PASS] 只重置 gsv/use_htp → 判为部分回退
  [PASS] 四个属性都重置 → 不判部分回退
  [PASS] mode.replace 字面量被识别
  这是诊断器的 fixture 自测，不是产品路由测试：…
  被测源码: onnx_role.py sha256=adc95557ab6b7f06…
  exit 0

$ python3 tools/diag_backend_routing.py
  源码: android/app/src/main/python/onnx_role.py
  仓库 revision: e42bffa5a0a2574799e21a8f25fbc0c5dcecb813
  被测源码 sha256: adc95557ab6b7f06…
  范围: AST 静态结构取证；不是运行时模拟，不证明设备上的必然执行
  [1] _ctx_load 调用点：1146 hutao_fromhar / 1191 hubert_mix_def_t4800 / 1193 rmvpe_fp32_64
      → 分母最大 = 3
  [2] 部分回退：line 1199 重置 gsv, use_htp
  [3] gen 路径：看 gen_htp=是，用 gen_ctx=是
  [4] mode.replace：line 1248 / 1299，字面量匹配
  exit 0

# 说明：工具在 e42bffa 上重跑，仓库 revision 随分支头变化；
# 被测源码 android/app/src/main/python/onnx_role.py 的 sha256 始终为
# adc95557ab6b7f06…（本 PR 从未修改产品代码），故行号与结论在该 sha 下有效。
```

---

## 9. 本次核验的边界

- 未安装 APK、未跑真机、未改动任何产品代码（仅文档 + 只读脚本）。
- 未逐行审计 `echidna_jni.cpp` / `rnnoise_jni.c` 与预编译 QNN/ORT 库。
- 未调整任何性能测试条件，未引用未标注来源的性能数字。
