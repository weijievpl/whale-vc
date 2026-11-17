import pathlib,json,collections,hashlib,shutil,zipfile,numpy as np
P=pathlib.Path('/workspace/rvc_benchmark_v1_1');D=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1_1');a=json.load(open(P/'asr_results.json'));q=json.load(open(P/'audio_results.json'));run=json.load(open(D/'device/results.json'));rows=[json.loads(s) for s in (P/'pilot_manifest.jsonl').read_text().splitlines()];assert len(a['results'])==20 and len(q)==20
summary=[]
for lang in sorted(set(r['language'] for r in rows)):
 pairs=[r for r in a['results'] if r['language']==lang];m=[r for r in q if r['language']==lang];clips=[r for r in run['results'] if r['language']==lang]
 rec={'language':lang,'n':2}
 for kind in ['input','output']:
  scores=[r[kind]['scores'] for r in pairs];rec[kind+'_CER']=sum(x['character_edits'] for x in scores)/sum(x['reference_characters'] for x in scores)
  wer=[x['wer'] for x in scores];rec[kind+'_WER_macro']=float(np.mean(wer)) if all(x is not None for x in wer) else 'UNKNOWN: CJK no word tokenizer'
 rec['delta_CER']=rec['output_CER']-rec['input_CER'];rec['clipped_fraction_max']=max(r['audio']['clipped_fraction'] for r in m);rec['zero_20ms_frames']=sum(round((z['end_s']-z['start_s'])/.02) for r in m for z in r['audio']['zero_20ms_intervals']);rec['F0_jump_candidates_over600c']=sum(r['audio']['f0_adjacent_jump_over_600c'] for r in m);rec['octave_candidates']=sum(r['audio']['f0_octave_candidates_1100_1300c'] for r in m);rec['dropped16']=sum(r['dropped16'] for r in clips);rec['duration_delta_s']=[r['duration_delta'] for r in m]
 summary.append(rec)
print(json.dumps(summary,ensure_ascii=False,indent=2));(P/'language_results.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2))
lines=['# V1.1 20段试运行：真实转换基线','', '**状态：20/20真实转换和原音/输出ASR完成；不通过自动扩大运行的条件。未作听感验收，不运行完整development，不触碰holdout。**','', '每语言development原manifest顺序前2条，非随机优选。10语均受Whisper multilingual tiny支持。正式推理未改，采用预登记key0/idx0/rms.25、6线程、Gamma/EQ/降噪开启；不是用户当前UI个人预设。保护未生效、索引未加载。CPU ContentVec10240+CPU RMVPE+CPU SineGen+HTP fromhar。旧mode字符串中的hub+gen不能当hub在HTP，engine_info明确ContentVec ORT。','', '|语言|原音CER|转换CER|增量|原音WER宏均值|转换WER宏均值|F0跳变候选|丢样本|','|---|---:|---:|---:|---|---|---:|---:|']
for r in summary:lines.append('|%s|%.4f|%.4f|%+.4f|%s|%s|%s|%s|'%(r['language'],r['input_CER'],r['output_CER'],r['delta_CER'],r['input_WER_macro'],r['output_WER_macro'],r['F0_jump_candidates_over600c'],r['dropped16']))
lines+=['','## 分语言判读']
for r in summary:
 lines+=['### '+r['language'],f"2段转换完成；CER {r['input_CER']:.4f} → {r['output_CER']:.4f}。F0跳变候选{r['F0_jump_candidates_over600c']}，八度候选{r['octave_candidates']}；PCM master削波比例最大{r['clipped_fraction_max']}；20ms全零帧{r['zero_20ms_frames']}。输入输出长度差秒={r['duration_delta_s']}。",'模型语言能力：UNKNOWN，未核实目标音色训练语言；引擎总体转换损伤：以原音/输出同ASR差异作为线索，不能单独归因；前后处理贡献：UNKNOWN，本轮未做消融；听感及辅音：待人工，不因分数或削波为0判合格。']
lines+=['','## ASR与指标口径','ASR openai/whisper-tiny，多语言版本（非tiny.en）。观察到revision 169d4a4341b33bc18d8881c4b69c2e104e1cc0af，所有实际加载文件另有SHA；CPU float32/4线程、明确指定语言、task=transcribe、greedy beam1、do_sample=false、max_new_tokens440、无时间戳；torch/transformers版本见asr_results.json。10语全部支持不等于10语识别准确，tiny仅初筛。','CER按字符编辑数/参考字符数汇总；WER表为两片段宏均值，中日语UNKNOWN而非假分词。规范化复用冻结评分器：NFKC/casefold、去标点、保留重音/ё/词内撇号；数字口语化、日本同音异写、外语专名仍有评分偏差。原文/识别稿/规范化文本全保留。','F0轨迹使用冻结NACF代理，不是RMVPE真值；跳变与八度只是候选，不能自动认定发颤。全零区间不等于异常掉音。保存逐块真实F0曲线、输出全F0代理、边界能量变化/样本跳变/削波和高频能量。基础失真只覆盖可观察信号异常；电流感、辅音损伤、语言模型幻听无法仅凭这些数值确认。','块边界用当前不变引擎540ms样本轴；这是离线文件时间轴，非硬件时间戳/端到端延迟。没有新增窗口dump或诊断框架。','', '## 复现与失败记录','convert_pilot.py只调用现有create/push/flush，源IEEE_FLOAT使用RIFF读取，未更改原文件；48k输入准备按既有离线入口线性重采样，每20ms喂入。保留末尾flush，时长差如上，不裁剪或填假声掩盖。','第一次因Python wave不支持IEEE_FLOAT失败，仅修一次性runner。第二次20段均已成功并落盘，最终对Chaquopy虚拟__file__哈希失败；恢复已有progress与逐条result，不重跑/不丢弃成功结果；最终Instrumentation code=1不能写成全程无错误。源码和APK哈希/模型哈希另存run_metadata.json/device/results.json。','', '## 公平性与验收','未改正式引擎/模型权重/音色配置，未安装新APK、未启动Activity/麦克风/播放/注入。固定20片段只取development，holdout未用于本轮转换/ASR。原始master float32、PCM16试听副本、输入字节与SHA全部保留，没做单独归一化。','20条公开素材只够试运行，不能代表每种语言总体质量，更不能把目标模型能力与引擎算法/后处理贡献分开。当前不宣布试运行音质通过；继续完整development须先审核逐语言ASR异常及人工试听。','试听目录listening/<language>/<id>/下原音original.wav、converted.wav、官方transcript.txt、metadata.json；listening/index.html便于切换。','人工表格检查：吐字/辅音、发颤、断续、音量跳变、电流/水声/拖音/新伪影。标明时间点，不重新录音。']
(P/'benchmark_report.md').write_text('\n'.join(lines))
for n in ['pilot_manifest.jsonl','asr_pilot.py','convert_pilot.py','measure_pilot.py','run_metadata.json','asr_revision.json','asr_results.json','audio_results.json','language_results.json','benchmark_report.md','asr.log','metrics.log']:shutil.copyfile(P/n,D/n)
# Hash actual delivered audios plus frozen pilot manifest; no self checksum recursion.
f=list((D/'listening').rglob('*.wav'))+list((D/'device').rglob('converted_float32.wav'))+[D/'pilot_manifest.jsonl'];(D/'pilot_checksums.sha256').write_text(''.join(hashlib.sha256(p.read_bytes()).hexdigest()+'  '+str(p.relative_to(D))+'\n' for p in sorted(f)))
with zipfile.ZipFile(D/'pilot_listening.zip','w',zipfile.ZIP_DEFLATED) as z:
 for p in (D/'listening').rglob('*'):
  if p.is_file():z.write(p,str(p.relative_to(D)))
 z.write(D/'benchmark_report.md','benchmark_report.md')
