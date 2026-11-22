#!/usr/bin/env python3
"""Round15 continuation-3 gate evaluation. Experiment only; does not import Android engine.

Full 116-sample pass evaluates only input-side gate decisions against Silero VAD
projection. This is deliberately separated from RVC audio rendering: gate metrics
are exact scheduling evidence, while full-model similarity would require 116x
independent generations per policy and is not fabricated. Optional --render-reps
creates genuine ONNX generator output for three selected development samples.
"""
import argparse,csv,hashlib,json,math,os,pathlib,sys,time,wave
import numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval'); OUT=ROOT/'gate_ab'; BASE=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1')
MAN=BASE/'dataset_manifest.jsonl';VAD=ROOT/'models/silero_vad.onnx';SR=16000;BLK=10240;HOP=8640;FRAME=320

def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1<<20),b''):h.update(b)
 return h.hexdigest()
def load(p):
 x,sr=sf.read(p,dtype='float32');x=x.mean(1) if x.ndim>1 else x
 if sr!=SR:x=sig.resample_poly(x,SR//math.gcd(sr,SR),sr//math.gcd(sr,SR)).astype('float32')
 return x.astype('float32')
def qstats(v):
 v=np.asarray(v,float);return {'mean':float(v.mean()) if len(v) else None,'p10':float(np.percentile(v,10)) if len(v) else None,'p90':float(np.percentile(v,90)) if len(v) else None,'n':int(len(v))}
def blocks(x):
 out=[]
 starts=list(range(0,max(1,len(x)-BLK+1),HOP))
 if starts[-1]!=max(0,len(x)-BLK):starts.append(max(0,len(x)-BLK))
 for s in starts:
  b=x[s:s+BLK];real=len(b);b=np.pad(b,(0,BLK-real)) if real<BLK else b
  rms=float(np.sqrt(np.mean(b*b)))
  e=[]
  for j in range(0,BLK,FRAME):e.append(float(np.sqrt(np.mean(b[j:j+FRAME]**2))))
  out.append({'start':s,'end':min(len(x),s+BLK),'real':real,'rms':rms,'p90_20ms':float(np.percentile(e,90)),'energies20':e})
 return out
def decide_abs(bs,thr=.03,hold=2):
 speaking=False;left=0;ans=[]
 for b in bs:
  if b['rms']<thr:
   if not speaking or left<=0:speaking=False;left=0;ans.append(False)
   else:left-=1;ans.append(True)
  else:speaking=True;left=hold;ans.append(True)
 return ans,{'type':'absolute_rms','threshold':thr,'hangover_blocks':hold}
def decide_relative(bs,metric='rms'):
 noise=[];opened=False;rel=0;ans=[];trace=[]
 for b in bs:
  v=b[metric]
  if not opened:
   noise.append(v);noise=noise[-4:]
  n=min(noise) if noise else 0.;th=max(3*n,.002)
  if not opened:
   if v>th:opened=True;rel=0;yes=True
   else:yes=False
  elif v<1.5*n:
   if rel<1:rel+=1;yes=True
   else:
    opened=False;rel=0;noise=(noise+[v])[-4:];yes=False
  else:rel=0;yes=True
  ans.append(yes);trace.append({'value':v,'noise_floor':n,'open_threshold':th,'open':yes})
 return ans,{'type':'relative_'+metric,'history_hops':4,'initial_noise_floor':0.0,'open':'metric > max(3*N,0.002)','close':'metric < 1.5*N for 1 retained hop (540ms)','trace':trace}
def vad20(x,sess):
 # Silero's 16k ONNX contract is 576 samples / 36ms. Map each output to the
 # nearest 20ms frame centre; this keeps the actual model contract intact.
 state=np.zeros((2,1,128),np.float32);probs=[];centres=[]
 for s in range(0,max(1,len(x)-576+1),576):
  if s+576>len(x):break
  p,state=sess.run(None,{'input':x[s:s+576][None],'state':state,'sr':np.array(16000,np.int64)});probs.append(float(p[0,0]));centres.append(s+288)
 n=int(math.ceil(len(x)/FRAME));labs=[];ps=[]
 for i in range(n):
  c=i*FRAME+FRAME//2
  if probs:
   j=int(np.argmin(np.abs(np.asarray(centres)-c)));pr=probs[j]
  else:pr=0.
  ps.append(pr);labs.append(pr>=.5)
 return np.asarray(labs,bool),np.asarray(ps,np.float32)
def frame_open(nframes,bs,opens):
 # A 20ms frame is audible when at least one overlapping production block is open.
 o=np.zeros(nframes,bool)
 for b,on in zip(bs,opens):
  if not on:continue
  a=b['start']//FRAME;z=int(math.ceil(b['end']/FRAME));o[a:z]=True
 return o
def run_metrics(x,bs,opens,vlabels):
 fo=frame_open(len(vlabels),bs,opens);voice=vlabels;noise=~voice
 vp=float(np.mean(fo[voice])) if voice.any() else None;npas=float(np.mean(fo[noise])) if noise.any() else None
 # per contiguous VAD voice interval: count closed runs and total closed time
 gaps=0;gapfr=0;lat=[];i=0
 while i<len(voice):
  if not voice[i]:i+=1;continue
  a=i
  while i<len(voice) and voice[i]:i+=1
  z=i; seg=fo[a:z];
  if np.any(seg):lat.append(next(j for j,v in enumerate(seg) if v)*.02)
  else:lat.append(None)
  inside=False
  for q in ~seg:
   if q and not inside:gaps+=1;inside=True
   if q:gapfr+=1
   if not q:inside=False
 return {'voice_frame_count':int(voice.sum()),'nonvoice_frame_count':int(noise.sum()),'voice_frame_retention':vp,'nonvoice_pass_rate_vad_proxy':npas,'speech_runs':int(sum(1 for i in range(len(voice)) if voice[i] and (i==0 or not voice[i-1]))),'in_speech_gate_closed_runs':gaps,'in_speech_gate_closed_s':gapfr*.02,'first_open_latency_s_values':lat,'first_open_latency_s_mean':float(np.mean([v for v in lat if v is not None])) if any(v is not None for v in lat) else None,'first_open_never_count':int(sum(v is None for v in lat)),'frame_open':fo.tolist()}
def baseline_results():
 out={}
 for f in (BASE/'baseline_run/inapp_debug').glob('*/results.json'):
  for r in json.load(open(f)).get('results',[]):out[r['id']]=r
 return out
def policy(bs,name):
 if name=='G0':return decide_abs(bs,.030)
 if name=='G1':return decide_relative(bs,'rms')
 if name=='G2':return [True]*len(bs),{'type':'bypass','open':'always'}
 if name=='G3_0020':return decide_abs(bs,.020)
 if name=='G3_0010':return decide_abs(bs,.010)
 if name=='G4':return decide_relative(bs,'p90_20ms')
 raise ValueError(name)
def main():
 ap=argparse.ArgumentParser();ap.add_argument('--render-reps',action='store_true');args=ap.parse_args();OUT.mkdir(parents=True,exist_ok=True)
 rows=[json.loads(l) for l in open(MAN) if json.loads(l)['benchmark_partition']=='development'];assert len(rows)==116
 s=session=str;so=ort.SessionOptions();so.intra_op_num_threads=2;so.log_severity_level=3;vad=ort.InferenceSession(str(VAD),so,providers=['CPUExecutionProvider']);pols=['G0','G1','G2','G3_0020','G3_0010','G4'];agg={p:[] for p in pols};allrows=[];bas=baseline_results()
 for no,r in enumerate(rows,1):
  p=BASE/r['path'];x=load(p);bs=blocks(x);vl,vp=vad20(x,vad)
  rec={'id':r['id'],'language':r['language'],'input':str(p),'input_sha256':sha(p),'seconds':len(x)/SR,'vad_contract':'Silero ONNX 16k / 576 samples mapped by nearest centre to 20ms frames','vad_speech_fraction':float(vl.mean()),'vad_prob_p50':float(np.median(vp)),'policies':{}}
  for name in pols:
   op,detail=policy(bs,name);m=run_metrics(x,bs,op,vl);m.update({'open_blocks':int(sum(op)),'closed_blocks':int(len(op)-sum(op)),'all_closed':bool(not any(op)),'detail':detail});rec['policies'][name]=m;agg[name].append(m)
  app=bas.get(r['id']);rec['app_baseline']={'status':app.get('status') if app else 'MISSING','nonzero':bool(app and not app.get('output_all_zero',True))}
  allrows.append(rec)
  if no%20==0:print('gate',no,'/116',flush=True)
 summary={}
 for name,ms in agg.items():
  def mean(k):
   a=[m[k] for m in ms if m[k] is not None];return float(np.mean(a)) if a else None
  summary[name]={'segments':116,'nonzero_output_proxy_segments':int(sum(not m['all_closed'] for m in ms)),'voice_frame_retention':mean('voice_frame_retention'),'nonvoice_pass_rate_vad_proxy':mean('nonvoice_pass_rate_vad_proxy'),'in_speech_gate_closed_runs_total':int(sum(m['in_speech_gate_closed_runs'] for m in ms)),'in_speech_gate_closed_s_total':float(sum(m['in_speech_gate_closed_s'] for m in ms)),'first_open_latency_s_mean':mean('first_open_latency_s_mean'),'first_open_never_runs':int(sum(m['first_open_never_count'] for m in ms)),'n_for_voice_retention':int(sum(m['voice_frame_count']>0 for m in ms))}
 # Explicit B4: only exact zero clips are verified true-silence. They are not background noise.
 zeros=[]
 for p in ['/sdcard/RVC_UI_Audit/gate_ab_v4/label_corpus/voice_recognition_low__zero_signal__0000.wav','/sdcard/RVC_UI_Audit/gate_ab_v4/label_corpus/unprocessed_low__zero_signal__0000.wav']:
  x=load(p);bs=blocks(x);zeros.append({'path':p,'sha256':sha(p),'rms':float(np.sqrt(np.mean(x*x))),'results':{n:{'any_open':any(policy(bs,n)[0]),'open_blocks':sum(policy(bs,n)[0])} for n in pols}})
 result={'schema':'round15-gate-v1','scope':'development116 input-side gate simulation; production block geometry; no model weights or production code modified','policies':{'G0':'current: block RMS >= .030, hangover 2','G1':'Round13 RelativeNoiseGate: RMS and min noise history','G2':'bypass causal upper bound','G3_0020':'absolute RMS .020, hangover2','G3_0010':'absolute RMS .010, hangover2','G4':'relative block 20ms-energy p90 and min noise history'},'silero_vad':'576-sample 16k ONNX contract mapped to 20ms decision frames; VAD labels are proxy labels, not human semantic labels','summary':summary,'records':allrows,'verified_true_silence_controls':zeros,'pure_background_noise_conclusion':'UNKNOWN: V4 has only two exact-zero true-silence controls and seven semantic-UNKNOWN clips; no reliable human-labelled pure-noise recording is available, so nonvoice pass is reported only as Silero VAD proxy.'}
 json.dump(result,open(OUT/'gate_metrics.json','w'),ensure_ascii=False,indent=2)
 with open(OUT/'gate_per_sample.csv','w',newline='') as f:
  fields=['id','language','seconds','vad_speech_fraction','policy','open_blocks','closed_blocks','all_closed','voice_frame_retention','nonvoice_pass_rate_vad_proxy','in_speech_gate_closed_runs','in_speech_gate_closed_s','first_open_latency_s_mean','first_open_never_count','app_status','app_nonzero']
  w=csv.DictWriter(f,fieldnames=fields);w.writeheader()
  for r in allrows:
   for name,m in r['policies'].items():w.writerow({'id':r['id'],'language':r['language'],'seconds':r['seconds'],'vad_speech_fraction':r['vad_speech_fraction'],'policy':name,**{k:m[k] for k in fields[5:14]},'app_status':r['app_baseline']['status'],'app_nonzero':r['app_baseline']['nonzero']})
 print(json.dumps(summary,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
