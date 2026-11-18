import os,json,hashlib
import numpy as np

def run(wav,model_dir,libs,files_dir,out_dir):
 import onnx_role as R
 root=os.path.join(files_dir,'deep_v2_snapshot');os.makedirs(root,exist_ok=True)
 R.reset();R.set_diagnostic_mode('off')
 try:
  R.create(model_dir,libs,True,6,0.,.25,files_dir,None,True,True,True,0.)
  paths=[os.path.join(model_dir,n) for n in ['config.json','hutao.onnx','rmvpe.onnx','contentvec_10240.onnx']]+[os.path.join(files_dir,'models',n) for n in ['hutao_fromhar_fp32_ctx.bin','hutao_sgen_cpu.onnx','df3r_T18_emb.onnx']]
  files={}
  for path in paths:
   h=hashlib.sha256()
   if os.path.isfile(path):
    with open(path,'rb') as f:
     for b in iter(lambda:f.read(1048576),b''):h.update(b)
    files[path]=dict(size=os.path.getsize(path),sha256=h.hexdigest())
   else:files[path]={'status':'MISSING'}
  r=dict(info=R.info(),denoise_requested=True,denoise_actual=R._DEN is not None,gamma_actual=R._GAMMA is not None,eq_actual=R._EQ is not None,role_parameters={k:repr(getattr(R._ROLE,k,None)) for k in ['pitch','index_rate','rms_mix','f0_backend','gen_htp','cv_htp','use_cv','index_loaded']},files=files)
  json.dump(r,open(os.path.join(root,'snapshot.json'),'w'),ensure_ascii=False,indent=2);return json.dumps(r,ensure_ascii=False)
 finally:R.reset()
