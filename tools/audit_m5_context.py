#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M5: ContentVec 特征「上下文长度」对保真度的影响。

只读实验：不改任何产品代码、不改模型。
方法：
  1. 取一段 >=8 s 的 16 kHz 音频；
  2. 整段（golden）过 ContentVec，得到逐帧特征；
  3. 用不同窗口长度（0.64 / 1.28 / 2.56 / 5.12 s）按 0.54 s 步进切块，
     每块单独过 ContentVec（这就是 App 的实时做法）；
  4. 把块特征按帧落到整段帧轴上，与 golden 逐帧算余弦；
  5. 输出 mean / p10 / p90。

用法：
  python3 tools/audit_m5_context.py --model contentvec_10240.onnx --wav in16k.wav
"""
import argparse
import json
import os
import sys

import numpy as np


def load_wav_16k(path):
    """极简 wav 读取（只支持 PCM16 / float32 单声道）。"""
    import wave
    with wave.open(path, "rb") as w:
        sr = w.getframerate()
        n = w.getnframes()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        raw = w.readframes(n)
    if sw == 2:
        a = np.frombuffer(raw, dtype='<i2').astype(np.float32) / 32768.0
    elif sw == 4:
        a = np.frombuffer(raw, dtype='<f4').astype(np.float32)
    else:
        raise SystemExit('unsupported sample width %d' % sw)
    if ch > 1:
        a = a.reshape(-1, ch).mean(axis=1)
    if sr != 16000:
        # 线性重采样（只为实验对齐，不追求音质）
        idx = np.linspace(0, len(a) - 1, int(len(a) * 16000 / sr))
        a = np.interp(idx, np.arange(len(a)), a).astype(np.float32)
    return a


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--model', required=True)
    ap.add_argument('--wav', required=True)
    ap.add_argument('--frames-out', default=None, help='可选：把结果写成 jsonl')
    a = ap.parse_args()

    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    s = ort.InferenceSession(a.model, so, providers=['CPUExecutionProvider'])
    in_name = s.get_inputs()[0].name
    print('model=%s in=%s shape=%s providers=%s'
          % (os.path.basename(a.model), in_name, s.get_inputs()[0].shape, s.get_providers()))

    wav = load_wav_16k(a.wav)
    print('wav %.2f s (%d samples @16k)' % (len(wav) / 16000.0, len(wav)))

    def feat(x):
        # contentvec_10240/20480 固定输入 [1,N]；hubert768v2 是 [1,1,time]。
        # 按模型实际 rank 决定是否补维度，不写死。
        r = len(s.get_inputs()[0].shape)
        arr = x.astype(np.float32)
        if r == 2:
            arr = arr[None, :]
        elif r == 3:
            arr = arr[None, None, :]
        o = s.run(None, {in_name: arr})[0]
        return np.asarray(o, np.float32).reshape(-1, o.shape[-1])

    # golden：整段一次
    g = feat(wav)
    print('golden frames', g.shape)

    results = {}
    for win_s in (0.64, 1.28, 2.56, 5.12):
        win = int(win_s * 16000)
        hop = int(0.54 * 16000)
        cos_all = []
        pos = 0
        while pos + win <= len(wav):
            seg = wav[pos:pos + win]
            f = feat(seg)                       # [T,768]
            # 帧率 = 帧数 / 窗长；与整段帧率一致，可按时间对齐
            fpr = f.shape[0] / win_s            # frames per second
            for i in range(f.shape[0]):
                t = pos / 16000.0 + i / fpr
                gi = int(round(t * (g.shape[0] / (len(wav) / 16000.0))))
                if 0 <= gi < g.shape[0]:
                    x, y = f[i], g[gi]
                    d = float(np.dot(x, y) / (np.linalg.norm(x) * np.linalg.norm(y) + 1e-12))
                    cos_all.append(d)
            pos += hop
        if cos_all:
            arr = np.asarray(cos_all)
            results['%.2f' % win_s] = {
                'n': int(arr.size),
                'mean': round(float(arr.mean()), 4),
                'p10': round(float(np.percentile(arr, 10)), 4),
                'p90': round(float(np.percentile(arr, 90)), 4),
            }
            print('win=%.2fs n=%5d mean=%.4f p10=%.4f p90=%.4f'
                  % (win_s, arr.size, arr.mean(), np.percentile(arr, 10),
                     np.percentile(arr, 90)))
        else:
            results['%.2f' % win_s] = {'n': 0}
            print('win=%.2fs 样本不足，跳过' % win_s)

    out = {'model': os.path.basename(a.model), 'wav': a.wav,
           'wav_sec': round(len(wav) / 16000.0, 2), 'context_cosine': results}
    print(json.dumps(out, ensure_ascii=False, indent=1))
    if a.frames_out:
        with open(a.frames_out, 'w') as f:
            json.dump(out, f, ensure_ascii=False, indent=1)
    return 0


if __name__ == '__main__':
    sys.exit(main())
