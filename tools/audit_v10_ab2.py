#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""第十轮：以同一真实 16 kHz 捕获建立整段 reference 与流式阶段指标。

本工具不修改产品参数。reference 不调用 Android/QNN：使用模型的动态轴 CPU
ContentVec、CPU RMVPE 与同源动态轴 generator；它刻意不做 AGC、RMS/gamma/EQ、
全局 OLA 或 limiter。stream_* 读取 App 已落盘的生产路径阶段 WAV。

用法：
  python3 tools/audit_v10_ab2.py --input <16k wav> --stage-dir <stage_probe> --out <ab2>
"""
import argparse, hashlib, json, os, sys, wave
import numpy as np
from ab2_metrics import boundary_spike_ratio
from audit_e1_ref_f0 import yin_f0

SR_IN, SR_OUT, FRAMES, HOP_OUT = 16000, 40000, 64, 21600
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CV = '/workspace/rvc/onnx/contentvec_fp32.onnx'
CV_DATA = '/workspace/rvc/onnx/contentvec_fp32.onnx.data'
GEN = '/workspace/rvc/onnx/hutao_generator_fp32.onnx'
GEN_DATA = '/workspace/rvc/onnx/hutao_generator_fp32.onnx.data'
RMVPE = '/sdcard/models/胡桃/rmvpe.onnx'


def sha(p):
    return hashlib.sha256(open(p,'rb').read()).hexdigest()


def read_wav(p):
    with wave.open(p,'rb') as w:
        sr,nch,sw=w.getframerate(),w.getnchannels(),w.getsampwidth(); raw=w.readframes(w.getnframes())
    if sw == 2: x=np.frombuffer(raw,'<i2').astype(np.float32)/32768
    elif sw == 4: x=np.frombuffer(raw,'<f4').astype(np.float32)
    else: raise RuntimeError('unsupported wav width %s'%sw)
    if nch>1:x=x.reshape(-1,nch).mean(1)
    return x,sr


def write_wav(p,x,sr):
    x=np.asarray(x,np.float32).reshape(-1)
    with wave.open(p,'wb') as w:
        w.setnchannels(1);w.setsampwidth(2);w.setframerate(sr)
        w.writeframes((np.clip(x,-1,1)*32767).astype('<i2').tobytes())


def resample_linear(x,a,b):
    if a==b:return x.astype(np.float32)
    t=np.arange(round(len(x)*b/a))*a/b
    return np.interp(t,np.arange(len(x)),x).astype(np.float32)


def mel_basis():
    # import production code definition with minimal dependency substitute
    sys.path.insert(0,os.path.join(REPO,'android/app/src/main/python'))
    import types
    sys.modules.setdefault('aa_resample',types.SimpleNamespace())
    import onnx_role as R
    return R._mel_basis(),R


def metrics(x,sr,bounds=()):
    x=np.asarray(x,np.float32).reshape(-1);d=np.abs(np.diff(x)) if len(x)>1 else np.zeros(1)
    N=min(16384,len(x));sp=np.abs(np.fft.rfft(x[:N]*np.hanning(N)))+1e-12;hz=np.fft.rfftfreq(N,1/sr)
    # Independent block-level YIN: this is an observable descriptor, not a claim
    # that the converted voice must equal the microphone F0.
    win=max(1024,int(.64*sr));hop=max(1,int(.54*sr)); fy=[]
    for st in range(0,max(0,len(x)-win+1),hop):
        f,_=yin_f0(x[st:st+win],sr)
        if f>0: fy.append(f)
    return {'samples':int(len(x)),'seconds':round(len(x)/sr,5),'rms':round(float(np.sqrt(np.mean(x*x))),7),
      'peak':round(float(np.max(np.abs(x))),7),'delta_max':round(float(d.max()),7),'delta_p9999':round(float(np.percentile(d,99.99)),7),
      'spectral_centroid_hz':round(float((sp*hz).sum()/sp.sum()),3),'yin_f0_median_hz':round(float(np.median(fy)),3) if fy else 0.0,
      'boundary_spike_ratios':[{'sample':int(b),'ratio':round(float(boundary_spike_ratio(x,b)),4)} for b in bounds if 0<b<len(x)]}


def decode_f0(prob,R): return R._f0_decode(prob,thred=.03)
def f0_coarse(f,R): return R._f0_to_coarse(f)


def main():
 ap=argparse.ArgumentParser();ap.add_argument('--input',required=True);ap.add_argument('--stage-dir',required=True);ap.add_argument('--out',required=True);ap.add_argument('--seconds',type=float,default=6.48);a=ap.parse_args()
 os.makedirs(a.out,exist_ok=True)
 import onnxruntime as ort
 x,sr=read_wav(a.input); x=resample_linear(x,sr,SR_IN); x=x[:int(a.seconds*SR_IN)]
 # generator's 64 frames are 0.64s. 6.48 aligns with 12 App 0.54s hops and fits stage output.
 basis,R=mel_basis(); so=ort.SessionOptions();so.intra_op_num_threads=4;so.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_ALL
 cv=ort.InferenceSession(CV,so,providers=['CPUExecutionProvider']);rm=ort.InferenceSession(RMVPE,so,providers=['CPUExecutionProvider']);gen=ort.InferenceSession(GEN,so,providers=['CPUExecutionProvider'])
 # whole ContentVec: dynamic full input, then upsample 50->100fps
 emb=cv.run(None,{cv.get_inputs()[0].name:x[None]})[0][0]; phone=np.repeat(emb,2,axis=0)
 # whole RMVPE: same production mel but once for all time frames
 mel=R._stft_mag(x,basis)
 # RMVPE U-Net requires its time axis divisible by four; this matches production _f0().
 n_mel=(mel.shape[1]//64)*64
 if n_mel < 4:
  mel=np.pad(mel,((0,0),(0,4-mel.shape[1]))); n_mel=4
 mel=mel[:,:n_mel]
 prob=rm.run(None,{rm.get_inputs()[0].name:mel[None].astype(np.float32)})[0].reshape(-1,360); f0=decode_f0(prob,R)
 T=min(len(phone),len(f0)); phone=phone[:T];f0=f0[:T]
 # 50% generator overlap, with the same fixed noise_z contract as production.
 noise_stream=np.random.default_rng(20251108).standard_normal(25600).astype(np.float32)
 noise_z=np.ascontiguousarray(noise_stream[:12288].reshape(1,192,64))
 out=np.zeros(T*400,np.float32);wt=np.zeros_like(out);step=32
 for st in range(0,max(1,T-FRAMES+1),step):
  ph=phone[st:st+FRAMES]
  ff=f0[st:st+FRAMES]
  if len(ph)<FRAMES:
   ph=np.pad(ph,((0,FRAMES-len(ph)),(0,0)),mode='edge');ff=np.pad(ff,(0,FRAMES-len(ff)),mode='edge')
  # Production uses the same fixed noise_z for each 64-frame window.
  # Reuse exactly that seed/prefix; differing random inputs would invalidate AB.
  z=noise_z
  y=gen.run(None,{'phone':ph[None].astype(np.float32),'phone_lengths':np.array([FRAMES],np.int64),'pitch':f0_coarse(ff,R)[None],'nsff0':ff[None].astype(np.float32),'sid':np.array([0],np.int64),'noise':z})[0].reshape(-1)
  w=np.hanning(len(y)).astype(np.float32);base=st*400;out[base:base+len(y)]+=y*w;wt[base:base+len(y)]+=w
 out=out[:T*400]/np.maximum(wt[:T*400],1e-6)
 write_wav(os.path.join(a.out,'ref_whole_key0_idx0_rms025_prot0.wav'),out,SR_OUT)
 write_wav(os.path.join(a.out,'00_input_16k.wav'),x,SR_IN);write_wav(os.path.join(a.out,'00_input_48k.wav'),resample_linear(x,SR_IN,48000),48000)
 # stage WAVs copied as named analyses; they are production run, not re-rendered.
 stage_map={'gen_ola.f32.wav':'02_stream_genOLA_noRMS_noGlobalOLA_noGamma_noEQ_noLimiter.wav','rms.f32.wav':'03_stream_RMSonly_noGlobalOLA_noGamma_noEQ_noLimiter.wav','global_ola.f32.wav':'04_stream_RMS_globalOLA_noGamma_noEQ_noLimiter.wav','gamma.f32.wav':'05_stream_RMS_globalOLA_gamma_noEQ_noLimiter.wav','eq.f32.wav':'06_stream_RMS_globalOLA_gamma_EQ_noLimiter.wav','final.f32.wav':'07_stream_full.wav'}
 rows={'reference':metrics(out,SR_OUT,range(HOP_OUT,len(out),HOP_OUT))}
 for src,dst in stage_map.items():
  p=os.path.join(a.stage_dir,src)
  if os.path.exists(p):
   y,ysr=read_wav(p);write_wav(os.path.join(a.out,dst),y,ysr);rows[dst]=metrics(y,ysr,range(HOP_OUT,len(y),HOP_OUT))
 res={'input':{'path':a.input,'sha256':sha(a.input),'seconds_used':len(x)/SR_IN},'models':{k:{'path':v,'sha256':sha(v)} for k,v in {'contentvec_fp32':CV,'hutao_generator':GEN,'rmvpe':RMVPE}.items()},'reference_contract':'CPU dynamic ContentVec + CPU RMVPE full segment; dynamic generator 64-frame windows, 50% Hann OLA; no app AGC/RMS/gamma/EQ/limiter','stream_contract':'existing App production stage capture; stage variants are causal prefixes, not independent reruns','metrics':rows}
 json.dump(res,open(os.path.join(a.out,'analysis.json'),'w'),ensure_ascii=False,indent=2)
 print(json.dumps(res,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
