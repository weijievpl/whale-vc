# -*- coding: utf-8 -*-
"""细粒度诊断：3 模型 × (CPU/QNN) + block() 分段耗时。

要回答两个问题：
  1) QNN 到底有没有比 CPU 快（同线程数、同进程、交替测）
  2) onnx_role.block() 里 gen 段 4916ms 的时间花在哪
"""
import os
import time

import numpy as np

MD = '/storage/emulated/0/models/胡桃'


def _feeds_gen():
    return {
        'phone': np.zeros((1, 64, 768), np.float32) + 0.01,
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200.0, np.float32),
        'sid': np.array([0], np.int64),
    }


def _feeds_hub():
    return {'source': np.zeros((1, 1, 16000), np.float32) + 0.01}


def _feeds_f0():
    return {'input': np.zeros((1, 128, 256), np.float32) + 0.1}


CASES = [
    ('hubert768v2.onnx', _feeds_hub),
    ('rmvpe.onnx', _feeds_f0),
    ('hutao.onnx', _feeds_gen),
]


def _bench(o, model, feeds_fn, opts, threads, n=3):
    feeds = feeds_fn()
    t0 = time.time()
    s = o.session(os.path.join(MD, model), opts, threads)
    ct = time.time() - t0
    s.run(feeds)
    ts = []
    for _ in range(n):
        t0 = time.time()
        s.run(feeds)
        ts.append((time.time() - t0) * 1000)
    s.close()
    return ct, ts


def main_text(native_lib_dir, threads=8):
    import onnx_role as R
    out = []
    try:
        o = R._Ort(os.path.join(native_lib_dir, 'libonnxruntime.so'))
        htp = os.path.join(native_lib_dir, 'libQnnHtp.so')
        qnn = {
            'backend_path': htp,
            'htp_performance_mode': 'burst',
            'rpc_control_latency': '100',
            'enable_htp_fp16_precision': '1',
            'htp_graph_finalization_optimization_mode': '3',
        }
        out.append('ORT %s threads=%d' % (o.ver, threads))
        out.append('providers=%s' % o.providers())

        # 交替测，避免热节流偏差
        for model, ff in CASES:
            for tag, opts in [('CPU', None), ('QNN', qnn)]:
                try:
                    ct, ts = _bench(o, model, ff, opts, threads)
                    out.append('%-18s %-3s create=%.2fs runs=%s avg=%.0fms'
                               % (model, tag, ct, [round(v) for v in ts],
                                  float(np.mean(ts))))
                except Exception as e:
                    out.append('%-18s %-3s FAIL %s' % (model, tag, str(e)[:200]))

        # block() 分段
        out.append('--- block() 分段 ---')
        role = R.OnnxRole(MD, native_lib_dir, use_qnn=True, threads=threads,
                          pitch=0.0, rms_mix=0.75, verbose=False)
        blk = (np.random.randn(R.BLK16).astype(np.float32) * 0.05)
        # 预热一次
        role.block(blk)
        for i in range(3):
            role.t_hub = role.t_f0 = role.t_gen = 0.0
            t0 = time.time()
            y = role.block(blk)
            tot = (time.time() - t0) * 1000
            out.append('blk%d total=%.0fms hub=%.0f f0=%.0f gen=%.0f peak=%.3f'
                       % (i, tot, role.t_hub * 1000, role.t_f0 * 1000,
                          role.t_gen * 1000, float(np.abs(y).max())))
        out.append('providers: ' + role.providers)
    except Exception as e:
        import traceback
        out.append('ERR ' + repr(e))
        out.append(traceback.format_exc())
    return '\n'.join(out)


if __name__ == '__main__':
    import sys
    print(main_text(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 8))
