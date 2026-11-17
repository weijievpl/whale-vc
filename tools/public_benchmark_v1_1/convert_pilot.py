"""One-off frozen pilot runner; calls unchanged production create/push/flush."""
import os,json,wave,hashlib,time
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R
 root=os.path.join(files_dir,'public_pilot_v1_1');os.makedirs(root,exist_ok=True)
 if os.path.exists(os.path.join(root,'results.json')):raise RuntimeError('immutable run already exists')
 base='/sdcard/RVC_UI_Audit/public_benchmark_v1'
 manifest='/sdcard/RVC_UI_Audit/public_benchmark_v1_1/pilot_manifest.jsonl'
 rows=[json.loads(s) for s in open(manifest)];results=[]
 def sha(p):
  h=hashlib.sha256()
  with open(p,'rb') as f:
   for b in iter(lambda:f.read(1048576),b''):h.update(b)
  return h.hexdigest()
 models={}
 for directory,names in [(model_dir,['contentvec_10240.onnx','rmvpe.onnx']), (os.path.join(files_dir,'models'),['hutao_fromhar_fp32_ctx.bin','hutao_sgen_cpu.onnx','df3r_T18_emb.onnx'])]:
  for name in names:
   p=os.path.join(directory,name);models[p]=sha(p) if os.path.isfile(p) else 'MISSING'
 for row in rows:
  src=os.path.join(base,row['path']);assert sha(src)==row['checksum']
  dest=os.path.join(root,row['id']);os.makedirs(dest,exist_ok=True)
  import struct
  data=open(src,'rb').read();pos=12;fmt=None;raw=None
  while pos+8<=len(data):
   tag=data[pos:pos+4];size=struct.unpack_from('<I',data,pos+4)[0];chunk=data[pos+8:pos+8+size]
   if tag==b'fmt ':fmt=struct.unpack_from('<HHIIHH',chunk)
   if tag==b'data':raw=chunk
   pos+=8+size+(size%2)
  assert fmt[1]==1 and fmt[2]==16000
  if fmt[0]==3 and fmt[5]==32:x=np.frombuffer(raw,'<f4').copy()
  elif fmt[0]==1 and fmt[5]==16:x=np.frombuffer(raw,'<i2').astype(np.float32)/32768
  else:raise RuntimeError('Unsupported source WAV format '+repr(fmt))
  a=np.interp(np.linspace(0,len(x)-1,len(x)*3),np.arange(len(x)),x).astype(np.float32)
  R.reset();R.set_diagnostic_mode('off');chunks=[];t=time.time()
  try:
   R.create(model_dir,libs,True,6,0.,.25,files_dir,None,True,True,True,0.)
   mode=R._ROLE.mode;info=R.info()
   for i in range(0,len(a),960):
    y=R.push(a[i:i+960].tobytes())
    if y:chunks.append(np.frombuffer(y,'<f4').copy())
   y=R.flush()
   if y:chunks.append(np.frombuffer(y,'<f4').copy())
   z=np.concatenate(chunks);assert len(z)>0 and np.isfinite(z).all()
   master=os.path.join(dest,'converted_float32.wav');R._write_f32_wav(master,z,40000)
   listen=os.path.join(dest,'converted.wav')
   with wave.open(listen,'wb') as w:w.setparams((1,2,40000,0,'NONE','not compressed'));w.writeframes((np.clip(z,-1,1)*32767).astype('<i2').tobytes())
   item=dict(id=row['id'],language=row['language'],input_sha256=sha(src),output_sha256=sha(master),listening_sha256=sha(listen),input_samples=len(x),output_samples=len(z),output_rate=40000,elapsed_s=time.time()-t,mode=mode,engine_info=str(info),dropped16=int(R._DROPPED),block_timings=getattr(R._ROLE,'blk_rows',[]),f0_curves=getattr(R._ROLE,'_f0_curves',[]),ok=True)
  except Exception as e:
   import traceback
   item=dict(id=row['id'],language=row['language'],ok=False,error=traceback.format_exc())
  finally:R.reset()
  results.append(item)
  json.dump(item,open(os.path.join(dest,'result.json'),'w'),ensure_ascii=False,indent=2)
  json.dump(dict(parameters=dict(key=0,index_rate=0,rms_mix=.25,threads=6,gamma=True,denoise=True,eq=True),models=models,results=results),open(os.path.join(root,'progress.json'),'w'),ensure_ascii=False,indent=2)
 json.dump(dict(parameters=dict(key=0,index_rate=0,rms_mix=.25,threads=6,gamma=True,denoise=True,eq=True),models=models,engine_py_sha256=sha(R.__file__),results=results),open(os.path.join(root,'results.json'),'w'),ensure_ascii=False,indent=2)
 return json.dumps(dict(ok=all(r['ok'] for r in results),n=len(results),out=root))
