#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""D4 迭代2：X5F（增益后置）24 段渲染，写入 ckpt。"""
import json, pathlib, sys
import numpy as np
CK = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval/gate_c2/ckpt')
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
import c1_noise_ab
import round15_gate_metrics2 as gm
import round15_g5v2 as g2
import round15_g6 as g6
from round15_g5v2_chunk import BASE, CV, RM, GEN
from round15_g5v2_run import REPS

def rows_sel(n=24):
    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    return [r for i, r in enumerate(dev) if i % 5 == 0 or r['id'] in REPS][:max(n, len(REPS))]

sel = rows_sel(24)
cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
for n, r in enumerate(sel, 1):
    ckf = CK / f"{r['id']}.json"
    if not ckf.is_file():
        print('skip(无ckpt)', r['id'], flush=True); continue
    d = json.load(open(ckf))
    x = g2.load_wav_compat(BASE / r['path']) if hasattr(g2, 'load_wav_compat') else None
    from round15_g5v2_chunk import load_wav as chunk_load
    try:
        x = chunk_load(BASE / r['path'])
    except TypeError:
        x = chunk_load(str(BASE / r['path']))
    vl = gm.vad20(x, vad)[0]
    old_items = {it['policy']: it for it in d.get('items', []) if 'policy' in it}
    y, yf, per = g6.render_eval(x, cv, rm, gen, vad, 'X5F')
    D = g6.measure_delay(x, y)
    m = {'policy': 'X5F', 'D_s': D, 'n_blocks': len(per),
         'generator_calls': sum(1 for p in per if p['open']),
         'output_all_zero': bool(not np.any(np.abs(y) > 1e-7))}
    m.update(g6.aligned_segment_metrics(x, y, vl, per, D))
    m.update(g6.far_stats(x, y, vl, D) or {})
    gp = g2.score(x, y, per, vl, 'X5F')
    for k in ('voice_frame_retention', 'far_audible_pass_rate', 'in_speech_gap_runs',
              'in_speech_gap_s', 'voice_out_median_rms'):
        m[k] = gp.get(k)
    old_items['X5F'] = m
    order = ['G0', 'G1', 'X5', 'X5F', 'G6a', 'G6b', 'G6c', 'G6d',
             'OFF45', 'OFF50', 'OFF55', 'OFF60']
    items = [old_items[p] for p in order if p in old_items]
    for p, it in old_items.items():
        if p not in items:
            items.append(it)
    d['items'] = items
    json.dump(d, open(ckf, 'w'), ensure_ascii=False, indent=1)
    print(f'[{n}/{len(sel)}] {r["id"]} X5F: far_L90={m.get("far_L90")} 起音={m.get("attack_vs_voice_db")}', flush=True)
print('X5F_DONE', flush=True)
