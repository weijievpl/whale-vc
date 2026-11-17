# 第十一轮诊断音频导出契约

## 修改位置与口径
- onnx_role._push_impl：解包后的48k Python边界输入独立写capture_input_48k；它不是Android HAL原始读数，坏类型已被现有逻辑替成静音时，本文件也记录静音。
- 同函数降噪/重采样返回a16后、进入_ACC前：engine_input连续写入，绝对起点取真实_END。没有按640ms窗裁剪，不受静音门/丢窗影响。它不是AGC后的模型输入。
- block：门前window事件；提前返回前gate事件；AGC乘法之后独立agc窗口；所有限幅完成、调用_hub之前独立model窗口。窗口文件不冒充连续录音。
- 删除旧_dump_in_block及其门后的调用；不修改任何推理表达式、模型、配置、UI或依赖。

## 元数据
capture_<session>.jsonl记录session-relative absolute_start_sample、sample_count、sample_rate、window_length、hop_length、overlaps_previous、gate_closed、passed_silence_gate、sent_to_model。
window事件的门结果是null（尚未判定），gate事件为实际含迟滞结果。agc窗口不是模型调用。model_input_absolute_start_sample将独立窗口文件映射回16k轴。
48k与16k是不同采样轴；会话创建wall clock不是硬件录音时间戳。DF3内部延迟未标定，不能用这两个文件的起点差当端到端延迟。
连续流断点/重写抛明确错误，经诊断日志记录，不猜测填零或裁重。磁盘写入失败后的证据完整性UNKNOWN，禁止拿受损会话做严格对拍。
.f32是little-endian float32；.f32.wav使用WAVE_FORMAT_IEEE_FLOAT=3，不再把float字节标为整数PCM。
新文件名刻意不再使用in_raw：现有UI最近录音选择器不会识别这些新文件，本轮禁止改UI，因此旧UI导出入口未迁移，须以本报告的新文件为准。

## 自动验证与证据
6项测试：多窗长/步进及尾部完整重建；真实录音逐位重建；拒绝时间轴缺口；执行真实block静音返回仍留gate和输入；执行真实block在诊断开关前后模型feed与输出逐位一致；执行真实push在诊断开关前后分窗、返回及样本位置一致，并核对16k流起点。
测试模型调用以记录feed的确定性替身隔离，不能冒充真实QNN/ORT真机对拍。
真实录音回放：300992样本，新导出300992，逐位相同；旧完整重叠窗追加模拟348160样本。
expected/new f32 SHA-256均为b0eb3610597357acd353882707e554c95c7d468e8c5e5e99c3c5cf3c890d502b。
旧导出模拟SHA-256=475d13febcd4ed5d55d539ff8a0b5527c7bdd44b523af55b67876c6466dc0da0。
详见docs/audit_evidence/round11/continuity.json、tests_final.txt、gate.txt、source_before/after.sha256。

## 验收边界
已实测：CPython合成/真实录音回放无重复、遗漏、样本错位；静音提前返回有证据；隔离模型调用时真实生产函数数值不变；fast Gate通过。
UNKNOWN：新代码在Android真实录音/Chaquopy/QNN进程中的落盘完整性、额外磁盘I/O对实时调度的影响、硬件时间轴。新增同步写盘一定有额外I/O开销，不宣称零性能影响。
未构建或安装APK，未切前台，不宣称已修复手机上当前安装包。需要后续获准构建及一次正常使用的真机采集，才能完成最后验收。
