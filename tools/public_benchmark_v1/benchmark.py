#!/usr/bin/env python3
"""Offline benchmark only; never imports or edits RVC engine. numpy/scipy/soundfile required."""
import argparse,json,pathlib,hashlib,unicodedata,collections
import numpy as np
import soundfile as sf
from scipy.signal import resample_poly
ROOT=pathlib.Path(__file__).resolve().parent

def normalize(text,language):
 # NFC preserves accents, Cyrillic е/ё and Korean syllables. NFKC handles fullwidth.
 text=unicodedata.normalize('NFKC',text).casefold().replace('’',"'")
 # Keep intra-word apostrophes, replace other punctuation with spaces. No invented number expansion.
 out=[]
 for i,c in enumerate(text):
  cat=unicodedata.category(c)
  if cat[0] in ('L','N','M'):out.append(c)
  elif c=="'" and i and i+1<len(text) and text[i-1].isalpha() and text[i+1].isalpha():out.append(c)
  else:out.append(' ')
 return ' '.join(''.join(out).split())

def distance(a,b):
 row=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  nr=[i]
  for j,y in enumerate(b,1):nr.append(min(row[j]+1,nr[-1]+1,row[j-1]+(x!=y)))
  row=nr
 return row[-1]

def text_score(reference,hypothesis,language):
 r=normalize(reference,language);h=normalize(hypothesis,language)
 # zh/ja have no reliable word boundaries: CER primary, WER explicitly undefined.
 chars=lambda s:[c for c in s if not c.isspace() and c!="'"]
 a,b=chars(r),chars(h);n=len(a)
 return dict(normalized_reference=r,normalized_hypothesis=h,cer=distance(a,b)/n if n else None,
  character_edits=distance(a,b),reference_characters=n,
  wer=None if language in ('cmn_hans_cn','ja_jp') or not r.split() else distance(r.split(),h.split())/len(r.split()),
  wer_note='UNKNOWN: no pinned word tokenizer' if language in ('cmn_hans_cn','ja_jp') else 'whitespace words; Korean eojeol; normalization-v1')

def measure(path,boundaries=None):
 x,sr=sf.read(path,dtype='float32',always_2d=True);x=x.mean(1);original_sr=sr
 if len(x)==0:raise ValueError('empty audio')
 if not np.isfinite(x).all():return dict(status='INVALID_NONFINITE')
 rms=lambda a:float(np.sqrt(np.mean(a.astype(np.float64)**2)))
 n=max(1,round(sr*.020));frames=[x[i:i+n] for i in range(0,len(x)-n+1,n)]
 env=np.array([rms(a) for a in frames]);zero=np.array([not np.any(a) for a in frames]);edge=np.diff(np.r_[False,zero,False].astype(int))
 silence=[dict(start_s=float(a*.02),end_s=float(b*.02)) for a,b in zip(np.flatnonzero(edge==1),np.flatnonzero(edge==-1))]
 # Windowed normalized autocorrelation proxy, NOT RMVPE, and not pitch ground truth.
 from math import gcd
 g=gcd(sr,16000);v=resample_poly(x,16000//g,sr//g).astype(np.float64)
 f0=[];conf=[];times=[]
 for st in range(0,len(v)-640+1,160):
  a=v[st:st+640];energy=rms(a);a=(a-a.mean())*np.hanning(640)
  ac=np.correlate(a,a,'full')[639:];lo,hi=16,320
  if ac[0]<=1e-15 or energy<.003:f0.append(0.);conf.append(0.);times.append((st+320)/16000);continue
  # Correct window/overlap attenuation before selecting a periodic peak.
  win=np.hanning(640);wc=np.correlate(win,win,'full')[639:]
  ac=ac/np.maximum(wc,1e-12);score=ac/max(ac[0],1e-15)
  peaks=[k for k in range(lo+1,hi) if score[k]>=score[k-1] and score[k]>score[k+1]]
  k=max(peaks,key=lambda k:score[k]) if peaks else lo
  # Prefer earliest near-best peak, avoid selecting a harmonic submultiple.
  k=next((q for q in peaks if score[q]>=max(.6,score[k]*.98)),k)
  c=float(score[k]);pitch=16000/k
  if 0<k<len(ac)-1:
   den=ac[k-1]-2*ac[k]+ac[k+1]
   if abs(den)>1e-15:pitch=16000/(k+.5*(ac[k-1]-ac[k+1])/den)
  f0.append(float(pitch) if c>=.6 else 0.);conf.append(c);times.append((st+320)/16000)
 f=np.array(f0);valid=(f[:-1]>0)&(f[1:]>0);cents=np.zeros(max(0,len(f)-1));cents[valid]=1200*np.log2(f[1:][valid]/f[:-1][valid])
 bd=[]
 if boundaries is not None:
  for t in boundaries:
   b=round(t*sr)
   if not 0<b<len(x):continue
   before=x[max(0,b-round(.02*sr)):b];after=x[b:min(len(x),b+round(.02*sr))]
   bd.append(dict(time_s=t,energy_step_db=20*np.log10(max(rms(after),1e-12)/max(rms(before),1e-12)),sample_jump=float(abs(x[b]-x[b-1]))))
 N=1024;pw=np.zeros(N//2+1)
 for st in range(0,len(v)-N+1,512):pw+=abs(np.fft.rfft(v[st:st+N]*np.hanning(N)))**2
 return dict(status='MEASURED',sample_rate=original_sr,samples=len(x),duration_s=len(x)/original_sr,rms=rms(x),peak=float(abs(x).max()),clipped_fraction=float(np.mean(abs(x)>=.999)),zero_20ms_intervals=silence,
  f0_estimator='NACF-v1 proxy; 40ms Hann/10ms hop, 50-1000Hz, confidence>=0.6, rms>=0.003; octave mistakes possible',
  f0_times_s=times,f0_hz=f0,f0_confidence=conf,voiced_fraction=float(np.mean(f>0)) if len(f) else None,
  f0_adjacent_jump_over_600c=int(np.sum(valid&(abs(cents)>600))),f0_octave_candidates_1100_1300c=int(np.sum(valid&(abs(cents)>=1100)&(abs(cents)<=1300))),
  boundary_metrics=bd if boundaries is not None else 'UNKNOWN: actual engine block/output time map required',
  highband_fraction_6k_to_8k=float(pw[384:].sum()/max(pw.sum(),1e-20)),
  abnormal_noise='UNKNOWN: noise energy is not noise identity',consonant_loss='UNKNOWN: requires ASR/listening',speaker_similarity='UNKNOWN: pinned speaker encoder and target reference required')

def main():
 ap=argparse.ArgumentParser();ap.add_argument('--root',type=pathlib.Path,default=ROOT);ap.add_argument('--outputs',type=pathlib.Path);ap.add_argument('--hypotheses',type=pathlib.Path);ap.add_argument('--partition',choices=['development','holdout','all'],default='development');ap.add_argument('--result',type=pathlib.Path,required=True);a=ap.parse_args()
 rows=[json.loads(s) for s in (a.root/'dataset_manifest.jsonl').read_text().splitlines()]
 if a.partition!='all':rows=[r for r in rows if r['benchmark_partition']==a.partition]
 hyp={r['id']:r for r in map(json.loads,a.hypotheses.read_text().splitlines())} if a.hypotheses else {}
 results=[]
 for r in rows:
  src=a.root/r['path'];assert hashlib.sha256(src.read_bytes()).hexdigest()==r['checksum']
  path=a.outputs/(r['id']+'.wav') if a.outputs else src
  z=dict(id=r['id'],language=r['language'],kind='RVC output' if a.outputs else 'input health only; NOT RVC quality',source_checksum=r['checksum'])
  z['audio']=measure(path) if path.exists() else {'status':'UNKNOWN','reason':'output missing'}
  z['asr']=text_score(r['original_text'],hyp[r['id']]['text'],r['language']) if r['id'] in hyp else {'status':'UNKNOWN','reason':'no pinned ASR hypothesis'}
  results.append(z)
 a.result.parent.mkdir(parents=True,exist_ok=True);a.result.write_text(json.dumps({'schema':1,'partition':a.partition,'n':len(results),'results':results},ensure_ascii=False,indent=2))
 print(json.dumps({'n':len(results),'result':str(a.result)}))
if __name__=='__main__':main()
