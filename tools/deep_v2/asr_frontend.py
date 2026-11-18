import pathlib,json,sys,math
import numpy as np,soundfile as sf,torch
from scipy.signal import resample_poly
from transformers import WhisperProcessor,WhisperForConditionalGeneration
sys.path.insert(0,'/workspace/rvc_benchmark_v1');from benchmark import text_score
p=pathlib.Path('/workspace/rvc_deep_v2');d=pathlib.Path('/sdcard/RVC_UI_Audit/deep_v2/listening/public_de');row=json.load(open(p/'reference_input.json'))
torch.set_num_threads(4);model=WhisperForConditionalGeneration.from_pretrained('/workspace/rvc_benchmark_v1_1/asr_model',local_files_only=True).eval();proc=WhisperProcessor.from_pretrained('/workspace/rvc_benchmark_v1_1/asr_model',local_files_only=True)
r=[]
for f in sorted(d.glob('*.wav')):
 x,sr=sf.read(f,dtype='float32');g=math.gcd(sr,16000);x=resample_poly(x,16000//g,sr//g);inp=proc(x,sampling_rate=16000,return_tensors='pt')
 with torch.inference_mode():ids=model.generate(inp.input_features,language='german',task='transcribe',do_sample=False,num_beams=1,max_new_tokens=440)
 txt=proc.batch_decode(ids,skip_special_tokens=True)[0];rec=dict(file=f.name,text=txt,scores=text_score(row['original_text'],txt,'de_de'));r.append(rec);print(json.dumps(rec,ensure_ascii=False),flush=True);(p/'asr_frontend_results.json').write_text(json.dumps(r,ensure_ascii=False,indent=2))
