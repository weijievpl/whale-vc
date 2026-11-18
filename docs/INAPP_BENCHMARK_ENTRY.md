# App 内公开基准入口（Debug）

提交：`09bb3fa`

## 目的与边界

- 入口只存在于 `src/debug/python/benchmark_runner.py`；Release APK 不会打包该运行器。
- 按固定顺序：最小生命周期 → 单段真机 RVC → 三段真机 RVC。
- 本提交**没有**修改 `onnx_role.py`、模型、index、sid、F0 后端、静音门、key、rms_mix、index_rate 或任何 Release Manifest/代码。
- 不运行 116 段 development 或 84 段 holdout。

## 如何触发

1. 正常打开已安装 Debug RVC App。
2. 设置页连续点版本号 5 次，进入“调试”。
3. 在“公开基准真机入口（Debug）”依次点击：
   - `开始基准最小生命周期验证`
   - 确认状态为 `FINISHED` 后点 `开始单段真实基准测试`
   - 只有单段状态为 `FINISHED` 且结果 JSON 内 `status=OK` 后，点 `开始三段真实基准测试`

按钮只在 Debug 构建可见；任务运行在 `viewModelScope + Dispatchers.IO`，不创建新的 Activity/Service/Provider，不录音、不播放、不注入。

## 真实链路

`DebugScreen → RvcViewModel → PreviewSession.DiagLease → RvcCore.pyBenchmarkRun → Chaquopy benchmark_runner → production onnx_role.create/push/flush/reset`

Runner 每段包裹 production role 的 `_hub`、`_f0` 与实际 generator `run`，记录 ContentVec、RMVPE、Generator 的真实调用次数。输入以字节复制存档，转换输出为新写的 PCM16 mono 40k WAV；不会回放或复制旧输出。

## 证据位置

- App 私有最新状态：`/data/user/0/com.rvc.app/files/benchmark_inapp_latest.json`
- App 私有活动任务记录：`/data/user/0/com.rvc.app/files/benchmark_inapp_active.json`
- 每次任务目录：`/sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/inapp_debug/<task_id>/`
  - `task_state.jsonl`：`START → RUNNING → FINISHED` 或 `FAILED`
  - `<sample_id>/input_frozen.wav`：冻结输入的字节副本
  - `<sample_id>/converted.wav`：新的 RVC 输出
  - `<sample_id>/result.json`：SHA-256、调用次数、block_timings、输出格式、时长、非有限/全零检查、异常
  - `results.json`：本次任务总汇

如果 App 在 `FINISHED/FAILED` 前被终止，下次构造 ViewModel 时将活动记录写为 `INTERRUPTED`，不伪装成功。

## 尚未验证

本说明仅记录代码和构建验证；尚未通过用户点击产生最小/单段/三段的真机执行证据。因此 116/84 段保持未执行。
