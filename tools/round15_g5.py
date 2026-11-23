#!/usr/bin/env python3
"""G5 experiment: always-run generator with output-side attenuation.

Block schedule and post-processing order identical to the manual engine replica:
AGC is folded into input, Gate removed, then 100 ms raised-cosine OLA, then a
per-block gain window is applied on the OLA output (G5 point of insertion). RMS
envelope and gamma/EQ/limiter are unchanged from the R7 reference.
"""
import argparse,hashlib,json,math,pathlib,sys,time,wave
import numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');BASE=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1');OUT=ROOT/'gate_ab2'
sys.path.insert(0,'/workspace/rvc-mobile/rvc-mobile/tools')
import round15_add_back as ab
import round15_gate_metrics2 as gm
SR=16000;OSR=40000;BLK=10240;HOP=8640;W=64;FRAME=400;XFO=4000;SPF=400
def f2(x):return float(x) if x is not None and np.isfinite(x) else None
def smooth(g,y):
  if len(g):y=y*np.pad(g,(0,max(0,len(y)-len(g))))[:len(y)]
  return y
GV_ATK=0.010;GV_REL=0.150;GV_FLOOR=-40.0
VARIANTS={'G5a':{'atk':.010,'rel':.150,'floor':-40.,'criterion':'energy_p90'},
 'G5b':{'atk':.010,'rel':.150,'floor':-40.,'criterion':'energy_or_vad'},
 'G5c':{'atk':.010,'rel':.150,'floor':-40.,'criterion':'energy_or_vad'},
}
def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1<<20),b''):h.update(b)
 return h.hexdigest()
def sess(p,nt=6):
 o=ort.SessionOptions();o.intra_op_num_threads=nt;o.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED;o.log_severity_level=3
 return ort.InferenceSession(p,o,providers=['CPUExecutionProvider'])
def act_energy_block(b):
 e=np.asarray(b['energies20'],float);base=max(float(np.median(e[5:45])),1e-9)
 return float(e.max()/base)
def decide_global_energy(bs,ratio=3.0,absfloor=.002):
 return [ (b['p90_20ms']>absfloor and act_energy_block(b)>ratio) for b in bs]
def decide_relative_energy(bs):
 noise=[];opened=False;rel=0;ans=[]
 for b in bs:
  v=b['p90_20ms']
  if not opened:noise.append(v);noise=noise[-4:]
  n=min(noise) if noise else 0.
  if not opened:opened=v>max(3*n,.002);ans.append(opened);rel=0
  elif v<1.5*n:
   if rel<1:rel+=1;ans.append(True)
   else:opened=False;rel=0;noise=(noise+[v])[-4:];ans.append(False)
  else:rel=0;ans.append(True)
 return ans
def gains(kinds,nv,use_vad):
 # 20 ms control grid. Voice activity comes from the block decisions, widened by
 # VAD for b/c; then attack 10ms / release 150ms one-pole in the 20ms grid.
 nk=(len(nv) if len(nv) else 0)+2
 ctrl=np.zeros(nk)
 for i,k in enumerate(kinds):
  a0=int(round(i*HOP/FRAME));a1=min(nk,int(round((i*HOP+BLK)/FRAME)))
  if k and a0<nk:ctrl[a0:a1]=1.0
 if use_vad and len(nv):
  nn=min(nk,len(nv));ctrl[:nn]=np.maximum(ctrl[:nn],nv[:nn].astype(float))
 y=np.empty(nk);cur=ctrl[0];a=1-math.exp(-0.020/0.010);r=1-math.exp(-0.020/0.150)
 for i,v in enumerate(ctrl):
  c=a if v>cur else r;cur=cur+(v-cur)*c;y[i]=cur
 floor=10**(-40/20.);gy=floor+(1-floor)*y
 n40=int(nk*FRAME);t=np.arange(n40)/OSR
 return np.interp(t,np.arange(len(gy))*0.020,gy)[:n40]
def render_g5(x,cv,rm,gen,vad_sess,variant):
 bs=gm.blocks(x);vl,vp=gm.vad20(x,vad_sess)
 if variant=='G5a':kinds=decide_global_energy(bs)
 elif variant=='G5b':
  e=decide_global_energy(bs,ratio=2.0,absfloor=.0015);kinds=[a or b for a,b in zip(e,[bool(v) for v in (np.repeat(vl,1)[:len(bs)] if len(vl)>=len(bs) else np.pad(vl,(0,len(bs)-len(vl))))])]
 else:kinds=decide_relative_energy(bs)
 ntot=int(round(len(x)/SR*OSR))+W*FRAME+XFO;acc=np.zeros(ntot,np.float32);ws=np.zeros(ntot,np.float32);lvl=None;per=[];calls=0
 t0=time.time()
 for b,k in zip(bs,kinds):
  s=b['start'];raw=x[s:s+BLK];real=len(raw);raw=np.pad(raw,(0,BLK-real)) if real<BLK else raw;out=np.zeros(W*FRAME,np.float32)
  r=b['rms'];lvl=max(r,.02) if lvl is None else lvl
  if r>.01:lvl=.92*lvl+.08*r
  z=np.clip(raw*float(np.clip(.12/max(lvl,1e-4),.5,12.)),-.98,.98);aft=float(np.sqrt(np.mean(z*z)));lim=.12*.45
  if aft<lim and aft>0:z=z*(aft/lim)
  p=ab.feat(z,cv);p=np.pad(p,((0,max(0,W-len(p))),(0,0)),mode='edge')[:W]
  f=ab.f0(z,rm);f=np.pad(f,(0,max(0,W-len(f))),mode='edge')[:W]*2
  calls+=1
  out=gen.run(None,{'phone':p[None],'phone_lengths':np.array([W],np.int64),'pitch':ab.coarse(f)[None],'nsff0':f[None].astype('float32'),'sid':np.array([0],np.int64),'noise':np.random.default_rng(20251121+s).standard_normal((1,192,W)).astype('float32')})[0].reshape(-1)
  out=ab.rms_envelope(out,z)
  if real<BLK:out=out[:max(1,int(round(real/BLK*len(out))))]
  pos=int(round(s/SR*OSR));w=np.ones(len(out),np.float32);ramp=.5*(1-np.cos(np.pi*np.arange(min(XFO,len(out)))/XFO))
  if s>0:w[:len(ramp)]=ramp
  if s+HOP<len(x):w[-len(ramp):]=ramp[::-1]
  acc[pos:pos+len(out)]+=out*w;ws[pos:pos+len(out)]+=w
  per.append({'start':s,'open':bool(k),'rms':r})
 y=acc[:int(round(len(x)/SR*OSR))]/np.maximum(ws[:int(round(len(x)/SR*OSR))],1e-6)
 g=gains(kinds,vl,True if variant!='G5a' else False)
 if len(g):y=y*np.pad(g,(0,max(0,len(y)-len(g))))[:len(y)]
 y=ab.limiter(ab.eq_fix.eq_oneshot(ab.p9_gamma.piecewise_gamma_oneshot(y)))
 wall=time.time()-t0
 return y,bs,vl,per,wall

def score_windows(x,y,bs,per,vl,label):
 g=np.zeros(len(vl),bool)
 for b,p in zip(bs,per):
  if p['open']:g[b['start']//FRAME:int(math.ceil(b['end']/FRAME))]=True
 voice=vl;far=gm.far_from_speech(vl);near=(~voice)&(~far)
 nv=int(len(vl));osr=OSR;S=len(y);ostart=np.array([int(round(b['start']/SR*osr)) for b in bs]);oend=np.array([int(round(b['end']/SR*osr)) for b in bs])
 # per-frame 20ms RMS on output
 n=int(S//FRAME);out_e=np.array([float(np.sqrt(np.mean(y[i*FRAME:(i+1)*FRAME]**2)+1e-12)) for i in range(n)])
 nf=min(n,len(vl));vfm=vl[:nf];ffm=far[:nf]
 voice_out=np.percentile(out_e[:nf][vfm],50) if vfm.any() else 0.
 # output attenuation introduces silent floor; the required metric is
 # (a) retention of voice AND (b) silence output relative to voice output.
 vdb=20*math.log10(max(voice_out,1e-12));noise_out=np.percentile(out_e[:nf][ffm],50) if ffm.any() else None
 rel=20*math.log10(max(noise_out,1e-12)/max(voice_out,1e-12)) if noise_out is not None else None
 # attack/tail proxies at input side (gate timing), output RMS ratio where possible
 atk=[];tail=[]
 i=0
 while i<len(vl):
  if not vl[i]:i+=1;continue
  a0=i
  while i<len(vl) and vl[i]:i+=1
  b0=i
  # first 100ms input energy vs output
  n100=5;oi=a0*FRAME;oe=min(S,(a0+n100)*FRAME)
  rin=float(np.sqrt(np.mean(x[a0*FRAME:min(len(x),(a0+n100)*FRAME)]**2)+1e-12));rout=float(np.sqrt(np.mean(y[oi:oe]**2)+1e-12)) if oe>oi else 0.
  if np.isfinite(rout) and np.isfinite(rin) and rin>1e-12:atk.append(20*math.log10(max(rout,1e-9)/rin))
  t0=max(a0,(b0-10))*FRAME;t1=b0*FRAME;rin2=float(np.sqrt(np.mean(x[t0:t1]**2)+1e-12)) if t1>t0 else 0.;rout2=float(np.sqrt(np.mean(y[min(S,t0):min(S,t1)]**2)+1e-12)) if t1>t0 else 0.
  if np.isfinite(rout2) and np.isfinite(rin2) and rin2>1e-12:tail.append(20*math.log10(max(rout2,1e-9)/rin2))
 return {'label':label,'n_input_frames':int(len(vl)),'voice_out_median_rms':float(voice_out),'far_out_median_rms':None if noise_out is None else float(noise_out),'far_silence_rel_voice_db':rel,'attack100_db_mean':float(np.mean([v for v in atk if np.isfinite(v)])) if any(np.isfinite(atk)) else None,'tail200_db_mean':float(np.mean([v for v in tail if np.isfinite(v)])) if any(np.isfinite(tail)) else None,'n_voice_runs':len(atk),'output_all_zero':bool(not np.any(np.abs(y)>1e-7))}
