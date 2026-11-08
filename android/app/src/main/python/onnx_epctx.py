# -*- coding: utf-8 -*-
"""决定性实验：用 ep.context_enable 让 QNN EP 把 hutao.onnx 编译成 EPContext。

来源：qai_appbuilder 2.51.40 的 qnncontext.py::_build_qnn_session 证实
  so.add_session_config_entry("ep.context_enable", "1")
  so.add_session_config_entry("ep.context_file_path", "<model>_ctx.onnx")
是 QNN EP 编译并序列化 HTP 图的官方路径。

之前只试了 qnn_context_cache_enable（那是 ORT 的缓存层，不是 EP 编译），
所以 HTP 从未真正被激活。

注意：qnncontext.py 明确说不要设 enable_htp_graph_finalization_optimization_level
和不要关 ORT 图优化（会破坏 layout transformer 对 nhwc 节点的协调）。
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


def _libs():
    try:
        return sorted({l.split()[-1] for l in open('/proc/self/maps')
                       if any(k in l for k in ('Qnn', 'cdsprpc', 'vmmem'))})
    except Exception:
        return []


def main_text(native_lib_dir, out_dir, threads=4):
    import ctypes
    import onnx_role as R
    out = []
    o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
    htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
    model = os.path.join(MD, 'hutao.onnx')
    f = _feeds()
    os.makedirs(out_dir, exist_ok=True)
    out.append('ORT %s' % o.ver)

    # CPU 基线
    s = o.session(model, threads)
    s.run(f)
    ts = []
    for _ in range(3):
        t0 = time.time()
        s.run(f)
        ts.append((time.time() - t0) * 1000)
    cpu = float(np.mean(ts))
    out.append('CPU avg=%.0fms' % cpu)
    s.close()

    ctx_path = os.path.join(out_dir, 'hutao_ctx.onnx')

    def make_session(extra):
        so = ctypes.c_void_p()
        o._check(o._cb('CreateSessionOptions', ctypes.c_void_p,
                       ctypes.POINTER(ctypes.c_void_p))(ctypes.byref(so)), 'opts')
        o._check(o._cb('SetIntraOpNumThreads', ctypes.c_void_p,
                       ctypes.c_void_p, ctypes.c_int)(so, threads), 'th')
        d = {'backend_path': htp}
        d.update(extra)
        n = len(d)
        keys = (ctypes.c_char_p * n)(*[k.encode() for k in d])
        vals = (ctypes.c_char_p * n)(*[str(v).encode() for v in d.values()])
        o._check(o._cb('SessionOptionsAppendExecutionProvider', ctypes.c_void_p,
                       ctypes.c_void_p, ctypes.c_char_p,
                       ctypes.POINTER(ctypes.c_char_p),
                       ctypes.POINTER(ctypes.c_char_p), ctypes.c_size_t)(
            so, b'QNNExecutionProvider', keys, vals, n), 'EP')
        sess = ctypes.c_void_p()
        o._check(o._cb('CreateSession', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_char_p,
                       ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(
            o.env, os.fsencode(model), so, ctypes.byref(sess)), 'CreateSession')
        o._cb('ReleaseSessionOptions', None, ctypes.c_void_p)(so)
        return R._Sess(o, sess)

    # 1) 编译：ep.context_enable
    try:
        t0 = time.time()
        s1 = make_session({
            'ep.context_enable': '1',
            'ep.context_file_path': ctx_path,
        })
        ct = time.time() - t0
        out.append('EPContext 编译 create=%.2fs' % ct)
        s1.run(f)
        ts = []
        for _ in range(3):
            t0 = time.time()
            s1.run(f)
            ts.append((time.time() - t0) * 1000)
        avg = float(np.mean(ts))
        out.append('EPContext 首次运行 avg=%.0fms gain=%.2fx %s'
                   % (avg, cpu / max(1e-6, avg), [round(v) for v in ts]))
        s1.close()
        out.append('ctx 文件: %s (%d KB)'
                   % (os.path.isfile(ctx_path),
                      os.path.getsize(ctx_path) // 1024 if os.path.isfile(ctx_path) else 0))
    except Exception as e:
        out.append('EPContext FAIL %s' % str(e)[:500])

    # 2) 加载已编译的 ctx（二次启动路径）
    if os.path.isfile(ctx_path):
        try:
            so = ctypes.c_void_p()
            o._check(o._cb('CreateSessionOptions', ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_void_p))(ctypes.byref(so)), 'opts2')
            o._check(o._cb('SetIntraOpNumThreads', ctypes.c_void_p,
                           ctypes.c_void_p, ctypes.c_int)(so, threads), 'th2')
            d = {'backend_path': htp}
            n = len(d)
            keys = (ctypes.c_char_p * n)(*[k.encode() for k in d])
            vals = (ctypes.c_char_p * n)(*[str(v).encode() for v in d.values()])
            o._check(o._cb('SessionOptionsAppendExecutionProvider', ctypes.c_void_p,
                           ctypes.c_void_p, ctypes.c_char_p,
                           ctypes.POINTER(ctypes.c_char_p),
                           ctypes.POINTER(ctypes.c_char_p), ctypes.c_size_t)(
                so, b'QNNExecutionProvider', keys, vals, n), 'EP2')
            sess = ctypes.c_void_p()
            t0 = time.time()
            o._check(o._cb('CreateSession', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.c_char_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_void_p))(
                o.env, os.fsencode(ctx_path), so, ctypes.byref(sess)), 'load ctx')
            ct = time.time() - t0
            s2 = R._Sess(o, sess)
            s2.run(f)
            ts = []
            for _ in range(3):
                t0 = time.time()
                s2.run(f)
                ts.append((time.time() - t0) * 1000)
            avg = float(np.mean(ts))
            out.append('加载 ctx create=%.2fs avg=%.0fms gain=%.2fx %s'
                       % (ct, avg, cpu / max(1e-6, avg), [round(v) for v in ts]))
            s2.close()
            o._cb('ReleaseSessionOptions', None, ctypes.c_void_p)(so)
        except Exception as e:
            out.append('加载 ctx FAIL %s' % str(e)[:400])

    out.append('libs: ' + (' | '.join(_libs()) or '无'))
    return '\n'.join(out)
