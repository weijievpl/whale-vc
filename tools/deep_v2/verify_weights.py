import pathlib,torch,onnx,numpy as np,json,hashlib
p=pathlib.Path('/workspace/rvc_deep_v2');ck=torch.load('/sdcard/源码/模型/胡桃/胡桃.pth',map_location='cpu',weights_only=True);m=onnx.load('/sdcard/models/胡桃/hutao.onnx');out=[]
for t in m.graph.initializer:
 name=t.name[4:] if t.name.startswith('net.') else t.name
 if name in ck['weight']:
  a=onnx.numpy_helper.to_array(t);b=ck['weight'][name].numpy()
  out.append(dict(name=name,shape=list(a.shape),equal=bool(a.shape==b.shape and np.array_equal(a,b.astype(a.dtype))),max_error=float(np.max(abs(a.astype(np.float64)-b.astype(np.float64)))) if a.shape==b.shape else None))
r=dict(named_matched=len(out),equal=sum(x['equal'] for x in out),total_initializers=len(m.graph.initializer),warning='unmatched or folded tensors are not proven by direct name comparison',tensors=out)
(p/'checkpoint_weight_comparison.json').write_text(json.dumps(r,indent=2));print({k:v for k,v in r.items() if k!='tensors'})
