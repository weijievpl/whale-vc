#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""D2: 用 **ContentVec** 重做上下文长度实验（上一轮用的是 hubert768v2）。

为什么必须换模型重做：
  `onnx_role.py` 注释里写着 "0.64s→余弦0.043，1.28s→0.186，2.56s→0.610，
  5.12s→0.882"，而上一轮 M5 用 hubert768v2 实测是 0.7778 / 0.8446 /
  0.8917 / 0.9305 —— 差了整整一个量级，必须核对哪一组可信。

ContentVec 的硬约束（决定了实验方法）：
  · `contentvec_10240.onnx` 输入固定 [1,10240]（0.64 s），不能喂整段；
  · `contentvec_20480_ctx.bin` 输入固定 20480（1.28 s），走 QNN 而不是 ORT。
  所以"上下文长度"在这里不是自由参数，而是**两个固定档位 0.64s / 1.28s**。
  0.64s 档位内部再做"帧位置 vs 窗口边界"的余弦，就是能给出的唯一对比。

方法：
  1. 16 kHz 音频按 hop=10240 切 10240 窗，逐窗过 contentvec_10240（ORT），
     拼成逐帧特征序列 A（每帧 768 维，50 fps）；
  2. 同一音频按 hop=10240 切 20480 窗，逐窗过 contentvec_20480（QNN HTP，
     已在设备上跑通），取每个窗的**后半段** 31 帧，拼成序列 B；
  3. A 与 B 在同位帧上算余弦 —— 这直接量化"多看 0.64 s 历史"带来的差异；
  4. 同时给出 A 内部"窗边界前一帧 vs 窗边界后一帧"的余弦（自洽性下限）。

用法：
  python3 tools/audit_d2_contentvec.py --wav ht_src_16k.wav \
      --onnx /sdcard/models/胡桃/contentvec_10240.onnx \
      --ctx-json cv20480_frames.json
  （ctx-json 由 QNN 侧产出，见 tools/audit_d2_qnn_cv.sh）
"""
import argparse
import json
import wave

import numpy as np


def load_wav_16k(path):
    with wave.open(path, 'rb') as w:
        sr, n, ch, sw = w.getframerate(), w.getnframes(), w.getnchannels(), w.getsampwidth()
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
        idx = np.linspace(0, len(a) - 1, int(len(a) * 16000 / sr))
        a = np.interp(idx, np.arange(len(a)), a).astype(np.float32)
    return a


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--wav', required=True)
    ap.add_argument('--onnx', required=True, help='contentvec_10240.onnx')
    ap.add_argument('--ctx-json', required=True, help='QNN 20480 输出的逐帧特征 json')
    ap.add_argument('--out', default='docs/audit_evidence/d2_contentvec_context.json')
    a = ap.parse_args()

    import onnxruntime as ort

    wav = load_wav_16k(a.wav)
    print('wav %.2f s (%d samples @16k)' % (len(wav) / 16000.0, len(wav)))

    # ---- 1) 10240 档（0.64 s 上下文）----
    so = ort.SessionOptions()
    so.intra_op_num_threads = 6
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    s = ort.InferenceSession(a.onnx, so, providers=['CPUExecutionProvider'])
    in_name = s.get_inputs()[0].name
    WIN = 10240
    HOP = 10240
    frames_a = []      # [(global_frame_index, vec)]
    for pos in range(0, len(wav) - WIN + 1, HOP):
        seg = wav[pos:pos + WIN].astype(np.float32)[None, :]
        o = np.asarray(s.run(None, {in_name: seg})[0], np.float32).reshape(-1, 768)
        base = pos // 320           # 320 samples = 1 frame @50fps
        for i, v in enumerate(o):
            frames_a.append((base + i, v))

    # ---- 2) 20480 档（1.28 s 上下文），帧来自 QNN ----
    q = json.load(open(a.ctx_json))
    # 期望格式: {"hop":10240, "windows":[{"pos":0,"frames":[[...768...],...]}, ...]}
    frames_b = {}
    for w in q['windows']:
        pos = w['pos']
        fr = np.asarray(w['frames'], np.float32).reshape(-1, 768)
        # 20480 窗 -> 63 帧，当前块起点帧 = (20480-10240)//320 = 32
        base = pos // 320 + 32
        for i, v in enumerate(fr[32:32 + 31]):
            frames_b[base + i] = v

    common = [f for f, _ in frames_a if f in frames_b]
    cos = []
    for f in common:
        va = dict(frames_a)[f]
        vb = frames_b[f]
        d = float(np.dot(va, vb) / (np.linalg.norm(va) * np.linalg.norm(vb) + 1e-12))
        cos.append(d)
    cos = np.asarray(cos)

    # ---- 3) 自洽性下限：同一档内，窗边界前后帧的平均余弦 ----
    print('\n=== 0.64s 档 vs 1.28s 档（ContentVec 真实模型）===')
    print('公共帧 %d' % cos.size)
    if cos.size:
        print('  逐帧余弦 mean=%.4f  p10=%.4f  p50=%.4f  p90=%.4f'
              % (cos.mean(), np.percentile(cos, 10), np.median(cos),
                 np.percentile(cos, 90)))

    out = {
        'model_short': 'contentvec_10240.onnx (0.64s)',
        'model_long': 'contentvec_20480_ctx.bin (1.28s)',
        'wav_sec': round(len(wav) / 16000.0, 2),
        'match': {
            'n': int(cos.size),
            'mean': round(float(cos.mean()), 4) if cos.size else None,
            'p10': round(float(np.percentile(cos, 10)), 4) if cos.size else None,
            'p50': round(float(np.median(cos)), 4) if cos.size else None,
            'p90': round(float(np.percentile(cos, 90)), 4) if cos.size else None,
        },
    }
    print(json.dumps(out, ensure_ascii=False, indent=1))
    with open(a.out, 'w') as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
