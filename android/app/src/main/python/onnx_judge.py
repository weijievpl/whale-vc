# -*- coding: utf-8 -*-
"""判定 QNN EP 是否真接管（用 disable_cpu_ep_fallback=1 硬性要求）。

逻辑：
  - 若 QNN 真能跑整个图 → noFallback 成功，且耗时与 fallback 版接近
  - 若 QNN 只接了部分/没接 → noFallback 会失败并报 unsupported op
  - 若 noFallback 成功但耗时和 CPU 一样 → QNN 接管了但 HTP 没生效
    （典型原因：backend_path 指到了 libQnnHtp.so 但 Skel 没被 DSP 加载，
     或 SoC 架构不匹配）

同时打印 HTP Skel 是否被 DSP 侧加载（/proc/<pid>/maps 看不到 DSP 侧，
但能看 stub 是否 load）。
"""
import os
import time

import numpy as np

MD = '/storage/emulated/0/models/胡桃'


def _gen_feeds():
    return {
        'phone': np.zeros((1, 64, 768), np.float32) + 0.01,
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200.0, np.float32),
        'sid': np.array([0], np.int64),
    }


def _qnn_libs():
    try:
        lines = open('/proc/self/maps').read().splitlines()
    except Exception:
        return []
    out = set()
    for l in lines:
        parts = l.split()
        if not parts:
            continue
        p = parts[-1]
        if any(k in p for k in ('Qnn', 'cdsprpc', 'vmmem', 'adsprpc')):
            out.add(p)
    return sorted(out)


def judge(native_lib_dir, threads=4):
    import onnx_role as R
    out = []
    o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
    htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
    qnn = {
        'backend_path': htp,
        'htp_performance_mode': 'burst',
        'rpc_control_latency': '100',
        'enable_htp_fp16_precision': '1',
        'htp_graph_finalization_optimization_mode': '3',
    }
    feeds = _gen_feeds()
    out.append('ORT %s' % o.ver)
    out.append('QNN 库已加载: %s' % (' | '.join(_qnn_libs()) or '无'))

    def run(tag, opts, nofb):
        try:
            t0 = time.time()
            s = o.session(os.path.join(MD, 'hutao.onnx'), opts, threads,
                          disable_cpu_fallback=nofb)
            ct = time.time() - t0
            s.run(feeds)
            ts = []
            for _ in range(3):
                t0 = time.time()
                s.run(feeds)
                ts.append((time.time() - t0) * 1000)
            s.close()
            out.append('%-22s create=%.2fs avg=%.0fms runs=%s'
                       % (tag, ct, float(np.mean(ts)), [round(v) for v in ts]))
            return True
        except Exception as e:
            out.append('%-22s FAIL %s' % (tag, str(e)[:260]))
            return False

    run('CPU', None, False)
    run('QNN(fallback on)', qnn, False)
    ok = run('QNN(no cpu fallback)', qnn, True)
    out.append('')
    if ok:
        out.append('判定: QNN EP 接受整图（noFallback 成功）')
        out.append('  若耗时 ≈ CPU → HTP 未真正生效（多为 Skel/DSP 侧问题）')
    else:
        out.append('判定: QNN 未接管整图（有 op 落到 CPU）')
    out.append('QNN 库最终: %s' % (' | '.join(_qnn_libs()) or '无'))
    return '\n'.join(out)


def main_text(native_lib_dir, threads=4):
    try:
        return judge(native_lib_dir, threads)
    except Exception as e:
        import traceback
        return 'ERR %r\n%s' % (e, traceback.format_exc())
