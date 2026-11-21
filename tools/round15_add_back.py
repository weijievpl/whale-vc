#!/usr/bin/env python3
"""Round15 continuation-2: controlled ONNX add-back study.

EXPERIMENT ONLY. It never imports or edits the Android production engine.
R0 is whole-utterance ONNX engineering reference. R1-R6 preserve whole-utterance
ContentVec/RMVPE/Generator rendering while add-back stages are applied in order;
R7 replaces only that rendering schedule with the production 640/540/100ms CPU
block scheduler. This isolates scheduler change from the earlier post-processing
stages. The implementation is deliberately explicit in add_back_manifest.json.
"""
import argparse, csv, hashlib, itertools, json, math, os, pathlib, sys, time, wave
import numpy as np
import soundfile as sf
import scipy.signal as sig
import librosa, faiss, onnxruntime as ort
from librosa.filters import mel as mel_filter

ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval')
OUT=ROOT/'add_back'
APP_PY='/workspace/rvc-mobile/rvc-mobile/android/app/src/main/python'
if APP_PY not in sys.path: sys.path.insert(0, APP_PY)
import p9_gamma, eq_fix
SR=16000; OSR=40000; FRAME=400; W=64; STEP=32; BLK=10240; HOP=8640; XFO=4000
CV='/workspace/rvc/onnx/contentvec_fp32.onnx'; RM='/sdcard/models/胡桃/rmvpe.onnx'; GEN='/workspace/rvc/onnx/hutao_generator_fp32.onnx'
TARGET='/sdcard/RVC_UI_Audit/ref_target/user_local_hutao_reference.wav'
MODEL3=str(ROOT/'models/3dspeaker_eres2net_base_sv_zh_cn_16k.onnx')
WAVLM='/workspace/wavlm_sv'; VAD=str(ROOT/'models/silero_vad.onnx')
MANIFEST='/sdcard/RVC_UI_Audit/public_benchmark_v1/dataset_manifest.jsonl'

def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1048576),b''):h.update(b)
 return h.hexdigest()
def session(p,threads=6):
 o=ort.SessionOptions();o.intra_op_num_threads=threads;o.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED;o.log_severity_level=3
 return ort.InferenceSession(p,o,providers=['CPUExecutionProvider'])
def read16(p,limit=8.0):
 x,s=sf.read(p,dtype='float32');x=x.mean(1) if x.ndim>1 else x
 if s!=SR:x=sig.resample_poly(x,SR//math.gcd(s,SR),s//math.gcd(s,SR)).astype('float32')
 return x[:int(limit*SR)].astype('float32')
def write(p,x): sf.write(p,np.clip(x,-1,1),OSR,subtype='PCM_16')
def cosine(a,b):return float(np.dot(a,b)/(np.linalg.norm(a)*np.linalg.norm(b)+1e-12))
def coarse(f):
 f=np.maximum(f,1.);m=1127*np.log(1+f/700);lo=1127*np.log(1+50/700);hi=1127*np.log(1+1100/700)
 return np.rint(np.clip((m-lo)*254/(hi-lo)+1,1,255)).astype(np.int64)
def f0(x,rs):
 b=mel_filter(sr=SR,n_fft=1024,n_mels=128,fmin=30,fmax=8000,htk=True).astype(np.float32)
 z=np.abs(librosa.stft(x,n_fft=1024,hop_length=160,win_length=1024,center=True,window='hann')).astype(np.float32)
 m=np.log(np.maximum(b@(z*z),1e-5));n=max(32,((m.shape[1]+31)//32)*32);m=np.pad(m,((0,0),(0,n-m.shape[1])))[None].astype(np.float32)
 p=rs.run(None,{'input':m})[0].reshape(-1,360); conf=p.max(1);bi=p.argmax(1);c=20*np.arange(360)+1997.3794084376191;y=(10*np.power(2,c/1200)).astype(np.float32)[bi];y[conf<=.03]=0
 nz=np.flatnonzero(y>0)
 if len(nz):y=np.interp(np.arange(len(y)),nz,y[nz]).astype('float32')
 return y
def feat(x,cv):
 z=cv.run(None,{'wav':x[None]})[0][0]
 return np.repeat(z,2,axis=0).astype('float32')
def render_whole(ph,ff,gen):
 ff=np.pad(ff,(0,max(0,len(ph)-len(ff))),mode='edge')[:len(ph)]*(2**(12/12))
 y=np.zeros((len(ph)+W)*FRAME,np.float32);ws=np.zeros_like(y);win=np.hanning(W*FRAME).astype('float32');rng=np.random.default_rng(20251121)
 st=list(range(0,max(1,len(ph)-W+1),STEP));
 if st[-1]!=len(ph)-W:st.append(max(0,len(ph)-W))
 for s in st:
  a=ph[s:s+W];q=ff[s:s+W]
  if len(a)<W:a=np.pad(a,((0,W-len(a)),(0,0)),mode='edge');q=np.pad(q,(0,W-len(q)),mode='edge')
  o=gen.run(None,{'phone':a[None],'phone_lengths':np.array([W],np.int64),'pitch':coarse(q)[None],'nsff0':q[None].astype('float32'),'sid':np.array([0],np.int64),'noise':rng.standard_normal((1,192,W)).astype('float32')})[0].reshape(-1)
  j=s*FRAME;y[j:j+len(o)]+=o*win;ws[j:j+len(o)]+=win
 return (y[:len(ph)*FRAME]/np.maximum(ws[:len(ph)*FRAME],1e-7)).astype('float32')
def agc_input(x):
 # Production-equivalent state equations measured on 640ms/540ms analysis windows;
 # gain is linearly crossfaded onto the original continuous utterance so R1 does not
 # change ContentVec/Generator scheduling.
 gs=[];pos=[];lvl=None
 for s in range(0,max(1,len(x)-BLK+1),HOP):
  b=x[s:s+BLK];r=float(np.sqrt(np.mean(b*b)))
  if lvl is None:lvl=max(r,.02)
  if r>.010:lvl=.92*lvl+.08*r
  gs.append(float(np.clip(.12/max(lvl,1e-4),.5,12.0)));pos.append(s+BLK//2)
 if not gs:return x.copy(),[]
 xp=np.r_[0,pos,len(x)-1];gp=np.r_[gs[0],gs,gs[-1]];return (x*np.interp(np.arange(len(x)),xp,gp)).astype('float32'),gs
def gate_mask(x):
 # Exact current absolute gate decision/2-hop hangover on production block grid.
 m=np.ones(len(x),np.float32);sp=False;hold=0;recs=[]
 for s in range(0,max(1,len(x)-BLK+1),HOP):
  b=x[s:s+BLK];r=float(np.sqrt(np.mean(b*b)));open_=True
  if r<.030:
   if (not sp) or hold<=0:sp=False;hold=0;open_=False
   else:hold-=1
  else:sp=True;hold=2
  if not open_:m[s:min(len(x),s+BLK)]=0
  recs.append({'start16':s,'rms':r,'open':open_})
 return m,recs
def rms_envelope(audio,src):
 # Same core frame-envelope recipe as production, but no AGC/limiter (those are
 # separate R1/R6 stages in this experiment).
 n=max(1,min(len(audio)//FRAME,len(src)//160));a=audio[:n*FRAME];q=src[:n*160]
 oe=np.sqrt(np.mean(a.reshape(n,FRAME)**2,1)+1e-12);se=np.sqrt(np.mean(q.reshape(n,160)**2,1)+1e-12)
 gain=np.clip(se/np.maximum(oe,1e-6),0,2.5);ref=np.median(se[se>1e-5]) if np.any(se>1e-5) else 1.;gain*=np.clip(se/max(ref*.08,1e-9),0,1)
 g=np.repeat(gain,FRAME);k=np.hanning(65);k/=k.sum();h=len(k)//2;g=np.convolve(np.pad(g,(h,h),mode='edge'),k,'valid')[:len(a)]
 mix=.25;fg=np.full(n,mix,np.float32);lo=.010;hi=.038*1.6;t=np.clip((se-lo)/max(hi-lo,1e-9),0,1);fg=mix+(.90-mix)*(1-t);fg[se<lo]=1.0;fm=np.repeat(fg,FRAME)[:len(a)]
 y=a*(1-fm)+(a*g)*fm
 return np.pad(y.astype('float32'),(0,len(audio)-len(y)))
def limiter(x):
 pk=float(np.max(np.abs(x))) if len(x) else 0.
 return (np.tanh(x*(.98/pk)*1.1)*.98).astype('float32') if pk>.98 else x.astype('float32')
def render_stream(x,cv,rm,gen,gate_threshold=.030):
 # Actual app block geometry: gate on raw blocks, then long-term input AGC, then
 # independent 640ms CPU CV/F0/gen and 100ms raised-cosine OLA.
 acc=np.zeros(int(round(len(x)/SR*OSR))+W*FRAME+XFO,np.float32);ws=np.zeros_like(acc);records=[];lvl=None
 starts=list(range(0,max(1,len(x)-BLK+1),HOP));
 if starts[-1]!=max(0,len(x)-BLK):starts.append(max(0,len(x)-BLK))
 for s in starts:
  b=x[s:s+BLK];real=len(b);b=np.pad(b,(0,BLK-real)) if real<BLK else b
  r=float(np.sqrt(np.mean(b*b)));out=np.zeros(W*FRAME,np.float32)
  if r>=gate_threshold:
   if lvl is None:lvl=max(r,.02)
   if r>.010:lvl=.92*lvl+.08*r
   b=np.clip(b*float(np.clip(.12/max(lvl,1e-4),.5,12.0)),-.98,.98)
   p=feat(b,cv)
   if len(p)<W:p=np.pad(p,((0,W-len(p)),(0,0)),mode='edge')
   p=p[:W];ff=f0(b,rm);ff=np.pad(ff,(0,max(0,W-len(ff))),mode='edge')[:W]*2
   out=gen.run(None,{'phone':p[None],'phone_lengths':np.array([W],np.int64),'pitch':coarse(ff)[None],'nsff0':ff[None].astype('float32'),'sid':np.array([0],np.int64),'noise':np.random.default_rng(20251121+s).standard_normal((1,192,W)).astype('float32')})[0].reshape(-1)
   out=rms_envelope(out,b)
  if real<BLK:out=out[:max(1,int(round(real/BLK*len(out))))]
  pos=int(round(s/SR*OSR));w=np.ones(len(out),np.float32);ramp=.5*(1-np.cos(np.pi*np.arange(min(XFO,len(out)))/XFO))
  if s>0:w[:len(ramp)]=ramp
  if s+HOP<len(x):w[-len(ramp):]=ramp[::-1]
  acc[pos:pos+len(out)]+=out*w;ws[pos:pos+len(out)]+=w;records.append({'start16':s,'rms':r,'open':bool(r>=.03)})
 y=acc[:int(round(len(x)/SR*OSR))]/np.maximum(ws[:int(round(len(x)/SR*OSR))],1e-6)
 return y.astype('float32'),records
def vadratio(x,vad):
 state=np.zeros((2,1,128),np.float32);ps=[]
 for i in range(0,len(x)-576+1,576):
  p,state=vad.run(None,{'input':x[i:i+576][None],'state':state,'sr':np.array(16000,np.int64)});ps.append(float(p[0,0]))
 return float(np.mean(np.asarray(ps)>=.5)) if ps else 0.
def period(x):
 x=sig.resample_poly(x,SR,OSR).astype('float32');q=[];a=[]
 for i in range(0,len(x)-640+1,160):
  z=x[i:i+640]-np.mean(x[i:i+640]);ac=np.correlate(z,z,'full')[639:];j=20+np.argmax(ac[20:267]);
  if ac[j]/max(ac[0],1e-12)>.35:q.append(j/SR);a.append(float(np.sqrt(np.mean(z*z))))
 if len(q)<4:return {'valid_periods':len(q),'jitter_proxy':None,'shimmer_proxy':None}
 return {'valid_periods':len(q),'jitter_proxy':float(np.mean(np.abs(np.diff(q)))/np.mean(q)),'shimmer_proxy':float(np.mean(np.abs(np.diff(a)))/(np.mean(a)+1e-12))}
def bnd(x):
 vals=[]
 for p in range(int(HOP/SR*OSR),len(x),int(HOP/SR*OSR)):
  z=np.abs(np.diff(x[max(0,p-200):min(len(x),p+200)]));vals.append(float(abs(x[p]-x[p-1])/max(np.median(z),1e-9)))
 return {'p50':float(np.median(vals)) if vals else None,'max':float(np.max(vals)) if vals else None}
def main():
 ap=argparse.ArgumentParser();ap.add_argument('--limit',type=float,default=8.0);ap.add_argument('--smoke',action='store_true');args=ap.parse_args();OUT.mkdir(parents=True,exist_ok=True)
 rows=[json.loads(x) for x in open(MANIFEST)]
 # Different languages, prefer male. Exact ids are stored before computation.
 chosen=[];seen=set()
 for r in rows:
  if r['benchmark_partition']=='development' and r['gender']=='MALE' and r['language'] not in seen:
   chosen.append(r);seen.add(r['language'])
  if len(chosen)==8:break
 if len(chosen)<8:raise RuntimeError('need 8 male development samples')
 # Smoke always uses a 2s excerpt; R7 can legitimately be fully gated on it.
 # The full 8s protocol below is the only data eligible for Round15 conclusions.
 if args.smoke:chosen=chosen[:1]
 cv=session(CV);rm=session(RM);gen=session(GEN);vad=session(VAD,2)
 import sherpa_onnx, torch
 from transformers import WavLMForXVector
 sp=sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(MODEL3,num_threads=2));torch.set_num_threads(4);wm=WavLMForXVector.from_pretrained(WAVLM).eval()
 def e3(x):st=sp.create_stream();st.accept_waveform(SR,sig.resample_poly(x,SR,OSR).astype('float32') if len(x) and OSR!=SR else x);st.input_finished();return np.asarray(sp.compute(st),np.float32)
 def ew(x):
  import torch
  z=sig.resample_poly(x,SR,OSR).astype('float32') if OSR!=SR else x
  with torch.no_grad():return wm(torch.from_numpy(z)[None]).embeddings[0].numpy()
 t=read16(TARGET,100.);pieces=[t[s:s+56000] for s in range(0,len(t)-56000+1,40000)];t3=np.mean([e3(x) for x in pieces],0);tw=np.mean([ew(x) for x in pieces],0)
 allm=[];runs=[]
 for n,r in enumerate(chosen,1):
  path='/sdcard/RVC_UI_Audit/public_benchmark_v1/'+r['path'];x=read16(path,args.limit);xag,gains=agc_input(x);mask,gate=gate_mask(xag);
  print('sample',n,r['id'],flush=True);ph=feat(x,cv);ff=f0(x,rm)
  r0=render_whole(ph,ff,gen);r1=render_whole(feat(xag,cv),f0(xag,rm),gen);r2=r1*sig.resample_poly(gate_mask(x)[0],OSR,SR)[:len(r1)];r3=rms_envelope(r2,x);r4=p9_gamma.piecewise_gamma_oneshot(r3);r5=eq_fix.eq_oneshot(r4);r6=limiter(r5);r7,stream=render_stream(x,cv,rm,gen);r7=eq_fix.eq_oneshot(p9_gamma.piecewise_gamma_oneshot(r7));r7=limiter(r7)
  # Isolated candidate: same R7 scheduler/post-processing, only bypass current absolute gate.
  r7g,stream_g=render_stream(x,cv,rm,gen,gate_threshold=0.0);r7g=eq_fix.eq_oneshot(p9_gamma.piecewise_gamma_oneshot(r7g));r7g=limiter(r7g)
  versions=[r0,r1,r2,r3,r4,r5,r6,r7,r7g]
  sx3=e3(x);sxw=ew(x)
  for vi,y in enumerate(versions):
   tag=f'R{vi}__{r["id"]}.wav';dst=OUT/tag;write(dst,y);yy=read16(str(dst),100.)
   rec={'sample_id':r['id'],'language':r['language'],'gender':r['gender'],'version':f'R{vi}','wav':str(dst),'sha256':sha(dst),'duration_s':len(y)/OSR,'nonzero':bool(np.any(np.abs(y)>1e-7)),'clip_ratio':float(np.mean(np.abs(y)>=.999)),'vad_speech_ratio':vadratio(yy,vad),'f0_voiced_proxy':period(y)['valid_periods'],'sim_target_3dspeaker':cosine(e3(yy),t3),'sim_target_wavlm':cosine(ew(yy),tw),'sim_source_3dspeaker':cosine(e3(yy),sx3),'sim_source_wavlm':cosine(ew(yy),sxw),**period(y),'boundary_spike':bnd(y)}
   allm.append(rec)
  runs.append({'sample_id':r['id'],'input':path,'input_sha256':sha(path),'language':r['language'],'gender':r['gender'],'seconds':len(x)/SR,'agc_gains':gains,'gate_blocks':gate,'gate_closed':sum(not z['open'] for z in gate),'stream_blocks':stream,'stream_closed':sum(not z['open'] for z in stream),'stream_gate_bypass_blocks':stream_g,'stream_gate_bypass_closed':sum(not z['open'] for z in stream_g)})
 json.dump({'schema':'round15-add-back-v1','scope':'EXPERIMENT ONLY; eight development inputs, key=+12, index=0','stages':{'R0':'whole utterance ONNX engineering reference','R1':'R0 + production-equation long-term input AGC; continuous render retained','R2':'R1 + current absolute .030 block gate mask','R3':'R2 + production-style RMS envelope core, no limiter','R4':'R3 + P9 gamma oneshot','R5':'R4 + EQ oneshot','R6':'R5 + final limiter','R7':'R6 semantics + actual 640/540/100ms CPU block scheduler'},'models':{x:sha(x) for x in [CV,RM,GEN,MODEL3,VAD]},'target':{'path':TARGET,'sha256':sha(TARGET),'exploratory_only':True},'runs':runs},open(OUT/'add_back_manifest.json','w'),ensure_ascii=False,indent=2)
 with open(OUT/'per_sample_metrics.csv','w',newline='') as f:
  w=csv.DictWriter(f,fieldnames=list(allm[0]));w.writeheader();w.writerows(allm)
 # aggregate with standard deviation, plus R2 nonzero-only branch
 summary={}
 for v in range(9):
  rr=[z for z in allm if z['version']==f'R{v}'];d={}
  for k in ['sim_target_3dspeaker','sim_target_wavlm','sim_source_3dspeaker','sim_source_wavlm','vad_speech_ratio','f0_voiced_proxy','jitter_proxy','shimmer_proxy','clip_ratio']:
   q=np.array([z[k] for z in rr if z[k] is not None],float);d[k]={'mean':float(q.mean()) if len(q) else None,'std':float(q.std(ddof=1)) if len(q)>1 else None,'n':len(q)}
  for k in ['p50','max']:
   q=np.array([z['boundary_spike'][k] for z in rr if z['boundary_spike'][k] is not None],float);d['boundary_'+k]={'mean':float(q.mean()) if len(q) else None,'std':float(q.std(ddof=1)) if len(q)>1 else None,'n':len(q)}
  d['nonzero_count']=sum(z['nonzero'] for z in rr);summary[f'R{v}']=d
 r2=[z for z in allm if z['version']=='R2' and z['nonzero']];summary['R2_nonzero_only']={'n':len(r2),'sim_target_3dspeaker':float(np.mean([z['sim_target_3dspeaker'] for z in r2])) if r2 else None,'sim_target_wavlm':float(np.mean([z['sim_target_wavlm'] for z in r2])) if r2 else None}
 json.dump({'summary':summary,'per_sample':allm},open(OUT/'metrics.json','w'),ensure_ascii=False,indent=2)
 print(json.dumps(summary,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
