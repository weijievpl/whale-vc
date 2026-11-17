#!/usr/bin/env python3
"""Read-only: detect exact duplicated overlap in legacy block-concatenated PCM16 dumps.
An exact match proves duplicate samples, not continuous acquisition or absence of gaps.
Never reconstruct across a non-matching overlap.
"""
import argparse,json,wave,numpy as np
p=argparse.ArgumentParser();p.add_argument('wav');p.add_argument('--out',required=True);a=p.parse_args()
with wave.open(a.wav) as w:
 sr=w.getframerate();sw=w.getsampwidth();ch=w.getnchannels();x=np.frombuffer(w.readframes(w.getnframes()),'<i2').copy()
assert (sr,sw,ch)==(16000,2,1),(sr,sw,ch)
B,O=10240,1600; rows=[];parts=[x[:B]]
for s in range(B,len(x),B):
 cur=x[s:min(s+B,len(x))]; n=min(O,len(cur));equal=np.array_equal(x[s-O:s-O+n],cur[:n]);rows.append({'sample':s,'overlap_samples':n,'identical':equal})
 if not equal:raise RuntimeError('nonmatching overlap at %s; cannot reconstruct safely'%s)
 parts.append(cur[n:])
y=np.concatenate(parts)
with wave.open(a.out,'wb') as w:
 w.setnchannels(1);w.setsampwidth(2);w.setframerate(sr);w.writeframes(y.tobytes())
print(json.dumps({'source':a.wav,'rows':rows,'stored_seconds':len(x)/sr,'deduplicated_seconds':len(y)/sr,'removed_samples':len(x)-len(y),'note':'legacy diagnostic reconstruction only; not newly recorded microphone data'},indent=2))
