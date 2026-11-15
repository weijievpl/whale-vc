#!/usr/bin/env python3
# Read-only ONNX CPU benchmark: no product files are modified.
import argparse, time, statistics, json
from pathlib import Path
import numpy as np, onnxruntime as ort
p=argparse.ArgumentParser(); p.add_argument('--models',default='.audit_model_tmp'); p.add_argument('-n',type=int,default=10); a=p.parse_args()
base=Path(a.models); so=ort.SessionOptions(); so.intra_op_num_threads=4; so.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_ALL
cases={
'hutao.onnx': {'phone':np.full((1,64,768),.01,np.float32),'phone_lengths':np.array([64],np.int64),'pitch':np.full((1,64),60,np.int64),'nsff0':np.full((1,64),200,np.float32),'sid':np.array([0],np.int64)},
'hubert768v2.onnx': {'source':np.full((1,1,10240),.01,np.float32)},
'rmvpe.onnx': {'input':np.full((1,128,256),.1,np.float32)},
}
for name,feed in cases.items():
 t=time.perf_counter(); s=ort.InferenceSession(str(base/name),so,providers=['CPUExecutionProvider']); create=(time.perf_counter()-t)*1000
 s.run(None,feed)
 xs=[]
 for _ in range(a.n):
  t=time.perf_counter(); out=s.run(None,feed); xs.append((time.perf_counter()-t)*1000)
 print(json.dumps({'model':name,'provider':s.get_providers(),'create_ms':create,'n':a.n,'runs_ms':xs,'p50_ms':statistics.median(xs),'p95_ms':sorted(xs)[max(0,round(.95*len(xs))-1)],'max_ms':max(xs),'outputs':[list(x.shape) for x in out]},ensure_ascii=False))
 s=None
