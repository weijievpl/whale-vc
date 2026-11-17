# 第十二轮：Android 真机诊断隔离

## 结果边界
Android App进程真实模型回放已实测；不是AudioRecord/AudioTrack实时验收。没有启动Activity、播放、注入或麦克风。实时输出连续性、硬件队列深度、诊断是否明显影响实时体验仍UNKNOWN。不能用下列回放数字代替验收。

## 线程与修改
修改前线程图/风险见ROUND12_DIAGNOSTIC_RISK.md（独立提交89f0d2b）。原open/write/close处于rvc-app-preview→withPy(pyLock)→push/block关键路径。
现为同一音频线程→诊断不可变复制→put_nowait→原音频运算继续；rvc-diagnostic-writer执行Capture及文件操作。128事件/4MiB双上限；任一溢出或写失败停止本次取证，标记incomplete，禁止当完整数据。退出只close(wait=False)，审计线程才等待。默认off，不改UI/音频线程调度/模型配置/推理表达式。复制/GIL/短锁仍有成本。
受控失败仅模拟writer抛OSError，不模拟内核永久卡死、ENOSPC或存储整机故障。有界队列能限制保留载荷，不能保证整个系统存储卡死时音频不受影响。

## 真机命令与原始结果
安装测试APK（versionCode保留242，构建哈希区别）：pm install -r -d /data/local/tmp/r12.apk → Success。
`/system/bin/su -c '/system/bin/am instrument -w com.rvc.app/com.rvc.app.DiagnosticAuditInstrumentation'`
```
INSTRUMENTATION_RESULT: result={"ok": true, "out_dir": "/data/user/0/com.rvc.app/files/round12"}
INSTRUMENTATION_CODE: 0
```
Debug专用Instrumentation通过现有诊断租约独占Python，固定round12_input.wav（用户录音解码16k），真实CPU ContentVec/CPU RMVPE/CPU SineGen/HTP fromhar。key=0 idx=0 rms=.25，threads=6。A/B/C顺序运行，仅一次，未随机排序、无热稳态控制。电量/温度UNKNOWN。每种545次20ms push、18个非静音推理块、20个含flush窗口。其余推理配置相同，非实时墙钟节拍回放。

|模式|块p50/p95/p99 ms（numpy线性百分位）|push p50/p95/p99 ms|丢弃16k样本|最大输入积压16k|输出累加器最大样本|
|---|---|---|---|---|---|
|关闭|237.8 / 266.115 / 271.623|0.076562 / 0.111354 / 252.305798|0|9920|4000|
|开启|248.15 / 291.07 / 304.534|0.238229 / 0.713531 / 267.977138|0|9920|4000|
|模拟写失败|261.2 / 374.82 / 406.644|0.094635 / 0.228042 / 327.620887|0|9920|4000|

开启writer事件耗时p50/p95/p99=0.158672 / 1.511766 / 4.216896 ms（含实际Capture操作和内存哈希，不是单次syscall）。队列峰值204800字节/54事件。模拟失败error=`OSError('simulated diagnostic disk write failure')`，推理完成、complete=false，不能把空hash字典相等认作验证通过。
输出累加器不是AudioTrack硬件队列。丢弃0不是AudioTrack underrun0。off/on/fail依序性能变慢，可能有温度/调度混杂，因果UNKNOWN；不宣称无明显干扰。

## 完整性
on complete=true。48k流523200样本，16k流174400样本。每个stream事件起点等于上一事件终点；末端与内存计数相等；全部raw与IEEE_FLOAT(format=3)WAV data逐字节一致。
writer实际收到的不可变内存载荷增量SHA与最终磁盘SHA相等（不等于HAL缓冲原始音频验证）：
- capture_input_48k d9ee0d495977ff6d254ff4771d47576086c42a5a793ed643c22b20f39b2715f5
- engine_input a0730901bf804ebb14d532df923e97cdf329beb02dacc5a8179ef658dc5b7fa1
18个AGC窗口、18个model窗口均逐文件验证SHA与WAV data；20个window/20个gate，其中2个closed，不漏门事件。窗口16k样本轴与流事件轴一致。未验证HAL timestamp与跨采样率硬件时延。
所有原始JSON、raw、WAV位于/storage/emulated/0/RVC_UI_Audit/round12/device/。摘要device_summary.json保留逐文件样本/sha/格式检查。

## 测试和构建
新增writer tests 3/3；更新R11 tests 6/6。模型替身回归仅证明数值隔离，非真机实推理对拍。原类型16项、gamma测试、fast Gate通过。build.txt: BUILD SUCCESSFUL in 1m13s。AST检查原有函数仅_diag_capture/_diag_stream/_diag_window/reset改变，reset只增加诊断非阻塞关停。
APK SHA256=92148a477f67448ac7c168059ce504e7b7f850be07881d2845ca9029e240e364，路径/storage/emulated/0/RVC_UI_Audit/round12/rvc-round12-diagnostic.apk。

## UNKNOWN及下一步
真实麦克风三模式同输入需要可重复的声学输入/输入注入夹具；用户重复朗读不是逐位同输入。当前没有AudioTrack真实队列/硬件timestamp/实时连续性三模式数据。未改音频调度、UI，也没有把App切前台。Debug shell入口仅回放；生产默认关闭。若要新实时采集，需后续显式启用诊断会话入口（本轮未改UI），并由用户手动启动；不能让用户以为此APK默认会录诊断。
