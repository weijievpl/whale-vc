#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""C2/D 聚合：把 gate_c2/ckpt/*.json 按 policy 聚合成一张表。

字段：每 policy 的段数、全零段、generator_calls（模型常跑性）、
far_L50/L90/L99（相对语音中位）、attack/tail_vs_voice_db、mid_dip_db、
D_s（对齐延迟）、per_block_s。输出 JSON + 控制台表。
"""
import argparse, glob, json, statistics as st
from collections import defaultdict


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--ckpt', default='/sdcard/RVC_UI_Audit/round15_auto_eval/gate_c2/ckpt')
    ap.add_argument('--out', default='/workspace/handover/c2d_aggregate.json')
    a = ap.parse_args()
    rows = []
    for f in sorted(glob.glob(a.ckpt + '/*.json')):
        try:
            d = json.load(open(f))
            # 去重：同文件内同 policy 保留最后一条（历史上并发写产生过重复）
            seen = {}
            for it in d.get('items', []):
                if 'policy' in it:
                    seen[it['policy']] = it
            rows.extend(seen.values())
        except Exception as e:
            print('skip', f, e)
    by = defaultdict(list)
    for r in rows:
        if 'policy' in r:
            by[r['policy']].append(r)
    out = {}
    keys_num = ['far_L50', 'far_L90', 'far_L99', 'attack_vs_voice_db',
                'tail_vs_voice_db', 'mid_dip_db', 'D_s', 'per_block_s',
                'generator_calls', 'n_far_frames', 'far_leak_rate']
    for pol, rs in sorted(by.items()):
        agg = {'n_segments': len(rs),
               'all_zero': sum(1 for r in rs if r.get('output_all_zero'))}
        for k in keys_num:
            vals = [r[k] for r in rs if isinstance(r.get(k), (int, float))]
            if vals:
                agg[k + '_median'] = round(st.median(vals), 2)
        out[pol] = agg
    json.dump(out, open(a.out, 'w'), ensure_ascii=False, indent=1)
    hdr = f"{'policy':8s} {'n':>3s} {'零':>3s} {'farL50':>8s} {'farL90':>8s} {'farL99':>8s} {'起音dB':>8s} {'词尾dB':>8s} {'每块ms':>8s} {'gen调用':>7s}"
    print(hdr)
    for pol, agg in sorted(out.items()):
        print(f"{pol:8s} {agg['n_segments']:>3d} {agg['all_zero']:>3d} "
              f"{agg.get('far_L50_median', float('nan')):>8.2f} "
              f"{agg.get('far_L90_median', float('nan')):>8.2f} "
              f"{agg.get('far_L99_median', float('nan')):>8.2f} "
              f"{agg.get('attack_vs_voice_db_median', float('nan')):>8.2f} "
              f"{agg.get('tail_vs_voice_db_median', float('nan')):>8.2f} "
              f"{agg.get('per_block_s_median', float('nan')):>8.3f} "
              f"{agg.get('generator_calls_median', float('nan')):>7.0f}")
    print('WROTE', a.out)


if __name__ == '__main__':
    main()
