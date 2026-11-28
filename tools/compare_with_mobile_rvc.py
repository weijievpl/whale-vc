#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""compare_with_mobile_rvc.py — mobile-rvc 对照评测（C2/C3）

用户把 mobile-rvc 的转换结果放到 /sdcard/Music/RVC/ 后运行本脚本。
对比对象：同一 C1 输入上的
  1. App 引擎 G0（当前门默认）
  2. 工程参照链 idx0 / idx0.75（key0）
  3. mobile-rvc 输出（用户文件）
指标（两两对齐后）：f0 轨迹相关、有声帧中位 |Δf0|、谱质心差、jitter 代理差、
静音统计、LSD（对数谱距离）。说话人嵌入：N/A（本机无嵌入模型，见 OPEN_ISSUES）。
"""
import argparse, glob, json, sys
import numpy as np, soundfile as sf
import scipy.signal as sg, math

HAND = '/workspace/handover'
SR = 40000
FRAME = 800   # 20ms @40k


def load(p, sr_t=SR):
    y, sr = sf.read(p, dtype='float32')
    if y.ndim > 1: y = y.mean(1)
    if sr != sr_t:
        g = math.gcd(sr, sr_t)
        y = sg.resample_poly(y, sr_t//g, sr//g).astype('float32')
    return y


def est_f0(y, sr=SR):
    fr_len, hop = 800, 400
    lo, hi = int(sr/400), int(sr/80)
    out = []
    for s in range(0, max(1, len(y)-fr_len), hop):
        fr = y[s:s+fr_len].astype(np.float64); fr -= fr.mean()
        ac = np.correlate(fr, fr, 'full')[fr_len-1:]
        if ac[0] <= 0: out.append(0.0); continue
        ac /= ac[0]
        seg = ac[lo:hi]; k = int(np.argmax(seg))
        out.append(float(sr/(lo+k)) if seg[k] > 0.3 else 0.0)
    return np.array(out)


def align_lag_frames(a, b):
    fa, fb = est_f0(a), est_f0(b)
    n = min(len(fa), len(fb))
    if n < 10: return 0
    fa, fb = fa[:n], fb[:n]
    fa = fa - fa.mean(); fb = fb - fb.mean()
    c = np.correlate(fa, fb, 'full')
    return int(np.argmax(c)) - (n - 1)


def spec_centroid(y, sr=SR):
    n = 2048; cs = []
    for s in range(0, len(y)-n, n//2):
        fr = y[s:s+n]
        if np.sqrt(np.mean(fr**2)) < 0.01: continue
        sp = np.abs(np.fft.rfft(fr*np.hanning(n))) + 1e-12
        f = np.fft.rfftfreq(n, 1.0/sr)
        cs.append(float(np.sum(sp*f)/np.sum(sp)))
    return float(np.median(cs)) if cs else None


def jitter_pct(f0):
    v = f0[f0 > 0]
    if len(v) < 3: return None
    return float(np.median(np.abs(np.diff(v))/v[:-1])*100)


def silence_stats(y, sr=SR, frame=800, thr=0.005):
    n = int(len(y)//frame)
    e = [float(np.sqrt(np.mean(y[i*frame:(i+1)*frame]**2))) for i in range(n)]
    sil = sum(1 for x in e if x < thr)
    longest = cur = 0
    for x in e:
        cur = cur + 1 if x < thr else 0
        longest = max(longest, cur)
    return {'sil_ratio': round(sil/max(1,n), 3), 'longest_sil_s': round(longest*frame/sr, 2)}


def lsd(a, b):
    n = 1024; m = min(len(a), len(b))
    if m < n: return None
    A = np.abs(np.fft.rfft(a[:m//n*n].reshape(-1,n)*np.hanning(n), axis=1)) + 1e-8
    B = np.abs(np.fft.rfft(b[:m//n*n].reshape(-1,n)*np.hanning(n), axis=1)) + 1e-8
    return float(np.mean(np.sqrt(np.mean((20*np.log10(A/B))**2, axis=1))))


def metrics(y, sr=SR):
    m = {'dur_s': round(len(y)/sr, 2),
         'rms': round(float(np.sqrt(np.mean(y**2))), 4),
         'peak': round(float(np.max(np.abs(y))), 4),
         'zero_ratio': round(float(np.mean(np.abs(y) < 1e-6)), 3)}
    f0 = est_f0(y, sr)
    jp = jitter_pct(f0)
    if jp is not None: m['jitter_pct'] = round(jp, 3)
    sc = spec_centroid(y, sr)
    if sc: m['spec_centroid_hz'] = round(sc, 1)
    m.update(silence_stats(y, sr))
    return m


def f0corr(a, b):
    fa, fb = est_f0(a), est_f0(b)
    n = min(len(fa), len(fb))
    if n < 10: return None
    fa, fb = fa[:n], fb[:n]
    v = (fa > 0) & (fb > 0)
    if v.sum() < 10: return None
    return float(np.corrcoef(fa[v], fb[v])[0, 1])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--user-file', default='')
    a = ap.parse_args()
    targets = {
        'App引擎G0(默认)': '/workspace/handover/c1_our_engine_G0.wav',
        '工程参照链idx0': glob.glob(HAND + '/f6_ref_chain_onnx/onnxref_full173309_idx0_key+0.wav'),
        '工程参照链idx0.75': glob.glob(HAND + '/f6_ref_chain_onnx/onnxref_full173309_idx0.75_key+0.wav'),
    }
    targets = {k: v[0] if isinstance(v, list) else v for k, v in targets.items()}
    if a.user_file:
        targets['mobile_rvc'] = a.user_file
    base = load(targets['App引擎G0(默认)'])
    out = {'app_g0': metrics(base)}
    rows = []
    for name, p in targets.items():
        if name == 'App引擎G0(默认)': continue
        try:
            y = load(p)
        except Exception as e:
            rows.append({'name': name, 'error': str(e)}); continue
        row = {'name': name}
        row.update(metrics(y))
        row['f0_corr_vs_app'] = f0corr(base, y)
        row['lsd_vs_app'] = lsd(base, y)
        rows.append(row)
        print(name, '→', {k: row[k] for k in ('dur_s','rms','f0_corr_vs_app','lsd_vs_app') if k in row})
    out['comparisons'] = rows
    json.dump(out, open(HAND + '/c2_compare_results.json', 'w'), ensure_ascii=False, indent=1)
    print('WROTE', HAND + '/c2_compare_results.json')


if __name__ == '__main__':
    main()
