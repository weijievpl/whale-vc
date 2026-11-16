#!/usr/bin/env python3
"""E1-2 参考 f0：对任意音频逐块做 YIN，作为 RMVPE 的独立对照基准。

为什么需要这个脚本：
  App 内的 f0_voiced 只有 4/64，可能是 (a) RMVPE/HTP 算错，也可能是
  (b) 输入本来就没音高。要区分这两者，必须有一个**不依赖 RMVPE**的
  独立音高估计。YIN 是最经典的自相关变体，纯 numpy 实现，与
  ONNX/QNN 完全无关 —— 它给出的"有没有音高"是可信的地面真值。

用法：
  python3 tools/audit_e1_ref_f0.py <wav> [--block 0.64] [--hop 0.54]

输出（JSON）：
  {"wav":..., "sha256":..., "sr":..., "blocks":[{"i","start","rms","f0","conf"}...],
   "summary":{"n_voiced_median","f0_median"}}
"""
import sys
import json
import wave
import hashlib
import numpy as np


def yin_f0(x, sr, lo=60.0, hi=600.0, thr=0.15):
    """返回 (f0_hz, 清晰度)。清晰度越小越可信（YIN 的 CMND 值）。"""
    x = np.asarray(x, np.float64)
    x = x - x.mean()
    rms = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
    if rms < 0.005 or len(x) < 1024:
        return 0.0, 1.0
    W = len(x) // 2
    x = x[:W]
    tau_max = int(sr / lo)
    tau_min = int(sr / hi)
    if tau_max >= W - 1:
        tau_max = W - 2
    d = np.zeros(tau_max + 1)
    for tau in range(1, tau_max + 1):
        diff = x[:W - tau] - x[tau:W]
        d[tau] = float(np.sum(diff * diff))
    cm = np.ones(tau_max + 1)
    run = 0.0
    for tau in range(1, tau_max + 1):
        run += d[tau]
        cm[tau] = d[tau] * (tau / run) if run > 1e-12 else 1.0
    for tau in range(tau_min, tau_max):
        if cm[tau] < thr:
            while tau + 1 < tau_max and cm[tau + 1] < cm[tau]:
                tau += 1
            return float(sr) / tau, float(cm[tau])
    seg = cm[tau_min:tau_max]
    if len(seg) == 0:
        return 0.0, 1.0
    k = int(np.argmin(seg)) + tau_min
    return float(sr) / k, float(cm[k])


def load_wav(path):
    with wave.open(path, 'rb') as w:
        sr = w.getframerate()
        nch = w.getnchannels()
        sw = w.getsampwidth()
        raw = w.readframes(w.getnframes())
    if sw == 2:
        a = np.frombuffer(raw, dtype='<i2').astype(np.float32) / 32768.0
    elif sw == 4:
        a = np.frombuffer(raw, dtype='<f4').astype(np.float32)
    else:
        raise RuntimeError('unsupported sample width %d' % sw)
    if nch > 1:
        a = a.reshape(-1, nch).mean(axis=1)
    return a, sr


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    path = sys.argv[1]
    block = 0.64
    hop = 0.54
    for i, a in enumerate(sys.argv):
        if a == '--block':
            block = float(sys.argv[i + 1])
        if a == '--hop':
            hop = float(sys.argv[i + 1])

    x, sr = load_wav(path)
    h = hashlib.sha256(open(path, 'rb').read()).hexdigest()
    B = int(round(block * sr))
    H = int(round(hop * sr))
    rows = []
    i = 0
    start = 0
    while start + B <= len(x):
        seg = x[start:start + B]
        f0, conf = yin_f0(seg, sr)
        rows.append({
            "i": i + 1,
            "start": int(start),
            "rms": round(float(np.sqrt(np.mean(seg ** 2))), 5),
            "f0": round(f0, 1),
            "conf": round(conf, 3),
        })
        i += 1
        start += H

    voiced = [r["f0"] for r in rows if r["f0"] > 0]
    out = {
        "wav": path,
        "sha256": h,
        "sr": sr,
        "block_sec": block,
        "hop_sec": hop,
        "n_blocks": len(rows),
        "blocks": rows,
        "summary": {
            "n_voiced": len(voiced),
            "voiced_ratio": round(len(voiced) / max(1, len(rows)), 3),
            "f0_median": round(float(np.median(voiced)), 1) if voiced else 0.0,
            "f0_p10": round(float(np.percentile(voiced, 10)), 1) if voiced else 0.0,
            "f0_p90": round(float(np.percentile(voiced, 90)), 1) if voiced else 0.0,
        },
    }
    print(json.dumps(out, ensure_ascii=False, indent=1))
    return 0


if __name__ == '__main__':
    sys.exit(main())
