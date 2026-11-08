# -*- coding: utf-8 -*-
"""QNN 参数矩阵测试：找能让 HTP 真正生效的组合。

关键怀疑：ORT 的 QNN EP 需要 htp_arch / soc_model 才能选对 Skel。
另外 backend_path 可能必须指向 QnnHtp 的"库目录"而非 .so 本身。
"""
import os
import time

import numpy as np

MD = '/storage/emulated/0/models/胡桃'


def feeds():
    return {
        'phone': np.zeros((1, 64, 768), np.float32) + 0.01,
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200.0, np.float32),
        'sid': np.array([0], np.int64),
    }


def _libs():
    try:
        return sorted({l.split()[-1] for l in open('/proc/self/maps')
                       if any(k in l for k in ('Qnn', 'cdsprpc', 'vmmem'))})
    except Exception:
        return []


def main_text(native_lib_dir, threads=4):
    import onnx_role as R
    out = []
    o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
    htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
    f = feeds()
    out.append('ORT %s' % o.ver)

    base = {'backend_path': htp, 'htp_performance_mode': 'burst'}

    cases = [
        ('base', dict(base)),
        ('+htp_arch', dict(base, htp_arch='v79')),
        ('+soc_model', dict(base, soc_model='69')),
        ('+arch+soc', dict(base, htp_arch='v79', soc_model='69')),
        ('+vtcm', dict(base, htp_arch='v79', soc_model='69', vtcm_mb='8')),
        ('+shmem', dict(base, htp_arch='v79', soc_model='69',
                        enable_htp_shared_memory_allocator='1')),
        ('+fp16', dict(base, htp_arch='v79', soc_model='69',
                       enable_htp_fp16_precision='1')),
        ('+graphopt', dict(base, htp_arch='v79', soc_model='69',
                           htp_graph_finalization_optimization_mode='3')),
        ('full', dict(base, htp_arch='v79', soc_model='69', vtcm_mb='8',
                      enable_htp_shared_memory_allocator='1',
                      enable_htp_fp16_precision='1',
                      htp_graph_finalization_optimization_mode='3')),
    ]

    # CPU 基线
    s = o.session(os.path.join(MD, 'hutao.onnx'), None, threads)
    s.run(f)
    ts = []
    for _ in range(3):
        t0 = time.time()
        s.run(f)
        ts.append((time.time() - t0) * 1000)
    cpu = float(np.mean(ts))
    out.append('CPU avg=%.0fms' % cpu)
    s.close()

    for tag, opts in cases:
        try:
            s = o.session(os.path.join(MD, 'hutao.onnx'), opts, threads)
            s.run(f)
            ts = []
            for _ in range(3):
                t0 = time.time()
                s.run(f)
                ts.append((time.time() - t0) * 1000)
            avg = float(np.mean(ts))
            gain = cpu / max(1e-6, avg)
            out.append('%-12s avg=%.0fms  gain=%.2fx' % (tag, avg, gain))
            s.close()
        except Exception as e:
            out.append('%-12s FAIL %s' % (tag, str(e)[:180]))

    out.append('QNN libs: ' + (' | '.join(_libs()) or '无'))
    return '\n'.join(out)
