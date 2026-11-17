#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""第十轮 B/D 可复现实验：YIN 标定、v241 F0 口径复核、输入门限审计。"""
import argparse, hashlib, json, os, subprocess, sys, wave
import numpy as np
sys.path.insert(0, os.path.dirname(__file__))
from audit_e1_ref_f0 import yin_f0


def load(p):
    with wave.open(p,'rb') as w:
        sr,nch,sw=w.getframerate(),w.getnchannels(),w.getsampwidth();raw=w.readframes(w.getnframes())
    x=np.frombuffer(raw,'<i2').astype(np.float32)/32768 if sw==2 else np.frombuffer(raw,'<f4')
    return (x.reshape(-1,nch).mean(1) if nch>1 else x),sr

def main():
 ap=argparse.ArgumentParser();ap.add_argument('--wav',required=True);ap.add_argument('--contract',required=True);ap.add_argument('--out',required=True);a=ap.parse_args()
 x,sr=load(a.wav); B,H=round(.64*sr),round(.54*sr)
 # in-repo independent YIN on exact same 0.64/0.54 schedule
 ys=[]
 for st in range(0,len(x)-B+1,H):
  f,c=yin_f0(x[st:st+B],sr);ys.append({'start':st,'hz':f,'cmnd':c})
 m=json.load(open(a.contract)); cs=m['run']['f0_curves']; rows=[]
 for z,y in zip(cs,ys):
  pre,post,yin=z['medpre'],z['med'],y['hz']
  cents=lambda u,v:None if not u or not v else abs(1200*np.log2(u/v))
  rows.append({'block':z['i'],'rmvpe_pre_hz':pre,'old_post_hz':post,'yin_hz':yin,'yin_cmnd':y['cmnd'],'pre_abs_cents':cents(pre,yin),'old_post_abs_cents':cents(post,yin),'old_post_over_pre':post/pre if pre else None})
 # 20 ms frames plus 0.64s block gates. This describes input, not a conclusion about words.
 F=round(.02*sr); fr=np.array([np.sqrt(np.mean(x[i:i+F]**2)) for i in range(0,len(x)-F+1,F)])
 br=np.array([np.sqrt(np.mean(x[i:i+B]**2)) for i in range(0,len(x)-B+1,H)])
 cal=[]
 for hz in (110.,220.):
  for phase in np.linspace(0,2*np.pi,20,endpoint=False):
   z=.08*np.sin(2*np.pi*hz*np.arange(B)/sr+phase); got,conf=yin_f0(z,sr);cal.append({'hz':hz,'got':got,'rel_err':abs(got-hz)/hz,'cmnd':conf})
 def summ(key):
  q=np.array([r[key] for r in rows if r[key] is not None]);return {'n':int(len(q)),'p50':float(np.median(q)),'p90':float(np.percentile(q,90)),'max':float(q.max())}
 out={'wav':a.wav,'sha256':hashlib.sha256(open(a.wav,'rb').read()).hexdigest(),'sr':sr,'f0_rows':rows,'f0_error_cents':{'rmvpe_pre':summ('pre_abs_cents'),'old_post':summ('old_post_abs_cents')},'yin_calibration':cal,'input':{'frame_ms':20,'frame_n':int(len(fr)),'frame_rms_p10_p50_p90':[float(np.percentile(fr,q)) for q in (10,50,90)],'frame_lt_001_ratio':float(np.mean(fr<.01)),'block_sec':.64,'hop_sec':.54,'block_n':int(len(br)),'block_rms':br.tolist(),'block_lt_silence_0030_ratio':float(np.mean(br<.03)),'block_lt_silence_0030_n':int(np.sum(br<.03))}}
 os.makedirs(os.path.dirname(a.out) or '.',exist_ok=True);json.dump(out,open(a.out,'w'),ensure_ascii=False,indent=2);print(json.dumps(out,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
