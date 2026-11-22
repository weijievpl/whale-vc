#!/usr/bin/env python3
"""Round15 continuation-3: zero-excluded reporting and representative render scoring."""
import csv,json,pathlib,sys,hashlib,numpy as np,soundfile as sf,scipy.signal as sig,torch
from transformers import WavLMForXVector
import sherpa_onnx
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');ADD=ROOT/'add_back';GATE=ROOT/'gate_ab';SR=16000
SPK=str(ROOT/'models/3dspeaker_eres2net_base_sv_zh_cn_16k.onnx');WAVLM='/workspace/wavlm_sv';TARGET='/sdcard/RVC_UI_Audit/ref_target/user_local_hutao_reference.wav'
def load(p,maxs=100):
 x,s=sf.read(p,dtype='float32');x=x.mean(1) if x.ndim>1 else x
 if s!=SR:x=sig.resample_poly(x,SR//np.gcd(s,SR),s//np.gcd(s,SR)).astype('float32')
 return x[:int(maxs*SR)]
def co(a,b):return float(np.dot(a,b)/(np.linalg.norm(a)*np.linalg.norm(b)+1e-12))
def st(v):
 v=np.asarray(v,float);return {'mean':float(v.mean()) if len(v) else None,'p10':float(np.percentile(v,10)) if len(v) else None,'std':float(v.std(ddof=1)) if len(v)>1 else None,'n':len(v)}
def bnd(x):
 # 40k expected; score nominal block boundary every 540ms.
 step=21600;vs=[]
 for p in range(step,len(x),step):
  d=np.abs(np.diff(x[max(0,p-200):min(len(x),p+200)]));vs.append(float(abs(x[p]-x[p-1])/max(np.median(d),1e-9)))
 return {'p50':float(np.median(vs)) if vs else None,'max':float(np.max(vs)) if vs else None}
def app_outputs():
 out={}
 for f in pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/inapp_debug').glob('*/results.json'):
  for r in json.load(open(f)).get('results',[]):
   p=pathlib.Path(r.get('output_path',''))
   if r.get('status')=='OK' and not r.get('output_all_zero',True) and p.is_file():out[r['id']]=str(p)
 return out
def main():
 sp=sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(SPK,num_threads=2));torch.set_num_threads(4);wm=WavLMForXVector.from_pretrained(WAVLM).eval()
 def e3(x):q=sp.create_stream();q.accept_waveform(SR,x);q.input_finished();return np.asarray(sp.compute(q),np.float32)
 def ew(x):
  with torch.no_grad():return wm(torch.from_numpy(x)[None]).embeddings[0].numpy()
 target=load(TARGET);parts=[target[s:s+56000] for s in range(0,len(target)-56000+1,40000)];t3=np.mean([e3(x) for x in parts],0);tw=np.mean([ew(x) for x in parts],0)
 rows=json.load(open(ADD/'metrics.json'))['per_sample'];apps=app_outputs();out={'add_back_zero_excluded':{},'app_real_overlap_zero_excluded':{},'representative_gate_render_scores':{}}
 for ver in ['R2','R7','R8']:
  a=[r for r in rows if r['version']==ver and r['nonzero']]
  out['add_back_zero_excluded'][ver]={'n':len(a),'sim_target_3dspeaker':st([r['sim_target_3dspeaker'] for r in a]),'sim_target_wavlm':st([r['sim_target_wavlm'] for r in a]),'sim_source_3dspeaker':st([r['sim_source_3dspeaker'] for r in a]),'sim_source_wavlm':st([r['sim_source_wavlm'] for r in a]),'boundary_p50':st([r['boundary_spike']['p50'] for r in a if r['boundary_spike']['p50'] is not None]),'boundary_max':st([r['boundary_spike']['max'] for r in a if r['boundary_spike']['max'] is not None])}
 # App only has 4 nonzero files overlapping the add-back 8 ids. Compute rather than assume score of zero WAV.
 ids=sorted(set(r['sample_id'] for r in rows if r['version']=='R0') & set(apps));ar=[]
 for sid in ids:
  y=load(apps[sid]); ar.append({'id':sid,'path':apps[sid],'sim_target_3dspeaker':co(e3(y),t3),'sim_target_wavlm':co(ew(y),tw),'boundary':bnd(sf.read(apps[sid],dtype='float32')[0].mean(1) if sf.read(apps[sid],dtype='float32')[0].ndim>1 else sf.read(apps[sid],dtype='float32')[0])})
 out['app_real_overlap_zero_excluded']={'n':len(ar),'items':ar,'sim_target_3dspeaker':st([r['sim_target_3dspeaker'] for r in ar]),'sim_target_wavlm':st([r['sim_target_wavlm'] for r in ar]),'boundary_p50':st([r['boundary']['p50'] for r in ar if r['boundary']['p50'] is not None]),'boundary_max':st([r['boundary']['max'] for r in ar if r['boundary']['max'] is not None])}
 rep=json.load(open(GATE/'representative_manifest.json'))['items']
 for pol in sorted(set(r['policy'] for r in rep)):
  a=[]
  for r in rep:
   if r['policy']!=pol or not r['nonzero_pcm16']:continue
   y=load(r['path']);a.append({'sample_id':r['sample_id'],'sim_target_3dspeaker':co(e3(y),t3),'sim_target_wavlm':co(ew(y),tw),'boundary':bnd(sf.read(r['path'],dtype='float32')[0])})
  out['representative_gate_render_scores'][pol]={'n':len(a),'items':a,'sim_target_3dspeaker':st([r['sim_target_3dspeaker'] for r in a]),'sim_target_wavlm':st([r['sim_target_wavlm'] for r in a]),'boundary_max':st([r['boundary']['max'] for r in a if r['boundary']['max'] is not None])}
 json.dump(out,open(GATE/'zero_excluded_and_rep_scores.json','w'),ensure_ascii=False,indent=2);print(json.dumps(out,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
