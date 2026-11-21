#!/usr/bin/env python3
"""Run four official RVC reference conversions on a PC CPU.
Uses the pinned Retrieval-based-Voice-Conversion-WebUI checkout's CLI. This script does not download models.
It validates hashes when provided, invokes exactly four fixed combinations, and writes a manifest.
"""
import argparse, hashlib, json, subprocess, sys
from pathlib import Path
COMBOS=[(0.0,12),(0.0,18),(0.75,12),(0.75,18)]
def sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for c in iter(lambda:f.read(1<<20),b''):h.update(c)
 return h.hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--rvc-root',required=True);p.add_argument('--input',required=True);p.add_argument('--model',required=True);p.add_argument('--index',required=True);p.add_argument('--rmvpe',required=True);p.add_argument('--out',required=True);p.add_argument('--python',default=sys.executable);p.add_argument('--expected-rmvpe-sha256',default='');a=p.parse_args()
 root=Path(a.rvc_root).resolve();out=Path(a.out).resolve();out.mkdir(parents=True,exist_ok=True)
 if not (root/'.git').exists():raise SystemExit('not an RVC checkout: '+str(root))
 commit=subprocess.check_output(['git','-C',str(root),'rev-parse','HEAD'],text=True).strip()
 if commit!='81eed5e8f68b6bed1789f682fe78cdd324495afc':raise SystemExit('wrong RVC commit: '+commit)
 for q in [a.input,a.model,a.index,a.rmvpe]:
  if not Path(q).is_file():raise SystemExit('missing: '+q)
 if a.expected_rmvpe_sha256 and sha(a.rmvpe).lower()!=a.expected_rmvpe_sha256.lower():raise SystemExit('rmvpe SHA mismatch')
 env={'rmvpe_root':str(Path(a.rmvpe).resolve().parent)}
 rows=[]
 for rate,key in COMBOS:
  dst=out/f'official_idx{rate:g}_key{key:+d}.wav'
  cmd=[a.python,'infer/cli.py','--model',str(Path(a.model).resolve()),'--input',str(Path(a.input).resolve()),'--output',str(dst),'--speaker-id','0','--pitch',str(key),'--f0-method','rmvpe','--index',str(Path(a.index).resolve()),'--index-rate',str(rate),'--rms-mix-rate','0.25','--protect','0.33','--format','wav','--overwrite']
  r=subprocess.run(cmd,cwd=root,env={**__import__('os').environ,**env},text=True,capture_output=True)
  row={'index_rate':rate,'key':key,'cmd':cmd,'returncode':r.returncode,'stdout':r.stdout[-4000:],'stderr':r.stderr[-4000:],'path':str(dst),'sha256':sha(dst) if dst.is_file() else None};rows.append(row)
  if r.returncode: break
 json.dump({'pinned_commit':commit,'input_sha256':sha(a.input),'model_sha256':sha(a.model),'index_sha256':sha(a.index),'rmvpe_sha256':sha(a.rmvpe),'runs':rows},open(out/'manifest.json','w'),ensure_ascii=False,indent=2)
 if any(x['returncode'] for x in rows):raise SystemExit(1)
if __name__=='__main__':main()
