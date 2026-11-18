import os,json,struct,time,hashlib
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R
 root=os.path.join(files_dir,'deep_v2_features');os.makedirs(root,exist_ok=True)
 rows=[json.loads(s) for s in open('/sdcard/RVC_UI_Audit/public_benchmark_v1_1/pilot_manifest.jsonl')];row=next(r for r in rows if r['language']=='de_de');src=os.path.join('/sdcard/RVC_UI_Audit/public_benchmark_v1',row['path']);d=open(src,'rb').read();pos=12
 while pos+8<=len(d):
  n=struct.unpack_from('<I',d,pos+4)[0]
  if d[pos:pos+4]==b'data':x=np.frombuffer(d[pos+8:pos+8+n],'<f4').copy()
  pos+=8+n+n%2
 a=np.interp(np.linspace(0,len(x)-1,len(x)*3),np.arange(len(x)),x).astype(np.float32)
 original=R.OnnxRole._f0_interp_cross_block;orms=R._apply_rms;out=[]
 oldhub=R.OnnxRole._hub;oldblock=R.OnnxRole.block;hrows=[];curstart=0
 def block(self,b,start):
  nonlocal curstart
  curstart=start;return oldblock(self,b,start)
 def hub(self,b):
  y=oldhub(self,b);tag='%06d'%curstart
  np.save(os.path.join(root,tag+'_input.npy'),b);np.save(os.path.join(root,tag+'_phone.npy'),y);hrows.append({'start16':curstart,'tag':tag})
  return y
 R.OnnxRole.block=block;R.OnnxRole._hub=hub
 try:
  for mode in ['baseline']:
   R.reset();R.set_diagnostic_mode('off');R.OnnxRole._f0_interp_cross_block=original if mode!='no_f0_cross_interp' else lambda self,f:f.copy();R._apply_rms=orms if mode!='no_rms' else lambda audio,*a,**k:audio
   R.create(model_dir,libs,True,6,0.,.25,files_dir,None,True,True,True,0.);chunks=[];t=time.perf_counter()
   R._STAGE_PROBE={k:[] for k in ['gen_raw','gen_ola','rms','global_ola','gamma','eq','final']}
   for i in range(0,len(a),960):
    y=R.push(a[i:i+960].tobytes())
    if y:chunks.append(np.frombuffer(y,'<f4').copy())
   y=R.flush()
   if y:chunks.append(np.frombuffer(y,'<f4').copy())
   z=np.concatenate(chunks)
   for k,v in R._STAGE_PROBE.items():
    np.concatenate(v).astype('<f4').tofile(os.path.join(root,k+'.f32'))
   R._STAGE_PROBE=None
   dest=os.path.join(root,mode+'.wav');R._write_f32_wav(dest,z,40000)
   out.append(dict(mode=mode,input_sha256=row['checksum'],id=row['id'],output_sha256=hashlib.sha256(open(dest,'rb').read()).hexdigest(),seconds=len(z)/40000,wall_s=time.perf_counter()-t,f0_curves=getattr(R._ROLE,'_f0_curves',[]),dropped=int(R._DROPPED)));R.reset()
  json.dump(hrows,open(os.path.join(root,'feature_rows.json'),'w'),indent=2)
  json.dump(out,open(os.path.join(root,'results.json'),'w'),indent=2);return json.dumps({'ok':True,'out':root})
 finally:R.OnnxRole._hub=oldhub;R.OnnxRole.block=oldblock;R.OnnxRole._f0_interp_cross_block=original;R._apply_rms=orms;R.reset()
