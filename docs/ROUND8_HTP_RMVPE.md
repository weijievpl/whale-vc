# 第八轮：HTP RMVPE 错误音高——对拍与安全回退

> 版本：v237（`f74529c`）  
> 本轮原则：先保存原始张量并对拍；在没有得到 HTP 原始输出前，不按猜测重排或修 ctx。

## R1 最小对拍

### 结论

**已完成设备内原始张量 dump 工具；真实 HTP vs CPU 张量结果尚未产生，等待用 v237 的 Debug 按钮运行一次。**

### 证据（已有）

```text
$ nm -D --defined-only libgsv_qnn.so | grep gsv_
gsv_execute
gsv_in_bytes
gsv_in_name
gsv_in_type
gsv_out_bytes
gsv_out_name
gsv_out_type
...
```

`libgsv_qnn.so` 不导出 rank/dims/shape，只有 bytes/type/name。因此旧代码
`raw.reshape(-1, 360)` 没有运行时维度元数据支持，不能被当作已验证布局。

此前同一真实采集的数值证据：

```text
start16   RMVPE(CPU)  App(HTP)
25920      119.2      557.5
34560      119.0      450.3
164160       0.0      952.4
406080       0.0     1010.0
449280       0.0      760.4
```

### 过程

新增 `onnx_role.f0_ab_dump_raw()`：

- 选五段：0、1 为正常男声；4、8、10 对应此前异常/CPU 静音时段。
- 存 `mel_blk*.f32`：实际送进 HTP 的 `(128,64)` `float32`，含 min/max/mean/有效列数。
- 同一 raw 同时送 HTP ctx 与 ORT `rmvpe.onnx`，分别存 `htp_blk*.f32` / `cpu_blk*.f32`。
- manifest 记录 HTP 的 `gsv_out_bytes/type_id/name`；元素数除以固定 360 得到 T，未猜排列。
- `tools/analyze_qnn_raw_dump.py f0 DIR` 对全部候选排列（线性 TB、BT 转置、time/bin 翻转等）逐个输出整体余弦、逐帧余弦、argmax 一致率、最大概率中位数；脚本不选任何一种作为正式布局。

### 状态

**工具/代码已构建并安装；真实对拍数据等待用户操作。**

## R2 精度分支

### 结论

**未进入。** R1 尚未判定布局、精度、或模型语义不一致三者中的哪一个。

### 证据

```text
model-builder/convert.py:160
snpe-onnx-to-dlc --input_network ... --float_bitwidth %s ...
model-builder/README.md:192
--float_bitwidth 32
```

这只能证明构建脚本默认请求 `float_bitwidth=32`；不能证明当前
`rmvpe_fp32_64.bin.bin` 的每个节点在 HTP 上实际为 FP32，也不能证明是否有 FP16
量化或 backend 精度回退。

### 过程

已定位转换入口和默认参数，但遵守 R2 前置条件，没有在 R1 未判为精度问题时擅自
改转换参数或 dump 中间层。

### 状态

**未知，等待 R1。**

## R3 CPU F0 兜底

### 结论

**正式路径已改为 ORT CPU RMVPE（6 线程）；ContentVec、SineGen、fromhar 保持原 HTP/CPU 分工。**

### 证据

代码路径：

```text
onnx_role.py:1018-
self.f0_backend = _F0_BACKEND_REQUEST  # 默认 cpu
self.s_f0 = self.o.session(.../rmvpe.onnx, 6)

onnx_role.py:_f0()
if self.use_htp and f0_backend == 'htp':  # 只有显式 HTP 实验才走 ctx
    ... gsv rmvpe ...
else:
    ... self.s_f0.run({'input': mel}) ...
```

构建验证：

```text
./gradlew clean assembleDebug --offline --max-workers=1 --no-daemon
BUILD SUCCESSFUL in 1m 45s
49 actionable tasks: 49 executed
```

APK：

```text
SHA-256 c2d0ef3eb59b75eae617344666128959abd92e89f25b7df85395dc4c873ed79a
/sdcard/RVC_UI_Audit/rvc-v237.apk
```

安装验证：

```text
Success
versionCode=237
versionName=0.4.195a
```

### 过程

- 拆分 `use_htp` 与 `f0_backend`：前者仍控制可用 HTP 加速件；后者只控制 F0。
- 新默认 `cpu`，并在 `engineInfo` 写 `f0_backend=CPU（原因）`。
- 设置页在引擎运行时显示实际 F0 后端；HTP 条目可见，但 R1 未通过前点击不会进入正式路径。
- CPU F0 是串行调用；**尚未实现与 ContentVec 双线程并行**，因为需要先取得 App 内 p50/p95 基线，不能凭理论声称加速。

### 状态

**代码、构建、安装已验证；App 内 60 块 p50/p95/RTF 与 f0=108–120Hz 等待用户跑离线原始采集验证。**

## R4 启动运行时守卫

### 结论

**已实现 220Hz 正弦 HTP↔CPU guard；HTP F0 未来被显式启用时，频率差>8% 或有声帧数差>20% 会自动降级 CPU。**

### 证据

`onnx_role.py:_f0_guard()`：固定 16k/0.64s/0.1 幅度 220Hz；CPU 与 HTP 都用
`[1,128,64]` mel；比较中位 Hz 和 voiced frame 数。结果进入 `_F0_GUARD_REASON`，
由 `info()` 输出给 UI。

### 过程

守卫不尝试 transpose、不尝试根据“有声帧更多”挑排列，只比较两条固定契约路径。
男声 guard 需要可随 APK 合法分发的样本；当前没有，因此男声场景由 R1 的真实采集 5 块
raw dump 覆盖。

### 状态

**代码已构建；HTP 被手工启用时的 guard 真机执行结果等待 R1。**

## R5 ContentVec HTP 对拍

### 结论

**已实现原始 embedding dump 与离线逐帧余弦工具；尚无设备结果，不能声称 ContentVec HTP 正确。**

### 证据

- `contentvec_ab_dump_raw()` 固定 20480 输入，保存 HTP `float16` 实际输入与 CPU
  `float32` 对应输入、两侧 embedding、运行时 bytes/type 元数据。
- `tools/analyze_qnn_raw_dump.py cv DIR` 输出：逐帧 cosine mean/p10/p50/p90 和 max abs。

### 过程

正式 HTP 路径本来明确把 ContentVec 输入转为 `float16`；CPU ONNX 接收 `float32`。
工具将此差异写进 manifest，而不是隐瞒为“相同 dtype”。输出按固定 embedding 维度 768
由元素数反推帧数。

### 状态

**等待 Debug dump；均值是否 ≥0.99 未知。**

## R6 key

### 结论

本轮没有改 key。+11 半音保留为此前 VoiceProfiler 的经验模型中心计算结果，不把“接近上限”直接当作 bug。

### 状态

**读代码得出；模型真实 f0_center 未知。** 若用户提供干净胡桃原声 ≥30s，可提取其中位 f0，写入 `config.json:f0_center` 作为可追溯模型中心。

## 当前后端状态

| 项 | 状态 |
|---|---|
| Kotlin→Python 输入传递 | 已修复并有 16 项单测防线 |
| HTP RMVPE | 已确认错误，根因（布局/精度/模型语义）仍未知 |
| 正式 F0 | CPU ORT 安全回退，需 App 内离线验证性能与数值 |
| ContentVec HTP | 未验证，不宣称正确 |
| Index/periphery | 仍缺失，idx 无效 |
| 自动 key | 未改；210Hz 是经验值，不是训练统计 |
