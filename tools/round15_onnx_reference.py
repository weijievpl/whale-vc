#!/usr/bin/env python3
"""Non-official engineering RVC reference: ONNX-only, no production engine import.
Uses dynamic ContentVec, RMVPE ONNX, FAISS retrieval, dynamic generator, 64 frame / 50% Hann OLA.
It is deliberately not called an official PyTorch reference.
"""
import os, json, hashlib, wave, time
import numpy as np, soundfile as sf, scipy.signal as sig, librosa, faiss, onnxruntime as ort
from librosa.filters import mel as mel_filter
OUT='/sdcard/RVC_UI_Audit/round15_auto_eval/ref_chain_onnx'
INDEX='/sdcard/源码/模型/胡桃/胡桃.index'
CV='/workspace/rvc/onnx/contentvec_fp32.onnx'
RM='/sdcard/models/胡桃/rmvpe.onnx'
GEN='/workspace/rvc/onnx/hutao_generator_fp32.onnx'
# Select one frozen development male input, recorded explicitly below.
INPUT='/sdcard/RVC_UI_Audit/public_benchmark_v1/audio/cmn_hans_cn/10048525650290665384.wav'
SR=16000; OSR=40000; T=64; STRIDE=32; SPF=400

def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for c in iter(lambda:f.read(1<<20),b''):h.update(c)
 return h.hexdigest()
def sess(p,nt=6):
 o=ort.SessionOptions();o.intra_op_num_threads=nt;o.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED;o.log_severity_level=3
 return ort.InferenceSession(p,o,providers=['CPUExecutionProvider'])
def coarse(f):
 f=np.maximum(f,1.);mel=1127*np.log(1+f/700);lo=1127*np.log(1+50/700);hi=1127*np.log(1+1100/700)
 return np.rint(np.clip((mel-lo)*254/(hi-lo)+1,1,255)).astype(np.int64)
def f0(x,rs):
 b=mel_filter(sr=SR,n_fft=1024,n_mels=128,fmin=30,fmax=8000,htk=True).astype(np.float32)
 z=np.abs(librosa.stft(x,n_fft=1024,hop_length=160,win_length=1024,center=True,window='hann')).astype(np.float32)
 m=np.log(np.maximum(b@(z*z),1e-5));n=max(32,((m.shape[1]+31)//32)*32);m=np.pad(m,((0,0),(0,n-m.shape[1])))[None].astype(np.float32)
 p=rs.run(None,{'input':m})[0].reshape(-1,360);confidence=p.max(1);bins=p.argmax(1); cents=20*np.arange(360)+1997.3794084376191
 y=(10*np.power(2,cents/1200)).astype(np.float32)[bins];y[confidence<=.03]=0
 nz=np.flatnonzero(y>0)
 if len(nz): y=np.interp(np.arange(len(y)),nz,y[nz]).astype(np.float32)
 return y
def subset_index(fi,n=40000):
 ids=np.linspace(0,fi.ntotal-1,n,dtype=np.int64)
 v=fi.reconstruct_batch(ids).astype(np.float32)
 ix=faiss.IndexFlatL2(fi.d);ix.add(v)
 return ix,{'selection':'40000 equally-spaced original vector IDs','n':int(n),'source_ntotal':int(fi.ntotal)}
def mix(feat,ix,rate):
 if rate==0:return feat
 d,i=ix.search(np.ascontiguousarray(feat,np.float32),8)
 vv=np.stack([ix.reconstruct_batch(row) for row in i])
 w=1/np.maximum(d,1e-6)**2;w/=w.sum(1,keepdims=True)
 r=(vv*w[:,:,None]).sum(1).astype(np.float32)
 return (rate*r+(1-rate)*feat).astype(np.float32)
def render(feat,f,key,ix,rate,tag):
 fmix=mix(feat,ix,rate); f=np.pad(f,(0,max(0,len(fmix)-len(f))),mode='edge')[:len(fmix)]*(2**(key/12))
 y=np.zeros((len(fmix)+T)*SPF,np.float32); wsum=np.zeros_like(y); win=np.hanning(T*SPF).astype(np.float32)
 rng=np.random.default_rng(20251121)
 starts=list(range(0,max(1,len(fmix)-T+1),STRIDE));
 if starts[-1]!=len(fmix)-T:starts.append(max(0,len(fmix)-T))
 for st in starts:
  ph=fmix[st:st+T]; ff=f[st:st+T]
  if len(ph)<T:ph=np.pad(ph,((0,T-len(ph)),(0,0)),mode='edge');ff=np.pad(ff,(0,T-len(ff)),mode='edge')
  a=G.run(None,{'phone':ph[None].astype(np.float32),'phone_lengths':np.array([T],np.int64),'pitch':coarse(ff)[None], 'nsff0':ff[None].astype(np.float32),'sid':np.array([0],np.int64),'noise':rng.standard_normal((1,192,T)).astype(np.float32)})[0].reshape(-1)
  pos=st*SPF;y[pos:pos+len(a)]+=a*win;wsum[pos:pos+len(a)]+=win
 y=y/np.maximum(wsum,1e-7); y=y[:len(fmix)*SPF]
 path=os.path.join(OUT,tag+'.wav'); sf.write(path,np.clip(y,-1,1),OSR,subtype='PCM_16')
 with wave.open(path) as q:raw=q.readframes(q.getnframes()); meta={'path':path,'sha256':sha(path),'sample_rate':q.getframerate(),'channels':q.getnchannels(),'sample_width_bytes':q.getsampwidth(),'frames':q.getnframes(),'duration_s':q.getnframes()/q.getframerate(),'nonzero_pcm16':bool(any(raw))}
 return meta
os.makedirs(OUT,exist_ok=True)
x,sr=sf.read(INPUT,dtype='float32');x=x.mean(1) if x.ndim>1 else x
if sr!=SR:x=sig.resample_poly(x,SR,np.gcd(sr,SR)).astype(np.float32)
x=x[:128000]  # fixed 8s development excerpt for C1, same source for all four categories
CVS=sess(CV); RMS=sess(RM);G=sess(GEN)
feat50=CVS.run(None,{'wav':x[None]})[0][0]; feat=np.repeat(feat50,2,axis=0); f=f0(x,RMS)
full=faiss.read_index(INDEX); full.nprobe=64; full.make_direct_map(); sub,submeta=subset_index(full)
outs=[]
for label,ix in [('full173309',full),('subset40000',sub)]:
 for key in [12,18]:
  for rate in [0.0,0.75]:outs.append(dict(index_variant=label,key=key,index_rate=rate,**render(feat,f,key,ix,rate,f'onnxref_{label}_idx{rate:g}_key{key:+d}')))
manifest={'non_official_engineering_reference':True,'warning':'ONNX-only engineering reference, not official PyTorch ground truth. No AGC/RMS/Gamma/EQ/limiter; dynamic ContentVec + full RMVPE ONNX + 64-frame 50% Hann OLA.','input':INPUT,'input_sha256':sha(INPUT),'input_used_samples_16k':int(len(x)),'input_used_duration_s':len(x)/SR,'models':{p:sha(v) for p,v in {'contentvec':CV,'rmvpe':RM,'generator':GEN,'index':INDEX}.items()},'full_index':{'ntotal':int(full.ntotal),'d':int(full.d),'nlist':int(full.nlist),'nprobe':int(full.nprobe)},'subset_index':submeta,'outputs':outs}
json.dump(manifest,open(os.path.join(OUT,'run_manifest.json'),'w'),ensure_ascii=False,indent=2)
print(json.dumps(manifest,ensure_ascii=False,indent=2))
