#!/usr/bin/env python3
"""Round15 v2 predeclared metric gate and target consistency control."""
import csv,json,pathlib,sys,itertools,numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort,torch
from transformers import WavLMForXVector
import sherpa_onnx
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');ADD=ROOT/'add_back';TARGET=pathlib.Path('/sdcard/RVC_UI_Audit/ref_target/user_local_hutao_reference.wav');SR=16000
SPK=str(ROOT/'models/3dspeaker_eres2net_base_sv_zh_cn_16k.onnx');VAD=str(ROOT/'models/silero_vad.onnx');WAVLM='/workspace/wavlm_sv'
def load(p,maxs=8):
 x,s=sf.read(p,dtype='float32');x=x.mean(1) if x.ndim>1 else x
 if s!=SR:x=sig.resample_poly(x,SR//np.gcd(s,SR),s//np.gcd(s,SR)).astype('float32')
 return x[:int(maxs*SR)]
def cos(a,b):return float(np.dot(a,b)/(np.linalg.norm(a)*np.linalg.norm(b)+1e-12))
def stat(x):return {'mean':float(np.mean(x)),'p10':float(np.percentile(x,10)),'std':float(np.std(x,ddof=1)) if len(x)>1 else None,'n':len(x)}
sp=sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(SPK,num_threads=2));torch.set_num_threads(4);wm=WavLMForXVector.from_pretrained(WAVLM).eval()
def e3(x):st=sp.create_stream();st.accept_waveform(SR,x);st.input_finished();return np.asarray(sp.compute(st),np.float32)
def ew(x):
 with torch.no_grad():return wm(torch.from_numpy(x)[None]).embeddings[0].numpy()
def app_lookup():
 # Results are kept in multiple task directories. Prefer evidence whose own
 # result.json says OK and output_all_zero=false; do not pick a gated WAV by
 # directory mtime.
 out={}
 for f in pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/inapp_debug').glob('*/results.json'):
  try: rows=json.load(open(f)).get('results',[])
  except Exception: continue
  for r in rows:
   p=pathlib.Path(r.get('output_path',''))
   if r.get('status')=='OK' and not r.get('output_all_zero',True) and p.is_file():
    out[r['id']]=p
 return out
def pitch(x):
 return sig.resample(sig.resample_poly(x,1,2),len(x)).astype('float32')
def main():
 runs=json.load(open(ADD/'add_back_manifest.json'))['runs'];apps=app_lookup();target=load(TARGET,100);segs=[target[s:s+56000] for s in range(0,len(target)-56000+1,40000)]
 t3=np.mean([e3(x) for x in segs],0);tw=np.mean([ew(x) for x in segs],0)
 rows=[];missing=[]
 for r in runs:
  sid=r['sample_id'];src=load(r['input']);ref=load(ADD/f'R0__{sid}.wav');app=apps.get(sid)
  if app is None:missing.append(sid);continue
  appx=load(app);px=pitch(src);base3=e3(src);basew=ew(src)
  for name,y in [('reference_R0',ref),('app_real',appx),('pitch_only',px),('source',src)]:
   rows.append({'sample_id':sid,'language':r['language'],'category':name,'path':str(app) if name=='app_real' else r['input'] if name in ('source','pitch_only') else str(ADD/f'R0__{sid}.wav'),'sim_target_3dspeaker':cos(e3(y),t3),'sim_target_wavlm':cos(ew(y),tw),'sim_source_3dspeaker':cos(e3(y),base3),'sim_source_wavlm':cos(ew(y),basew)})
 # direction checks per model
 result={'schema':'round15-v2-gate','criteria_source':str(ROOT/'scoring_config.json'),'samples_requested':len(runs),'samples_scored':len(runs)-len(missing),'missing_app_outputs':missing,'per_sample':rows,'aggregate':{},'gate':{}}
 for metric in ('sim_target_3dspeaker','sim_target_wavlm','sim_source_3dspeaker','sim_source_wavlm'):
  result['aggregate'][metric]={}
  for c in ('reference_R0','app_real','pitch_only','source'):
   v=[z[metric] for z in rows if z['category']==c];result['aggregate'][metric][c]=stat(v) if v else None
 for suffix in ('3dspeaker','wavlm'):
  ref=np.array([z[f'sim_target_{suffix}'] for z in rows if z['category']=='reference_R0']);app=np.array([z[f'sim_target_{suffix}'] for z in rows if z['category']=='app_real']);pit=np.array([z[f'sim_target_{suffix}'] for z in rows if z['category']=='pitch_only']);src=np.array([z[f'sim_target_{suffix}'] for z in rows if z['category']=='source'])
  rs=np.array([z[f'sim_source_{suffix}'] for z in rows if z['category']=='reference_R0']);as_=np.array([z[f'sim_source_{suffix}'] for z in rows if z['category']=='app_real']);ps=np.array([z[f'sim_source_{suffix}'] for z in rows if z['category']=='pitch_only']);ss=np.array([z[f'sim_source_{suffix}'] for z in rows if z['category']=='source'])
  d=ref-app; result['gate'][suffix]={'target_ref_minus_app':stat(d),'target_ref_gt_app_all':bool(np.all(d>0)),'target_ref_gt_pitch_mean':bool(ref.mean()>pit.mean()),'target_ref_gt_source_mean':bool(ref.mean()>src.mean()),'source_ref_lt_app_mean':bool(np.mean(rs)<np.mean(as_)),'source_app_lt_pitch_mean':bool(as_.mean()<pit.mean()),'source_app_lt_source_mean':bool(as_.mean()<ss.mean())}
 # Target self consistency control: three unrelated development input voices
 controls=[]
 for r in runs[:3]:
  x=load(r['input'],100);ss=[x[s:s+56000] for s in range(0,max(1,len(x)-56000+1),40000)]
  if len(ss)<2:continue
  controls.append({'sample_id':r['sample_id'],'language':r['language'],'3dspeaker':stat([cos(e3(a),e3(b)) for a,b in itertools.combinations(ss,2)]),'wavlm':stat([cos(ew(a),ew(b)) for a,b in itertools.combinations(ss,2)])})
 result['target_self_consistency']={'target':{'3dspeaker':stat([cos(e3(a),e3(b)) for a,b in itertools.combinations(segs,2)]),'wavlm':stat([cos(ew(a),ew(b)) for a,b in itertools.combinations(segs,2)])},'three_development_controls':controls}
 # v2 pass needs every declared bool per model and model agreement.
 passes={m:all(v for k,v in d.items() if isinstance(v,bool)) for m,d in result['gate'].items()};result['gate']['model_passes']=passes;result['gate']['passed']=bool(passes.get('3dspeaker') and passes.get('wavlm'))
 json.dump(result,open(ROOT/'c1_v2_metrics.json','w'),ensure_ascii=False,indent=2)
 with open(ROOT/'c1_v2_metrics.csv','w',newline='') as f:w=csv.DictWriter(f,fieldnames=list(rows[0]));w.writeheader();w.writerows(rows)
 print(json.dumps(result['gate'],ensure_ascii=False,indent=2))
if __name__=='__main__':main()
