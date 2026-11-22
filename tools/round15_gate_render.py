#!/usr/bin/env python3
"""Render representative gate A/B WAVs with ONNX CPU chain; experiment only."""
import sys,json,pathlib,hashlib,math,wave
import numpy as np,soundfile as sf,scipy.signal as sig,onnxruntime as ort
ROOT=pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval');OUT=ROOT/'gate_ab';sys.path.insert(0,'/workspace/rvc-mobile/rvc-mobile/tools')
import round15_add_back as ab
import round15_gate_eval as ge
SR=16000;OSR=40000;BLK=10240;HOP=8640;W=64;FRAME=400;XFO=4000
CV='/workspace/rvc/onnx/contentvec_fp32.onnx';RM='/sdcard/models/胡桃/rmvpe.onnx';GEN='/workspace/rvc/onnx/hutao_generator_fp32.onnx'
def sha(p):
 h=hashlib.sha256();
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1<<20),b''):h.update(b)
 return h.hexdigest()
def sess(p):
 o=ort.SessionOptions();o.intra_op_num_threads=6;o.log_severity_level=3
 return ort.InferenceSession(p,o,providers=['CPUExecutionProvider'])
def render(x,opens,cv,rm,gen):
 acc=np.zeros(int(round(len(x)/SR*OSR))+W*FRAME+XFO,np.float32);ws=np.zeros_like(acc);lvl=None
 bs=ge.blocks(x)
 for b,on in zip(bs,opens):
  s=b['start'];raw=x[s:s+BLK];real=len(raw);raw=np.pad(raw,(0,BLK-real)) if real<BLK else raw;out=np.zeros(W*FRAME,np.float32)
  if on:
   r=b['rms'];lvl=max(r,.02) if lvl is None else lvl
   if r>.01:lvl=.92*lvl+.08*r
   z=np.clip(raw*float(np.clip(.12/max(lvl,1e-4),.5,12.)), -.98,.98)
   # AGC's post-gain noise floor guard from production _apply_rms, applied per
   # block before ContentVec. This removes the DC/level discontinuity seen at
   # gated->open transitions and must be present in every policy equally.
   aft=float(np.sqrt(np.mean(z*z)));lim=.12*.45
   if aft<lim and aft>0:z=z*(aft/lim)
   p=ab.feat(z,cv);p=np.pad(p,((0,max(0,W-len(p))),(0,0)),mode='edge')[:W]
   f=ab.f0(z,rm);f=np.pad(f,(0,max(0,W-len(f))),mode='edge')[:W]*2
   noise=np.random.default_rng(20251121+s).standard_normal((1,192,W)).astype('float32')
   out=gen.run(None,{'phone':p[None],'phone_lengths':np.array([W],np.int64),'pitch':ab.coarse(f)[None],'nsff0':f[None].astype('float32'),'sid':np.array([0],np.int64),'noise':noise})[0].reshape(-1)
   out=ab.rms_envelope(out,z)
  if real<BLK:out=out[:max(1,int(round(real/BLK*len(out))))]
  pos=int(round(s/SR*OSR));w=np.ones(len(out),np.float32);ramp=.5*(1-np.cos(np.pi*np.arange(min(XFO,len(out)))/XFO))
  if s>0:w[:len(ramp)]=ramp
  if s+HOP<len(x):w[-len(ramp):]=ramp[::-1]
  acc[pos:pos+len(out)]+=out*w;ws[pos:pos+len(out)]+=w
 y=acc[:int(round(len(x)/SR*OSR))]/np.maximum(ws[:int(round(len(x)/SR*OSR))],1e-6)
 return ab.limiter(ab.eq_fix.eq_oneshot(ab.p9_gamma.piecewise_gamma_oneshot(y)))
def main():
 m=json.load(open(OUT/'gate_metrics.json'));rec={r['id']:r for r in m['records']}
 # most discontinuous G0, a normal recovery and a high-VAD sentence.
 ids=['fleurs_ru_ru_10015465823387918619','fleurs_cmn_hans_cn_10026684690566417990','fleurs_es_419_10192388533260519980']
 # Third: obvious G0 full-silence recurrence across languages from this corpus,
 # including one CMN case, so selection is not a single Russian outlier.
 ids=['fleurs_ru_ru_10015465823387918619','fleurs_cmn_hans_cn_10026684690566417990','fleurs_cmn_hans_cn_10040380210557600780']
 cv=sess(CV);rm=sess(RM);gen=sess(GEN);manifest=[]
 for sid in ids:
  r=rec[sid];x=ge.load(r['input']);bs=ge.blocks(x)
  for pol in ['G0','G1','G2','G3_0020','G3_0010','G4']:
   op,_=ge.policy(bs,pol);y=render(x,op,cv,rm,gen);p=OUT/f'{pol}__{sid}.wav';sf.write(p,np.clip(y,-1,1),OSR,subtype='PCM_16')
   with wave.open(str(p)) as w: fmt=[w.getframerate(),w.getnchannels(),w.getsampwidth(),w.getnframes()]
   manifest.append({'sample_id':sid,'policy':pol,'path':str(p),'sha256':sha(p),'format':fmt,'nonzero_pcm16':bool(np.any(np.abs(y)>1e-7)),'open_blocks':int(sum(op))})
 json.dump({'scope':'real ONNX CPU experimental renders; not App/HTP results','samples':ids,'items':manifest},open(OUT/'representative_manifest.json','w'),ensure_ascii=False,indent=2)
 print(json.dumps(manifest,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
