# 来源、版本、许可与下载

## 实际使用：Google FLEURS
官方发布 https://huggingface.co/datasets/google/fleurs ，固定 revision `70bb2e84b976b7e960aa89f1c648e09c59f894dd`（不是宣称最新版本）。原始发布标注CC-BY-4.0。许可 https://creativecommons.org/licenses/by/4.0/ 。署名：Alexis Conneau, Min Ma, Simran Khanuja, Yu Zhang, Vera Axelrod, Siddharth Dalmia, Jason Riesa, Clara Rivera, Ankur Bapna；FLEURS: Few-shot Learning Evaluation of Universal Representations of Speech, 2022, https://arxiv.org/abs/2205.12446 。
保留署名、来源及许可链接；转换衍生音频须注明转换及参数，不暗示Google或录音人背书。数据许可不等于角色模型许可或人格权授权。
每个条目保存官方raw_transcription（TSV第3列）和normalized transcription（第4列），不是ASR生成稿。原WAV字节未修改；时间/采样率由文件实读。TSV与README快照在sources/。
下载：固定revision的 `data/<language>/test.tsv` 和 `data/<language>/audio/test.tar.gz`。流式读取tar，只保存入选完整WAV，不解压任意路径。首次选择按固定archive顺序，3–20秒取前20个有效样本，>=20秒取前2个压力样本；这是固定便利样本，不代表随机抽样的语言总体。

## 核实但本V1未纳入：Mozilla Common Voice
官方 https://github.com/common-voice/cv-dataset 说明通过Mozilla Data Collective浏览器/API/SDK下载： https://mozilladatacollective.com/organization/cmfh0j9o10006ns07jq45h7xk 。语音数据集通常标CC0-1.0；仓库代码MPL-2.0不能混作语音许可。本轮没有选定/下载某个Common Voice release，实际使用版本=NONE，10语言在某个固定release的逐项可用性=UNKNOWN，不算覆盖。不得绕过下载条件，也未读取凭据。可在后续独立补充集固定release和client_id后提高口音/说话者覆盖。

## 核实但本V1未纳入：VoxPopuli
官方 https://github.com/facebookresearch/voxpopuli ，核查commit `f7a3bb98d664e1d031763ec4f7639c4a530c64e9`。README许可表区分：Data CC0；code/pretrained models CC-BY-NC-4.0；原欧洲议会录音另有legal notice。不能把根LICENSE直接套给数据，也不能把数据CC0套给预训练模型。
公开ASR标注覆盖本任务的英语/德语/法语/西语/意语；葡语只有无标注音频，中文/日语/韩语/俄语不在该ASR表，不能声称覆盖10语言。
官方流程：`python -m voxpopuli.download_audios --root ROOT --subset asr`；`python -m voxpopuli.get_asr_data --root ROOT --lang en`。产出含ID/transcript/speaker ID的TSV；原音是欧洲议会自然演讲。需要实际下载、对齐、冻结后才纳入；本轮NONE。FLEURS长句是独立替代材料，不冒充自然演讲。
