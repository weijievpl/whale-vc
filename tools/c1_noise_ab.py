#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""C1：Generator 噪声系数 A/B —— 现状 1.0 vs 官方语义 0.66666。

依据：hutao_generator_fp32.onnx 图内无 0.66666 常量（1111 节点全查），
ZProducer.forward = (m + exp(logs)*rnd)*mask（export_onnx.py:77-81），
App 运行时喂 raw standard_normal（onnx_role.py:191），官方 RVC 语义为 randn*0.66666
→ 我们的有效采样噪声 = 官方 1.5×（+3.5dB）。

实现：包装 Generator ORT 会话，对 'noise' 输入乘缩放系数（零侵入渲染代码），
每段两版渲染，同输入同 seed。指标（输出 40k 波形）：
  - jitter 代理：自相关 f0 相邻有声帧 |Δf0|/f0 中位
  - 谱平坦度：hann 帧几何均值/算术均值（dB，取能量前 50% 帧）
  - 边界尖峰：HOP 边界样本跳变 / 全信号中位跳变
  - RMS/峰值/全零
说话人嵌入：本轮环境无 sherpa/3D-Speaker 分片，记 OPEN_ISSUES。
"""
import argparse, json, math, pathlib, sys
import numpy as np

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
from round15_g5v2_run import load_wav, REPS

BASE = (pathlib.Path('/workspace/pv1_data')
        if pathlib.Path('/workspace/pv1_data/dataset_manifest.jsonl').is_file()
        else pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1'))
HOP = 8640
OSR = 40000


class ScaledGen:
    def __init__(self, sess, scale):
        self.s, self.k = sess, scale

    def run(self, out_names, feed, **kw):
        f = dict(feed)
        if 'noise' in f:
            f['noise'] = f['noise'] * np.float32(self.k)
        return self.s.run(out_names, f, **kw)


def est_f0_ac(y, sr=40000, frame=800, fmin=80, fmax=400):
    """自相关 f0（40ms 帧），有声帧输出 Hz、无声 0。"""
    half = frame // 2
    lo, hi = int(sr / fmax), int(sr / fmin)
    out = []
    for s in range(0, len(y) - frame, half):
        fr = y[s:s + frame].astype(np.float64)
        if np.sqrt(np.mean(fr ** 2)) < 0.01:
            out.append(0.0); continue
        fr = fr - fr.mean()
        ac = np.correlate(fr, fr, 'full')[frame - 1:]
        if ac[0] <= 0:
            out.append(0.0); continue
        ac /= ac[0]
        seg = ac[lo:hi]
        k = int(np.argmax(seg))
        if seg[k] < 0.3:
            out.append(0.0); continue
        out.append(float(sr / (lo + k)))
    return np.array(out)


def jitter_proxy(f0):
    v = f0[f0 > 0]
    if len(v) < 3:
        return None
    d = np.abs(np.diff(v))
    return float(np.median(d / v[:-1]) * 100)


def spec_flat_db(y, sr=40000, n=2048):
    vals = []
    for s in range(0, len(y) - n, n // 2):
        fr = y[s:s + n]
        if np.sqrt(np.mean(fr ** 2)) < 0.02:
            continue
        sp = np.abs(np.fft.rfft(fr * np.hanning(n))) + 1e-12
        vals.append(np.exp(np.mean(np.log(sp))) / np.mean(sp))
    if not vals:
        return None
    return float(20 * np.log10(np.median(vals)))


def boundary_spike(y, hop=HOP):
    d = np.abs(np.diff(y))
    med = float(np.median(d)) + 1e-9
    spikes = []
    for s in range(hop, min(len(d) - 1, hop * 40), hop):
        spikes.append(float(d[s]))
    if not spikes:
        return None
    return float(np.max(spikes) / med)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--samples', type=int, default=8)
    ap.add_argument('--out', required=True)
    a = ap.parse_args()

    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    sel = []
    for i, r in enumerate(dev):
        if i % 3 == 0 or r['id'] in REPS:
            sel.append(r)
    sel = sel[:max(a.samples, len(REPS))]

    base_sess = g2.sess('/workspace/rvc/onnx/hutao_generator_fp32.onnx')
    cv = g2.sess('/workspace/rvc/onnx/contentvec_fp32.onnx')
    rm = g2.sess('/sdcard/models/胡桃/rmvpe.onnx')
    vad = g2.sess(str(gm.VAD), 2)

    items = []
    for n, r in enumerate(sel, 1):
        try:
            x = load_wav(BASE / r['path'], BASE)
        except Exception as e:
            items.append({'id': r['id'], 'error': str(e)}); continue
        row = {'id': r['id'], 'language': r['language']}
        for name, k in (('raw1_0', 1.0), ('official_0666', 0.66666)):
            y, per, wall = g2.render_policy(x, cv, rm, ScaledGen(base_sess, k), vad, 'G0')
            zero = bool(np.max(np.abs(y)) == 0.0)
            m = {'wall_s': round(wall, 2), 'zero': zero,
                 'peak': round(float(np.max(np.abs(y))), 4),
                 'rms': round(float(np.sqrt(np.mean(y ** 2))), 5)}
            if not zero:
                f0 = est_f0_ac(y)
                jp = jitter_proxy(f0)
                if jp is not None: m['jitter_proxy_pct'] = round(jp, 3)
                sf = spec_flat_db(y)
                if sf is not None: m['spec_flat_db'] = round(sf, 2)
                bs = boundary_spike(y)
                if bs is not None: m['boundary_spike_ratio'] = round(bs, 1)
            row[name] = m
        try:
            rj, ro = row['raw1_0'], row['official_0666']
            if not rj['zero'] and not ro['zero']:
                row['delta'] = {kk: round(rj.get(kk, 0) - ro.get(kk, 0), 4)
                                for kk in ('jitter_proxy_pct', 'spec_flat_db',
                                           'boundary_spike_ratio')}
        except KeyError:
            pass
        items.append(row)
        print(f'[{n}/{len(sel)}] {r["id"]} done', flush=True)

    json.dump({'schema': 'c1-noise-ab', 'n': len(sel), 'rows': items},
              open(a.out, 'w'), ensure_ascii=False, indent=1)
    print('WROTE', a.out, flush=True)


if __name__ == '__main__':
    main()
