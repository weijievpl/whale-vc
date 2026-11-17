import sys,pathlib,json,hashlib
sys.path.insert(0,'/workspace/rvc_benchmark_v1');from benchmark import measure
P=pathlib.Path('/workspace/rvc_benchmark_v1_1');D=pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1_1/device');rows=[json.loads(s) for s in (P/'pilot_manifest.jsonl').read_text().splitlines()];out=[]
for r in rows:
 p=D/r['id']/'converted_float32.wav';j=json.load(open(D/r['id']/'result.json'));assert hashlib.sha256(p.read_bytes()).hexdigest()==j['output_sha256']
 # Output time axes follow unchanged push/flush. No AudioRecord or hardware latency measured.
 dur=j['output_samples']/40000;bounds=[i*.54 for i in range(1,int(dur/.54)+1) if i*.54<dur]
 out.append(dict(id=r['id'],language=r['language'],input_duration=r['original_duration'],output_duration=dur,duration_delta=dur-r['original_duration'],audio=measure(p,bounds)))
 (P/'audio_results.json').write_text(json.dumps(out,ensure_ascii=False,indent=2));print(r['id'],dur,flush=True)
