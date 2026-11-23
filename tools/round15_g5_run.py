#!/usr/bin/env python3
"""Round15 cont-4 driver: G5a/b/c metrics, representative WAVs, G1 reference render.

G5 = model always runs (no pre-model gate); only the OLA output is attenuated by
a 10 ms attack / 150 ms release, -40 dB floor gain curve. Block scheduling, RMS
envelope, gamma, EQ and limiter stay as in the R7 replica.
"""
import argparse,hashlib,json,math,pathlib,sys,time,wave
import numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');BASE=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1');OUT=ROOT/'gate_ab2'
sys.path.insert(0,'/workspace/rvc-mobile/rvc-mobile/tools')
import round15_add_back as ab
import round15_gate_metrics2 as gm
import round15_g5 as g5
CV='/workspace/rvc/onnx/contentvec_fp32.onnx';RM='/sdcard/models/胡桃/rmvpe.onnx';GEN='/workspace/rvc/onnx/hutao_generator_fp32.onnx'
REPS=['fleurs_ru_ru_10015465823387918619','fleurs_cmn_hans_cn_10026684690566417990','fleurs_cmn_hans_cn_10040380210557600780']
def sess(p,nt=6):
 o=ort.SessionOptions();o.intra_op_num_threads=nt;o.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED;o.log_severity_level=3
 return ort.InferenceSession(p,o,providers=['CPUExecutionProvider'])
def main():
 ap=argparse.ArgumentParser();ap.add_argument('--samples',type=int,default=24);args=ap.parse_args();OUT.mkdir(parents=True,exist_ok=True)
 rows=[json.loads(l) for l in open(BASE/'dataset_manifest.jsonl') if json.loads(l)['benchmark_partition']=='development']
 sel=[]
 for i,r in enumerate(rows):
  if i%5==0 or r['id'] in REPS:sel.append(r)
 sel=sel[:max(args.samples,len(REPS))]
 cv=sess(CV);rm=sess(RM);gen=sess(GEN);vad=sess(str(gm.VAD),2)
 items=[];reps=[]
 for n,r in enumerate(sel,1):
  x=gm.load(str(BASE/r['path']));bs=gm.blocks(x);vl,vp=gm.vad20(x,vad)
  for var in ['G5a','G5b','G5c']:
   y,bs2,vl2,per,wall=g5.render_g5(x,cv,rm,gen,vad,var);m=g5.score_windows(x,y,bs2,per,vl2,var)
   m.update({'id':r['id'],'language':r['language'],'variant':var,'wall_s':round(wall,2),'generator_calls':len(per),'per_block_sec':round(wall/max(1,len(per)),4),'open_blocks':int(sum(p['open'] for p in per))})
   items.append(m)
  print('G5',n,r['id'],flush=True)
 for sid in REPS:
  r=next(q for q in rows if q['id']==sid);x=gm.load(str(BASE/r['path']));bs=gm.blocks(x);vl,vp=gm.vad20(x,vad)
  for var in ['G5a','G5b','G5c']:
   y,bs2,vl2,per,wall=g5.render_g5(x,cv,rm,gen,vad,var);p=OUT/f'{var}__{sid}.wav';sf.write(p,np.clip(y,-1,1),40000,subtype='PCM_16')
   with wave.open(str(p)) as w:reps.append({'sample_id':sid,'variant':var,'path':str(p),'sha256':g5.sha(p),'format':[w.getframerate(),w.getnchannels(),w.getsampwidth(),w.getnframes()],'open_blocks':int(sum(q['open'] for q in per))})
 json.dump({'schema':'round15-g5-v1','scope':'ONNX CPU experiment; block schedule same as production; G5 inserts gain after OLA','selection':'deterministic every-5th development row plus three representatives','items':items,'representatives':reps},open(OUT/'g5_metrics.json','w'),ensure_ascii=False,indent=2)
 agg={}
 for var in ['G5a','G5b','G5c']:
  q=[i for i in items if i['variant']==var]
  def mean(k):
   v=[i[k] for i in q if i[k] is not None and np.isfinite(i[k])];return float(np.mean(v)) if v else None
  agg[var]={'n':len(q),'far_silence_rel_voice_db':mean('far_silence_rel_voice_db'),'attack100_db_mean':mean('attack100_db_mean'),'tail200_db_mean':mean('tail200_db_mean'),'per_block_sec':mean('per_block_sec'),'generator_calls_mean':mean('generator_calls'),'all_zero':sum(i['output_all_zero'] for i in q)}
 json.dump(agg,open(OUT/'g5_summary.json','w'),ensure_ascii=False,indent=2);print(json.dumps(agg,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
