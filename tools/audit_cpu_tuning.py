#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""H5 / CPU 兜底调优：线程数 + ORT session 选项对三段推理耗时的影响。

只读实验：不改产品代码、不改模型。每个组合 warmup 后采样 n 次，输出 p50/p95。

用法：
  python3 tools/audit_cpu_tuning.py --models .audit_model_tmp -n 9
"""
import argparse
import itertools
import json
import statistics
import sys
import time

import numpy as np

CASES = {
    'hubert768v2.onnx': lambda: {'source': np.full((1, 1, 10240), .01, np.float32)},
    'rmvpe.onnx': lambda: {'input': np.full((1, 128, 256), .1, np.float32)},
    'hutao.onnx': lambda: {
        'phone': np.full((1, 64, 768), .01, np.float32),
        'phone_lengths': np.array([64], np.int64),
        'pitch': np.full((1, 64), 60, np.int64),
        'nsff0': np.full((1, 64), 200, np.float32),
        'sid': np.array([0], np.int64),
    },
}


def bench(path, feed, n, threads, opt_level, use_arena, spin):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    so.graph_optimization_level = opt_level
    so.enable_cpu_mem_arena = use_arena
    if spin is not None:
        so.add_session_config_entry('session.intra_op.allow_spinning', '1' if spin else '0')
    t0 = time.perf_counter()
    s = ort.InferenceSession(str(path), so, providers=['CPUExecutionProvider'])
    create = (time.perf_counter() - t0) * 1000
    s.run(None, feed)                      # warmup
    xs = []
    for _ in range(n):
        t = time.perf_counter()
        s.run(None, feed)
        xs.append((time.perf_counter() - t) * 1000)
    s = None
    xs.sort()
    return {'create_ms': round(create, 1), 'n': n, 'p50': round(statistics.median(xs), 1),
            'p95': round(xs[max(0, int(round(.95 * len(xs))) - 1)], 1),
            'min': round(xs[0], 1), 'max': round(xs[-1], 1)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--models', default='.audit_model_tmp')
    ap.add_argument('-n', type=int, default=9)
    ap.add_argument('--out', default=None)
    a = ap.parse_args()

    import onnxruntime as ort
    from pathlib import Path
    base = Path(a.models)
    rows = []
    # 组合：线程 2/3/4/6/8 × 默认选项
    for th in (2, 3, 4, 6, 8):
        row = {'threads': th, 'opt': 'ALL', 'arena': True, 'spin': None}
        for name, mk in CASES.items():
            p = base / name
            if not p.is_file():
                continue
            row[name] = bench(p, mk(), a.n, th, ort.GraphOptimizationLevel.ORT_ENABLE_ALL, True, None)
        rows.append(row)
        tot = sum(v['p50'] for k, v in row.items() if isinstance(v, dict) and 'p50' in v)
        print('threads=%d  total_p50=%.1f ms  %s' % (
            th, tot, {k: v['p50'] for k, v in row.items() if isinstance(v, dict) and 'p50' in v}))
        sys.stdout.flush()

    # 选项组合（固定 4 线程）
    variants = [
        ('ALL/arena', ort.GraphOptimizationLevel.ORT_ENABLE_ALL, True, None),
        ('ALL/no-arena', ort.GraphOptimizationLevel.ORT_ENABLE_ALL, False, None),
        ('ALL/nospin', ort.GraphOptimizationLevel.ORT_ENABLE_ALL, True, False),
        ('BASIC/arena', ort.GraphOptimizationLevel.ORT_ENABLE_BASIC, True, None),
        ('DISABLE/arena', ort.GraphOptimizationLevel.ORT_DISABLE_ALL, True, None),
    ]
    for tag, lvl, arena, spin in variants:
        row = {'threads': 4, 'opt': tag, 'arena': arena, 'spin': spin}
        for name, mk in CASES.items():
            p = base / name
            if not p.is_file():
                continue
            row[name] = bench(p, mk(), a.n, 4, lvl, arena, spin)
        rows.append(row)
        tot = sum(v['p50'] for k, v in row.items() if isinstance(v, dict) and 'p50' in v)
        print('opt=%-12s total_p50=%.1f ms  %s' % (
            tag, tot, {k: v['p50'] for k, v in row.items() if isinstance(v, dict) and 'p50' in v}))
        sys.stdout.flush()

    out = {'cases': list(CASES), 'n': a.n, 'rows': rows}
    if a.out:
        with open(a.out, 'w') as f:
            json.dump(out, f, ensure_ascii=False, indent=1)
        print('wrote', a.out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
