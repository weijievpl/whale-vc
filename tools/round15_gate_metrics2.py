#!/usr/bin/env python3
"""Round15 cont-4: gate metric revision (A) plus output-side attenuation (G5) evaluation.

Experiment only. No Android engine import, no official-chain edits, no holdout.
All per-frame labels are Silero VAD ONNX (576-sample/16k contract mapped to 20ms
centres), explicitly a proxy label, never human semantics.
"""
import argparse,csv,hashlib,json,math,os,pathlib,sys,time,wave
import numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');BASE=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1')
MAN=BASE/'dataset_manifest.jsonl';VAD=str(ROOT/'models/silero_vad.onnx');SR=16000;OSR=40000
BLK=10240;HOP=8640;FRAME=320;SPF=400;XFO=4000
OUT2=ROOT/'gate_ab2'
def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1<<20),b''):h.update(b)
 return h.hexdigest()
def load(p):
 x,s=sf.read(p,dtype='float32');x=x.mean(1) if x.ndim>1 else x
 if s!=SR:x=sig.resample_poly(x,SR//math.gcd(s,SR),s//math.gcd(s,SR)).astype('float32')
 return x.astype('float32')
def blocks(x):
 out=[];starts=list(range(0,max(1,len(x)-BLK+1),HOP))
 if starts[-1]!=max(0,len(x)-BLK):starts.append(max(0,len(x)-BLK))
 for s in starts:
  b=x[s:s+BLK];real=len(b);b=np.pad(b,(0,BLK-real)) if real<BLK else b
  rms=float(np.sqrt(np.mean(b*b)))
  e=[float(np.sqrt(np.mean(b[j:j+FRAME]**2))) for j in range(0,BLK,FRAME)]
  out.append({'start':s,'end':min(len(x),s+BLK),'real':real,'rms':rms,'p90_20ms':float(np.percentile(e,90)),'energies20':e})
 return out
def vad20(x,sess):
 state=np.zeros((2,1,128),np.float32);probs=[];centres=[]
 for s in range(0,max(1,len(x)-576+1),576):
  if s+576>len(x):break
  p,state=sess.run(None,{'input':x[s:s+576][None],'state':state,'sr':np.array(16000,np.int64)});probs.append(float(p[0,0]));centres.append(s+288)
 n=int(math.ceil(len(x)/FRAME));labs=[];ps=[];cent=np.asarray(centres)
 for i in range(n):
  c=i*FRAME+FRAME//2
  pr=probs[int(np.argmin(np.abs(cent-c)))] if probs else 0.
  ps.append(pr);labs.append(pr>=.5)
 return np.asarray(labs,bool),np.asarray(ps,np.float32)
def decide_abs(bs,thr=.03,hold=2):
 sp=False;left=0;ans=[]
 for b in bs:
  if b['rms']<thr:
   if not sp or left<=0:sp=False;left=0;ans.append(False)
   else:left-=1;ans.append(True)
  else:sp=True;left=hold;ans.append(True)
 return ans
def decide_relative(bs,metric='rms'):
 noise=[];opened=False;rel=0;ans=[]
 for b in bs:
  v=b[metric]
  if not opened:noise.append(v);noise=noise[-4:]
  n=min(noise) if noise else 0.;th=max(3*n,.002)
  if not opened:
   opened=v>th;ans.append(opened);rel=0
  elif v<1.5*n:
   if rel<1:rel+=1;ans.append(True)
   else:opened=False;rel=0;noise=(noise+[v])[-4:];ans.append(False)
  else:rel=0;ans.append(True)
 return ans
def frame_open(nf,bs,opens):
 o=np.zeros(nf,bool)
 for b,on in zip(bs,opens):
  if on:o[b['start']//FRAME:int(math.ceil(b['end']/FRAME))]=True
 return o
def far_from_speech(vl,gapf=50):
 idx=np.flatnonzero(vl)
 if not len(idx):return np.ones(len(vl),bool)
 # distance to nearest voice frame index
 d=np.full(len(vl),10**9)
 d[idx]=0
 # forward/backward 1D distance transform
 for i in range(1,len(d)):d[i]=min(d[i],d[i-1]+1)
 for i in range(len(d)-2,-1,-1):d[i]=min(d[i],d[i+1]+1)
 return d>=gapf
def fade_gain(n,kinds,peak=-40.,atk=0.010,rel=0.150):
 # target gain curve then attack/release smoother, one-pole (linear dB domain)
 floor=10**(peak/20.);g=np.where(kinds,1.0,floor).astype(np.float64)
 a=1-math.exp(-1.0/(atk*OSR));r=1-math.exp(-1.0/(rel*OSR));y=np.empty_like(g);cur=g[0]
 for i,v in enumerate(g):
  c=a if v>cur else r;cur=cur+(v-cur)*c;y[i]=cur
 return y.astype(np.float32)
def rms_db(v):return 20*math.log10(max(v,1e-9))
def run_gate_metrics(x,bs,opens,vl):
 fo=frame_open(len(vl),bs,opens);voice=vl;nv=~voice;far=far_from_speech(vl)
 vp=float(np.mean(fo[voice])) if voice.any() else None
 near=nv&~far;fp=float(np.mean(fo[far])) if far.any() else None;npass=float(np.mean(fo[near])) if near.any() else None
 gaps=0;gapfr=0;lat=[]
 i=0
 while i<len(vl):
  if not vl[i]:i+=1;continue
  a0=i
  while i<len(vl) and vl[i]:i+=1
  seg=fo[a0:i]
  lat.append(next((j for j,v in enumerate(seg) if v),None));inside=False
  for q in ~seg:
   if q and not inside:gaps+=1;inside=True
   if q:gapfr+=1
   if not q:inside=False
 return {'voice_frame_count':int(voice.sum()),'near_voice_nonvoice_frames':int(near.sum()),'far_nonvoice_frames':int(far.sum()),'voice_frame_retention':vp,'far_noise_pass_rate':fp,'near_voice_noise_pass_rate':npass,'in_speech_gate_closed_runs':gaps,'in_speech_gate_closed_s':gapfr*.02,'first_open_latency_s_mean':float(np.mean([v for v in lat if v is not None])) if any(v is not None for v in lat) else None,'first_open_never_count':int(sum(v is None for v in lat)),'all_closed':bool(not any(opens))}
def activity_curve(bs,vp):
 # 20ms curve from energy (median of block rms/own baseline) and/or vad prob
 dev=[]
 for b in bs:
  e=b['energies20'];base=max(float(np.median(e[5:45])) if len(e)>50 else b['rms'],1e-9)
  dev.append((b['start']//FRAME,e,base))
 return dev
def main():
 ap=argparse.ArgumentParser();ap.add_argument('--limit',type=float,default=0);args=ap.parse_args()
 rows=[json.loads(l) for l in open(MAN) if json.loads(l)['benchmark_partition']=='development'];assert len(rows)==116
 so=ort.SessionOptions();so.intra_op_num_threads=2;so.log_severity_level=3;vad=ort.InferenceSession(VAD,so,providers=['CPUExecutionProvider'])
 pols=['G0','G1','G2','G3_0020','G3_0010','G4'];agg={p:[] for p in pols};records=[]
 for no,r in enumerate(rows,1):
  p=BASE/r['path'];x=load(p);bs=blocks(x);vl,vp=vad20(x,vad);fo={}
  for name in pols:
   op={'G0':decide_abs(bs,.03),'G1':decide_relative(bs,'rms'),'G2':[True]*len(bs),'G3_0020':decide_abs(bs,.02),'G3_0010':decide_abs(bs,.01),'G4':decide_relative(bs,'p90_20ms')}[name]
   m=run_gate_metrics(x,bs,op,vl);m['open_blocks']=int(sum(op));m['closed_blocks']=int(len(op)-sum(op));fo[name]=m;agg[name].append(m)
  records.append({'id':r['id'],'language':r['language'],'input':str(p),'input_sha256':sha(p),'seconds':len(x)/SR,'vad_speech_fraction':float(vl.mean()),'far_nonvoice_fraction':float(far_from_speech(vl).mean()),'policies':fo,'near_far_split':{n:{'far_pass':fo[n]['far_noise_pass_rate'],'near_pass':fo[n]['near_voice_noise_pass_rate']} for n in pols}})
  if no%25==0:print('A',no,flush=True)
 summary={}
 for n,ms in agg.items():
  def mn(k):
   v=[m[k] for m in ms if m[k] is not None];return float(np.mean(v)) if v else None
  summary[n]={'segments':116,'nonzero_output_proxy_segments':int(sum(not m['all_closed'] for m in ms)),'voice_frame_retention':mn('voice_frame_retention'),'far_noise_pass_rate_vad_proxy':mn('far_noise_pass_rate'),'near_voice_noise_pass_rate_vad_proxy':mn('near_voice_noise_pass_rate'),'in_speech_gate_closed_runs_total':int(sum(m['in_speech_gate_closed_runs'] for m in ms)),'in_speech_gate_closed_s_total':float(sum(m['in_speech_gate_closed_s'] for m in ms)),'first_open_latency_s_mean':mn('first_open_latency_s_mean')}
 OUT2.mkdir(parents=True,exist_ok=True)
 json.dump({'schema':'round15-gate-v2-metrics','scope':'input-side policy comparison only; no model rendered in this file','silero':'576-sample 16k ONNX mapped to 20ms centres','far_from_speech_definition':'VAD nonvoice frame at >=1.0s (50 frames) from any VAD voice frame','summary':summary,'records':records},open(OUT2/'gate_metrics_v2.json','w'),ensure_ascii=False,indent=2)
 with open(OUT2/'gate_v2_per_sample.csv','w',newline='') as f:
  w=csv.DictWriter(f,fieldnames=['id','language','policy','open_blocks','closed_blocks','all_closed','voice_frame_retention','far_noise_pass_rate','near_voice_noise_pass_rate','in_speech_gate_closed_runs','in_speech_gate_closed_s','first_open_latency_s_mean']);w.writeheader()
  for r in records:
   for n,m in r['policies'].items():w.writerow({'id':r['id'],'language':r['language'],'policy':n,**{k:m[k] for k in w.fieldnames[3:]}})
 print(json.dumps(summary,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
