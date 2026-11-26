#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""A3：development 24 段，G0（当前正式门）渲染，前后（gamma 数字静音短路）对比。

指标：VAD 非语音且距语音 ≥1s（gm.far_from_speech, 50 帧×20ms）的帧，
输出 20ms 帧 RMS 相对「语音帧 RMS 中位」的 dB 值 → p50/p90/p99。
同时报：n、零输出段数、每段 far 帧数。只跑 development，不碰 holdout。
用法：a3_silence_eval.py --out <json 路径>
"""
import argparse, json, math, pathlib, sys
import numpy as np

sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')

# ---- librosa shim（proot ARM 上 numba JIT 崩溃，用纯 numpy 等价实现替代）----
# 只需 mel_filter(htk) 与 stft(reflect pad)。前后两次运行用同一实现，对比口径一致。
import types as _t
def _htk_mel(sr, n_fft, n_mels=128, fmin=30.0, fmax=8000.0, htk=True, norm=None, **kw):
    f0m = 1127.0 * np.log(1.0 + fmin / 700.0)
    f1m = 1127.0 * np.log(1.0 + fmax / 700.0)
    pts = f0m + np.linspace(0, 1, n_mels + 2) * (f1m - f0m)
    hz = 700.0 * (np.exp(pts / 1127.0) - 1.0)
    freqs = np.fft.rfftfreq(n_fft, 1.0 / sr)
    fm = 1127.0 * np.log(1.0 + freqs / 700.0)
    b = np.zeros((n_mels, len(freqs)), np.float32)
    for i in range(n_mels):
        lo, ce, hi = hz[i], hz[i + 1], hz[i + 2]
        up = (freqs - lo) / (ce - lo)
        dn = (hi - freqs) / (hi - ce)
        b[i] = np.maximum(0.0, np.minimum(up, dn))
    return b
def _stft(y, n_fft=1024, hop_length=160, win_length=1024, center=True, window='hann', **kw):
    y = np.asarray(y, np.float64)
    if center:
        y = np.pad(y, n_fft // 2, mode='reflect')
    w = np.hanning(win_length + 1)[:win_length]
    n = 1 + (len(y) - n_fft) // hop_length
    out = np.zeros((1 + n_fft // 2, n), complex)
    for i in range(n):
        s = y[i * hop_length:i * hop_length + win_length]
        out[:, i] = np.fft.rfft(s * w)
    return out
_lib = _t.ModuleType('librosa'); _fil = _t.ModuleType('librosa.filters')
_fil.mel = _htk_mel; _lib.filters = _fil; _lib.stft = _stft
sys.modules['librosa'] = _lib; sys.modules['librosa.filters'] = _fil
# ---- shim 结束 ----

import round15_gate_metrics2 as gm
import round15_g5v2 as g2
from round15_g5v2_run import load_wav, REPS

BASE = (pathlib.Path('/workspace/pv1_data')
        if pathlib.Path('/workspace/pv1_data/dataset_manifest.jsonl').is_file()
        else pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1'))


def far_rel_db(y, vl, far, frame=320):
    """远场帧输出电平相对语音中位的 dB 分布。"""
    n = int(len(y) // frame)
    out_e = np.array([float(np.sqrt(np.mean(y[i*frame:(i+1)*frame] ** 2) + 1e-12))
                      for i in range(n)])
    nf = min(n, len(vl))
    voice, farf = vl[:nf], far[:nf]
    if not voice.any() or not farf.any():
        return None, 0
    vm = float(np.percentile(out_e[:nf][voice], 50))
    lv = out_e[:nf][farf]
    db = 20 * np.log10(np.maximum(lv, 1e-12) / max(vm, 1e-12))
    return db, int(farf.sum())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True)
    ap.add_argument('--samples', type=int, default=24)
    a = ap.parse_args()

    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    sel = []
    for i, r in enumerate(dev):
        if i % 5 == 0 or r['id'] in REPS:
            sel.append(r)
    sel = sel[:max(a.samples, len(REPS))]

    cv = g2.sess(g2.__dict__.get('CV', '/workspace/rvc/onnx/contentvec_fp32.onnx'))
    rm = g2.sess('/sdcard/models/胡桃/rmvpe.onnx')
    gen = g2.sess('/workspace/rvc/onnx/hutao_generator_fp32.onnx')
    vad = g2.sess(str(gm.VAD), 2)

    out_rows, pooled_db = [], []  # 零输出段不计入 pooled_db
    zero_out = 0
    for n, r in enumerate(sel, 1):
        try:
            x = load_wav(BASE / r['path'], BASE)
        except Exception as e:
            out_rows.append({'id': r['id'], 'error': f'{type(e).__name__}: {e}'})
            print('SKIP', r['id'], e, flush=True)
            continue
        y, per, wall = g2.render_policy(x, cv, rm, gen, vad, 'G0')
        vl, _ = gm.vad20(x, vad)
        far = gm.far_from_speech(vl)
        db, nfar = far_rel_db(y, vl, far)
        is_zero = bool(np.max(np.abs(y)) == 0.0)
        zero_out += int(is_zero)
        if is_zero:
            out_rows.append({'id': r['id'], 'status': 'GATED_ALL_ZERO',
                             'all_zero': True, 'note': '零输出段不入池化统计'})
            print(f'[{n}/{len(sel)}] {r["id"]} GATED_ALL_ZERO（不入池化）', flush=True)
            continue
        row = {'id': r['id'], 'language': r['language'], 'status': 'OK',
               'all_zero': is_zero, 'n_far_frames': nfar, 'wall_s': round(wall, 2)}
        if db is not None and len(db):
            row.update({'far_p50_db': round(float(np.percentile(db, 50)), 2),
                        'far_p90_db': round(float(np.percentile(db, 90)), 2),
                        'far_p99_db': round(float(np.percentile(db, 99)), 2)})
            pooled_db.append(db)
        out_rows.append(row)
        print(f'[{n}/{len(sel)}] {r["id"]} zero={is_zero} far={nfar} '
              f'p50={row.get("far_p50_db")} p90={row.get("far_p90_db")} '
              f'p99={row.get("far_p99_db")}', flush=True)

    agg = {}
    if pooled_db:
        allv = np.concatenate(pooled_db)
        agg = {'pooled_n_frames': int(len(allv)),
               'pooled_p50_db': round(float(np.percentile(allv, 50)), 2),
               'pooled_p90_db': round(float(np.percentile(allv, 90)), 2),
               'pooled_p99_db': round(float(np.percentile(allv, 99)), 2)}
    doc = {'schema': 'a3-silence-eval', 'gamma_short_circuit':
           'UNDETERMINED_RUN_MARKER', 'n_segments': len(out_rows),
           'zero_output_segments': zero_out, 'aggregate': agg, 'rows': out_rows}
    json.dump(doc, open(a.out, 'w'), ensure_ascii=False, indent=1)
    print('WROTE', a.out, flush=True)


if __name__ == '__main__':
    main()
