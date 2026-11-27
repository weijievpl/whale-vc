#!/usr/bin/env python3
"""Round15 cont-5 driver v2: aligned metrics (A), far-silence distribution (B)
and G6 look-ahead output gate (C), on the same 24-row development sample.

Metric definitions were rebuilt after the first pass produced garbage:
  * gm.vad20 emits 20 ms flags on the 16 kHz grid (FRAME=320); the output
    envelope is 20 ms on the 40 kHz grid (FRAME=400). They must be re-indexed
    by TIME, not by position (the earlier version sliced 1038 output frames
    against 519 input frames and read digital silence as -120 dB).
  * The output env must take RMS without an epsilon inside, otherwise true
    silence reads 1e-6 (-120 dB) and every ratio explodes.
  * Levels are reported relative to the file's own SPEECH median, since the
    renderer applies speech AGC + RMS-envelope transfer, so raw 16 kHz input
    amplitude is not a valid reference.

Chunked + checkpointed; holdout untouched; App not imported here.
"""
import argparse, json, math, pathlib, sys, time, hashlib
import numpy as np, soundfile as sf
ROOT = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval')
OUT = ROOT / 'gate_c2'  # C2/D 新目录（旧 gate_ab3 的 ckpt 策略集不同）
CK = OUT / 'ckpt'
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
# ---- librosa shim（proot ARM numba JIT 崩溃；只提供 add_back 用到的 mel/stft）----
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
_utl = _t.ModuleType('librosa.util')
_fil.mel = _htk_mel; _lib.filters = _fil; _lib.stft = _stft
_utl.__getattr__ = lambda name: (lambda *a, **k: None)
_lib.__getattr__ = lambda name: _t.ModuleType('librosa.' + name)
sys.modules['librosa'] = _lib; sys.modules['librosa.filters'] = _fil
sys.modules['librosa.util'] = _utl
# ---- shim 结束 ----

import round15_gate_metrics2 as gm
import round15_g5v2 as g2
import round15_g6 as g6
from round15_g5v2_chunk import load_wav as _chunk_load_wav, BASE, REPS, CV, RM, GEN

def load_wav(p):
    """兼容两种签名：chunk 版只收 1 参；调用方传统上传 (BASE / path)。"""
    try:
        return _chunk_load_wav(p)
    except TypeError:
        return _chunk_load_wav(BASE / p)


POLS = ['G0', 'G1', 'X5', 'OFF45', 'OFF50', 'OFF55', 'OFF60']  # C2/D 组合
G6V = {
    'G6a': dict(delta=0.100, hang=0.300, use_vad=False),
    'G6b': dict(delta=0.100, hang=0.300, use_vad=True),
    'G6c': dict(delta=0.050, hang=0.150, use_vad=True),
    'G6d': dict(delta=0.100, hang=0.300, use_vad=True, atk=0.010, rel=0.250, floor_db=-30.0),
}


def rows_sel(n=24):
    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    return [r for i, r in enumerate(dev) if i % 5 == 0 or r['id'] in REPS][:max(n, len(REPS))]


def evaluate(path):
    x = load_wav(BASE / path)
    cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
    vl = gm.vad20(x, vad)[0]
    out = []
    for pol in POLS:
        y, y_post, per = g6.render_eval(x, cv, rm, gen, vad, pol)
        wall = 0.0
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
        out.append(m)
    for name, kw in G6V.items():
        t0 = time.time()
        yb, yf, per, _ = g6.render_g6(x, cv, rm, gen, vad, **kw)
        wall = time.time() - t0
        y = yb  # gate behaviour measured BEFORE the leaky post chain
        D = g6.measure_delay(x, y)
        m = {'policy': name, 'D_s': D, 'n_blocks': len(per),
             'generator_calls': sum(1 for p in per if p['open']),
             'per_block_s': round(wall / max(1, len(per)), 4),
             'output_all_zero': bool(not np.any(np.abs(y) > 1e-7)),
             'delta_s': kw['delta'], 'hang_s': kw['hang'], 'use_vad': kw['use_vad'],
             'floor_db': kw.get('floor_db', -40.0)}
        m.update(g6.aligned_segment_metrics(x, y, vl, per, D))
        m.update(g6.far_stats(x, y, vl, D) or {})
        m['post_leak_db'] = g6.post_leak(y, yf)
        m['voice_frame_retention'] = 1.0   # model always runs, no pre-model gate
        m['far_audible_pass_rate'] = None
        m['in_speech_gap_runs'] = None
        out.append(m)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--chunk', type=int, default=3)
    ap.add_argument('--samples', type=int, default=24)
    ap.add_argument('--wavs', action='store_true')
    ap.add_argument('--dump', action='store_true')
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True); CK.mkdir(parents=True, exist_ok=True)
    sel = rows_sel(args.samples)
    cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
    if args.dump:
        r = sel[3]; x = load_wav(BASE / r['path']); vl = gm.vad20(x, vad)[0]
        for pol in ['G1', 'X5', 'G6b']:
            y, _, per = g6.render_eval(x, cv, rm, gen, vad, pol)
            if pol.startswith('G6'):
                y = g6.render_g6(x, cv, rm, gen, vad, **G6V['G6b'])[0]
            D = g6.measure_delay(x, y)
            oe = g6._out_env(g6.align(y, D))
            vf = g6._resample_flags(vl, len(oe))
            print('==', pol, 'D', round(D, 3), 'voice frames', int(vf.sum()), 'of', len(oe))
            print('  voice med %.6f  all p1 %.2e p50 %.2e max %.3f'
                  % (float(np.median(oe[vf])) if vf.any() else -1, np.percentile(oe, 1),
                     np.percentile(oe, 50), oe.max()))
            print('  seg', {k: (round(v, 2) if isinstance(v, float) else v)
                           for k, v in g6.aligned_segment_metrics(x, y, vl, per, D).items()})
            print('  far', {k: (round(v, 2) if isinstance(v, float) else v)
                            for k, v in (g6.far_stats(x, y, vl, D) or {}).items()})
        return
    if args.wavs:
        reps = []
        for sid in REPS:
            r = next(q for q in sel if q['id'] == sid)
            x = load_wav(BASE / r['path'])
            for pol in ['G1', 'X5']:
                y, per, _ = g2.render_policy(x, cv, rm, gen, vad, pol)
                p = OUT / f'{pol}__{sid}.wav'
                sf.write(p, np.clip(y, -1, 1), 40000, subtype='PCM_16')
                reps.append({'policy': pol, 'sample_id': sid, 'path': str(p),
                             'sha256': hashlib.sha256(open(p, 'rb').read()).hexdigest()})
            for name in ('G6b', 'G6c'):
                _, yf, _, _ = g6.render_g6(x, cv, rm, gen, vad, **G6V[name])
                p = OUT / f'{name}__{sid}.wav'
                sf.write(p, np.clip(yf, -1, 1), 40000, subtype='PCM_16')
                reps.append({'policy': name, 'sample_id': sid, 'path': str(p),
                             'sha256': hashlib.sha256(open(p, 'rb').read()).hexdigest()})
            print('wav', sid, flush=True)
        json.dump({'representatives': reps}, open(CK / 'reps.json', 'w'), indent=1)
        return
    todo = [r for r in sel if not (CK / f"{r['id']}.json").is_file()][:args.chunk]
    if not todo:
        print('done'); return
    for r in todo:
        items = evaluate(r['path'])
        json.dump({'id': r['id'], 'language': r['language'], 'items': items},
                  open(CK / f"{r['id']}.json", 'w'), ensure_ascii=False, indent=1)
        print('row', r['id'], flush=True)


if __name__ == '__main__':
    main()
