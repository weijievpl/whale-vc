import pathlib,json,hashlib,sys,importlib.metadata,math
import numpy as np,soundfile as sf,torch
from scipy.signal import resample_poly
from transformers import WhisperProcessor,WhisperForConditionalGeneration
P=pathlib.Path('/workspace/rvc_deep_v2');S=pathlib.Path('/workspace/rvc_benchmark_v1');D=pathlib.Path('/sdcard/RVC_UI_Audit/deep_v2')
sys.path.insert(0,str(S));from benchmark import text_score
langs={'cmn_hans_cn':'chinese','de_de':'german','en_us':'english','es_419':'spanish','fr_fr':'french','it_it':'italian','ja_jp':'japanese','ko_kr':'korean','pt_br':'portuguese','ru_ru':'russian'}
torch.set_num_threads(4)
proc=WhisperProcessor.from_pretrained(pathlib.Path('/workspace/rvc_benchmark_v1_1/asr_model'),local_files_only=True)
model=WhisperForConditionalGeneration.from_pretrained(pathlib.Path('/workspace/rvc_benchmark_v1_1/asr_model'),local_files_only=True).eval()
rows=[json.loads(s) for s in (pathlib.Path('/workspace/rvc_benchmark_v1_1/pilot_manifest.jsonl')).read_text().splitlines()];results=[]
ids=set(json.load(open("/workspace/rvc_benchmark_v1_1/zero_outputs.json")));rows=[r for r in rows if r["id"] in ids]
for row in rows:
 rec={'id':row['id'],'language':row['language']}
 for kind,path in [('output',D/'device'/row['id']/'gate_bypass'/'output.corrected_float32.wav')]:
  if not path.exists():rec[kind]={'status':'UNKNOWN','reason':'conversion missing'};continue
  x,sr=sf.read(path,dtype='float32');g=math.gcd(sr,16000);x=resample_poly(x,16000//g,sr//g)
  assert len(x)<=480000,'pilot >30s needs long-form ASR'
  inp=proc(x,sampling_rate=16000,return_tensors='pt')
  with torch.inference_mode():
   ids=model.generate(inp.input_features,language=langs[row['language']],task='transcribe',do_sample=False,num_beams=1,max_new_tokens=440,return_timestamps=False)
  txt=proc.batch_decode(ids,skip_special_tokens=True)[0]
  rec[kind]={'text':txt,'scores':text_score(row['original_text'],txt,row['language'])}
 results.append(rec);print(row['language'],row['id'],json.dumps(rec,ensure_ascii=False),flush=True)
 (P/'asr_results.json').write_text(json.dumps({'model':'openai/whisper-tiny','inference':'CPU float32, threads4, greedy num_beams1, no sampling, transcribe, explicit language, max_new_tokens440; <=30s','versions':{m:importlib.metadata.version(m) for m in ['transformers','torch','numpy']},'model_files_sha256':{f.name:hashlib.sha256(f.read_bytes()).hexdigest() for f in (pathlib.Path('/workspace/rvc_benchmark_v1_1/asr_model')).iterdir() if f.is_file()},'results':results},ensure_ascii=False,indent=2))
