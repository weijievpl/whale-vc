import pathlib,json,sys,numpy as np,soundfile as sf
sys.path.insert(0,'/workspace/rvc_benchmark_v1');from benchmark import measure
p=pathlib.Path('/sdcard/RVC_UI_Audit/deep_v2');out=[]
for f in sorted((p/'listening/public_de').glob('*.wav')):
 x,sr=sf.read(f);dur=len(x)/sr
 r=measure(f,[.54*i for i in range(1,int(dur/.54)+1)]);out.append(dict(file=f.name,metrics=r))
json.dump(out,open(p/'quality_metrics.json','w'),indent=2)
for r in out:print(r['file'],r['metrics']['rms'],r['metrics']['f0_adjacent_jump_over_600c'])
