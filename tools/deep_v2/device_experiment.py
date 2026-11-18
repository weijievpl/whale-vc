"""Independent experiment; no persistent engine parameter modification."""
import os,json,struct,time,hashlib
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R
 import gsv_api
 root=os.path.join(files_dir,'deep_v2');os.makedirs(root,exist_ok=True)
 if os.path.exists(os.path.join(root,'results.json')):raise RuntimeError('immutable result exists')
 rows=[json.loads(s) for s in open('/sdcard/RVC_UI_Audit/public_benchmark_v1_1/pilot_manifest.jsonl')]
 ids=set(json.load(open('/sdcard/RVC_UI_Audit/public_benchmark_v1_1/zero_outputs.json')))
 rows=[r for r in rows if r['id'] in ids]
 oldblock=R.OnnxRole.block;oldhub=R.OnnxRole._hub;oldf0=R.OnnxRole._f0;oldgs=gsv_api.Gsv.run
 threshold=R.SILENCE_RMS;results=[];calls={};current={}
 def hub(self,b):calls['hub']+=1;return oldhub(self,b)
 def f0(self,b):calls['f0']+=1;return oldf0(self,b)
 def gs(self,feeds):
  if self.graph_name=='hutao_fromhar':
   calls['gen']+=1
   if 'condition' not in current:
    current['condition']={k:dict(shape=list(v.shape),dtype=str(v.dtype),min=float(v.min()),max=float(v.max()),sha256=hashlib.sha256(v.tobytes()).hexdigest()) for k,v in feeds.items()}
    current['runtime_contract']=[dict(name=self.in_name(i),bytes=int(self._lib.gsv_in_bytes(i)),dtype=int(self._lib.gsv_in_type(i))) for i in range(self.n_in)]
  return oldgs(self,feeds)
 windows=[]
 def block(self,b,start):
  before=dict(calls);speak=bool(getattr(self,'_speaking',False));hold=int(getattr(self,'_hold',0));rms=float(np.sqrt(np.mean(b*b)))
  gate=rms<R.SILENCE_RMS and (not speak or hold<=0)
  y=oldblock(self,b,start)
  windows.append(dict(start16=int(start),sample_count=len(b),rms=rms,peak=float(abs(b).max()),threshold=float(R.SILENCE_RMS),speaking_before=speak,hold_before=hold,gate_closed=gate,early_return_reason='below threshold without hangover' if gate else None,stage_calls={k:calls[k]-before[k] for k in calls},output_nonzero=int(np.count_nonzero(y))))
  return y
 R.OnnxRole.block=block;R.OnnxRole._hub=hub;R.OnnxRole._f0=f0;gsv_api.Gsv.run=gs
 try:
  for row in rows:
   src=os.path.join('/sdcard/RVC_UI_Audit/public_benchmark_v1',row['path']);data=open(src,'rb').read();assert hashlib.sha256(data).hexdigest()==row['checksum']
   pos=12;fmt=None;raw=None
   while pos+8<=len(data):
    tag=data[pos:pos+4];n=struct.unpack_from('<I',data,pos+4)[0];ch=data[pos+8:pos+8+n]
    if tag==b'fmt ':fmt=struct.unpack_from('<HHIIHH',ch)
    if tag==b'data':raw=ch
    pos+=8+n+n%2
   assert fmt[0]==3 and fmt[2]==16000
   x=np.frombuffer(raw,'<f4').copy();a=np.interp(np.linspace(0,len(x)-1,len(x)*3),np.arange(len(x)),x).astype(np.float32)
   for mode in ['baseline','gate_bypass']:
    dest=os.path.join(root,row['id'],mode);os.makedirs(dest,exist_ok=True)
    R.reset();R.set_diagnostic_mode('off');R.SILENCE_RMS=threshold if mode=='baseline' else 0.
    calls={'hub':0,'f0':0,'gen':0};windows=[];current={};out=[];t=time.perf_counter()
    R.create(model_dir,libs,True,6,0.,.25,files_dir,None,True,True,True,0.)
    info=R.info()
    for i in range(0,len(a),960):
     y=R.push(a[i:i+960].tobytes())
     if y:out.append(np.frombuffer(y,'<f4').copy())
    y=R.flush()
    if y:out.append(np.frombuffer(y,'<f4').copy())
    z=np.concatenate(out);assert np.isfinite(z).all()
    p=os.path.join(dest,'output.wav');R._write_f32_wav(p,z,40000)
    res=dict(id=row['id'],language=row['language'],mode=mode,input_sha256=row['checksum'],output_sha256=hashlib.sha256(open(p,'rb').read()).hexdigest(),input_samples=len(x),output_samples=len(z),elapsed_s=time.perf_counter()-t,engine_info=info,calls=dict(calls),skipped=sum(w['gate_closed'] for w in windows),windows=list(windows),output_nonzero=int(np.count_nonzero(z)),output_rms=float(np.sqrt(np.mean(z*z))),condition=current,block_timings=list(R._ROLE.blk_rows))
    results.append(res);json.dump(res,open(os.path.join(dest,'result.json'),'w'),ensure_ascii=False,indent=2)
    json.dump(results,open(os.path.join(root,'progress.json'),'w'),ensure_ascii=False,indent=2);R.reset()
  json.dump(results,open(os.path.join(root,'results.json'),'w'),ensure_ascii=False,indent=2)
  return json.dumps({'ok':True,'runs':len(results),'out':root})
 finally:
  R.SILENCE_RMS=threshold;R.OnnxRole.block=oldblock;R.OnnxRole._hub=oldhub;R.OnnxRole._f0=oldf0;gsv_api.Gsv.run=oldgs;R.reset()
