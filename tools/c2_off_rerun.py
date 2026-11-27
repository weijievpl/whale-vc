#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""C2 修复补跑：只重渲染 OFF45/50/55/60（阈值符号修复后），合并回 ckpt。"""
import json, pathlib, sys, time
import numpy as np
CK = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval/gate_c2/ckpt')
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
import c1_noise_ab  # librosa shim
import round15_gate_metrics2 as gm
import round15_g5v2 as g2
import round15_g6 as g6
from round15_g5v2_chunk import BASE, CV, RM, GEN
from round15_g5v2_run import REPS
import os
os.environ.setdefault('NUMBA_DISABLE_JIT', '1')

def rows_sel(n=24):
    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    return [r for i, r in enumerate(dev) if i % 5 == 0 or r['id'] in REPS][:max(n, len(REPS))]

OFFS = ['OFF45', 'OFF50', 'OFF55', 'OFF60']
sel = rows_sel(24)
cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
for n, r in enumerate(sel, 1):
    ckf = CK / f"{r['id']}.json"
    if not ckf.is_file():
        print('skip(无ckpt)', r['id'], flush=True); continue
    d = json.load(open(ckf))
    x = g6.__dict__.get('load_wav')
    from round15_g5v2_chunk import load_wav as chunk_load
    try:
        x = chunk_load(BASE / r['path'])
    except TypeError:
        x = chunk_load(str(BASE / r['path']))
    vl = gm.vad20(x, vad)[0]
    old_items = {it['policy']: it for it in d.get('items', []) if 'policy' in it}
    for pol in OFFS:
        y, yf, per = g6.render_eval(x, cv, rm, gen, vad, pol)
        D = g6.measure_delay(x, y)
        m = {'policy': pol, 'D_s': D, 'n_blocks': len(per),
             'generator_calls': sum(1 for p in per if p['open']),
             'output_all_zero': bool(not np.any(np.abs(y) > 1e-7))}
        m.update(g6.aligned_segment_metrics(x, y, vl, per, D))
        m.update(g6.far_stats(x, y, vl, D) or {})
        gp = g2.score(x, y, per, vl, pol)
        for k in ('voice_frame_retention', 'far_audible_pass_rate', 'in_speech_gap_runs',
                  'in_speech_gap_s', 'voice_out_median_rms'):
            m[k] = gp.get(k)
        old_items[pol] = m
    # 保持原 items 顺序：G0,G1,X5,OFF...
    order = ['G0', 'G1', 'X5', 'G6a', 'G6b', 'G6c', 'G6d',
             'OFF45', 'OFF50', 'OFF55', 'OFF60']
    items = [old_items[p] for p in order if p in old_items]
    for p, it in old_items.items():
        if p not in items:
            items.append(it)
    d['items'] = items
    json.dump(d, open(ckf, 'w'), ensure_ascii=False, indent=1)
    print(f'[{n}/{len(sel)}] {r["id"]} OFF 已更新', flush=True)
print('OFF_RERUN_DONE', flush=True)
