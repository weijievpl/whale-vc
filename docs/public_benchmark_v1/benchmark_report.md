# RVC 多语言公开基准 V1：建立结果

## 已完成
200段核心：10语言各20；另20段原始长句。原始WAV、官方完整文本、固定revision、原始member ID、时长、率、SHA256和许可已冻结。原音未降噪、未裁切、未标准化音量；不使用个人录音。本轮无正式引擎/模型/参数/音色变更。

## 复现
在本目录执行：
```
sha256sum -c dataset_checksums.sha256
python3 restore_frozen.py
python3 test_benchmark.py
python3 benchmark.py --partition development --result dev_input_health.json
python3 benchmark.py --partition development --outputs /absolute/run/outputs --hypotheses /absolute/run/asr.jsonl --result /absolute/run/results.json
```
outputs命名为manifest的id.wav；hypotheses每行含id/text。评分器能计算CER、适用语言WER；本轮没有可靠固定ASR推理器，所以不是一键自动ASR全链。必须对原音也跑同一ASR，报告输入WER/CER、转换WER/CER与增量，避免把ASR自身错误全算引擎问题。
restore只下载原manifest member，哈希不符立即失败；不自动挑替代样本。首次acquire在manifest存在时拒绝重选。远端未来删除仍可能使重下载不可用，当前本地副本及哈希可验证。

## 指标边界
input_health_results是实际原音测量，包含全F0 proxy曲线/有声比/600c跳变及八度候选、20ms全零段、削波、峰值、高频能量。NACF不是RMVPE也不是标注F0，纯正弦校验不代表所有语言可靠。octave候选不自动判不合理；唱腔/真实跳调须上下文检查。
输出边界指标可计算但需真实引擎输出时间轴，不能仅按固定hop伪造；重叠抵消需真实窗口对及时间映射。高频比例不是高频失真结论，静音不是掉帧结论。所有尚未识别的噪声/音色相似度/细节损失=UNKNOWN。

## 本轮没有冒充完成的项目
baseline_results.json明确n_rvc_outputs=0，所有RVC质量数字UNKNOWN。没有跑200段当前App转换，没有下载并固定多语言ASR权重，没有目标说话者干净参考和固定embedding模型；故角色相似度UNKNOWN。VoxPopuli/Common Voice未实际纳入，连续数分钟自然演讲压力集待建。原始文本未逐条听校，原音洁净度未人工验收。

## 公平性
每次run保存源码revision+dirty diff、所有模型/ctx/运行库SHA、实际provider、音色/生效参数、输入manifest哈希、输出格式、设备/温度/线程和逐文件输出哈希。拒绝覆盖旧run。只改一个因素，不给实验组单独归一化。目标音色未知不能偷偷补默认。JSON配置是预登记方案，不是已运行结果。
按原始句ID全语言统一SHA分区：development 116段、holdout 84段，避免同句不同朗读/翻译跨区。公开语料可能已被ASR训练使用，因此不是模型泛化独立证明。holdout不用于调参；输入健康检查不包含引擎试验。若反复看holdout结果调参则废止其独立验收资格。

## 验收答案
- 10语言有效文件：是，格式/时长/样本/校验已实测；干净程度须人工。
- 可信来源和官方文本：是，不是自动转写；标注准确性非绝对保证。
- 重复下载/校验：固定revision+member+SHA可恢复，当前本地可校验；远端永久可用不保证。
- 版本公平比较：有固定输入与比较协议；实际run必须锁模型/参数/输出时间轴才能通过。
- 自动吐字/音高/连续性：文本评分器与音频proxy已实现；ASR自动识别、真实引擎基线和时间轴对接尚未完成。
- 人工必需：辅音清楚度、自然度、发颤、电流/水声/拖音、新伪影、角色音色及标注核听。

结论：数据固定部分完成；自动端到端多语言质量基准尚未完整验收，不宣称引擎音质改善。
