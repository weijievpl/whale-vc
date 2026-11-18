# RVC 深度诊断 V2 — 实测交付与边界

## 执行范围与时间
开始 2026-11-17T23:45:11+00:00；收尾 2026-11-18T00:25:01.999165+00:00；墙钟 2391 秒。未完成三小时连续负载；没有用休眠或重复跑数凑时长。CPU HAL单次读数达到96.1°C，因此不追加高负载；电池最高39.7°C，监控79次。ThermalStatus为0不能排除短时降频。监控含其他系统负载，温升不能全归因RVC；无连续长跑RTF/OOM验收。

正式源码基线895700a，git diff --quiet 895700a -- android通过；模型/正式配置不变。实验仅development；不使用holdout、不启动Activity、不读其他App私有目录。

## A 环境：结论 / 证据 / 过程 / 状态
结论：CPU ContentVec10240、CPU RMVPE、CPU SineGen、HTP fromhar；key0 idx0 rms.25 六线程；Gamma/EQ实际启用；DF3模型缺失而实际未启用。
证据：snapshot/snapshot.json 原文 `"denoise_requested": true, "denoise_actual": false`；含模型大小/sha和engine_info原文；environment_initial.txt / environment_final.txt和monitor.txt含battery、频率、meminfo原始输出。
过程：App进程创建真实会话并读取实际对象，核对当前和V1.1哈希；未通过请求开关推断实际后端。
状态：已实测。精确长期峰值内存/持续降频/OOM/真实音频延迟 UNKNOWN；无设备I/O路径。

## B 9段全零：结论 / 证据 / 过程 / 状态
结论：这9段在本配置下全部因块级静音门提前返回零，而非语言不支持或生成器未出声。
证据：device/results.json逐窗口原始RMS/peak/threshold/hold/early_return_reason/stage_calls。baseline 156/156门关闭，hub/f0/gen各0；旁路156/156各阶段调用，9/9输出非零。instrumentation_gate.txt原文 `INSTRUMENTATION_CODE: 0`。
过程：每段同输入同参数两次；唯一变量SILENCE_RMS在独立进程暂设0，finally恢复；不归一化。保留全部失败样本。实验关闭门不是推荐的生产修复，仍可能放大底噪。
状态：已实测，因果成立；旁路后的听感合格与否 UNKNOWN。

|文件ID|窗口数|baseline门关闭|旁路Generator调用|
|---|---:|---:|---:|
|fleurs_cmn_hans_cn_10026684690566417990|20|20|20|
|fleurs_cmn_hans_cn_10040380210557600780|16|16|16|
|fleurs_en_us_1003119935936341070|20|20|20|
|fleurs_en_us_10233995782544396174|8|8|8|
|fleurs_fr_fr_10138021779681596478|16|16|16|
|fleurs_fr_fr_10174413140250646001|14|14|14|
|fleurs_ko_kr_10015989594226850325|23|23|23|
|fleurs_ko_kr_10107840715193359973|24|24|24|
|fleurs_ru_ru_10011799110630615565|15|15|15|

## C 胡桃条件：结论 / 证据 / 过程 / 状态
结论：sid int32[0]实际传入fromhar，sid反事实0→1在CPU/HTP均改变输出；条件生效，但不能证实第0行是胡桃。
证据：device/results.json condition/runtime_contract，generator/w000_sid.npy及speaker1反事实raw；checkpoint_metadata.json显示109×256 embedding、v2/40k/200epoch，无speaker map。checkpoint_weight_comparison.json `named_matched=247,equal=247,total_initializers=353`。
过程：安全weights_only读取原PTH，按名对照权重及emb表；运行时枚举输入与捕获feed；单独改sid做反事实，不部署sid1。speaker_source_audit.md是较早只读子审计，其PTH未读取/ctx待确认部分已被本节新证据更新。
状态：条件传递/部分权重同源已实测；sid0身份/预期角色能力 UNKNOWN。目录名胡桃不构成身份凭证，109行不证明模型错误。缺训练speaker map、原始发布来源或可信目标声参考，不伪造相似度。

## D 发颤/模糊：结论 / 证据 / 过程 / 状态
结论：不能锁定唯一根因；短窗口上下文、F0历史重叠和包络重建仍是候选，不继续扩大相位实验。
证据：feature_check.json：同模型同输入App与原生CPU的三次特征mean cosine均1.0，最大绝对误差3.3080578e-5；10个同位重叠区不同上下文mean cosine .2773601443。frontend/results.json记录实际F0曲线；quality_metrics.json保留逐边界能量/跳变候选。
过程：同固定ContentVec输入对拍排查封装错误，按实际起点取重叠；公共德语单变量旁路F0跨块插值、RMS；保留WAV，不凭余弦宣布清晰度。既有100ms历史重叠问题尚未正式修复；同位特征差异受边缘/上下文影响，不等于模型错误。
状态：数值差异已实测，听感与因果优先级为推测。单样本ASR不是听感验收；原始发音细节/音色仍需试听。

### 正确解码后的德语识别对照
Whisper tiny，与V1.1同固定权重，CPU float32/4线程/显式de/greedy/transcribe。完整模型哈希/参数见asr_results.json。下表比例不是百分数，单段n=1，非独立泛化结论。
|文件|CER|WER|
|---|---:|---:|
|00_original.wav|0.0467|0.2174|
|01_app_HTP.wav|0.6067|0.8696|
|02_app_CPU_generator_EXPERIMENT.wav|0.5600|0.7391|
|03_no_F0_cross_interp_EXPERIMENT.wav|0.6000|0.8261|
|04_no_RMS_EXPERIMENT.wav|0.5333|0.6087|
|05_whole_reference_NOT_single_variable.wav|0.2733|0.6087|

整段reference同时改变上下文、前后处理等多个变量，只提示有改善空间，不能归因某一模块。旁路F0不构成全面改善；noRMS也只是内容识别候选，不能直接关闭正式RMS。

## E CPU/HTP：结论 / 证据 / 过程 / 状态
结论：同生成器权重和完全相同feed下HTP与CPU高度接近；不支持把本样本模糊全部归于fromhar数值误差。
证据：generator/results.json逐12窗cos .9998397827–.9998977780；generator_timing_summary.json CPU p50/p95 543.9702605/561.0668408ms，HTP 89.4606770/96.8468462ms，n12。generator_corrected_comparison.json整链496800样本cos .9999001974、max绝对差 .01405748725、差值RMS .0015564542。
过程：从实际hutao.onnx裁切SineGen/随机输入边界，无权重改动；使用捕获的phone/pitch/sid/noise/har，确认两轮feed逐位一致。仅这一生成器变量对拍；不是整个标准RVC实现一致性证明。
状态：已实测；n12非热稳态性能；标准PTH端到端、角色身份及音质等价UNKNOWN。

## 必要勘误：诊断WAV标头
结论：旧_write_f32_wav把float32 payload写成整数PCM32标头(format1)，常规播放器/分析会误解，可能制造诊断音频的强噪声。不能据此证明真实AudioTrack也有相同错误。
证据：artifact_header_corrections.json 24个副本；data_payload_unchanged=true。仅派生副本改format=3，原文件不覆盖；新的listening为正确PCM16。INVALID_HEADER ASR保留但作废。
过程：检查RIFF fmt/data，并按float原始字节重新解码/生成试听，再重跑ASR一次。
状态：已实测。V1.1正确PCM16 ASR不受影响；其错误float master读出的非零RMS/F0/削波指标作废。全零的9段和调用0不受影响。新原音也不允许按PCM32误读。本轮未修正式导出函数。

## F 交付 / 异常索引 / 成功率
- anomaly_index.json：9段逐窗静音起点、持续长度、德语边界候选；候选不等于听觉异常。
- experiment_configs.json：每组输入/唯一变量/条件；snapshot含模型哈希；all_artifact_checksums.sha256含所有原始输出和试听文件。
- listening/gate：9组原音、baseline静音、旁路版；listening/public_de：原音、HTP、CPU生成器、noF0、noRMS、非单因素整段reference；listening/generator：逐窗对拍及sid1反事实。
- 静音因果18/18实验结果存在；9/9旁路恢复非零（不是9/9音质合格）。generator12/12完成；固定CV3/3对拍完成；主观音质验收0项确认。

## A–H最终回答与优先级
A：9段全零由门限在AGC前拒绝全部有效低电平语音造成，156窗因果对照成立。
B：sid0条件正确按当前代码传递并生效；它是否是胡桃UNKNOWN。
C：“只变调”的唯一原因UNKNOWN。不能用key0基准证明实际key11效果；speaker map缺失、无index、内容/包络不稳均为候选，不能据此私改speaker或key。
D：发颤候选为同位F0/内容上下文差异及拼接，历史重叠有代码问题；未证明唯一主因，HTP生成器数值差异不支持主要归因。
E：吐字模糊候选为短上下文特征和前后处理；整段reference CER .2733 vs App .6067只是多变量线索，不是模块因果证明。
F：生成器子路径近似一致；完整标准离线链路不等价，不能称已通过。
G：已证实静音门、导出标头错误、DF3未启用、sid条件生效和生成器对拍。身份/主观音质/端到端延迟/三小时稳定性仍UNKNOWN。
H：优先低电平有效语音被门限阻断；不能简单取消门作为最终方案。

下一轮三个最值得做的实验（不是本轮正式变更）：
1. 在development固定语音与真实底噪上验证输入电平自适应门/迟滞，保持原音不归一化，防止靠开门引入持续幻觉声。
2. 找到原训练speaker map与可信胡桃参考，固定身份后比对原PTH标准推理；不遍历109个sid猜身份。
3. 同权重同时间轴仅改变ContentVec上下文，并与F0历史去重单独对照，保留辅音/颤动听感材料；不扩相位实验。
