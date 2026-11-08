# -*- coding: utf-8 -*-
"""关键实验：hutao.onnx 能否在 HTP 上跑（用 gsv 的 QNN 底层，而不是 ORT）。

背景（实测）：
  - ORT 1.22 的 QNN EP 在这台机器上接了图但没接 HTP（QNN libs 里无 V79 Stub）
  - 但 gsv(libgsv_qnn.so) 能让预编译 QNN bin 真上 HTP：hubert 9ms / rmvpe 31ms
  - 问题：hutao 没有预编译 bin（角色包缺失），只有 ONNX

本实验验证：ORT QNN EP 在**禁掉 CPU fallback 且只跑 gen**时到底报什么错，
从而判断是"图不被支持"还是"Skel 加载失败"。
"""
import os
import time

import numpy as np

MD = '/storage/emulated/0/models/胡桃'


def _feeds():
    return {
        'phone': np.zeros((1, 64, 768), np.float32) + 0.01,
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200.0, np.float32),
        'sid': np.array([0], np.int64),
    }


def main_text(native_lib_dir, threads=4):
    import onnx_role as R
    out = []
    o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
    htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
    f = _feeds()
    out.append('ORT %s' % o.ver)

    # 1) CPU 基线（同线程）
    s = o.session(os.path.join(MD, 'hutao.onnx'), threads)
    s.run(f)
    ts = []
    for _ in range(5):
        t0 = time.time()
        s.run(f)
        ts.append((time.time() - t0) * 1000)
    cpu = float(np.mean(ts))
    out.append('CPU  avg=%.0fms  %s' % (cpu, [round(v) for v in ts]))
    s.close()

    # 2) QNN + 禁 CPU fallback（若图不支持会报错，那就是"不支持"）
    qnn = {
        'backend_path': htp,
        'htp_performance_mode': 'burst',
        'soc_model': '69',
        'htp_arch': 'v79',
    }
    try:
        opts = R._Ort.session.__get__(o)
        # 手工构造带 disable_cpu_ep_fallback 的 session
        import ctypes
        so = ctypes.c_void_p()
        o._check(o._cb('CreateSessionOptions', ctypes.c_void_p,
                       ctypes.POINTER(ctypes.c_void_p))(ctypes.byref(so)), 'opts')
        o._check(o._cb('SetSessionGraphOptimizationLevel', ctypes.c_void_p,
                       ctypes.c_void_p, ctypes.c_int)(so, 99), 'opt')
        o._check(o._cb('SetIntraOpNumThreads', ctypes.c_void_p,
                       ctypes.c_void_p, ctypes.c_int)(so, threads), 'th')
        d = dict(qnn)
        d['session.disable_cpu_ep_fallback'] = '1'
        n = len(d)
        keys = (ctypes.c_char_p * n)(*[k.encode() for k in d])
        vals = (ctypes.c_char_p * n)(*[str(v).encode() for v in d.values()])
        o._check(o._cb('SessionOptionsAppendExecutionProvider', ctypes.c_void_p,
                       ctypes.c_void_p, ctypes.c_char_p,
                       ctypes.POINTER(ctypes.c_char_p),
                       ctypes.POINTER(ctypes.c_char_p), ctypes.c_size_t)(
            so, b'QNNExecutionProvider', keys, vals, n), 'EP')
        sess = ctypes.c_void_p()
        st = o._cb('CreateSession', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_char_p,
                   ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(
            o.env, os.fsencode(os.path.join(MD, 'hutao.onnx')), so, ctypes.byref(sess))
        if st:
            code = o._cb('GetErrorCode', ctypes.c_int, ctypes.c_void_p)(st)
            msg = o._cb('GetErrorMessage', ctypes.c_char_p, ctypes.c_void_p)(st)
            out.append('QNN(noFallback) CreateSession FAIL code=%d' % code)
            out.append('  msg: %s' % (msg.decode()[:600] if msg else ''))
        else:
            ss = R._Sess(o, sess)
            ss.run(f)
            ts = []
            for _ in range(3):
                t0 = time.time()
                ss.run(f)
                ts.append((time.time() - t0) * 1000)
            out.append('QNN(noFallback) OK avg=%.0fms %s'
                       % (float(np.mean(ts)), [round(v) for v in ts]))
            ss.close()
        o._cb('ReleaseSessionOptions', None, ctypes.c_void_p)(so)
    except Exception as e:
        out.append('QNN(noFallback) EXC %s' % str(e)[:400])

    libs = sorted({l.split()[-1] for l in open('/proc/self/maps')
                   if any(k in l for k in ('Qnn', 'cdsprpc', 'vmmem'))})
    out.append('libs: ' + (' | '.join(libs) or '无'))
    return '\n'.join(out)
