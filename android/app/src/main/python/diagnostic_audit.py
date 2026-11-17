"""Debug-only caller: actual Android model replay; NOT microphone/realtime validation."""
import os,json,time,hashlib,threading
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R
 os.makedirs(out_dir,exist_ok=True)
 results={}
 original_push=R.push
 for mode in ('off','on','fail'):
  calls=[]
  def push(x):
   t=time.perf_counter_ns();y=original_push(x)
   calls.append(dict(ms=(time.perf_counter_ns()-t)/1e6,output_samples=len(y)//4,
     backlog16=0 if R._ACC is None else max(0,R._ACC_BASE+len(R._ACC)-R._POS),
     output_accumulator_samples=0 if R._OUT is None else len(R._OUT),
     dropped16=int(R._DROPPED)))
   return y
  R.set_diagnostic_mode(mode);R.push=push
  try:
   row=json.loads(R.offline_run(wav,20,model_dir,libs,files_dir,True,0.,.25,0.))
  finally:R.push=original_push;R.set_diagnostic_mode('off')
  c=R._LAST_DIAGNOSTIC_CAPTURE if mode!='off' else None
  if c:
   c.close(wait=True);row['capture']=c.snapshot();row['capture_tag']=c.tag
  row['push_calls']=calls
  a=np.array([x['ms'] for x in calls])
  row['push_ms_percentiles']=dict(zip(('p50','p95','p99'),np.percentile(a,[50,95,99]).tolist())) if len(a) else {}
  row['condition']='Android App process fixed WAV replay with actual models; NOT live AudioRecord/AudioTrack'
  row['audio_device_queue_depth']='UNKNOWN: replay has no AudioTrack'
  results[mode]=row
  with open(os.path.join(out_dir,'mode_'+mode+'.json'),'w') as f:json.dump(row,f,ensure_ascii=False,indent=2)
 result=dict(kind='Android model replay, not realtime acceptance',thread=threading.current_thread().name,
  input=wav,input_sha256=hashlib.sha256(open(wav,'rb').read()).hexdigest(),runs=results)
 with open(os.path.join(out_dir,'device_replay.json'),'w') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 return json.dumps({'ok':all(r.get('ok') for r in results.values()),'out_dir':out_dir})
