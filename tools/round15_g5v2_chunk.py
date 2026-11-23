#!/usr/bin/env python3
"""Chunked, checkpointing driver for G5/G0/G1 gate comparison.

Why chunks: the full 6-policy x 24-row matrix in one process reached ~1.3 GB
RSS on this phone and the ORT session segfaulted at row 21. Here each chunk
runs a bounded number of rows, writes a JSON checkpoint, and exits, so a crash
costs at most one chunk.

Data is read from the byte-identical proot copy (/workspace/pv1_data) because
/sdcard FUSE intermittently returns 'System error' on open during long runs.
"""
import argparse, json, math, pathlib, sys, time, wave, hashlib
import numpy as np, soundfile as sf, onnxruntime as ort
ROOT = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval')
BASE = pathlib.Path('/workspace/pv1_data') if pathlib.Path('/workspace/pv1_data/dataset_manifest.jsonl').is_file() \
    else pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1')
OUT = ROOT / 'gate_ab2'
CKPT = OUT / 'ckpt_g5v2'
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
import round15_gate_metrics2 as gm
import round15_g5v2 as g2

CV = '/workspace/rvc/onnx/contentvec_fp32.onnx'
RM = '/sdcard/models/胡桃/rmvpe.onnx'
GEN = '/workspace/rvc/onnx/hutao_generator_fp32.onnx'
REPS = ['fleurs_ru_ru_10015465823387918619', 'fleurs_cmn_hans_cn_10026684690566417990',
        'fleurs_cmn_hans_cn_10040380210557600780']
POLS = ['G0', 'G1', 'G2', 'G5a', 'G5b', 'G5c', 'X5']
import os
if os.environ.get('POLS'):
    POLS = os.environ['POLS'].split(',')


def load_wav(p):
    p = pathlib.Path(p)
    for c in [p, pathlib.Path('/workspace/pv1_data/audio') / str(p).split('/audio/')[1]
              if '/audio/' in str(p) else None]:
        if c is None:
            continue
        for _ in range(3):
            try:
                return gm.load(str(c))
            except Exception:
                time.sleep(3)
    data = open(str(p), 'rb').read()
    if data[:4] != b'RIFF':
        raise RuntimeError('unreadable wav ' + str(p))
    q = 12; fmt = None; raw = None
    while q + 8 <= len(data):
        tag = data[q:q + 4]; n = int.from_bytes(data[q + 4:q + 8], 'little')
        blob = data[q + 8:q + 8 + n]
        if tag == b'fmt ':
            fmt = blob
        if tag == b'data':
            raw = blob
        q += 8 + n + (n & 1)
    fmtid = int.from_bytes(fmt[0:2], 'little'); ch = int.from_bytes(fmt[2:4], 'little')
    sr = int.from_bytes(fmt[4:8], 'little')
    x = np.frombuffer(raw, '<f4') if fmtid == 3 else np.frombuffer(raw, '<i2').astype('float32') / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(1)
    if sr != 16000:
        from math import gcd
        import scipy.signal as sg
        gg = gcd(sr, 16000)
        x = sg.resample_poly(x, 16000 // gg, sr // gg)
    return x.astype('float32')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--chunk', type=int, default=4)
    ap.add_argument('--samples', type=int, default=24)
    ap.add_argument('--wavs', action='store_true')
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True); CKPT.mkdir(parents=True, exist_ok=True)
    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    sel = [r for i, r in enumerate(dev) if i % 5 == 0 or r['id'] in REPS][:max(args.samples, len(REPS))]
    if args.wavs:
        setv = ['X5'] if os.environ.get('TAG') == 'x5' else POLS
        reps = []
        cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
        for sid in REPS:
            r = next(q for q in rows if q['id'] == sid)
            x = load_wav(BASE / r['path'])
            for pol in setv:
                y, per, wall = g2.render_policy(x, cv, rm, gen, vad, pol)
                p = OUT / f'{pol}__{sid}.wav'
                sf.write(p, np.clip(y, -1, 1), 40000, subtype='PCM_16')
                rawb = open(str(p), 'rb').read()
                with wave.open(str(p)) as w:
                    reps.append({'sample_id': sid, 'policy': pol, 'path': str(p),
                                 'sha256': hashlib.sha256(rawb).hexdigest(),
                                 'format': [w.getframerate(), w.getnchannels(), w.getsampwidth(), w.getnframes()],
                                 'generator_calls': sum(1 for z in per if z['open']),
                                 'nonzero_pcm16': bool(any(w.readframes(w.getnframes())))})
                print('wav', pol, sid, flush=True)
        json.dump({'representatives': reps}, open(CKPT / 'reps.json', 'w'), ensure_ascii=False, indent=2)
        return
    tag = os.environ.get('TAG', '')
    def ck(rid):
        return CKPT / (f"x5_{rid}.json" if tag == 'x5' else f"{rid}.json")
    todo = [r for r in sel if not ck(r['id']).is_file()][:args.chunk]
    if not todo:
        print('done'); return
    cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
    for r in todo:
        x = load_wav(BASE / r['path'])
        vl = gm.vad20(x, vad)[0]
        items = []
        for pol in POLS:
            y, per, wall = g2.render_policy(x, cv, rm, gen, vad, pol)
            m = g2.score(x, y, per, vl, pol)
            m.update({'id': r['id'], 'language': r['language'], 'policy': pol,
                      'wall_s': round(wall, 2), 'n_blocks': len(per),
                      'per_block_s': round(wall / max(1, len(per)), 3)})
            items.append(m)
        json.dump({'id': r['id'], 'items': items, 'input_sha256': r['checksum']},
                  open(ck(r['id']), 'w'), ensure_ascii=False, indent=2)
        print('row', r['id'], flush=True)


if __name__ == '__main__':
    main()
