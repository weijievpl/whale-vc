import os,json,hashlib,time,struct
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R,gsv_api
 root=os.path.join(files_dir,'deep_v2_generator_cpu');os.makedirs(root,exist_ok=True)
 rows=[json.loads(s) for s in open('/sdcard/RVC_UI_Audit/public_benchmark_v1_1/pilot_manifest.jsonl')]
 row=next(r for r in rows if r['language']=='de_de')
 data=open(os.path.join('/sdcard/RVC_UI_Audit/public_benchmark_v1',row['path']),'rb').read();pos=12
 while pos+8<=len(data):
  tag=data[pos:pos+4];n=struct.unpack_from('<I',data,pos+4)[0]
  if tag==b'data':x=np.frombuffer(data[pos+8:pos+8+n],'<f4').copy()
  pos+=8+n+n%2
 a=np.interp(np.linspace(0,len(x)-1,len(x)*3),np.arange(len(x)),x).astype(np.float32)
 old=gsv_api.Gsv.run;records=[];chunks=[];sess=None;cpu_outputs=[]
 def gs(self,feeds):
  nonlocal sess
  if self.graph_name!='hutao_fromhar':return old(self,feeds)
  # Actual production feed: compare HTP and CPU with identical phone/pitch/har/noise/sid.
  t=time.perf_counter();o=old(self,feeds);htp=np.asarray(o['audio'],np.float32).reshape(-1).copy();htp_ms=(time.perf_counter()-t)*1000
  if sess is None:sess=R._ROLE.o.session('/sdcard/RVC_UI_Audit/deep_v2/fromhar_same_weights_experiment.onnx',6)
  f={'phone':feeds['phone'],'phone_lengths':feeds['phone_lengths'].astype(np.int64),'pitch':feeds['pitch'].astype(np.int64),'sid':feeds['sid'].astype(np.int64),'/RandomNormalLike_output_0':feeds['noise_z'],'/dec/m_source/l_sin_gen/Add_3_output_0':feeds['_dec_m_source_l_sin_gen_Add_3_output_0']}
  t=time.perf_counter();cpu=np.asarray(sess.run(f)['audio'],np.float32).reshape(-1).copy();cpu_ms=(time.perf_counter()-t)*1000
  tag='w%03d'%len(records)
  for name,b in [('htp',htp),('cpu',cpu)]:b.tofile(os.path.join(root,tag+'_'+name+'.f32'))
  for k,b in feeds.items():np.save(os.path.join(root,tag+'_'+('har' if 'Add_3' in k else k)+'.npy'),b)
  if not records:
   ff=dict(f);ff['sid']=np.array([1],np.int64);other=np.asarray(sess.run(ff)['audio'],np.float32).reshape(-1).copy();other.tofile(os.path.join(root,'speaker1_COUNTERFACTUAL.f32'))
   oldsid=feeds['sid'];ffh=dict(feeds);ffh['sid']=np.array([1],np.int32);oh=np.asarray(old(self,ffh)['audio'],np.float32).reshape(-1).copy();oh.tofile(os.path.join(root,'speaker1_htp_COUNTERFACTUAL.f32'))
  rec=dict(tag=tag,htp_ms=htp_ms,cpu_ms=cpu_ms,cos=float(np.dot(htp,cpu)/max(np.linalg.norm(htp)*np.linalg.norm(cpu),1e-15)),max_abs_error=float(abs(htp-cpu).max()),htp_rms=float(np.sqrt(np.mean(htp*htp))),cpu_rms=float(np.sqrt(np.mean(cpu*cpu))))
  records.append(rec);cpu_outputs.append(cpu)
  return {'audio':cpu}
 R.reset();R.set_diagnostic_mode('off');gsv_api.Gsv.run=gs
 try:
  R.create(model_dir,libs,True,6,0.,.25,files_dir,None,True,True,True,0.)
  info=R.info()
  for i in range(0,len(a),960):
   b=R.push(a[i:i+960].tobytes())
   if b:chunks.append(np.frombuffer(b,'<f4').copy())
  b=R.flush()
  if b:chunks.append(np.frombuffer(b,'<f4').copy())
  R._write_f32_wav(os.path.join(root,'app_baseline.wav'),np.concatenate(chunks),40000)
  res=dict(id=row['id'],input_sha256=row['checksum'],engine_info=info,records=records,cpu_model='cut graph from actual hutao.onnx; weights unchanged, random/har inputs replaced with identical production tensors',not_standard_full_pipeline=True)
  json.dump(res,open(os.path.join(root,'results.json'),'w'),indent=2);return json.dumps({'ok':True,'out':root,'windows':len(records)})
 finally:
  if sess:sess.close()
  gsv_api.Gsv.run=old;R.reset()
