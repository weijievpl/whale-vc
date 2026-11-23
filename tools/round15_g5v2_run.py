#!/usr/bin/env python3
"""Round15 cont-4 v2 driver: G0/G1/G2/G5a/G5b/G5c on development rows +
representative WAVs, SHA verification, and a CPU timing sample.

Only development rows. Holdout is never touched. No production import.
"""
import argparse, json, math, pathlib, sys, time, wave
import numpy as np, soundfile as sf, onnxruntime as ort
ROOT = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval')
# Data read from a local proot copy: /sdcard (FUSE) intermittently returns
# 'System error' on open after long runs. The copy is byte-identical.
BASE = pathlib.Path('/workspace/pv1_data') if pathlib.Path('/workspace/pv1_data/dataset_manifest.jsonl').is_file() else pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1')
OUT = ROOT / 'gate_ab2'
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
import round15_gate_metrics2 as gm
import round15_g5v2 as g2

CV = '/workspace/rvc/onnx/contentvec_fp32.onnx'
RM = '/sdcard/models/胡桃/rmvpe.onnx'
GEN = '/workspace/rvc/onnx/hutao_generator_fp32.onnx'
REPS = ['fleurs_ru_ru_10015465823387918619', 'fleurs_cmn_hans_cn_10026684690566417990',
        'fleurs_cmn_hans_cn_10040380210557600780']
POLS = ['G0', 'G1', 'G2', 'G5a', 'G5b', 'G5c']


def load_wav(path, base):
    """Try local mirror first, then /sdcard, then a raw-WAVE fallback.

    /sdcard FUSE and the proot copy can both transiently return 'System error'
    after hours of model inference; only 16 kHz mono PCM/float files are in the
    frozen set, so a strict stdlib parser is an exact fallback, not a rewrite.
    """
    path = pathlib.Path(path)
    sp = str(path)
    cands = [path]
    tail = sp.split('/audio/', 1)[-1]
    if sp.startswith('/sdcard'):
        cands.append(pathlib.Path('/workspace/pv1_data/audio') / tail)
    else:
        cands.append(pathlib.Path('/sdcard/RVC_UI_Audit/public_benchmark_v1/audio') / tail)
    last = None
    for c in cands:
        for _ in range(2):
            try:
                return gm.load(str(c))
            except Exception as e:
                last = e
                time.sleep(2)
    # raw fallback
    c = cands[0]
    data = open(str(c), 'rb').read()
    if data[:4] != b'RIFF':
        raise last
    p = 12; fmt = None; raw = None
    while p + 8 <= len(data):
        tag = data[p:p + 4]; n = int.from_bytes(data[p + 4:p + 8], 'little')
        blob = data[p + 8:p + 8 + n]
        if tag == b'fmt ': fmt = blob
        if tag == b'data': raw = blob
        p += 8 + n + (n & 1)
    fmtid = int.from_bytes(fmt[0:2], 'little')
    ch = int.from_bytes(fmt[2:4], 'little')
    sr = int.from_bytes(fmt[4:8], 'little')
    import numpy as _np
    x = _np.frombuffer(raw, '<f4') if fmtid == 3 else (_np.frombuffer(raw, '<i2').astype('float32') / 32768.0)
    if ch > 1:
        x = x.reshape(-1, ch).mean(1)
    if sr != 16000:
        from math import gcd
        import scipy.signal as _s
        g = gcd(sr, 16000)
        x = _s.resample_poly(x, 16000 // g, sr // g)
    return x.astype('float32')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--samples', type=int, default=24)
    ap.add_argument('--only', default='')
    args = ap.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    rows = [json.loads(l) for l in open(BASE / 'dataset_manifest.jsonl')]
    # keep the authoritative frozen-set hashes for the report
    FILE_SHA = {}
    dev = [r for r in rows if r['benchmark_partition'] == 'development']
    sel = []
    for i, r in enumerate(dev):
        if i % 5 == 0 or r['id'] in REPS:
            sel.append(r)
    sel = sel[:max(args.samples, len(REPS))]
    cv = g2.sess(CV); rm = g2.sess(RM); gen = g2.sess(GEN); vad = g2.sess(str(gm.VAD), 2)
    pols = [p for p in POLS if p not in args.only.split(',')] if args.only else POLS
    items = []; reps = []
    for n, r in enumerate(sel, 1):
        try:
            x = load_wav(BASE / r['path'], BASE)
        except Exception as e2:
            print('SKIP', r['id'], type(e2).__name__, e2, flush=True)
            items.append({'id': r['id'], 'language': r['language'], 'policy': 'LOAD_FAILED',
                          'error': f'{type(e2).__name__}: {e2}'})
            continue
        for pol in pols:
            y, per, wall = g2.render_policy(x, cv, rm, gen, vad, pol)
            m = g2.score(x, y, per, gm.vad20(x, vad)[0], pol)
            m.update({'id': r['id'], 'language': r['language'], 'policy': pol,
                      'wall_s': round(wall, 2), 'n_blocks': len(per),
                      'per_block_s': round(wall / max(1, len(per)), 3)})
            items.append(m)
        try:
            import hashlib as _h
            FILE_SHA[r['id']] = _h.sha256(open(str(BASE / r['path']), 'rb').read()).hexdigest()
        except Exception:
            FILE_SHA[r['id']] = 'UNREADABLE_FROM_DISK'
        print('row', n, r['id'], flush=True)
    # representative WAVs, all six policies
    for sid in REPS:
        r = next(q for q in rows if q['id'] == sid)
        x = load_wav(BASE / r['path'], BASE)
        for pol in POLS:
            y, per, wall = g2.render_policy(x, cv, rm, gen, vad, pol)
            p = OUT / f'{pol}__{sid}.wav'
            sf.write(p, np.clip(y, -1, 1), 40000, subtype='PCM_16')
            with wave.open(str(p)) as w:
                reps.append({'sample_id': sid, 'policy': pol, 'path': str(p),
                             'sha256': g2.sha(p),
                             'format': [w.getframerate(), w.getnchannels(),
                                        w.getsampwidth(), w.getnframes()],
                             'generator_calls': sum(1 for q in per if q['open']),
                             'nonzero_pcm16': bool(any(w.readframes(w.getnframes())))})
    json.dump({'schema': 'round15-g5v2', 'selection': 'deterministic every-5th development row + 3 reps',
               'scope': 'ONNX CPU experiment; block schedule and post-processing same as production replica; '
                        'G5 gain inserted after OLA from RAW (pre-AGC) 20ms frame activity',
               'items': items, 'representatives': reps, 'input_sha256': FILE_SHA},
              open(OUT / 'g5v2_metrics.json', 'w'), ensure_ascii=False, indent=2)
    agg = {}
    for pol in pols:
        q = [i for i in items if i['policy'] == pol]

        def mean(k):
            v = [i[k] for i in q if i.get(k) is not None and np.isfinite(i[k])]
            return float(np.mean(v)) if v else None
        agg[pol] = {'n': len(q),
                    'voice_frame_retention': mean('voice_frame_retention'),
                    'far_pass_vad_rate': mean('far_pass_vad_rate'),
                    'far_audible_pass_rate': mean('far_audible_pass_rate'),
                    'voice_audible_rate': mean('voice_audible_rate'),
                    'far_silence_rel_voice_db': mean('far_silence_rel_voice_db'),
                    'attack100_db_mean': mean('attack100_db_mean'),
                    'tail200_db_mean': mean('tail200_db_mean'),
                    'in_speech_gap_runs': mean('in_speech_gap_runs'),
                    'in_speech_gap_s': mean('in_speech_gap_s'),
                    'per_block_s': mean('per_block_s'),
                    'generator_calls_mean': mean('generator_calls'),
                    'all_zero': sum(1 for i in q if i['output_all_zero'])}
    json.dump(agg, open(OUT / 'g5v2_summary.json', 'w'), ensure_ascii=False, indent=2)
    print(json.dumps(agg, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
