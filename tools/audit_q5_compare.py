#!/usr/bin/env python3
# Read-only Q5 audio comparison: waveform / spectrum / f0 / speaker similarity.
# Compares the on-device engine output (captured wav) against a desktop-reference
# output of the same input, and reports objective deltas. No product code touched.
#
# Usage:
#   python3 tools/audit_q5_compare.py --a ref.wav --b out.wav --outdir /tmp/q5
import argparse
import json
import os
import wave

import numpy as np


def read_wav(path):
    with wave.open(path, "rb") as w:
        n, ch, sw, sr = w.getnframes(), w.getnchannels(), w.getsampwidth(), w.getframerate()
        raw = w.readframes(n)
    if sw == 2:
        a = np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0
    elif sw == 4:
        a = np.frombuffer(raw, np.int32).astype(np.float32) / 2147483648.0
    else:
        raise RuntimeError("unsupported sampwidth %d" % sw)
    if ch > 1:
        a = a.reshape(-1, ch).mean(axis=1)
    return np.ascontiguousarray(a, np.float32), sr


def resample(x, sr_in, sr_out):
    if sr_in == sr_out:
        return x
    n = int(round(len(x) * sr_out / sr_in))
    idx = np.clip((np.arange(n) * (sr_in / sr_out)).astype(np.int64), 0, len(x) - 1)
    return x[idx]


def f0_autocorr(x, sr, frame=1024, hop=160):
    """Crude autocorrelation f0 (no external deps); returns (f0 array, voiced mask)."""
    n = max(0, (len(x) - frame) // hop + 1)
    out = np.zeros(n, np.float32)
    for i in range(n):
        seg = x[i * hop:i * hop + frame]
        seg = seg - seg.mean()
        e0 = float(np.dot(seg, seg))
        if e0 < 1e-9:
            continue
        min_lag = max(2, int(sr / 900))
        max_lag = min(int(sr / 60), frame - 2)
        best, best_lag = 0.0, 0
        for lag in range(min_lag, max_lag):
            a = seg[:-lag]
            b = seg[lag:]
            denom = float(np.sqrt(np.dot(a, a) * np.dot(b, b))) + 1e-12
            v = float(np.dot(a, b)) / denom
            if v > best:
                best, best_lag = v, lag
        if best > 0.35 and best_lag > 0:
            out[i] = sr / best_lag
    return out, out > 0


def spectrum(x, sr, nfft=2048):
    if len(x) < nfft:
        x = np.pad(x, (0, nfft - len(x)))
    frames = (len(x) - nfft) // (nfft // 2) + 1
    acc = np.zeros(nfft // 2 + 1)
    win = np.hanning(nfft)
    for i in range(frames):
        seg = x[i * (nfft // 2): i * (nfft // 2) + nfft] * win
        acc += np.abs(np.fft.rfft(seg))
    acc /= max(1, frames)
    freqs = np.fft.rfftfreq(nfft, 1 / sr)
    return freqs, acc


def mfcc_like_embedding(x, sr, n_mels=40, n_mfcc=20):
    """Cheap speaker-ish embedding: log-mel + DCT. Not a real speaker model, but
    deterministic and dependency-free; used only for a *relative* similarity number."""
    if len(x) < 4096:
        x = np.pad(x, (0, 4096 - len(x)))
    nfft, hop = 512, 160
    frames = (len(x) - nfft) // hop + 1
    win = np.hanning(nfft)
    spec = np.zeros((frames, nfft // 2 + 1), np.float32)
    for i in range(frames):
        spec[i] = np.abs(np.fft.rfft(x[i * hop:i * hop + nfft] * win))
    freqs = np.fft.rfftfreq(nfft, 1 / sr)
    # triangular mel banks
    def hz2mel(f):
        return 2595 * np.log10(1 + f / 700)
    def mel2hz(m):
        return 700 * (10 ** (m / 2595) - 1)
    mel_pts = mel2hz(np.linspace(hz2mel(50), hz2mel(min(sr / 2, 8000)), n_mels + 2))
    fb = np.zeros((n_mels, len(freqs)), np.float32)
    for m in range(n_mels):
        lo, ce, hi = mel_pts[m], mel_pts[m + 1], mel_pts[m + 2]
        for k, f in enumerate(freqs):
            if lo <= f <= ce and ce > lo:
                fb[m, k] = (f - lo) / (ce - lo)
            elif ce < f <= hi and hi > ce:
                fb[m, k] = (hi - f) / (hi - ce)
    mel = spec @ fb.T
    logmel = np.log(mel + 1e-8)
    # DCT-II
    n = n_mels
    dct = np.zeros((n_mfcc, n), np.float32)
    for k in range(n_mfcc):
        dct[k] = np.cos(np.pi * k * (2 * np.arange(n) + 1) / (2 * n))
    mf = logmel @ dct.T
    emb = mf.mean(axis=0)
    emb = (emb - emb.mean()) / (emb.std() + 1e-9)
    return emb


def cos(a, b):
    return float(np.dot(a, b) / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-12))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--a", required=True, help="reference wav (desktop / offline)")
    ap.add_argument("--b", required=True, help="candidate wav (device engine)")
    ap.add_argument("--outdir", default="/tmp/q5cmp")
    ap.add_argument("--label-a", default="reference")
    ap.add_argument("--label-b", default="device")
    args = ap.parse_args()
    os.makedirs(args.outdir, exist_ok=True)

    a, sr_a = read_wav(args.a)
    b, sr_b = read_wav(args.b)
    sr = 40000
    a = resample(a, sr_a, sr)
    b = resample(b, sr_b, sr)
    n = min(len(a), len(b))
    a, b = a[:n], b[:n]

    res = {"reference": {"path": args.a, "sr_in": sr_a, "samples": int(len(a))},
           "candidate": {"path": args.b, "sr_in": sr_b, "samples": int(len(b))},
           "aligned_samples": int(n)}

    res["rms"] = {"reference": float(np.sqrt(np.mean(a ** 2))),
                  "candidate": float(np.sqrt(np.mean(b ** 2)))}
    res["peak"] = {"reference": float(np.abs(a).max()),
                   "candidate": float(np.abs(b).max())}

    fa, va = f0_autocorr(a, sr)
    fb, vb = f0_autocorr(b, sr)
    m = min(len(fa), len(fb))
    fa, fb, va, vb = fa[:m], fb[:m], va[:m], vb[:m]
    both = va & vb
    f0a = float(np.median(fa[va])) if va.any() else 0.0
    f0b = float(np.median(fb[vb])) if vb.any() else 0.0
    res["f0_median_hz"] = {"reference": round(f0a, 1), "candidate": round(f0b, 1)}
    res["f0_voiced_ratio"] = {"reference": round(float(va.mean()), 3),
                              "candidate": round(float(vb.mean()), 3)}
    res["f0_abs_diff_median_hz"] = (round(float(np.median(np.abs(fa[both] - fb[both]))), 1)
                                    if both.any() else None)

    _, sa = spectrum(a, sr)
    _, sb = spectrum(b, sr)
    k = min(len(sa), len(sb))
    sa, sb = sa[:k], sb[:k]
    sa_n = sa / (sa.sum() + 1e-12)
    sb_n = sb / (sb.sum() + 1e-12)
    res["spectral_cosine"] = round(cos(sa_n, sb_n), 4)
    res["spectral_centroid_hz"] = {
        "reference": round(float((np.fft.rfftfreq(2048, 1 / sr)[:k] * sa_n).sum()), 1),
        "candidate": round(float((np.fft.rfftfreq(2048, 1 / sr)[:k] * sb_n).sum()), 1),
    }

    ea = mfcc_like_embedding(a, sr)
    eb = mfcc_like_embedding(b, sr)
    res["timbre_embedding_cosine"] = round(cos(ea, eb), 4)

    # optional real speaker embedding
    try:
        from resemblyzer import VoiceEncoder, preprocess_wav  # type: ignore
        enc = VoiceEncoder("cpu")
        def emb(x):
            w = preprocess_wav(x, source_sr=sr)
            return enc.embed_utterance(w)
        res["resemblyzer_cosine"] = round(cos(emb(a), emb(b)), 4)
    except Exception as e:
        res["resemblyzer_cosine"] = None
        res["resemblyzer_note"] = "%s: %s" % (type(e).__name__, e)

    # plots (optional)
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        t = np.arange(n) / sr
        fig, ax = plt.subplots(3, 1, figsize=(10, 9))
        ax[0].plot(t, a, lw=.4, label=args.label_a)
        ax[0].plot(t, b, lw=.4, alpha=.7, label=args.label_b)
        ax[0].set_title("waveform"); ax[0].legend(loc="upper right")
        fa_f, sa_f = spectrum(a, sr)
        _, sb_f = spectrum(b, sr)
        kk = min(len(sa_f), len(sb_f))
        ax[1].semilogy(fa_f[:kk], sa_f[:kk], lw=.8, label=args.label_a)
        ax[1].semilogy(fa_f[:kk], sb_f[:kk], lw=.8, alpha=.7, label=args.label_b)
        ax[1].set_title("magnitude spectrum"); ax[1].set_xlim(0, 8000); ax[1].legend()
        ax[2].plot(fa, lw=.8, label=args.label_a)
        ax[2].plot(fb, lw=.8, alpha=.7, label=args.label_b)
        ax[2].set_title("f0 (autocorr)"); ax[2].set_ylim(0, 600); ax[2].legend()
        fig.tight_layout()
        png = os.path.join(args.outdir, "compare.png")
        fig.savefig(png, dpi=110)
        res["plot"] = png
    except Exception as e:
        res["plot"] = None
        res["plot_note"] = "%s: %s" % (type(e).__name__, e)

    print(json.dumps(res, ensure_ascii=False, indent=1))
    with open(os.path.join(args.outdir, "compare.json"), "w") as f:
        json.dump(res, f, ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
