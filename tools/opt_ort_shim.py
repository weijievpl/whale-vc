"""离线 shim：把 onnx_role 的 ctypes _Ort 换成 ORT Python API。

用法：
    import opt_ort_shim  # 必须在 import onnx_role 之前
    import onnx_role
    role = onnx_role.create(...)
"""
import os as _os
import numpy as np
import onnxruntime as _ort


class _PySess:
    """模拟 onnx_role._Sess 的最小接口：n_in / in_name / run。"""

    def __init__(self, path, threads=4):
        threads = int(_os.environ.get("RVC_ORT_THREADS", threads))
        so = _ort.SessionOptions()
        so.intra_op_num_threads = threads
        so.graph_optimization_level = _ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        self.s = _ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
        self.n_in = len(self.s.get_inputs())

    def in_name(self, i):
        return self.s.get_inputs()[i].name

    def run(self, feed):
        names = [i.name for i in self.s.get_inputs()]
        arrs = []
        nframes = None
        for n in names:
            if n not in feed:
                # 【离线确定性】gen 的 noise 显式输入：喂固定种子噪声，
                # 保证离线回归/等价对比可复现（端上 HTP ctx 本来就固定噪声）。
                if n == "noise":
                    if nframes is None:
                        f0v = feed.get("nsff0")
                        nframes = int(np.asarray(f0v).shape[-1]) if f0v is not None else 64
                    if _os.environ.get("RVC_NOISE_ZEROS") == "1":
                        v = np.zeros((1, 192, nframes), np.float32)
                        arrs.append(np.ascontiguousarray(v))
                        continue
                    rng = np.random.default_rng(20251108)
                    base = rng.standard_normal(192 * 25600).astype(np.float32)
                    need = 192 * nframes
                    nz = np.resize(base, need) if need > base.size else base[:need]
                    v = nz.reshape(1, 192, nframes)
                else:
                    raise KeyError(f"missing feed {n}")
            else:
                v = feed[n]
                if not isinstance(v, np.ndarray):
                    v = np.asarray(v)
                if n == "nsff0":
                    nframes = int(v.shape[-1])
            arrs.append(np.ascontiguousarray(v))
        outs = self.s.run(None, dict(zip(names, arrs)))
        onames = [o.name for o in self.s.get_outputs()]
        return dict(zip(onames, outs))


class _PyOrt:
    def __init__(self, so_path=None, api_version=22):
        pass

    def session(self, path, threads=4):
        return _PySess(path, threads)


def install():
    import onnx_role
    onnx_role._Ort = _PyOrt
    return onnx_role
