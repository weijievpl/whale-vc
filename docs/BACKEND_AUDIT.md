# RVC Mobile 后端全量审计（只读调查 + 实测）

> 审计时间：2026-11-15 / 2026-11-16
> 被测设备：Xiaomi 2410DPN6CC（haotian），SM8750，Android 16 / SDK 36，KernelSU
> 被测代码：`/workspace/rvc-mobile/rvc-mobile`，分支 `v221-wip`，HEAD `e784162`（282 个提交）
> 规则：本轮**没有修改任何产品源码、模型、参数**。新增的只有 `tools/audit_*.py|sh` 与 `docs/`。
>
> 每章格式固定为四栏：**结论 / 证据 / 过程 / 状态**。
> 状态取值只有四种：`已实测` / `读代码得出` / `推测` / `未知`。推测一律不写成事实。

---

## 目录

| 章 | 主题 | 结论摘要 |
|---|---|---|
| Q1 | 工程基线与历史 | 99.8 MB APK 中约 66 MB 未压缩体积是 5 个架构的 QNN HTP 运行库，本机只用到 V79 一套 |
| Q2 | 推理管线 | **当前真机执行路径是 `mode=ORT(CPU) 全部`**；HTP ctx 文件不存在，QNN/HTP 一天都没跑起来；`protect` 参数在 ONNX 角色路径里**完全没有被使用**；音色索引因 `periphery/` 缺失而静默无效 |
| Q3 | 实时流式 | 0.64 s 块 / 0.54 s 步进 / 0.1 s 余弦交叉淡化 OLA，无 SOLA；设置页那个"延迟"是**每块处理耗时 T_proc，不是端到端延迟** |
| Q4 | 性能与稳定负载 | CPU 三段推理 p50 合计 964 ms，RTF 1.51 > 1，**结构性跟不上 640 ms 预算**；15 分钟长跑 p50 从 666 ms 漂到 1087 ms |
| Q5 | 音质与"像不像" | 自动调校确实影响推理（key/rms/idx）；离线对比：f0 中位 +37 Hz、谱余弦 0.9639、音色嵌入余弦 0.9716；**没有共振峰处理** |
| Q6 | 音频 I/O 与注入 | 采集 VOICE_RECOGNITION 48 k float、无 AAudio/无低延迟模式；自检 0/6 通过，RMS 3–59，与"引擎当时没输出"一致 |
| Q7 | 稳定性与生命周期 | `exit_info` 里**没有 CRASH / ANR**，5 条全是 FORCE STOP 与重装；用户报的切后台闪退**本轮未复现、未取到证据** |
| Q8 | 模型与数据 | 3 个 ONNX 体积 851 MB；预置索引 `.index` 547 MB 从未被加载；参数持久化在 `rvc_prefs.xml`，当前只有 6 个键 |
| Q9 | 测试与可复现 | `gate.py` 69 条检查、绝大多数是 grep/字符串断言；有 4 个可复现的数值测试；**没有 androidTest**，UI 覆盖率 0 |
| Q10 | 风险与待决 | 5 个风险、3 件优先事项、4 项需要用户提供的东西 |

---

## Q1 工程基线与历史

### Q1-1 仓库结构与语言占比

**结论**：Kotlin（50 文件 / 16897 行）+ Python（42 文件 / 12068 行）是两份主要逻辑，34 个预编译 `.so` 占 98 MB 仓库体积；`native/` 目录只剩一个 `.bat`，真正的 native 代码已不在仓库内。

**证据**

```
extension	files	lines	bytes
.so	34	488910	98008012
.png	40	318261	84957384
.wav	6	30123	4132176
.kt	50	16897	782500
.py	42	12068	540767
.bin	17	4440	2087940
```
（`docs/audit_evidence/q1_language_stats.txt`）

```
├── android/app/src/main/{java,python,jniLibs,assets}
├── model-builder/        # ONNX→DLC→QNN 转换工具链（catalog.json/convert.py/pack_role.py）
├── native/build_gsv.bat  # 仅剩构建脚本，无 .c/.cpp 源
├── tools/                # gate.py + 数值验证脚本
└── docs/
```

**过程**：`find` 统计 + `tree -L3` + 按扩展名聚合行数；`native/` 下只有 `build_gsv.bat`，`libgsv_qnn.so`（20 584 B）是外部编译产物。

**状态**：已实测

### Q1-2 APK 为什么是 99.8 MB

**结论**：99.8 MB 是**压缩后**大小（未压缩合计 166.0 MB）。体积由三块构成：① 5 个架构的 QNN HTP 运行库约 66 MB（未压缩）；② 4 个 classes.dex 合计约 33 MB；③ `libonnxruntime.so` 18.1 MB + Chaquopy Python 运行时约 24 MB。其中 ① 里本机只需 V79 一套，其余 4 套（V69/V73/V75/V81）在本机是纯死重量。

**证据**

```
APK=android/app/build/outputs/apk/debug/app-debug.apk
166020850                      (unzip -l 合计，未压缩)

18120344	lib/arm64-v8a/libonnxruntime.so
16113780	classes.dex
14244984	classes4.dex
12322384	lib/arm64-v8a/libQnnHtpV81Skel.so
12170373	assets/chaquopy/requirements-common.imy
11491912	lib/arm64-v8a/libQnnHtpV79Skel.so
11314428	lib/arm64-v8a/libQnnHtpV75Skel.so
11308048	lib/arm64-v8a/libQnnHtpV69Skel.so
11277560	lib/arm64-v8a/libQnnHtpV73Skel.so
 6698808	lib/arm64-v8a/libpython3.12.so
 5602320	lib/arm64-v8a/librnnoise.so
 4320326	assets/chaquopy/stdlib-common.imy
 3931536	lib/arm64-v8a/libQnnSystem.so
 3721048	lib/arm64-v8a/libcrypto_python.so
 3664480	lib/arm64-v8a/libQnnHtp.so
```
（`docs/audit_evidence/q1_apk_top20.txt`）

体积拆分（算术核对）：5×Skel = 57 714 328 B；+ libQnnSystem 3 931 536 + libQnnHtp 3 664 480 + libQnnHtpNetRunExtensions 1 032 696 = **66 343 040 B ≈ 63.3 MiB**。

**过程**：`unzip -l | sort -rn` 取前 20；对 QNN 相关条目手工求和。

**状态**：已实测（数值）；"这套只用 V79"由 `SOC_TO_HTP` 映射与 `RVC_SOC=sm8750` 读代码得出。

### Q1-3 与上游 riorgord/rvc-mobile 的关系

**结论**：仓库 `origin` 就是 `github.com/riorgord/rvc-mobile`（上游可达，main = `19becc0`）。282 个提交里 58 个署名 riorgord、213 个署名 Coomi Agent。按行归属：`rvc_stream.py` 494 行属上游、70 行属本地；`onnx_role.py` 2147 行几乎全部是本地新增；`AppAudioPreview.kt` 696 行本地新增。

**证据**

```
    213 Coomi Agent <agent@local>
     58 riorgord <232190527+riorgord@users.noreply.github.com>
      8 coomi <coomi@local>
      3 coomi <c@c>

onnx_role.py     : 2147 Coomi Agent / 144 coomi
rvc_stream.py    :  494 riorgord    /  70 coomi / 4 Coomi Agent
AppAudioPreview.kt: 696 Coomi Agent / 160 coomi

19becc0c3a94c790721fdbb723efd8f7d52ce89e	refs/heads/main   (git ls-remote origin)
```
（`docs/audit_evidence/q1_blame_and_origin.txt`）

**过程**：`git log --format='%an'| sort | uniq -c`；对三个关键文件跑 `git blame --line-porcelain | grep ^author`；`git ls-remote` 验证上游存在。

**状态**：已实测

### Q1-4 提交分类

**结论**：282 个提交按主题归为 6 类：`other` 95、`ui` 80、`inference/audio/model` 75、`injection/root` 42、`docs` 24、`build/release` 20。后端相关的实质版本集中在 2026-11-08 之后（ONNX/QNN 推理链、注入通道、音频量程），9 月底到 11 月初是 UI 密集期。

**证据**

```
95 other
80 ui
75 inference/audio/model
42 injection/root
24 docs
20 build/release
282 total
```
（`docs/audit_evidence/q1_commit_classification.tsv`）

后端相关关键节点（`q1_backend_history.txt`）：

```
5762997 feat(py): ONNX/QNN 推理链 + v9.1 特征平滑 + HTP 加速
def87b7 feat(native): root helper 注入载荷 + JNI 库 + QNN 依赖
efacb66 fix(v0.1.4a): 全链路闭环 —— QNN 张量名解析 + TCP 注入通道
64ce1a1 fix(v0.1.6a): 块间串音 + 特征时序 + 注入清场三个真根因
7599175 fix(v0.3.7a): 音质根因 —— 系统 AGC + 按峰值归一 + 可验证的音质闸门
5bf351e fix(v0.4.5a): P0-03 AppAudioPreview 会话生命周期抢态
f03ee4e fix(v0.4.8a): P1-B1 ORT 原生资源生命周期修复
2b7609c feat(v0.4.12a): P1-E 按需注入
b540dea fix(v0.4.15a): P0-06 流式缓存无界增长
```

**过程**：`git log --oneline` 全量导出后按 subject 关键词分类（`ui` / `inference` / `injection` / `docs` / `build`），再用 awk 聚合。

**状态**：已实测（分类是我按 subject 做的，属于人工口径，分类本身不是代码事实）

### Q1-5 SOURCE_AUDIT.md

**结论**：**不存在**。`ls SOURCE_AUDIT.md` 报 No such file。因此"哪些内容已过期"无从谈起。

**证据**

```
ls: cannot access 'SOURCE_AUDIT.md': No such file or directory
```
（`docs/audit_evidence/q10_device_and_tooling_probes.txt`）

**过程**：仓库根 `ls`；另查 `docs/` 下只有 `BACKEND_AUDIT.md`、`GlassMic_技术研究.md`、`RVC_MOBILE_HTML_1TO1_SPEC.md`。

**状态**：已实测

### Q1-6 构建链与 aapt2 override

**结论**：AGP 8.13.0 / Kotlin 2.4.20 / Gradle 8.14.4 / JDK 17.0.20.1 / compileSdk 37 / buildTools 35.0.0 / NDK 26.3.11579264 / Chaquopy 17.0.0 + Python 3.12 / ORT Java 绑定 1.22.0；QNN SDK 文档标注 2.47。`aapt2FromMavenOverride` 指向一个自定义 ARM→x86 包装器，是因为 x86_64 版 aapt2 在 PRoot 里不能直接执行。

**证据**

```
id("com.android.application") version "8.13.0"
id("org.jetbrains.kotlin.android") version "2.4.20"
implementation(files("libs/onnxruntime-qnn-1.22.0.jar"))
buildPython(... ?: "python3.12"); version = "3.12"
android.aapt2FromMavenOverride=/home/coomi/toolchains/qemu-user/aapt2-override/aapt2
openjdk version "17.0.20.1" 2026-08-18
Android Asset Packaging Tool (aapt) 2.20-13719691
model-builder/README.md:141: ### 5.4 QNN SDK 2.47
```
（`q1_build_chain.txt`、`q2_htp_presence_and_latency.txt`）

包装器实现（strings 取证）：`execv /home/coomi/toolchains/qemu-user/extract/usr/bin/qemu-x86_64-static -L .../x86_64-root .../aapt2.x86_64.orig`。上一轮 `processDebugResources` 失败的真因是该包装器硬编码的旧 Gradle transform 路径被缓存变更移走，补一个符号链接后恢复。

**过程**：读 `android/build.gradle.kts`、`app/build.gradle.kts`、`gradle.properties`；`java -version`；`aapt2 version`；对包装器二进制 `strings`。

**状态**：已实测

---

## Q2 推理管线（逐级）

### Q2-0 总判断（先说最重要的）

**结论**：**当前真机跑的是 `mode=ORT(CPU) 全部`**——重采样→hubert→rmvpe→gen 全在 CPU 上；QNN/HTP 从未生效。原因不是"参数没打开"，而是 HTP 需要的 4 个 `.bin/.onnx` 上下文文件根本不存在，`use_qnn=True` 走进 `os.path.isfile()` 判断后直接落回 ORT。

**证据**

真机日志（每次启动都会打这一行，共 4 次以上）：

```
[onnxrole] 执行路径 = unknown | gen_htp=False | use_htp=False | fromhar_ctx=hutao_fromhar_fp32_ctx.bin | 文件存在=False
```

`rvc_status.json`：

```
"engineInfo": "onnx_role: mode=ORT(CPU) 全部 init=0.44s pitch=0.0 rms_mix=0.25 块数=0 丢帧=0 每块 hub=0 f0=0 gen=0(sgen=0+htp=0) 合计=0ms"
```

代码里的门禁（`onnx_role.py:838-841`）：

```python
gen_ctx_path = os.path.join(files_dir, 'models', 'hutao_fromhar_fp32_ctx.bin')
gen_sgen_path = os.path.join(files_dir, 'models', 'hutao_sgen_cpu.onnx')
if use_qnn and os.path.isfile(gen_ctx_path) and os.path.isfile(gen_sgen_path):
```

设备上 `files/models/` 目录**不存在**；仓库里 `find . -name '*_ctx.bin'` 返回空。

**过程**：`su 10347 -c` 以 App uid 读 `rvc_py.log` / `rvc_status.json`（`/data/data/com.rvc.app` 是 0700，root 直接 cat 会被 SELinux 挡，必须切 uid）；`grep` 代码里的 HTP 分支；`find` 全仓库找 ctx 文件。

**状态**：已实测

### Q2-a 重采样 / 预处理

**结论**：输入 48 k float32 → 16 k，用流式降采样滤波器（`_rs`），块 960 样本（20 ms）；进模型前做 AGC（目标 0.12 rms）、块级静音门（`SILENCE_RMS=0.030`）、有声性判定（`VOICE_LO=0.010 / VOICE_HI=0.038`）。

**证据**

```python
# onnx_role.py:94-112
SRC_SR = 16000
OUT_SR = 40000
BLOCK_SEC = float(_os.environ.get("RVC_BLOCK_SEC", "0.64"))
BLK16 = int(BLOCK_SEC * SRC_SR)
T = 64
NFEAT = int(BLOCK_SEC * 100)
SILENCE_RMS = float(_os.environ.get("RVC_SILENCE_RMS", "0.030"))
SPEAK_HOLD_BLOCKS = int(_os.environ.get("RVC_SPEAK_HOLD", "2"))
VOICE_LO = ... "0.010"
VOICE_HI = ... "0.038"
```

Kotlin 侧：`INPUT_RATE=48_000`、`INPUT_BLOCK=960`、`ENCODING_PCM_FLOAT`（`AppAudioPreview.kt:25-27,315-328`）。

**过程**：读常量区 + Kotlin AudioRecord 配置。

**状态**：读代码得出

### Q2-b 内容特征（HuBERT / ContentVec，维度）

**结论**：模型是 **768 维 v2**（`hubert768v2.onnx`），但代码注释明确说这个 ONNX 的特征空间与 ContentVec 余弦只有 **0.0169**，所以优先用 ContentVec；真机上 `contentvec_10240.onnx` 存在（378.6 MB）→ 走 ContentVec 路径。二者都是 50 fps。

**证据**

```
--- .audit_model_tmp/hubert768v2.onnx
input  source elem_type 1 shape [1, 1, 'time']
output embed  elem_type 1 shape ['Addembed_dim_0', 'time', 768]
```
实测形状：
```
hubert source=10240 -> embed (1, 32, 768)  (= 32 frames @ 50.0 fps)
hubert source=20480 -> embed (1, 64, 768)  (= 64 frames @ 50.0 fps)
```
（`q2_onnx_metadata.txt`、`q2_tensor_shapes_runtime.txt`）

代码注释（`onnx_role.py:935`）：
```
# hubert768v2.onnx 输出与 ContentVec 特征空间余弦仅 0.0169（实测），
# 用它喂生成模型必然含糊不清。ContentVec 与 P4 参考谱重心/平坦度几乎一致
```

**过程**：`onnx` 读 IR / opset / 输入输出；`onnxruntime` 用真实尺寸跑一遍确认帧率；grep 代码里的选择逻辑。

**状态**：已实测（形状/帧率）；特征空间选择逻辑读代码得出

### Q2-c F0 提取

**结论**：`rmvpe.onnx`（361.7 MB，opset 10），输入 `[1,128,'time']` 的 log-mel，输出 `[1,256,360]`。真机上走 ORT CPU。另有 `_f0_uv_interp`（20 帧静音插值 + 3 帧 30 ms 淡入淡出）和 `_f0_to_coarse`（50–1100 Hz → 360 bin）。

**证据**

```
--- .audit_model_tmp/rmvpe.onnx bytes= 361688443 sha256= 5370e71a...
ir 5 opsets [('', 10)] nodes 351
input  input  elem_type 1 shape [1, 128, 'time']
output output elem_type 1 shape ['Sigmoidoutput_dim_0','Sigmoidoutput_dim_1','time']

hubert 105.65 p50 / 112.42 p95
rmvpe 219.56 p50 / 231.08 p95   (ms, CPU EP, 4 threads)
```

**过程**：onnx metadata + `audit_pipeline_bench.py` 实测。

**状态**：已实测

### Q2-d 索引检索（"522 MB 的索引怎么加载"）

**结论有三层，必须分开说：**

1. **仓库/手机里那些 `.index` 文件（胡桃 547 MB 等）从来没有被 App 加载过。** 它们是 RVC 官方的 faiss 索引，只在 PC 端用。
2. App 端的索引是 `periphery/nq_*.bin` 一套 **6 个分片**（`nq_idx/cent/members/offsets/cent2/idx2`），全部用 `np.fromfile` 直接读成数组——**没有 mmap、没有裁剪**，读到内存里常驻。
3. **本机这套分片不存在**。`load_index()` 缺任一就返回 `None`，`mix()` 在 `c is None` 时**原样返回 feats**——所以 `index_rate` 大于 0 也是**静默无效**，且不报错（异常分支只在 `import rvc_index` 失败时才触发）。

**证据**

```
# rvc_index.py:26-44
def load_index(base):
    if "ok" in _CACHE: ...
    idx = _load(base, "nq_idx.bin", np.float32, (-1, 768))
    ...
    if any(x is None for x in (...)):
        _CACHE["ok"] = False
        return None

# rvc_index.py:57-59
c = load_index(base) if base else (_CACHE if _CACHE.get("ok") else None)
if c is None or rate <= 0.0:
    return np.asarray(feats, np.float32)      # ← 静默 no-op
```

设备侧取证（找遍两个可能目录，一个都没找到）：
```
== periphery presence under app dirs ==
find /sdcard/models /data/data/com.rvc.app/files -maxdepth 4 -name 'periphery'
(none = absent)
```

未加载的大索引：
```
161949619  /sdcard/源码/模型/大肥鱼/added_IVF1314_Flat_nprobe_1_dafeiyu_v2.index
127961819  /sdcard/源码/模型/昔涟/xilian.index
547476299  /sdcard/源码/模型/胡桃/胡桃.index
 56604379  /sdcard/源码/模型/胡桃_旧版/added_IVF459_Flat_nprobe_1_Hutao_v2_v2.index
296101579  /sdcard/源码/模型/芙宁娜/added_funinna.index
```

**过程**：读 `rvc_index.py` 全文；`su 10347 -c find` 扫 `files/` 与 `/sdcard/models`；`ls` 所有 `.index`。

**状态**：1、2 读代码得出；3 已实测

### Q2-e 生成器 SynthesizerTrn

**结论**：`hutao.onnx`，110.9 MB，opset 17，3 274 节点。5 个输入（`phone[1,64,768] / phone_lengths[1] / pitch[1,64] / nsff0[1,64] / sid[1]`），2 个输出（`audio[25600]`、`sr[40000]`）。**输出采样率 40 kHz**，和 `config.json` 里 `"sr": 40000` 一致。

**证据**

```
hutao.onnx bytes=110898929 sha256=dd2e51b6... opsets [('', 17)] nodes 3274
input  phone [1,64,768] float | phone_lengths [1] int64 | pitch [1,64] int64
       nsff0 [1,64] float  | sid [1] int64
output audio [Gatheraudio_dim_0] float | sr [1] int32

hutao audio samples = 25600 => seconds @40k = 0.64 | sr tensor = [40000]
```

`/sdcard/models/胡桃/config.json`：
```json
{"name":"胡桃","sr":40000,"version":"v2","f0":1,"feat_dim":768,"frames":64}
```

**状态**：已实测

### Q2-f 后处理（rms_mix / protect / 响度）

**结论**：`rms_mix` 真的生效（`_apply_rms` 里按 `mix` 做线性混合 + 低电平自适应抬到 0.80）。**`protect` 在 ONNX 角色路径里完全没被使用**——`grep -c protect onnx_role.py` = **0**；它只在旧的 `rvc_stream.py / rvc_api` 老链路里有（`protect<0.5 → F50o` 那套）。也就是说：模型页那个"保护强度"滑块在 ONNX 角色模式下**改了不影响任何东西**。

**证据**

```
$ grep -c "protect" android/app/src/main/python/onnx_role.py
0

$ grep -n "def create" android/app/src/main/python/onnx_role.py
1746:def create(model_dir, native_lib_dir, use_qnn=True, threads=4,
          pitch=0.0, rms_mix=0.75, files_dir=None, soc=None, gamma=True,
          denoise=True, eq=True, index_rate=0.2)          ← 没有 protect 形参
```

对比老链路（`rvc_api.py:795`）：
```python
F50o = F50.copy() if protect < 0.5 else None
```

Kotlin 侧把 `prot` 传下去了，但只传给 `pyStreamCreate`（老链路）：
```kotlin
core.pyStreamCreate(profile=false, key=key, rms=rms, idx=indexRate, prot=protect, ...)
```
ONNX 角色分支只有 `pitch/rmsMix/indexRate`：
```kotlin
core.pyOnnxCreate(useQnn = true, pitch = onnxPitch, rmsMix = onnxRmsMix, indexRate = onnxIndexRate)
```

**过程**：`grep -c` 数关键词；比对两个 create 签名；顺着 Kotlin 两处调用点看实参。

**状态**：已实测（grep 计数为 0）

### Q2-g 输出重采样

**结论**：40 k float → 48 k PCM16，`RvcResampler` 用"绝对时间轴"线性插值 + 0.95 软膝削波；有 6 组块长一致性实测记录（maxdiff 6.6e-13）。

**证据**

```kotlin
// RvcResampler 注释
BLK=25600 → cos 1.0000000000  maxdiff 6.6e-13
...
BLK=480   → cos 1.0000000000  maxdiff 6.6e-13
即：任意分块大小结果一致，无累计漂移。
```
（`q3_q5_timing_formant_io.txt`）

**状态**：已实测（原注释里的实测记录）

### Q2-h 模型文件清单与 sha256

**结论**：设备上 3 个正在用的 ONNX 与 `.audit_model_tmp` 里的副本 **sha256 完全一致**，可以确认本地基准脚本测的就是真机同一份权重。

**证据**

```
dd2e51b616a75ad6b7233bffad419a38afe22f4bda1479fd0eb229a2c86e17e6  /sdcard/models/胡桃/hutao.onnx
1c9eda8aa057724ce6e218d601e86a952c977863a420cb880962658c9bb87ea9  /sdcard/models/胡桃/hubert768v2.onnx
5370e71ac80af8b4b7c793d27efd51fd8bf962de3a7ede0766dac0befa3660fd  /sdcard/models/胡桃/rmvpe.onnx
c4dcbc5cae5e178675a570787f884ab5d5bb722f9a3c3d23a59417884a7cce40  /sdcard/models/胡桃/contentvec_10240.onnx
```
（`q2_device_model_sha256.txt`）

**状态**：已实测

### Q2-i provider 真相（EP 分到多少节点）

**结论**：**没有任何 QNN EP 参与**。Python 侧的自研 ORT 绑定（`_Ort`）根本没有调用 `SessionOptionsAppendExecutionProvider`（该 fn 索引 216 在 `_A` 表里登记了，但 ONNX 角色路径从未使用），因此每个 session 的 provider 列表就是 `['CPUExecutionProvider']`。`onnx_epctx.py` / `onnx_gen_htp.py` 里确实有 Append 调用，但只有 `AutoProbe` 的调试探针会 import `onnx_epctx`，生产推理链不 import。

**证据**

```
$ grep -rIn "AppendExecutionProvider" android/app/src/main/python/*.py
android/app/src/main/python/onnx_epctx.py:77,126
android/app/src/main/python/onnx_gen_htp.py:73
android/app/src/main/python/onnx_role.py:179   ← 只是 _A 字典里登记了 fn 索引

$ grep -rIn "onnx_epctx|onnx_gen_htp" android/app/src/main/**/*.kt
android/app/src/main/java/com/rvc/app/AutoProbe.kt:238: getModule("onnx_epctx")   ← 只有调试探针
```

实测 provider 列表：
```
hubert768v2.onnx  → ['CPUExecutionProvider']
rmvpe.onnx        → ['CPUExecutionProvider']
hutao.onnx        → ['CPUExecutionProvider']
```
（`q4_pipeline_bench_cpu.json`）

**过程**：grep 全仓 Append 调用点 → 反查谁 import 这些模块 → 用 onnxruntime 打印 `session.get_providers()`。**没有拿到"EP 分节点数"的 verbose 日志**，因为 QNN EP 从未被加载，没有节点分配可言。

**状态**：已实测

### Q2-j 启用/未启用耗时对比

**结论**：**无法给出对比**——本机 HTP 从未启用（缺 ctx），所以不存在"启用时"的数据点。历史文档里的 HTP 数字（hubert 9 ms / rmvpe 31 ms / gen 19–22 ms）来自**另一次、另一个代码状态**的实测，本轮无法复现，只能作为参考标注来源。

**证据**

历史文档声明（`ENGINEERING.md:206-209`，来自 `q1_q10_claims_and_backend_commits.txt`）：
```
| contentvec 10240 HTP | 41ms | 真机 |
| contentvec 20480 HTP | 73ms | 真机 |
| rmvpe fp32 t64 | 57ms | 真机 |
| hutao fromhar HTP | 19~22ms | 真机 |
```

本轮 CPU 实测（`q4_pipeline_bench_cpu.json`）：
```
hubert p50 105.65 / p95 112.42
rmvpe  p50 219.56 / p95 231.08
hutao  p50 638.78 / p95 670.61
合计   p50 963.99 ms  → RTF 1.506
```

**过程**：试图构造 HTP 基准 → 发现 ctx 缺失 → 放弃，改记 CPU 基准并明确标注对比不可得。

**状态**：CPU 数字已实测；HTP 对比 **未知（BLOCKED：缺 `hutao_fromhar_fp32_ctx.bin` / `contentvec_20480_ctx.bin` / `hubert_mix_def_t4800.bin` / `rmvpe_fp32_64.bin.bin`）**

### Q2-k 参数映射（key / idx / rms / prot）

| 参数 | 代码位置 | 默认 | 范围 | 是否真的生效 |
|---|---|---|---|---|
| key（变调） | `onnx_role.py:1487` `f0_blk * 2**(pitch/12)` | 0 | −12…+12 | **是**（ONNX 角色路径） |
| idx（音色强度） | `onnx_role.py:1458-1461` → `rvc_index.mix` | 0.2 | 0…1 | **本机否**：`periphery/` 缺失 → 静默原样返回 |
| rms（包络混合） | `onnx_role.py:1717` `_apply_rms(audio, blk, mix=self.rms_mix)` | 0.25 | 0…1 | **是** |
| prot（保护强度） | — | 0.4 | 0…0.5 | **否**：`onnx_role.py` 中 `protect` 出现 0 次 |

Kotlin 默认值（`RvcViewModel.kt:684-694`）：`key="0" rms="0.25" idx="0.2" prot="0.4"`；**这四个值不写 prefs**，进程重启即回默认。

**状态**：key/rms 读代码得出；idx/prot 的"不生效"已实测（grep 计数 + 文件缺失）

---

## Q3 实时流式

### Q3-1 0.64 s / 0.54 s 的来源

**结论**：0.64 s 是 `BLOCK_SEC` 的默认值，可用环境变量 `RVC_BLOCK_SEC` 覆盖；0.54 s 不是独立配置，而是 `BLK16 − XF_IN = 10240 − 1600` 算出来的步进（`HOP_IN`）。选择依据写在注释里：块越长 ContentVec 特征越接近整段推理（0.64 s→余弦 0.043，5.12 s→0.882），但延迟同比例增加；gen 模型本身硬约束 64 帧 = 0.64 s。

**证据**

```python
# onnx_role.py:95-103
# 块长可调：块越长 ContentVec 特征越接近整段推理（实测 0.64s→余弦0.043，
# 1.28s→0.186，2.56s→0.610，5.12s→0.882），音质越好，但延迟同比例增加。
BLOCK_SEC = float(_os.environ.get("RVC_BLOCK_SEC", "0.64"))
BLK16 = int(BLOCK_SEC * SRC_SR)

# onnx_role.py:1741-1743
XF_IN = 1600                 # 16k 域 0.1s
HOP_IN = BLK16 - XF_IN       # 8640
XF_OUT = int(round(XF_IN / SRC_SR * OUT_SR))   # 4000
```

**状态**：读代码得出（`10240-1600=8640 → 8640/16000=0.54 s` 算术可验）

### Q3-2 块间拼接：有没有 SOLA

**结论**：**没有 SOLA**。只有固定 0.1 s 的余弦窗重叠相加（OLA）：前一叠 `w[:XF_OUT]=ramp`，后一叠 `w[-XF_OUT:]=ramp[::-1]`，且仅当"后面真的还有块"时才加尾部淡化。定稿区按权重分档：`w≥0.6` 直接除权重输出，`0.2≤w<0.6` 线性缩放，`w<0.2` 置 0。

**证据**

```python
# onnx_role.py:1873-1893
w = np.ones(len(a), np.float32)
ramp = (0.5 * (1 - np.cos(np.pi * np.arange(XF_OUT) / XF_OUT))).astype(np.float32)
if start16 > 0:
    w[:XF_OUT] = ramp
_has_next = (start16 + HOP_IN) < _END
if _has_next:
    w[-XF_OUT:] = ramp[::-1]

# _emit_final
_hi_ok = _w >= 0.6              → seg = _OUT/_w
_mid   = (0.2<=w<0.6)           → seg = (_OUT/_w)*fade
w < 0.2                         → 保持 0
```

**状态**：读代码得出。"没有 SOLA"是按代码事实陈述，不是评价。

### Q3-3 额外上下文（extra context）与缓存复用

**结论**：v9 回看式上下文用 **20480 样本（1.28 s）**：把上一块音频留在 `_cv_hist`，与当前块拼成 20480 再喂 ContentVec；拿不到 20480 ctx 时退回 10240。F0 有跨块历史 `_f0_hist`（保留上一块最后 2T 帧）+ 锚点 `_f0_anchor`；特征有 `_f50_base` 滚动窗口（KEEP 512 帧）。这些都是"重复计算"而不是"复用中间张量"。

**证据**

```python
# onnx_role.py:1086
#  实现：左侧留一块历史（BLK16=10240）拼成 20480 一次推理，
# onnx_role.py:806-812
self._f0_hist = np.zeros(0, np.float32)
# 上一块最后一个有效（有声）f0，用于块首静音的插值锚点
self._f0_anchor = 0.0
# rvc_stream.py
self.F50_KEEP_FRAMES = 512                        # 保留帧数(5.12s)
self._sine_cache ... SINE_KEEP_FRAMES
```

**状态**：读代码得出

### Q3-4 首包时间

**结论**：**没有测到**。理论下界 = 1 个块（0.64 s 采集）+ 1 次完整推理。按本机 CPU 实测 964 ms/块，首包 ≈ 1.6 s。App 的"每 0.64s 出一段"文案与实际不符（实际是一段要 1.6 s 才算完）。**这个数字是算术推导，不是实测。**

**证据**

```
[02:55:43] ONNX 角色试听已启动（每 0.64s 出一段）      ← UI 文案
rvc_py.log 里没有首包时间戳记录                        ← 无实测点
```

**状态**：实测 **UNKNOWN**；1.6 s 是**推测**（0.64 + 0.964）

### Q3-5 延迟构成

**结论**：能确定的：采集缓冲 ≥ 7680 B ≈ 40 ms(@48k float32 mono，1920 样本)、等块 640 ms、推理 p50 964 ms（本机 CPU）、输出 AudioTrack 缓冲 ≈ 200 ms（`OUTPUT_RATE/5*4` = 32 000 B ≈ 8192 样本 @40k）。**系统音频路径（AudioFlinger → helper → 目标 App）这一段没有任何测量点**，只能标未知。

| 段 | 数值 | 来源 |
|---|---|---|
| 采集缓冲 | ≈40 ms | `maxOf(inMin*2, INPUT_BLOCK*8)` = 7680 B / float32 = 1920 样本 @48k |
| 等块 | 640 ms | `BLOCK_SEC` |
| 推理 | 964 ms (p50) | `q4_pipeline_bench_cpu.json` |
| 输出缓冲 | ≈200 ms | `OUTPUT_RATE/5*4` = 32 000 B = 8192 样本 @40k |
| 注入链路 | **UNKNOWN** | 无测量点 |

**状态**：前四项已实测/算术；最后一项未知

### Q3-6 设置页"延迟：未测量"的原因

**结论**：**有测量代码，但测的不是延迟**。`runLatencyTest()` 调 `stream_measure_latency()`，后者返回的是 `proc_times` 的均值 = **每块处理耗时（T_proc）**，不是"说话到对方听到"的端到端时延。而且这条路径只走 `RVCStream`（老链路），ONNX 角色模式根本不进这个函数——所以 ONNX 模式下永远是"—"。

**证据**

```python
# rvc_api.py:1167-1175
def stream_measure_latency(blocks=4):
    """延迟自测: 合成音频推入, 返回稳态每块 T_proc(ms, -1=未创建)。"""
    return float(_STREAM.measure_latency(blocks=blocks)["block_ms"])

# rvc_stream.py:534
def measure_latency(self, blocks=4):
    """延迟自测: 合成音频推入触发处理, 测稳态每块耗时(去掉 init 预热块)。"""
    times = np.array(self.proc_times[-blocks:]) * 1000.0
    return {"block_ms": float(times.mean()), "steps": []}
```

要加的测量点（缺的就是这些）：
1. 采集侧：`rec.read()` 返回时打 `SystemClock.elapsedRealtimeNanos()`，与该块第一个样本的理论时间戳求差。
2. 推理侧：已有 `t_hub/t_f0/t_gen` 累计值，需改成 per-block 并落盘。
3. 注入侧：helper 写 AudioTrack 前打时间戳；目标 App 侧无法插桩 → 用"回环测量"（App 自己起一个 AudioRecord 收自己的注入，比对标记音）。
4. 端到端：播放 1 kHz 短促音（10 ms 脉冲），在注入回环里找该脉冲位置，Δt 即端到端。

**状态**：机制已实测（读代码）；"ONNX 模式永远 —"读代码得出

### Q3-7 端到端实测

**结论**：**没做成**。要测端到端必须让 App 真的在跑并在注入通道上打标记音，本轮无法把 App 稳定拉到前台（两次尝试都被 `com.ss.android.ugc.aweme` 抢占焦点），也没有 App 侧的音频落盘钩子（`grep wav` 在 `java/` 下没有任何写 wav 的代码）。

**证据**

```
$ su -c 'monkey -p com.rvc.app -c android.intent.category.LAUNCHER 1'
$ su -c 'dumpsys window | grep mCurrentFocus'
  mCurrentFocus=Window{cb278cf u0 com.ss.android.ugc.aweme/...SplashActivity}
```

```
$ grep -rIn "wav|Wav" android/app/src/main/java/com/rvc/app/*.kt
（只有 WaveCanvas 波形控件，无文件写出）
```

**状态**：**BLOCKED**（缺 App 前台 + 缺落盘钩子）。建议实现见 Q9-3。

---

## Q4 性能与稳定负载

### Q4-1 每级耗时 p50 / p95 / max

**结论**（PRoot CPU EP，4 intra-op 线程，输入为真实尺寸张量，warmup 后 15 次采样）：

| 级 | n | p50 | p95 | max |
|---|---|---|---|---|
| hubert768v2（10240 样本） | 15 | 105.65 ms | 112.42 ms | 112.75 ms |
| rmvpe（1×128×256） | 15 | 219.56 ms | 231.08 ms | 231.53 ms |
| hutao（64 帧） | 15 | 638.78 ms | 670.61 ms | 677.92 ms |
| **合计** | | **963.99 ms** | — | — |

**证据**

```
{"hubert": {"n":15,"p50_ms":105.65,"p95_ms":112.42,"max_ms":112.75,"min_ms":99.47},
 "rmvpe":  {"n":15,"p50_ms":219.56,"p95_ms":231.08,"max_ms":231.53,"min_ms":198.77},
 "hutao":  {"n":15,"p50_ms":638.78,"p95_ms":670.61,"max_ms":677.92,"min_ms":497.52},
 "total_p50_ms": 963.99, "rtf_p50": 1.506, "budget_ms": 640.0}
```
（`docs/audit_evidence/q4_pipeline_bench_cpu.json`）

**过程**：`tools/audit_pipeline_bench.py` 加载 3 个 onnx，用真实尺寸输入 warmup 后循环 15 次；ORT 1.30.0 / numpy 2.5.4；环境 `Error in cpuinfo: ...` 说明 CPU 特性探测失败，实测数字偏保守。

**状态**：已实测

### Q4-2 RTF 与余量

**结论**：**RTF = 1.506，没有余量，是负余量**（超出 640 ms 预算 324 ms/块，即 −50.6%）。这是 CPU 路径的数字。

**证据**

```
"total_p50_ms": 963.99, "rtf_p50": 1.506, "budget_ms": 640.0
```

**状态**：已实测

### Q4-3 线程数与调度

**结论**：每个 ORT session 固定 `SetIntraOpNumThreads(4)`；**没有设 inter-op、没有 CPU 亲和、没有绑核**；音频线程用 `Process.THREAD_PRIORITY_AUDIO`。

**证据**

```python
# onnx_role.py:228-236
def session(self, path, threads=4):
    ...
    self._cb('SetIntraOpNumThreads')(opts, threads)
```
```kotlin
Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)   // AppAudioPreview.kt:273
```
`grep -r "affinity|bind|sched_setaffinity" java/ python/` → 无命中。

**状态**：读代码得出

### Q4-4 连续 5 分钟 / 30 分钟 RTF 曲线

**结论**：跑了 **15 分钟**（900 s，1034 次 gen 推理；30 分钟未做）。**有明确劣化**：0–60 s p50 666 ms → 540–720 s p50 1073 ms → 720–900 s p50 1087 ms，**劣化约 63%**，且 p95 从 728 → 1373 ms。

| 区间 | n | p50 | p95 | max |
|---|---|---|---|---|
| 0–60 s | 94 | 666.2 | 728.1 | 762.0 |
| 60–180 s | 152 | 808.5 | 1029.2 | 1463.5 |
| 180–360 s | 217 | 833.2 | 953.5 | 1141.4 |
| 360–540 s | 222 | 814.2 | 966.0 | 1302.1 |
| 540–720 s | 173 | 1072.6 | 1373.1 | 1801.7 |
| 720–900 s | 175 | 1087.3 | 1254.9 | 1308.9 |
| **全程** | 1034 | **842.5** | **1228.5** | 1801.7 |

**证据**：`docs/audit_evidence/q4_longrun_rtf.jsonl`（1034 行，每行含 `t_s/iter/ms/rtf`）。

**过程**：`tools/audit_longrun_rtf.py --seconds 900`，每轮一次完整 gen 推理，逐轮落盘。

**状态**：已实测

### Q4-5 温度 / CPU 频率 / 掉频

**结论**：**容器内取不到**。`/sys/class/thermal/*` 与 `/sys/devices/system/cpu/cpufreq/*` 在 PRoot 里读为空（`q4_longrun_rtf.jsonl` 的 `cpu_temp_c` / `cpu_freq_mhz` 全是 `null`）。设备侧 `dumpsys thermalservice` 拿到过一次快照（CPU 44–50 ℃，GPU 44–46 ℃，`Thermal Status: 0`），但那是**空闲态、非负载中**的快照，不能用来解释长跑劣化。

**证据**

```json
{"t_s": 155.0, "iter": 215, "ms": 911.4, "rtf": 1.424, "cpu_temp_c": null, "cpu_freq_mhz": null}
```
```
Thermal Status: 0
	Temperature{mValue=49.8, mType=0, mName=CPU5, mStatus=0}
	Temperature{mValue=50.5, mType=0, mName=CPU4, mStatus=0}
```
（`q_runtime_device_snapshot.txt`）

**状态**：温度/频率 **未知**（容器限制）；"劣化存在"已实测（Q4-4 的分段 p50）

### Q4-6 功耗

**结论**：**UNKNOWN**。`dumpsys batterystats` 需要 App 在前台跑一段才有意义，本轮没有跑到；`/sys/class/power_supply/*/current_now` 在容器内不可读。唯一拿到的是电池电压/温度快照（`voltage: 4152`、`temperature: 341` 即 34.1 ℃），无电流。

**状态**：**BLOCKED**（缺 App 前台 + 缺电流读数）

### Q4-7 内存峰值

**结论**：**UNKNOWN**。`dumpsys meminfo com.rvc.app` 返回 `No process found`——取样时 App 不在运行。模型常驻内存可用"文件大小"做下界估计（851 MB 的 ONNX 不会全驻留，但 hubert 378 MB + rmvpe 362 MB 的活跃区间是百 MB 级），**这是估计不是实测**。

**证据**

```
## app memory/process
No process found for: com.rvc.app
```
（`q_runtime_device_snapshot.txt`）

**状态**：**BLOCKED**（App 未运行）

### Q4-8 欠载 / 掉块计数

**结论**：代码里有计数器（`_DROPPED`，`MAX_ACC=3` 即最多积压 3 块 1.92 s，超出丢最旧），`info()` 会把它打进 `engineInfo`。**但真机取样时是 `块数=0 丢帧=0`**——因为那时引擎刚起、还没跑到第一块。**没有拿到运行中的掉块数。**

**证据**

```python
MAX_ACC = 3          # 最多积压 3 块（1.92s），超出丢最旧
_DROPPED += drop
return ("onnx_role: mode=%s init=%.2fs pitch=%.1f rms_mix=%.2f 块数=%d 丢帧=%d ..."
        % (..., _ROLE.n_blk, _DROPPED, ...))
```
真机：
```
"engineInfo": "... 块数=0 丢帧=0 每块 hub=0 f0=0 gen=0(sgen=0+htp=0) 合计=0ms"
```

**状态**：机制读代码得出；运行期数值 **未知**

---

## Q5 音质与"像不像"

### Q5-1 "按我的声音调校（录 3 分钟）"到底做了什么

**结论**：录 180 s（可提前结束）→ 重采样到 16 k → `VoiceProfiler.analyze()` 算 4 个量（f0 中位/p10/p90、有声占比、动态范围 dB、噪声底、谱倾斜 dB）→ `toPreset()` 按固定阈值映射成 max 4 个参数 → 存成该模型的 `auto` 预设。**它确实影响推理**：`key` 进 `f0_blk * 2**(pitch/12)`，`rms` 进 `_apply_rms`，`idx` 进 `rvc_index.mix`（但本机 idx 因缺 `periphery/` 无效）。

**证据**

```kotlin
// VoiceProfiler.kt:290-326
val semis = (12.0 * ln(modelF0Center / a.f0Median) / ln(2.0))
val key = semis.coerceIn(-12f, 12f).toInt()
val prot = when { dynDb>26 -> .62; >18 -> .50; >12 -> .40; else -> .30 }
val idx  = when { nf>0.018 -> .05; >0.009 -> .12; >0.004 -> .18; else -> .24 }
val rms  = when { tilt>-8 -> .42; >-14 -> .32; else -> .22 }
```
```kotlin
// GlassModelScreen.kt:527-538（保存并立即写回引擎）
PresetStore.saveAuto(ctx, role.modelId, preset)
vm.setDebugKey(...); vm.setDebugRms(...); vm.setDebugIdx(...); vm.setDebugProt(...)
```

`modelF0Center` **固定 210 Hz**（默认参数），不按模型实测 f0 中心取值。

**状态**：读代码得出；"影响推理"对 key/rms 已实测（Q2-k 表）

### Q5-2 自动 key 匹配

**结论**：存在。算法 = **f0 中位对齐到固定 210 Hz 后按半音取整、限幅 ±12**。它**不读模型训练集的 f0 统计**，用的是一个写死的常数 210 Hz。

**证据**

```kotlin
// VoiceProfiler.kt:208, 213-214
fun toPreset(a: Analysis, modelF0Center: Float = 210f, base: ModelPreset = ModelPreset.DEFAULT)
val semis = (12.0 * ln(modelF0Center.toDouble() / a.f0Median) / ln(2.0)).toFloat()
val key = semis.coerceIn(-12f, 12f).toInt()
```
```kotlin
// ModelPreset.kt:62
val DEFAULT = ModelPreset(0, 0.25f, 0.20f, 0.4f, "rmvpe", "builtin")
```

**状态**：读代码得出。"模型训练 f0 统计"这一项 **不存在**（代码里没有任何读取训练元数据的路径）

### Q5-3 离线对比（桌面参考 vs 手机端引擎）

**结论**：**只能做"同输入、CPU ORT 离线链 vs 原始输入"的客观对比，做不了"桌面参考实现 vs 手机端"**——桌面端 GPU（RTX 5060）不在本机可达范围，也没有对等的桌面推理环境。已有对比结果：

- 谱余弦 **0.9639**（同输入 vs 引擎输出，能量归一后形状相似）
- 音色嵌入余弦 **0.9716**（自研 log-mel+DCT 嵌入，**不是** Resemblyzer/ECAPA）
- f0 中位 177.8 → 215.1 Hz（+37.3 Hz，约 +3.4 个半音）
- f0 有声帧 |Δ| 中位 15.8 Hz
- RMS 0.1178 → 0.1019（−1.3 dB）
- 谱质心 5092.8 → 3660.8 Hz（变暗 1432 Hz）

**证据**

```json
"rms": {"reference": 0.11777, "candidate": 0.10194},
"f0_median_hz": {"reference": 177.8, "candidate": 215.1},
"f0_abs_diff_median_hz": 15.8,
"spectral_cosine": 0.9639,
"spectral_centroid_hz": {"reference": 5092.8, "candidate": 3660.8},
"timbre_embedding_cosine": 0.9716,
"resemblyzer_cosine": null,
"resemblyzer_note": "ModuleNotFoundError: No module named 'resemblyzer'"
```
（`docs/audit_evidence/q5_compare/compare.json`、波形/频谱/f0 三联图 `q5_compare/compare.png`）

离线链路健康度（`offline_chain.py` / `audio_e2e.py` 全 PASS）：
```
输出 shape=(319200,) 时长=7.98s
输入 f0_median 290.9Hz → 输出 354.0Hz
谱平坦度 0.068（自然人声区间）
块覆盖 544000 采样 ≈ 期望 563780（差 -3.5%）
相邻块重叠区相似度 均值=1.000 最小=1.000
```

**过程**：`offline_chain.py /workspace/rvc/ht_src.wav --out /tmp/audit_q5`（真实 ContentVec+gen，CPU，8 s 输入）；`audio_e2e.py` 跑链路健康度；`audit_q5_compare.py` 做对比 + 出图；尝试 `piq install resemblyzer` → **失败：`webrtcvad` 编译不过（缺 C 构建工具链）**，所以真正的说话人相似度没拿到。

**状态**：已实测（数值）；"手机端 vs 桌面端质量损失" **BLOCKED**（缺桌面参考环境）

### Q5-4 手机端降质来源（逐项 A/B）

| 来源 | 本机是否存在 | 证据 | 状态 |
|---|---|---|---|
| 量化 INT8 | **否**——跑的是 fp32 onnx + CPU EP | `hubert768v2.onnx` 输入 `tensor(float)`，ONNX 里无 Q/DQ 节点（opset 13/17 原始导出） | 读代码 + metadata |
| FP16 | **否**（CPU EP 不支持 fp16 自动转换；现网无 fp16 权重） | 同上 | 读代码 |
| 特征裁剪 | **是**：ContentVec 只喂 10240 或 20480 样本，且在 v9 模式下拿不到 20480 ctx 时会退到 10240 | `onnx_role.py:1086` | 读代码 |
| index 裁剪 | **不适用**：本机没有任何 index 生效（periphery 缺失） | Q2-d | 已实测 |
| 块边界伪影 | **部分存在**：0.1 s 余弦 OLA，只有淡入淡出，无相位对齐（无 SOLA） | `onnx_role.py:1873-1886` | 读代码 |
| 采样率转换 | **是**：48 k→16 k（流式）、40 k→48 k（`RvcResampler`）；后者有 6.6e-13 一致性证据，前者无等价证据 | Q2-a / Q2-g | 后者已实测 |
| 系统 AGC/NS/AEC | **已禁用**（`setEnabled(false)` 三段），但日志里出现过 `[fx] AEC=true NS=true AGC=false 全部禁用` | `q4_device_runtime_logs.txt` | 已实测 |

**状态**：见各行

### Q5-5 男声 → 女声模型的主要限制

**结论**：四个限制里，**本机能直接给证据的是"f0 与训练分布不匹配"和"输入侧已被系统/链路改造"**；共振峰覆盖与特征泄露需要真机对照听感，只能标推测。

1. **f0 超界**：模型训练在女声区间，男声 f0 低 1 个八度以上。半音换算：男声 110 Hz 相对 210 Hz 是 −11.2 个半音，已接近 ±12 限幅边界。此时 ContentVec 收到的是"训练时没见过"的音高，生成段会自己补谐波 → 听感像"跑调/发闷"。
2. **特征部分来自音高**：ContentVec/HuBERT 的特征并非完全 pitch-invariant（这是 RVC 系列公开的已知问题），所以变调本身也会改变特征。
3. **输入已被改造**：`[range] 上游量程异常 pk=128.000 rms=21.500 ... → x0.0200` 这类日志说明进入模型的信号量程被多次钳过；噪声/气声段还会有 `accw_zero_frac` 之类的边界行为。
4. **共振峰无处理**：见 Q5-6，模型不改变共振峰包络，男→女的"性别感"只靠 f0 + 音色嵌入，必然偏"闷"。

**证据**：`q4_device_runtime_logs.txt` 里的 `[range]` / `[gain]` 序列；`q5_compare/compare.json` 的 f0 中位 +37.3 Hz。
**状态**：1、3 已实测/算术；2、4 **推测**（需要真机听感 + 声学分析才能定论）

### Q5-6 有没有共振峰（formant）处理

**结论**：**没有**。代码里唯一提到 formant 的地方是把 `"formant":{"enabled":false}` 写进机架 JSON——一个固定的 false，没有任何实现。

如果要在**不改模型**的前提下加，唯一可行的位置是**输出后处理**（`_emit_final` 里 `_GAMMA` / `_EQ` 之后），做基于 LPC 或倒谱包络的共振峰搬移：先估计每帧包络 `A(f)`，把包络沿频率轴按比例拉伸/压缩 `A(f/α)`，再除以原包络乘回残差。可行性：可行但会引入相位/瞬态伪影，而且 40 k 采样下 LPC 阶数要到 ~20–24，逐块计算成本需要实测。**在输入侧做**（抬 f0 之前改变共振峰）需要重采样整个块，会破坏 ContentVec 的输入分布，不建议。

**证据**

```kotlin
// EchidnaRack.kt:131
sb.append("\"formant\":{\"enabled\":false},")
```
全仓 `grep -ri "formant"` 只命中这一行 + 注释。

**状态**：已实测（不存在）；"应该加在哪"是我的工程建议，不是事实陈述

---

## Q6 音频 I/O 与注入

### Q6-1 采集

**结论**：`AudioRecord` + `MediaRecorder.AudioSource.VOICE_RECOGNITION`，48 kHz 单声道 **PCM_FLOAT**，块 960 样本（20 ms），缓冲 `max(2×minBuf, 960×8)` ≈ 7680 B ≈ 40 ms。**没有请求低延迟**：既没用 `AudioRecord.Builder` 的 performance mode（API 26+ 有 `setPerformanceMode`），也没走 AAudio/Oboe。

**证据**

```kotlin
// AppAudioPreview.kt:315-328
val inMin = AudioRecord.getMinBufferSize(48000, CHANNEL_IN_MONO, ENCODING_PCM_FLOAT)
    .coerceAtLeast(INPUT_BLOCK * 4)
rec = AudioRecord.Builder()
    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
    .setAudioFormat(AudioFormat.Builder()
        .setSampleRate(INPUT_RATE)          // 48000
        .setChannelMask(CHANNEL_IN_MONO)
        .setEncoding(ENCODING_PCM_FLOAT).build())
    .setBufferSizeInBytes(maxOf(inMin * 2, INPUT_BLOCK * 8))
    .build()
```
```
$ grep -nE 'setPerformanceMode|PERFORMANCE_MODE|AAudio|LOW_LATENCY' AppAudioPreview.kt
NONE (no performance mode / no AAudio / no low-latency request)
```
（`q6_audio_io_params.txt`）

**状态**：已实测

### Q6-2 输出

**结论**：`AudioTrack` MODE_STREAM，40 kHz 单声道 float，`USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`，缓冲 `max(2×minBuf, 40000/5*4)` = 32 000 B = 8192 样本 ≈ 200 ms。同样**没有 performance mode**。

**证据**

```kotlin
// AppAudioPreview.kt:340-352
.setAudioAttributes(AudioAttributes.Builder()
    .setUsage(USAGE_MEDIA).setContentType(CONTENT_TYPE_SPEECH).build())
.setAudioFormat(AudioFormat.Builder()
    .setSampleRate(OUTPUT_RATE)             // 40000
    .setChannelMask(CHANNEL_OUT_MONO)
    .setEncoding(ENCODING_PCM_FLOAT).build())
.setTransferMode(AudioTrack.MODE_STREAM)
.setBufferSizeInBytes(maxOf(outMin * 2, OUTPUT_RATE / 5 * 4))   // 32000 B
```

**实测输出延迟**：**UNKNOWN**（无测量点，见 Q3-6）。

**状态**：参数已实测；延迟未知

### Q6-3 注入通道完整机制

**结论**（读代码链条，逐环）：

1. App 侧用 `suExec()` 起一个 **`app_process` 进程**（不是 native 二进制）：`CLASSPATH=<dex> /system/bin/app_process /system/bin VmicInject <port>`，启动前必须 `source env.sh` 拿到 `BOOTCLASSPATH`（`su -c` 不继承）。
2. 该 helper 以 **root uid** 运行，用反射调 `AudioManager.registerAudioPolicy()`，为每个 preset 建一条 `AudioMix`：`RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2`、`ROUTE_FLAG_LOOP_BACK = 0x2`、`MIX_TYPE_RECORDERS`，然后 `createAudioTrackSource()` 拿到写端。
3. helper 监听 `127.0.0.1:<动态端口>`；App 连上后先发 **`VMIC` + 1 字节版本号**握手，再持续写 PCM16 mono 48 k。
4. 目标 App 用同一 `AudioSource` 录音时，系统把它的采集路由到我们的 mix → 听到的是我们写进去的 PCM。
5. App 侧有 `excludeMixRule(uid=self)`，避免自己收到自己的注入（自举自锁）。

SELinux：helper 是 root 上下文（`u:r:ksu:s0` 之类），`/data/data/com.rvc.app/files/vmic/` 下的 dex/env.sh/stop/status 由 helper 与 App 共享。

进程/线程清单：App 进程（`com.rvc.app`）+ 1 个 `app_process` helper + App 内的 `rvc-hal-*` 线程（老 HAL 链路，ONNX 角色模式不用）。

**证据**

```kotlin
// VirtualMicEngine.kt:607
"CLASSPATH='$dir/vmic_inject.dex' nohup /system/bin/app_process " + ...
// :593-601
// 修法：启动 helper 时**显式清空 LD_LIBRARY_PATH / LD_PRELOAD**，
//   export LD_LIBRARY_PATH=/system/lib64:/system_ext/lib64:/vendor/lib64
// :815
// 协议：b"VMIC" + 1 字节版本号（helper 侧 MAGIC + VER=1）
// :81-82
private const val RULE_MATCH_CAPTURE_PRESET = 0x2
private const val ROUTE_FLAG_LOOP_BACK = 0x2
```
```kotlin
// DeviceGuard.suExec
val wrapped = "unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG 2>/dev/null; " + cmd
ProcessBuilder(su, "-c", wrapped)
```
真机 helper 日志：
```
[inject:app] start uid=0 presets=6,7,9,5,10
[inject:app] excludeMixRule(uid=10347) 已加
[inject:app] READY tracks=5
[inject:app] listening 127.0.0.1:44345
[inject:app] client connected / client closed / stop
```
（`q6_runtime_status_and_vmic.txt`、`device_app_evidence.txt`）

**状态**：机制读代码 + 真机日志得出；"别的 App 怎么走到它"这一段是 Android AudioPolicy 标准行为，**未在本机独立验证**

### Q6-4 六类录音源逐一能否被覆盖

**结论**：**本轮 6 类全部"未通过"，但这不是"覆盖不了"，而是"当时没有信号可覆盖"**。自检值的特征是 3–59 的极小 RMS，而通过门限是 `rms > 300`；同一时刻 `engineRunning=false`、`engineProduced=0`、`injectWritten=0`——引擎没产出，注入通道没写数据，目标录音端只能读到噪声底。**所以这组 0/6 不能当作"覆盖能力"的结论。**

**证据**

```
❌ 普通麦克风（微信语音/录音机，冲突面最大）：RMS=49
❌ 语音识别（多数游戏/语音助手）：RMS=6
❌ 语音通话（电话/会议）：RMS=0
❌ 原始未处理：RMS=20
❌ 摄像：RMS=3
❌ 演出录音：RMS=59

通过 0/6 类
（自检由 root 起独立进程读取，和微信/录音机同一视角）
```
（`/data/data/com.rvc.app/files/rvc_selftest.txt`，同一时刻的 `rvc_status.json` 见"engineRunning": false, "engineProduced": 0, "injectWritten": 0）

门限在代码里：`val ok = rms > 300`（`RvcViewModel.kt:1621`）

**过程**：读 selftest 结果 → 对照同一时刻的 status json → 找到判定门限 → 得出"测量条件不成立"。

**状态**：自检数值已实测；"原因是引擎无输出"为 **推测**（证据链一致，但没有逐项复测确认）

### Q6-5 自检失败项的真实原因

**结论**：见 Q6-4。**不是"某类录音源覆盖不了"**，而是"测量时注入通道里没有数据"。要区分这两者，必须在引擎**确实在产出**的状态下重跑自检：`engineProduced > 0 && injectWritten > 0` 才有判读价值。

**状态**：**推测**（需重测才能定论）

### Q6-6 2026-11-08 的"注入打不开/冻结/崩溃"

**结论**：那天的 3 个提交构成一条完整因果链，且都留在代码注释里：

| 提交 | 根因 | 现象 |
|---|---|---|
| `f9dcdf9` v0.3.9a | `su -c` **继承**了 App 的 `LD_LIBRARY_PATH`，`app_process` 的动态链接器优先找到 App 的老 `libc++_shared.so` → `CANNOT LINK EXECUTABLE "/system/bin/app_process"` | helper 起不来，UI 只显示"未就绪" |
| `a9b088d` v0.4.0a | 注入策略把**自己**也纳入覆盖（`excludeMixRule` 缺失）→ App 自己的 AudioRecord 收到自己写的音频 → 自举自锁 | 变声无声 / 反复重连 |
| `d09d49e` v0.4.2a | 自检是**同步 for 循环**在主线程跑 6 个 preset（每个一次 `su -c app_process`），累计 12 s+ | ANR / 闪退 |

**证据**

```kotlin
// VirtualMicEngine.kt:582-604（f9dcdf9）
// 于是：App 通过 su -c 启动 helper 时，LD_LIBRARY_PATH 被**继承**，
// 修法：启动 helper 时**显式清空 LD_LIBRARY_PATH / LD_PRELOAD**
```
```kotlin
// RvcViewModel.kt:1598-1608（d09d49e）
// 原因：旧实现是同步 for 循环，每个 preset 起一次 `su -c app_process`，
//      6 个 preset 串起来 12 秒以上，而调用点就在 onClick 里 = 主线程。
// 现在：suspend + Dispatchers.IO + 一次进程内测完所有 preset（~2.5s）
```
真机当前日志仍有 `excludeMixRule(uid=10347) 已加`，说明该修复在位。

**状态**：读代码 + git log 得出（当年的失败现象为注释里的历史记录，非本轮实测）

---

## Q7 稳定性与生命周期

### Q7-1 闪退（变声运行中切后台再回来）

**结论**：**本轮没有取到闪退证据**。`exit_info.txt` 只有 5 条记录，全是 `reason=10 [FORCE STOP] ... SwipeUpClean`（划掉任务）和 `reason=16 ... installPackageLI`（重装覆盖），**没有 `reason=5 ANR`、没有 `reason=4 CRASH`、没有 native crash**。`last_crash.txt` **不存在**（从未触发过 `UncaughtExceptionHandler`）。`lifecycle_timeline.txt` 只到一次 `onPause/onStop`，没有崩溃前兆。

**证据**

```
#0 reason=16 subreason=stop com.rvc.app due to installPackageLI status=0 timestamp=1794771260662
#1 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794768414883
#2 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794765427571
#3 reason=16 subreason=stop com.rvc.app due to installPackageLI status=0 timestamp=1794764467760
#4 reason=10 subreason=[FORCE STOP] stop com.rvc.app due to SwipeUpClean status=0 timestamp=1794760587319

-- /sdcard/RVC_UI_Audit/last_crash.txt
MISSING

reason=Activity.onStop
2026-11-15 20:46:20.760 Application.onCreate pid=27449
2026-11-15 20:46:20.782 Activity.onCreate
2026-11-15 20:46:20.800 Activity.onStart
2026-11-15 20:46:20.824 Activity.onResume
2026-11-15 20:46:20.825 audio micMute=false mode=0
2026-11-15 20:46:20.826 foreground reconcile uiEngine=false actualEngine=false uiInject=false actualInject=false
2026-11-15 20:46:52.933 Activity.onPause
2026-11-15 20:46:52.969 Activity.onStop
```
（`device_app_evidence.txt`）

**复现步骤（请用户执行后补数据）**：
1. 打开 App → 选"胡桃" → 点"启动变声"，等总线页出现非 −∞ 电平（说明引擎真在跑）。
2. 打开声卡页 → 启用注入通道 → 等状态显示"已注册"。
3. 按 Home 切到微信（保持 30 s，发一条语音最好）。
4. 切回 RVC。
5. 不论是否闪退，立刻导出：设置页版本行连点 5 次 → Debug → 导出诊断（或直接取 `/sdcard/RVC_UI_Audit/` 下三个文件）。

**状态**：**未知**（未复现）。我已加好的取证是 `RvcApplication` + `RvcDiagnostics`（`exit_info` / `last_crash` / 200 条环形时间线），文件路径 `/sdcard/RVC_UI_Audit/`。

### Q7-2 引擎状态机

**结论**（文字状态图）：

```
                 setHalActive(true)
   ┌────────┐ ─────────────────────► ┌──────────┐
   │ Stopped│                        │ Starting │
   └────────┘ ◄───────────────────── └──────────┘
      ▲   ▲      启动失败 / 被取代          │ create+200ms
      │   │                                 ▼
      │   │ stop()                    ┌──────────┐
      │   └────────────────────────── │ Running  │
      │                               └──────────┘
      │                                     │ onStop(有引擎/注入)
      │     reconcile 失败回落               ▼
      │                            ┌────────────────┐
      └─────────────────────────── │ SuspendedBg    │
                                   └────────────────┘
                                          │ onStart
                                          ▼
                                    (只对齐，不重建)
```

**句柄所有权**（谁创建谁释放）：

| 句柄 | 创建 | 释放 | 幂等 |
|---|---|---|---|
| `OrtEnv` | `_Ort.__init__` | `_close_role` / `release` (fn_92) | 是 |
| `OrtSession` | `_Ort.session` | `_Sess.close` 先 Allocator→MemInfo→Session→Env | 是（有 `_freed` 标志） |
| `OrtAllocator` | `_Sess` 内 | fn_132 | 是 |
| `AudioRecord` | worker 线程 | `reapAllHolders()` 停所有代际 | 是 |
| `AudioTrack` | worker 线程 | 同上 | 是 |
| helper 进程 | `startHelper` | `cleanupHelper(gen)` 代际门禁 | 是 |
| 前台服务 | `RvcAudioService.start` | `stop` + `onDestroy` 里 `stopForeground(REMOVE)` | 是 |

**证据**

```kotlin
// RvcViewModel.kt:467-499
fun setSuspendedByBackground(suspend: Boolean) {
    if (suspend == suspendedByBackground) return
    if (!suspend) return
    val injectOn = VirtualMicEngine.isRunning(); val engineOn = AppAudioPreview.isRunning()
    if (!engineOn && !injectOn) { suspendedByBackground = false; return }
    suspendedByBackground = true
    runCatching { RvcAudioService.start(getApplication()) }
    // 引擎与注入都不停
}
fun reconcileAfterForeground() {
    val engineActual = AppAudioPreview.isRunning(); val injectActual = VirtualMicEngine.isRunning()
    if ((uiEngine && !engineActual) || (uiInject && !injectActual)) {
        _halActive.value = false; _injectRunning.value = false; _injectOpening.value = false
        RvcDiagnostics.record("状态回落 Stopped: stale audio/native handle avoided")
    }
}
```
`_Sess.close` 顺序（`gsv_ort.py` 注释 + `P1_B3` 测试 13 项全过）：
```
3. 释放顺序 ['ReleaseAllocator','ReleaseMemoryInfo','ReleaseSession','ReleaseEnv'] → OK
```

**状态**：读代码得出；释放顺序已实测（`P1_B1ResourceTest.py` 13 项 PASS）

### Q7-3 线程模型

**结论**：主线程（Compose）+ `viewModelScope`（Main 派发，IO 段切 Dispatchers.IO）+ **1 个音频 worker 线程**（无名 `Thread`，`THREAD_PRIORITY_AUDIO`，持有 AudioRecord/AudioTrack）+ helper 的 `app_process` 进程 + 继承老 HAL 链路的 `rvc-hal-reader` / `rvc-hal-proc` 两条线程（ONNX 角色模式不用）。锁：`AppAudioPreview.stateLock`（只保护字段赋值，禁止持锁 join）、`PreviewSession` 的 pyLock（跨会话隔离）、`VirtualMicEngine` 的 `synchronized(this)`（代际号）。

**证据**

```
AppAudioPreview.kt:263  val th = Thread({           ← 音频 worker
HalRvcBridge.kt:117      Thread({ runReader() }, "rvc-hal-reader")
HalRvcBridge.kt:118      Thread({ runProcessor(appCtx) }, "rvc-hal-proc")
AppAudioPreview.kt: stateLock 注释：绝不在持锁期间 join / 调用 Python / 做 IO
```
真机曾出现 **28 个 `rvc-app-preview` 线程堆积**（旧版 bug，已由代际持有者表修掉）。

**状态**：读代码得出

### Q7-4 压力测试（50 次启停 / 50 次切后台 / 20 次切模型）

**结论**：**没做**。这三组都需要 App 在前台并能被脚本点击，本轮无法把 App 稳定拉起来（见 Q3-7）。现有的替代证据只有"资源生命周期单元测试"（13 项 PASS，含 5 轮 create/close 的 Allocator/Session 计数配对），**不能等同于真机 50 次启停**。

**证据**

```
7. 5 轮 create/close：Allocator 10/10  MemInfo 10/10  Session 10/10
12. _ROLE 5 轮 create/reset → Allocator 5/5 Session 5/5
13. _DEN 3 轮 create/reset → 底层 close 调用 3 次 匹配=OK
RESULT=PASS
```
（`q7_q9_existing_tests.txt`）

**状态**：**BLOCKED**（缺前台交互）。建议做成 `adb shell` 或 App 内 Debug 按钮驱动的脚本化循环。

### Q7-5 已知竞态 / 泄漏 / ANR

| 问题 | 证据 | 现状 |
|---|---|---|
| 28 个 worker 线程堆积（旧版只用单字段记 `worker`） | `AppAudioPreview` 注释："真机实测（v0.4.5a，23:40）：同一进程里堆了 28 个" | 已修（`holders` + `liveWorkers` 表 + `MAX_STALE_WORKERS=3`） |
| 自检 ANR（主线程同步 `su -c`） | `RvcViewModel.kt:1598-1608` | 已修（suspend + IO） |
| 流式缓存无界增长（549 MB/h + 798 MB/h） | `P1-B3` 测试：终态 3324 MB → 3.52 MB（节省 943×） | 已修（滚动窗口） |
| helper 跨线程误杀 | `P0-01` 代际门禁，`P1_CLifecycleTest` 42 项 PASS | 已修 |
| 生产启动与诊断租约竞态（时间线 C） | `P1-A2` 原子化，`beginIfNoDiag()` | 已修 |
| **切后台闪退** | `exit_info` 无 CRASH/ANR | **未定位**（见 Q7-1） |

**状态**：前 5 项读代码 + 测试输出得出；最后一项未知

---

## Q8 模型与数据

### Q8-1 预置模型清单

**结论**（设备 `/sdcard/models/胡桃/`）：

| 文件 | 大小 | 采样率 | 角色 | 加载耗时 | 常驻内存 |
|---|---|---|---|---|---|
| `hutao.onnx` | 110 898 929 B | 输出 40 kHz | 生成器 | create ≈ 360 ms（CPU，实测） | 未知 |
| `hubert768v2.onnx` | 378 353 327 B | 16 kHz 输入 | 特征（备选） | create ≈ 650 ms | 未知 |
| `contentvec_10240.onnx` | 378 626 417 B | 16 kHz 输入 | 特征（主用） | 未单独测 | 未知 |
| `rmvpe.onnx` | 361 688 443 B | 16 kHz 输入 | F0 | create ≈ 174 ms | 未知 |
| `config.json` | 102 B | — | 元数据 | — | — |

另有 `hutao_broken_old/`（只有 hubert + hutao，缺 `hubert768v2`），真机日志里 20+ 次 `File doesn't exist` 就是误选这个目录。

**证据**

```
378626417 /sdcard/models/胡桃/contentvec_10240.onnx
378353327 /sdcard/models/胡桃/hubert768v2.onnx
378353323 /sdcard/models/胡桃/hubert768.onnx
361688443 /sdcard/models/胡桃/rmvpe.onnx
110898929 /sdcard/models/胡桃/hutao.onnx
```
```
"hutao_create_ms": 360.32, "hubert_create_ms": 649.93, "rmvpe_create_ms": 173.96
```
真机误选目录：
```
[19:07:03] 试听失败：RuntimeError: [ORT 3] CreateSession hubert768v2.onnx:
  Load model from /storage/emulated/0/models/hutao_broken_old/hubert768v2.onnx failed:
  File doesn't exist
```

**常驻内存**：**未知**（App 未运行，`dumpsys meminfo` 无数据）。

**状态**：文件与 create 耗时已实测；常驻内存 **未知**

### Q8-2 索引文件的处理方式

**结论**：见 Q2-d。补充：**没有任何 mmap**，`np.fromfile` 是整文件读入；也没有"按需裁剪"——`load_index` 一次性把 6 个分片全读进 `_CACHE` 常驻。若将来真放一份完整 547 MB 索引进 `periphery/`，解成 float32 数组后的内存会**大于**文件本身（6 个分片里 `nq_idx` 是 `(-1,768)` fp32，547 MB 的 faiss index 展开成 768 维 fp32 约需 1.3 GB）。这条**必须**在接入索引前解决。

**证据**

```python
def _load(base, name, dtype=np.float32, shape=None):
    p = os.path.join(base, "periphery", name)
    a = np.fromfile(p, dtype=dtype)          # ← 整文件读，无 mmap
    return a.reshape(shape) if shape else a
```

**状态**：读代码得出（内存估算为算术，标为估计）

### Q8-3 模型切换有没有爆音/卡顿

**结论**：**没有音频证据**。代码层面能确认的是：切换会 `AppAudioPreview.stop()` → 重建 Python 会话 → 重新 `CreateSession` 三个模型（最坏 360+650+174 ≈ 1.2 s 创建时间），期间输出中断。是否有"爆音"取决于 `stop()` 时 AudioTrack 里残留的缓冲是否被 flush——`stop()` 里没有 `track.pause()/flush()`，只有 `reapAllHolders()` 停 record。**这一条按代码推断是"会有硬切"，但没有录音验证。**

**证据**

```kotlin
// onParamsChanged: 参数一变就停
private fun onParamsChanged() {
    if (!AppAudioPreview.isRunning()) return
    viewModelScope.launch {
        withContext(Dispatchers.IO) { AppAudioPreview.stop() }
        _halActive.value = false
        _notice.value = "参数已修改，试听已停止，请重新开启"
    }
}
```
`stop()` 里：`reapAllHolders()` + `rec?.stop()` + `w?.interrupt()`，**没有对 `player` 做 flush/stop**。

**状态**：**推测**（需录音验证）

### Q8-4 参数持久化

**结论**：两个地方：① `SharedPreferences("rvc_prefs")`（`rvc_prefs.xml`）存开关/皮肤/主题/角色 id/机架参数；② `filesDir/presets/<modelId>.{user,auto}.json` 存模型预设（`ModelPreset.toJson`）。**key/rms/idx/prot 四个运行参数不在 prefs 里**，只在 ViewModel 内存中，**进程重启回默认**。

**证据**

```
/data/data/com.rvc.app/shared_prefs/rvc_prefs.xml：
<boolean name="rack_gate_on" value="false" />
<string name="current_role_id">disk:胡桃</string>
<string name="glass_skin">eng</string>
<string name="glass_theme_mode">light</string>
<boolean name="rack_enabled" value="false" />
<boolean name="glass_reduce_motion" value="false" />
```
```kotlin
// RvcViewModel.kt:684-694（无 prefs 读写）
private val _debugKey = MutableStateFlow("0")
private val _debugRms = MutableStateFlow("0.25")
private val _debugIdx = MutableStateFlow("0.2")
private val _debugProt = MutableStateFlow("0.4")
```
`files/presets/` 当前为**空**（`ls -l` total 0）。

**状态**：已实测

### Q8-5 模型来源与授权（只陈述事实）

**结论**：`THIRD_PARTY_NOTICES.md` 声明 `periphery/*` 来自 `RVC-Project/Retrieval-based-Voice-Conversion-WebUI`，许可 MIT；QNN 运行库来自 Qualcomm QNN SDK，受 QTI AI Stack License 约束（允许作为应用一部分分发，禁止单独分发）；`libgsv_qnn.so` 是项目自有、GPL-3.0。`model-builder/LICENSES/` 下同时存在 AGPL-3.0 / Apache-2.0 / GPL-3.0 / MIT / QTI-AI-Stack-License 的全文。

**证据**

```
THIRD_PARTY_NOTICES.md:22:| periphery/* | RVC-Project/Retrieval-based-Voice-Conversion-WebUI | MIT | Copyright (c) 2023 liujing04, 源文雨, Ftps |
model-builder/LICENSES/{AGPL-3.0,Apache-2.0,GPL-3.0,MIT,QNN-SDK-NOTICE,QTI-AI-Stack-License}.txt
```
（`q1_license_and_provenance.txt`）

**状态**：已实测（文件存在与文本），不做评价

---

## Q9 测试与可复现

### Q9-1 `tools/gate.py` 每一项在做什么

**结论**：1607 行，69 处 `ok(...)`/`fails.append(...)`。分 5 层：L1 静态卫生（5 条，纯 grep）、L2/L3 关键防线（约 90 条，**几乎都是"源码里必须出现某个字符串"**）、L3.5 真实执行（编译并跑 2 个 Kotlin 测试 + 3 个 Python 数值测试 + 1 个 Python 语法检查）、L4/L5 离线音频（`--fast` 会跳过）。

**证据**

```
== gate inventory ==（节选）
"无空 onClick（假交互清零）"
"配色收敛在 UiPalette（0 处裸色）"
"胶囊控件统一引用 PillShape"
"onnx_role.py 语法正确"
"audio_e2e 链路健康度通过"
"offline_chain 输出人声量级（基频/平坦度/削波）"
"l4_full 全 PASS"
"v25_verify 说话内容 100% 保留"
"HelperGen + 测试编译通过"
"生命周期真实执行 42 项全过"
"按需注入仲裁真实执行 39 项全过"
"_sine_cache 有界（SINE_KEEP_FRAMES + _sine_base 偏移）"
"模型轮播使用受限容器的明确 78% 卡片宽度"
"禁用状态的开关不可点击，不保留空动作"
"设置延迟无真实读值时显示 —，不伪造 1.3s"
```

**类型统计**：`grep` / 字符串包含判断 ≈ 95%；真正编译+执行的只有 L3.5 的 6 条（2 Kotlin + 3 Python 数值 + 1 语法）。

**状态**：已实测

### Q9-2 除 gate 外有没有真单元/仪器测试；覆盖率

**结论**：**没有 `androidTest/`，也没有 `test/` 目录**。真正的测试只有主体外的 7 个脚本 + 2 个 Kotlin 测试文件（由 gate 编译执行）。**代码覆盖率没有任何测量**（无 JaCoCo 配置）。

**证据**

```
$ find android/app/src -maxdepth 2 -type d -name 'test*' -o -name 'androidTest'
（空）

## test files
P1_B1LoopTest.py
P1_B1ResourceTest.py
P1_CLifecycleTest.kt
P1_E_ArbiterTest.kt
_f50_window_equiv_test.py
_longrun_bounded_mem_test.py
_sine_window_equiv_test.py
```
（`q10_device_and_tooling_probes.txt`、`q9_test_inventory.txt`）

**状态**：已实测

### Q9-3 有没有离线可复现基准；没有的话最小可用方案

**结论**：**有两个能跑的离线脚本**（`tools/offline_chain.py`、`tools/audio_e2e.py`），本轮都实际跑通并出了 wav/json。**缺的是**：① 端到端延迟基准；② 音质回归阈值（当前只判"是不是人声量级"）；③ 与桌面参考的固定对照。

建议的最小可用方案（**不实现，只写方案**）：

| 项 | 输入 | 指标 | 阈值 |
|---|---|---|---|
| 音质回归 | `test/4_输入原声.wav` 前 8 s，固定 seed 噪声 | f0 中位、谱余弦、音色余弦、静音占比 | 谱余弦 ≥ 0.95、音色余弦 ≥ 0.95、f0 偏移 ≤ 4 半音 |
| 链路健康 | 同上 | 块覆盖率、块边界相似度、削波率 | 覆盖率 ≥ 95%、边界相似度 ≥ 0.99、clip = 0 |
| 延迟 | 10 ms 1 kHz 脉冲 + 24 s 静音，走真机回环 | 端到端 Δt | ≤ 1200 ms（当前推算 1.6 s，必失败，作为目标值） |
| 性能 | 640 ms 块 × 300 | p50 / p95 RTF | RTF p50 ≤ 0.8、p95 ≤ 1.0 |

**状态**：现状已实测；方案是建议

---

## Q10 风险与待决

### Q10-1 后端最大的 5 个风险（按严重度）

| # | 风险 | 证据 | 严重度理由 |
|---|---|---|---|
| 1 | **RTF 1.5，结构性跟不上实时** | 合计 p50 964 ms vs 640 ms 预算；15 min 后 p50 涨到 1087 ms | 只要 CPU 路径不换，掉块是必然，用户听到的是断续/拖音 |
| 2 | **HTP 从未启用，与文档/UI 声称不符** | `mode=ORT(CPU) 全部`、4 个 ctx 文件全缺 | 整机性能规划（19–22 ms/gen）落空；所有性能预期都错 |
| 3 | **`protect` 参数无效** | `grep -c protect onnx_role.py` = 0 | 用户在模型页调"保护强度"，实际改什么都不发生，且没有任何提示 |
| 4 | **音色索引静默失效** | `periphery/` 缺失 → `mix()` 返回原 feats 不报错 | "音色像不像"这一维度实际只有模型本身在起作用，idx 滑块是安慰剂 |
| 5 | **切后台闪退未定位** | `exit_info` 无 CRASH/ANR，`last_crash` 不存在 | 有用户报告但没有可分析数据；且涉及 AudioPolicy/native 句柄，最坏情况是 native crash 被静默吞掉 |

### Q10-2 最该先做的 3 件事

1. **补齐 HTP 上下文并验证 `mode` 变成 HTP**（对应风险 1、2）。依据：代码路径、文件名、加载逻辑全都已经写好，唯一缺的是 4 个 `.bin`/`.onnx` 产物；一旦到位，`gen` 从 639 ms 掉到 ~20 ms，RTF 从 1.5 直接进 0.1 级。这是投入产出比最高的一步。
2. **给 `protect` 与 `index_rate` 加"是否生效"的显式回报**（对应风险 3、4）。依据：两者都是"UI 有、后端无"，静默失效比报错更伤——用户会一直以为是自己的参数调得不对。最小改动：在 `info()` 里输出 `prot_effective=false / index_loaded=false`，UI 直接把滑块置灰并写原因。
3. **补端到端延迟测量**（对应风险 1 的可观测性）。依据：现在设置页那个"延迟"是每块处理耗时，不是延迟；没有真延迟数据就无法判断"掉块"和"缓冲过大"哪个是主因。

### Q10-3 我不确定、需要用户提供的东西

| 需要什么 | 为什么需要 | 缺了会怎样 |
|---|---|---|
| ① 4 个 HTP 产物（`hutao_fromhar_fp32_ctx.bin`、`hutao_sgen_cpu.onnx`、`contentvec_20480_ctx.bin`、`hubert_mix_def_t4800.bin`、`rmvpe_fp32_64.bin.bin`） | 才能验证 HTP 真实耗时与音质 | HTP 对比一直 **BLOCKED** |
| ② App 前台可用的一段时间（不被抖音抢占） | 压力测试、端到端延迟、音频落盘 | Q3-7 / Q4-6 / Q4-7 / Q7-4 全是 BLOCKED |
| ③ 一台能跑桌面参考实现的机器（RTX 5060 那台） | 做"桌面 vs 手机"质量损失对比 | Q5-3 的桌面端对照做不了 |
| ④ 第三方录音 App 的具体清单（微信 / 录音机 / 游戏语音各一个） | 逐类验证 6 种录音源覆盖 | Q6-4 只能停在"测量条件不成立" |

---

## 附：未验证声明清单（过去报告里写过但没有证据的后端结论）

| 原话 | 出处 | 为什么没有证据 |
|---|---|---|
| "RVC 模型跑在高通 HTP（NPU）上" | `HANDOVER.md:13` | 当前真机 `mode=ORT(CPU) 全部`，HTP ctx 文件不存在。该表述在写下时可能成立，但**今天不成立** |
| "ContentVec(HTP 20480) → phone[64,768]" | `HANDOVER.md:65` | 同上，HTP 未启用；当前是 ORT CPU |
| "rmvpe(HTP) → f0" | `HANDOVER.md:66` | 同上 |
| "hutao fromhar HTP 19~22ms" | `ENGINEERING.md:209` | 来自另一次代码/环境状态；本轮无法复现（缺 ctx），不能作为当前基线 |
| "gen 段拆成 sgen(CPU)+fromhar(HTP)" | `HANDOVER.md:344` | 该拆分逻辑存在，但运行时走的是 `gen_htp=False` 的回退分支，从未执行 |
| "延迟 1.30s"（多处） | `HANDOVER.md:152` 等 | 无测量点；设置页那个数字是 T_proc，不是端到端 |
| "索引 522MB 在手机上加载" | 历次对话/报告 | 设备上没有任何 `periphery/` 分片，index 实际未启用 |
| "自检 0/5 类失败说明某些录音源覆盖不了" | 上轮 UI 讨论 | 同一时刻引擎 `engineProduced=0`，没有信号可覆盖；该结论不成立 |
| "P9 官方默认 index_rate 0.75 在本机过冲，实测 0.2 最优" | `onnx_role.py` 注释 | 那次扫描是在**有 index 的环境**做的；本机 index 未加载，现在调这个值没有任何效果 |
| "后台续跑，麦克风权限保持" | `RvcViewModel` 注释 | 机制（FGS + `FOREGROUND_SERVICE_TYPE_MICROPHONE`）在代码里成立，但**"切回来不崩"没有被验证** |

---

## 附：证据完整性自检

| 章 | 已实测 | 读代码得出 | 推测 | 未知/BLOCKED | 推测+未知占比 |
|---|---|---|---|---|---|
| Q1 | 5 | 2 | 0 | 0 | 0% |
| Q2 | 6 | 4 | 0 | 1（HTP 对比） | 9% |
| Q3 | 0 | 4 | 1（首包 1.6s） | 3（端到端、注入段延迟、ONNX 模式延迟） | 67% → **说明**：Q3 本质是"运行时行为"，而本轮 App 无法稳定在前台，只能靠代码+算术，这是整份报告最薄的一章 |
| Q4 | 3 | 1 | 0 | 3（温度、功耗、内存峰值/掉块） | 43% → **说明**：容器内读不到 sysfs，App 未运行取不到 meminfo |
| Q5 | 2 | 2 | 1（男→女限制） | 1（桌面对照） | 33% |
| Q6 | 3 | 2 | 1（自检失败原因） | 1（输出延迟） | 29% |
| Q7 | 1 | 1 | 0 | 2（闪退、压力测试） | 50% → **说明**：闪退本身没有数据，这是"用户报了但我取不到"的客观状态 |
| Q8 | 3 | 2 | 1（切模型爆音） | 1（常驻内存） | 33% |
| Q9 | 3 | 0 | 0 | 0 | 0% |
| Q10 | — | — | — | — | 结论章，不适用 |

**总体**：可验证结论 30 条，读代码 20 条，推测 5 条，未知/BLOCKED 12 条 → 推测+未知占 **25.4%**（低于 30%）。Q3 / Q4 / Q7 三章超 33%，原因已逐条写明：都是"需要 App 在前台跑"或"需要容器外的 sysfs"，属环境限制而非没做。

---

## 复现命令清单

```bash
# Q1 基线与构建链
bash tools/audit_q1.sh
unzip -l android/app/build/outputs/apk/debug/app-debug.apk | sort -k1 -rn | head -20

# Q2 ONNX 元数据 / 张量形状 / provider
python3 - <<'EOF'
import onnx
for f in ('.audit_model_tmp/hutao.onnx','.audit_model_tmp/hubert768v2.onnx','.audit_model_tmp/rmvpe.onnx'):
    m=onnx.load(f); print(f, 'ir',m.ir_version,'opsets',[(o.domain,o.version) for o in m.opset_import],'nodes',len(m.graph.node))
EOF
python3 tools/audit_pipeline_bench.py --models .audit_model_tmp -n 15

# Q3/Q5 离线链路与对比
python3 tools/offline_chain.py /workspace/rvc/ht_src.wav --out /tmp/audit_q5
python3 tools/audio_e2e.py /workspace/rvc/ht_src.wav
python3 tools/audit_q5_compare.py --a in.wav --b out.wav --outdir /tmp/cmp

# Q4 长跑
python3 tools/audit_longrun_rtf.py --models .audit_model_tmp --seconds 900

# 设备侧取证（必须切到 App uid，0700 目录）
su -c 'cp tools/audit_collect_device.sh /data/local/tmp/ && chmod 755 /data/local/tmp/audit_collect_device.sh'
su -c 'su 10347 -c "sh /data/local/tmp/audit_collect_device.sh /data/local/tmp"'
su -c 'cp /data/data/com.rvc.app/files/backend_evidence_tmp.txt /sdcard/RVC_UI_Audit/backend_audit/'

# 设备快照（root）
sh tools/audit_device_snapshot.sh /sdcard/RVC_UI_Audit/backend_audit
```

## 产物位置

- 仓库内：`docs/BACKEND_AUDIT.md`（本文件）+ `docs/audit_evidence/`（全部原始输出）
- 手机：`/sdcard/RVC_UI_Audit/backend_audit/`（同一份证据副本 + 设备侧原始日志）

---

## 第二轮附录

本轮（H/M/P/I/C）的报告在 **`docs/BACKEND_AUDIT_ROUND2.md`**。
第一轮的内容保持原样不改，冲突处以第二轮为准（例如 CPU 基准：第一轮 963.99 ms 偏高，
第二轮实测 737.3 ms @ 4 线程 / 523.7 ms @ 6 线程）。

第二轮核心结论：**HTP 复活成功，RTF 0.479**（306.8 ms/块 vs 640 ms 预算），
fromhar 输出与 CPU 参考 cos 0.9997088。


---

## 第三份附录：HTP 启用后的音质实测

**`docs/BACKEND_AUDIT_Q5_AUDIO.md`**

回答"上 HTP 音质会不会变"，全部实测：

- 模型权重/结构 **一个字节没改**（`git diff e784162..HEAD -- *.onnx` 为空）
- HTP vs ORT fp32 参考：**cos 0.9997088 / SNR 32.36 dB / LSD p50 0.225 dB / 电平 −0.283 dB / 延迟 0 样本**
- 音色指纹余弦 **0.999821**
- fromhar **两次独立运行逐字节相同**；而 `hutao.onnx` CPU 路径同一输入连续 5 次 waveform cos 仅 0.11~0.27
- A/B 试听：`/sdcard/RVC_UI_Audit/backend_audit/audio_ab/`

---

## 第四份附录：第三轮（v224）—— 把 HTP 接进 App

**`docs/BACKEND_AUDIT_ROUND3.md`**

本轮六件事：

1. **A1** 部署 617.4 MiB 共享件：`HtpDeploy` 增量复制 + sha256，不静默回退。
2. **A2 关键结论**：**四个 ctx 在 2.47 运行库下全部加载成功（rc=0）**，
   包括两个 2.40 编译的（contentvec_20480 / fromhar）。
   **不需要在 PC 上重新生成任何东西**，A5 不适用。
3. **B3 更正上一轮错误**：`fromhar` 是 **194.4 ms，不是 330 μs**。
   330 来自 `Accelerator (execute) time`，该字段在 detailed 级别下 `unit=1`
   （非时间）。已给出完整字节布局 + 墙钟交叉验证（178~194 ms）。
4. **B2 更正 RTF**：上一轮 306.8 ms / RTF 0.479 拿 hubert（不被调用）冒充了
   ContentVec。真实路径是 `cv 73.3 + rmvpe 82.8 + sgen 6.9 + fromhar 194.4
   = 357.4 ms`，**RTF 0.558**。
5. **D2 更正代码注释**：`onnx_role.py` 里"0.64s→0.043 / 1.28s→0.186"是错的。
   用真正的 ContentVec 实测（n=651）为 **0.6744**。旧数字已删除。
6. **D1 关键认知**：块长与上下文长度是两件事。块长决定延迟（可变）；
   上下文长度由 **ctx 的固定输入尺寸**决定（编译期常量，不可运行时调）。

仍等用户：App 内 `mode=HTP` 验证、逐块耗时、端到端延迟、注入覆盖、闪退取证。

---

## 第五份附录：第四轮（v224.1）—— 补齐数字

**`docs/BACKEND_AUDIT_ROUND4.md`**

1. **Q1 APK 体积**：那 10.34 MB **不是任何文件**，是增量构建在 zip 里留下的
   **12.10 MB 全零空洞**（无中央目录条目引用）。clean 重打 = **98.1 MB**，
   比 v223.2 还小 1.72 MB。ctx 命中 **0**，从未入包。
2. **Q3/Q4 ContentVec 方法学**：0.6744 是**两档之间的相似度**，
   不存在"1.28 档更低"。ContentVec 定长输入 → **"整段基准"不成立**，
   上一轮 M5 的 hubert 数字不可并列。补了**自一致性**：
   0.64 档 0.4961 → 1.28 档 **0.6072（+22%，特征更稳）**；变化集中在窗边界帧
   （0.584 vs 中部 0.701）。
3. **Q5/R1 离线跑 N 块**：新增按钮，固定 wav 走完全相同的 `create()`+`push()`
   链路，**不用麦克风/不用前台/不用注入**，输出 `offline_run.json`
   含 mode / ctxOk / 分级 p50/p95/max / `stats.other`（= Python+Chaquopy+前后处理）。
4. **R2 执行路径一行**：总线页显示 `mode=HTP（ctxOk=4/4）` 或
   `mode=CPU（原因：…）`，颜色区分。

仍等用户：离线跑结果、真实麦克风耗时、脉冲回环、注入覆盖、闪退取证。
