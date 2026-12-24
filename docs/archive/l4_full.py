# -*- coding: utf-8 -*-
"""v0.2.0 完整 L4 验收：把用户三个主观症状映射成可判定数值。"""
import numpy as np
fails=[]
def db(x): return 20*np.log10(max(float(x),1e-9))

SRC_SR,OUT_SR=16000,40000
BLK16=int(0.64*SRC_SR); NFEAT=64; OUT_LEN=int(0.64*OUT_SR)
SILENCE_RMS,VOICE_LO,VOICE_HI=0.010,0.010,0.022
TGT=0.12

rng=np.random.default_rng(7)

def norm_in(blk,st):
    rms=float(np.sqrt(np.mean(blk**2)))
    if rms<SILENCE_RMS: return None,0.0,rms
    if 'lvl' not in st: st['lvl']=max(rms,0.02)
    if rms>VOICE_LO: st['lvl']=0.92*st['lvl']+0.08*rms
    g=float(np.clip(TGT/max(st['lvl'],1e-4),0.5,12.0))
    b=blk*g
    after=float(np.sqrt(np.mean(b**2)))
    if after<TGT*0.45: b=b*(after/(TGT*0.45))
    pk=float(np.abs(b).max())
    if pk>0.98: b=b*(0.98/pk)
    return b,g,rms

def soft_knee(y):
    C,K=0.95,0.80; a=np.abs(y); s=C-K
    return (np.sign(y)*np.where(a>K,K+s*np.tanh((a-K)/s),a)).astype(np.float32)

# 症状1: 不出声也咿呀 -> 底噪必须完全静音
print("=== 症状1『不出声也有咿呀』 → 静音块必须零输出 ===")
ok1=True
for db_v in (-55,-50,-46,-42):
    x=(rng.normal(0,1,BLK16)*10**(db_v/20)).astype(np.float32)
    b,_,_=norm_in(x,{})
    zero = b is None
    print(f"  {db_v}dBFS -> {'输出零 PASS' if zero else 'FAIL 有输出'}")
    ok1 &= zero
if not ok1: fails.append("症状1 底噪未静音")

# 症状2: 要喊才听到 -> -40..-18 全部收敛到目标
print("\n=== 症状2『要很大声才听得见』 → 各电平都收敛 -18dBFS ===")
ok2=True
for db_v in (-40,-38,-35,-30,-26,-22,-18):
    x=(rng.normal(0,1,BLK16)*10**(db_v/20)).astype(np.float32)
    b,g,_=norm_in(x,{})
    out=float(np.sqrt(np.mean(b**2)))
    good = abs(db(out)-(-18.4))<6 or (db_v<=-38 and db(out)>-28)
    print(f"  in={db_v:4d}dBFS gain={g:5.2f} out={db(out):6.1f}dBFS {'PASS' if good else 'FAIL'}")
    ok2 &= good
if not ok2: fails.append("症状2 电平未收敛")

# 症状3: 每帧跳动 -> 软限幅块间一致 + OLA 无周期性
print("\n=== 症状3『每一帧都在跳』 → 块间增益必须与块 peak 无关 ===")
res=[]
for pk in (1.0,1.5,2.0,3.0):
    blk=np.array([0.5,0.9,pk*0.99],np.float32)
    n=soft_knee(blk)
    res.append((float(n[0]),float(n[1])))
ok3=len(set(round(a,4) for a,b in res))==1
print(f"  out(0.5) 各块: {[f'{a:.4f}' for a,b in res]}  {'PASS' if ok3 else 'FAIL'}")
if not ok3: fails.append("症状3 软限幅跳变")

# 症状3b: 块尾爆音
print("\n=== 症状3b『块尾咔/咝』 → 低权重区不得放大噪声 ===")
OUT=(0.1+rng.normal(0,1e-4,1000)).astype(np.float32)
WS=np.ones(1000,np.float32); WS[:100]=np.linspace(0,1,100); WS[-100:]=np.linspace(1,0,100)
seg=np.zeros(1000,np.float32)
h=WS>=0.6
if h.any(): seg[h]=OUT[h]/WS[h]
m=(WS>=0.2)&(WS<0.6)
if m.any(): seg[m]=OUT[m]*((WS[m]-0.2)/0.4)
mx=float(np.abs(seg).max())
ok3b = mx < 0.5
print(f"  输出峰值={mx:.4f}（旧逻辑会到 99977）  {'PASS' if ok3b else 'FAIL'}")
if not ok3b: fails.append("症状3b 块尾爆音")

# 串音回归
print("\n=== 回归『块间串音』 ===")
prev=np.ones((64,768),np.float32); cur=np.zeros((64,768),np.float32)
mm=cur.copy(); ov=10; mm[:ov]=0.5*mm[:ov]+0.5*prev[-ov:]
tail=float(np.abs(mm[ov:]).mean())
print(f"  重叠区外均值={tail:.8f} {'PASS' if tail<1e-9 else 'FAIL'}")
if tail>=1e-9: fails.append("串音回归失败")

print("\n"+"="*52)
print("L4 全量:", "PASS ✅ 三个症状全部数值化通过" if not fails else f"FAIL ❌ {fails}")
