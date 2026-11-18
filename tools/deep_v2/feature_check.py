import pathlib,json,numpy as np,onnxruntime as ort
p=pathlib.Path('/sdcard/RVC_UI_Audit/deep_v2/features');rows=json.load(open(p/'feature_rows.json'));out=[];so=ort.SessionOptions();so.intra_op_num_threads=4
sess=ort.InferenceSession('/sdcard/models/胡桃/contentvec_10240.onnx',so,providers=['CPUExecutionProvider'])
for r in rows[:3]:
 x=np.load(p/(r['tag']+'_input.npy'));got=np.load(p/(r['tag']+'_phone.npy'));emb=sess.run(None,{'source':x[None]})[0].reshape(-1,768);expected=np.repeat(emb,2,axis=0);expected=np.concatenate([expected,np.repeat(expected[-1:],64-len(expected),axis=0)])
 cos=(expected*got).sum(1)/(np.linalg.norm(expected,axis=1)*np.linalg.norm(got,axis=1));out.append(dict(start16=r['start16'],mean_cos=float(cos.mean()),min_cos=float(cos.min()),max_abs_error=float(abs(got-expected).max())))
pairs=[]
for a,b in zip(rows,rows[1:]):
 if b['start16']-a['start16']!=8640:continue
 x=np.load(p/(a['tag']+'_phone.npy'))[-10:];y=np.load(p/(b['tag']+'_phone.npy'))[:10];c=(x*y).sum(1)/(np.linalg.norm(x,axis=1)*np.linalg.norm(y,axis=1));pairs.append(dict(start16=b['start16'],mean_cos=float(c.mean())))
r=dict(app_vs_native_cpu_same_model_same_input=out,overlap_context_pairs=pairs,overlap_mean=float(np.mean([x['mean_cos'] for x in pairs])));print(json.dumps(r,indent=2));json.dump(r,open('/workspace/rvc_deep_v2/feature_check.json','w'),indent=2)
