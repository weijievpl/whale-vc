# -*- coding: utf-8 -*-
"""gen 模型耗时拆解：为什么 Java 侧 478ms，Python 侧 543ms/块。

测法：
  1) 同进程内 CPU vs QNN，同输入，交替跑（排除热节流）
  2) 不同线程数
  3) 首次 vs 稳态（QNN 首次要编译图）
"""
import os
import time

import numpy as np

MD = '/storage/emulated/0/models/胡桃'


def feeds():
    return {
        'phone': (np.random.randn(1, 64, 768).astype(np.float32) * 0.1),
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200.0, np.float32),
        'sid': np.array([0], np.int64),
    }


def bench(native_lib_dir, threads=4, n=5):
    import onnx_role as R
    o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
    htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
    qnn = {
        'backend_path': htp,
        'htp_performance_mode': 'burst',
        'rpc_control_latency': '100',
        'enable_htp_fp16_precision': '1',
        'htp_graph_finalization_optimization_mode': '3',
    }
    out = ['ORT %s threads=%d' % (o.ver, threads)]
    f = feeds()

    for tag, opts in [('CPU', None), ('QNN', qnn), ('CPU2', None), ('QNN2', qnn)]:
        try:
            t0 = time.time()
            s = o.session(os.path.join(MD, 'hutao.onnx'), opts, threads)
            ct = time.time() - t0
            t_first = time.time()
            s.run(f)
            first = (time.time() - t_first) * 1000
            ts = []
            for _ in range(n):
                t0 = time.time()
                s.run(f)
                ts.append((time.time() - t0) * 1000)
            out.append('%-5s create=%.2fs first=%.0fms steady=%s avg=%.0fms'
                       % (tag, ct, first, [round(v) for v in ts], float(np.mean(ts))))
            s.close()
        except Exception as e:
            out.append('%-5s FAIL %s' % (tag, str(e)[:200]))

    # QNN 下线程数影响
    for th in (1, 2, 4, 8):
        try:
            s = o.session(os.path.join(MD, 'hutao.onnx'), qnn, th)
            s.run(f)
            ts = []
            for _ in range(3):
                t0 = time.time()
                s.run(f)
                ts.append((time.time() - t0) * 1000)
            out.append('QNN threads=%d avg=%.0fms' % (th, float(np.mean(ts))))
            s.close()
        except Exception as e:
            out.append('QNN threads=%d FAIL %s' % (th, str(e)[:150]))
    return '\n'.join(out)


def main_text(native_lib_dir, threads=4):
    try:
        return bench(native_lib_dir, threads)
    except Exception as e:
        import traceback
        return 'ERR %r\n%s' % (e, traceback.format_exc())
