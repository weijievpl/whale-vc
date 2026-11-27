#!/usr/bin/env python3
"""Round15 cont-4 v2: G5 always-run generator with output-side attenuation,
plus G1 production-style gate rendered through the SAME renderer so the only
difference is the gate placement.

Key fix vs v1: silence must be judged on the *block INPUT energy before AGC*.
v1 fed the AGC-normalised audio into the generator and then tried to decide
speech from the same normalised signal, which made far-silence blocks look as
loud as speech (AGC gain up to 12x). Here:
  - generator input = AGC-normalised block (identical to production), so the
    model always sees a well-conditioned signal;
  - output gain curve = decided from the *raw* 16k block frames (20 ms RMS),
    plus optional Silero VAD;
  - gain is applied after the OLA, before gamma/EQ/limiter (G5 insertion point).
G1 here = same renderer, but the block is zeroed *before* the model (production
semantics), so G0/G1/G5 differ in exactly one dimension: where the gate acts.
"""
import json, math, pathlib, sys, time, wave
import numpy as np, soundfile as sf, onnxruntime as ort
ROOT = pathlib.Path('/sdcard/RVC_UI_Audit/round15_auto_eval')
BASE = pathlib.Path('/workspace/pv1_data')
OUT = ROOT / 'gate_ab2'
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/tools')
import round15_add_back as ab
import round15_gate_metrics2 as gm

SR = 16000; OSR = 40000; BLK = 10240; HOP = 8640; W = 64; FRAME = 400; XFO = 4000
# 20 ms control grid = FRAME samples at 40k. 10240/16000 = 0.64 s = 32 frames.
N20_IN = BLK // 320      # 32 frames of 20 ms inside one block


def sha(p):
    h = __import__('hashlib').sha256()
    with open(p, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


def sess(p, nt=6):
    o = ort.SessionOptions(); o.intra_op_num_threads = nt
    o.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED
    o.log_severity_level = 3
    return ort.InferenceSession(p, o, providers=['CPUExecutionProvider'])


# ---------------- activity decisions (input side, before AGC) ----------------
def raw_frames(b):
    """20 ms RMS of the *raw* block in the block's own coordinates."""
    e = np.asarray(b['energies20'], float)
    # blocks() already stores raw 20ms energies at FRAME=320 (16k). GM.blocks
    # uses FRAME=320 for energies20, so len == 32.
    return e


def decide_abs(bs, thr=0.030, hold=2):
    sp = False; left = 0; ans = []
    for b in bs:
        if b['rms'] < thr:
            if not sp or left <= 0:
                sp = False; left = 0; ans.append(False)
            else:
                left -= 1; ans.append(True)
        else:
            sp = True; left = hold; ans.append(True)
    return ans


def decide_relative(bs, metric='rms'):
    """Production Round13 adaptive gate, replicated on the same input."""
    noise = []; opened = False; rel = 0; ans = []
    for b in bs:
        v = b[metric]
        if not opened:
            noise.append(v); noise = noise[-4:]
        n = min(noise) if noise else 0.
        if not opened:
            opened = v > max(3 * n, .002); ans.append(opened); rel = 0
        elif v < 1.5 * n:
            if rel < 1:
                rel += 1; ans.append(True)
            else:
                opened = False; rel = 0; noise = (noise + [v])[-4:]; ans.append(False)
        else:
            rel = 0; ans.append(True)
    return ans


def energy_activity(bs, ratio=3.0, absfloor=0.002):
    """G5a: block-level p90-of-20ms vs the block's own quiet floor."""
    out = []
    for b in bs:
        e = raw_frames(b)
        base = max(float(np.median(e[5:27])), 1e-9)
        out.append(bool(b['p90_20ms'] > absfloor and (float(e.max()) / base) > ratio))
    return out


def voiced_frames(b, kinds_i, use_vad, vl):
    """Per-20ms voice flags inside block i (32 frames) from raw frame energy,
    widened to VAD when requested."""
    e = raw_frames(b)
    base = max(float(np.percentile(e, 20)), 1e-6)
    flags = (e > max(2.0 * base, 0.002)).astype(float)
    if use_vad:
        s = b['start']
        n = len(vl)
        for j in range(N20_IN):
            c = (s + j * 320) // 320
            if 0 <= c < n and vl[c]:
                flags[j] = 1.0
    if kinds_i:
        # never invent voice in a block classified silent
        pass
    return flags


def gain_curve(flags20, atk=0.010, rel=0.150, floor_db=-40.0):
    """One-pole attack/release over the 20 ms control grid, then upsample to 40k."""
    n = len(flags20)
    ctrl = np.asarray(flags20, float)
    a = 1 - math.exp(-0.020 / atk)
    r = 1 - math.exp(-0.020 / rel)
    y = np.empty(n); cur = ctrl[0] if n else 0.
    for i, v in enumerate(ctrl):
        c = a if v > cur else r
        cur = cur + (v - cur) * c
        y[i] = cur
    fl = 10 ** (floor_db / 20.)
    g = fl + (1 - fl) * y
    n40 = n * FRAME
    t = np.arange(n40) / OSR
    return np.interp(t, np.arange(n) * 0.020, g)[:n40]


# ---------------- one renderer for G0/G1/G2/G5 ------------------------------
def render_policy(x, cv, rm, gen, vad_sess, policy):
    """policy in {G0,G1,G2,G5a,G5b,G5c}. Returns (y, per_block, wall_s)."""
    bs = gm.blocks(x)
    vl, vp = gm.vad20(x, vad_sess)
    if policy == 'G0':
        openk = decide_abs(bs, 0.030, 2)
    elif policy == 'G1':
        openk = decide_relative(bs, 'rms')
    elif policy == 'G2':
        openk = [True] * len(bs)
    elif policy == 'G5a':
        openk = [True] * len(bs)
    elif policy == 'G5b':
        openk = [True] * len(bs)
    elif policy == 'G5c':
        openk = [True] * len(bs)
    elif policy == 'X5':
        openk = [True] * len(bs)
    elif policy == 'X6':
        # X6 = X5 (always run) + production's own AGC input-normalisation
        # path (I deleted it in the base renderer, so X6 re-adds it disabled
        # via flag; see agc_in in render loop).
        openk = [True] * len(bs)
    elif policy == 'X5':
        # X5: no pre-model gate; output gain decided from the production
        # adaptive (relative-noise) gate, which only ever closes on real
        # silence because it never sees spoken blocks while open.
        openk = [True] * len(bs)
    elif policy == 'X5F':
        openk = [True] * len(bs)
    elif policy.startswith('OFF'):
        # 【C2 官方式门】模型始终运行；输入级 10ms 帧置零在 render 循环内做
        openk = [True] * len(bs)
    else:
        raise ValueError(policy)

    g5 = policy.startswith('G5')
    g5c = policy in ('X5', 'X6', 'X5F')
    # X6 uses the real production AGC rule: update the long-term level
    # baseline only on blocks above VOICE_LO, then normalise to 0.12.
    agc_prod = policy == 'X6'
    VOICE_LO_X6 = 0.010
    if g5c:
        sil = decide_relative(bs, 'rms')
    ntot = int(round(len(x) / SR * OSR)) + W * FRAME + XFO
    acc = np.zeros(ntot, np.float32); ws = np.zeros(ntot, np.float32)
    lvl = None; per = []; calls = 0; flags_by_block = []
    t0 = time.time()
    for i, (b, k) in enumerate(zip(bs, openk)):
        s = b['start']; raw = x[s:s + BLK]; real = len(raw)
        raw = np.pad(raw, (0, BLK - real)) if real < BLK else raw
        out = np.zeros(W * FRAME, np.float32)
        r = b['rms']
        # 【C2 官方式门】10ms 帧输入置零（AGC 前），模型始终运行。
        # 语义来自官方 realtime_gui（mobile-rvc rt_pipeline.py:430-437 /
        # rvc_engine.cpp:600-601）：帧 RMS(dB) < threshold → 该帧输入置零，
        # 不跳过推理。OFF45/OFF50/OFF55/OFF60 = 阈值 -45/-50/-55/-60 dBFS。
        official = policy.startswith('OFF')
        if official:
            fr = SR // 100          # 160 样本 = 10ms
            nf10 = (real + fr - 1) // fr
            db = [20 * math.log10(max(float(np.sqrt(np.mean(raw[j*fr:(j+1)*fr] ** 2))), 1e-5))
                  for j in range(nf10)]
            thr_db = -float(policy[3:])   # OFF45 → -45 dBFS（修复：原误写成 +45）
            raw2 = raw.copy()
            for j in range(nf10):
                if db[j] < thr_db:
                    raw2[j * fr:(j + 1) * fr] = 0
            raw = raw2
            k = True                # 模型始终运行
        # AGC state identical to production: it only updates on voiced blocks.
        lvl = max(r, .02) if lvl is None else lvl
        if agc_prod:
            if r > VOICE_LO_X6:
                lvl = .92 * lvl + .08 * r
        elif r > 0.01:
            lvl = .92 * lvl + .08 * r
        z = np.clip(raw * float(np.clip(.12 / max(lvl, 1e-4), .5, 12.)), -.98, .98)
        aft = float(np.sqrt(np.mean(z * z))); lim = .12 * .45
        if 0 < aft < lim:
            z = z * (aft / lim)
        if not g5 and not k:
            # G0/G1: pre-model gate -> zero output block, no model calls.
            per.append({'start': s, 'open': False, 'rms': r})
            flags_by_block.append(np.zeros(N20_IN))
            pos = int(round(s / SR * OSR))
            ws[pos:pos + W * FRAME] += 1.0
            continue
        p = ab.feat(z, cv)
        p = np.pad(p, ((0, max(0, W - len(p))), (0, 0)), mode='edge')[:W]
        f = ab.f0(z, rm)
        f = np.pad(f, (0, max(0, W - len(f))), mode='edge')[:W] * 2
        calls += 1
        out = gen.run(None, {
            'phone': p[None], 'phone_lengths': np.array([W], np.int64),
            'pitch': ab.coarse(f)[None], 'nsff0': f[None].astype('float32'),
            'sid': np.array([0], np.int64),
            'noise': np.random.default_rng(20251121 + s).standard_normal((1, 192, W)).astype('float32')
        })[0].reshape(-1)
        out = ab.rms_envelope(out, z)
        if real < BLK:
            out = out[:max(1, int(round(real / BLK * len(out))))]
        pos = int(round(s / SR * OSR))
        w = np.ones(len(out), np.float32)
        ramp = .5 * (1 - np.cos(np.pi * np.arange(min(XFO, len(out))) / XFO))
        if s > 0:
            w[:len(ramp)] = ramp
        if s + HOP < len(x):
            w[-len(ramp):] = ramp[::-1]
        acc[pos:pos + len(out)] += out * w
        ws[pos:pos + len(out)] += w
        per.append({'start': s, 'open': bool(k), 'rms': r})
        if g5c:
            if agc_prod:
                flags_by_block.append(np.ones(N20_IN) if sil[i] else np.zeros(N20_IN))
            else:
                flags_by_block.append(np.ones(N20_IN) if sil[i] else np.zeros(N20_IN))
        elif g5:
            use_vad = policy in ('G5b', 'G5c')
            flags_by_block.append(voiced_frames(b, k, use_vad, vl))
        else:
            flags_by_block.append(np.ones(N20_IN))
    n = int(round(len(x) / SR * OSR))
    y = acc[:n] / np.maximum(ws[:n], 1e-6)
    if g5 or g5c:
        flags20 = []
        for i, fl in enumerate(flags_by_block):
            # a block's 32 frames map onto the 20 ms grid at HOP stride; for the
            # first block all frames are new, later blocks advance by 27 frames
            flags20.append(fl)
        # build the absolute grid from block geometry (max coverage wins)
        grid = np.zeros(int(math.ceil(len(x) / 320)))
        for b, fl in zip(bs, flags_by_block):
            a0 = int(b['start'] // 320)
            for j, v in enumerate(fl):
                idx = a0 + j
                if 0 <= idx < len(grid):
                    grid[idx] = max(grid[idx], float(v))
        if policy == 'X5F':
            pass  # 增益在后处理之后应用（见函数尾部）
        else:
            g = gain_curve(grid)
            y = y * np.pad(g, (0, max(0, len(y) - len(g))))[:len(y)]
    if policy == 'X5F':
        # 【D4 迭代1】后处理先做，增益最后做：post-leak 实测把数字静音再注入
        # 10-28dB，先后处理后增益才能真正压住远场残留。
        gpost = gain_curve(grid)
        y = ab.limiter(ab.eq_fix.eq_oneshot(ab.p9_gamma.piecewise_gamma_oneshot(y)))
        y = y * np.pad(gpost, (0, max(0, len(y) - len(gpost))))[:len(y)]
    else:
        y = ab.limiter(ab.eq_fix.eq_oneshot(ab.p9_gamma.piecewise_gamma_oneshot(y)))
    return y, per, time.time() - t0


# ---------------- metrics ---------------------------------------------------
def score(x, y, per, vl, label):
    n = int(len(y) // FRAME)
    out_e = np.array([float(np.sqrt(np.mean(y[i * FRAME:(i + 1) * FRAME] ** 2) + 1e-12)) for i in range(n)])
    nf = min(n, len(vl))
    voice = vl[:nf]; far = gm.far_from_speech(vl)[:nf]
    voice_out = float(np.percentile(out_e[:nf][voice], 50)) if voice.any() else 0.
    noise_out = float(np.percentile(out_e[:nf][far], 50)) if far.any() else None
    vdb = 20 * math.log10(max(voice_out, 1e-12))
    rel = 20 * math.log10(max(noise_out, 1e-12) / max(voice_out, 1e-12)) if noise_out is not None else None
    # gate coverage of VAD voice frames
    gate = np.zeros(len(vl), bool)
    for b, p in zip(gm.blocks(x), per):
        if p['open']:
            gate[b['start'] // 320:int(math.ceil(b['end'] / 320))] = True
    ret = float((gate & vl).sum() / max(1, vl.sum()))
    farpass = float((gate & far).sum() / max(1, far.sum()))
    # run structure inside speech
    runs = 0; gap_s = 0.0; i = 0
    while i < len(vl):
        if not vl[i]:
            i += 1; continue
        a0 = i
        while i < len(vl) and vl[i]:
            i += 1
        seg = gate[a0:i]
        if seg[0]:
            k = 0
            while k < len(seg):
                if not seg[k]:
                    k2 = k
                    while k2 < len(seg) and not seg[k2]:
                        k2 += 1
                    runs += 1; gap_s += (k2 - k) * 0.020
                    k = k2
                else:
                    k += 1
    # attack completeness / tail retention measured in the *output* (post-gain)
    atk = []; tail = []
    i = 0
    while i < len(vl):
        if not vl[i]:
            i += 1; continue
        a0 = i
        while i < len(vl) and vl[i]:
            i += 1
        b0 = i
        rin = float(np.sqrt(np.mean(x[a0 * 320:min(len(x), (a0 + 5) * 320)] ** 2) + 1e-12))
        rout = float(np.sqrt(np.mean(y[a0 * FRAME:min(len(y), (a0 + 5) * FRAME)] ** 2) + 1e-12))
        if rin > 1e-6:
            atk.append(20 * math.log10(max(rout, 1e-9) / rin))
        t0 = max(a0, b0 - 10); t1 = b0
        if t1 > t0:
            rin2 = float(np.sqrt(np.mean(x[t0 * 320:min(len(x), t1 * 320)] ** 2) + 1e-12))
            rout2 = float(np.sqrt(np.mean(y[t0 * FRAME:min(len(y), t1 * FRAME)] ** 2) + 1e-12))
            if rin2 > 1e-6:
                tail.append(20 * math.log10(max(rout2, 1e-9) / rin2))
    # post-gain gated pass rate: a far-silence frame counts as "passed" only
    # if the output retains >= 1% (-40 dB) of the voice output level.
    gate_out = np.zeros(nf, bool)
    m = int(math.ceil(len(x) / 320))
    gate_in = np.zeros(m, bool)
    for b, p in zip(gm.blocks(x), per):
        if p['open']:
            gate_in[b['start'] // 320:int(math.ceil(b['end'] / 320))] = True
    if far.any():
        gpi = gate_in[:len(far)][far].mean() if far.any() else None
        gpo = float((out_e[:nf][far] > 0.01 * max(voice_out, 1e-12)).mean())
    else:
        gpi = None; gpo = None
    return {'label': label, 'voice_out_median_rms': voice_out,
            'far_out_median_rms': noise_out, 'far_silence_rel_voice_db': rel,
            'far_in_gate_pass_rate': gpi, 'far_audible_pass_rate': gpo,
            'voice_audible_rate': float((out_e[:nf][voice] > 0.01 * max(voice_out, 1e-12)).mean()) if voice.any() else None,
            'attack100_db_mean': float(np.mean([v for v in atk if np.isfinite(v)])) if atk else None,
            'tail200_db_mean': float(np.mean([v for v in tail if np.isfinite(v)])) if tail else None,
            'voice_frame_retention': ret, 'far_pass_vad_rate': farpass,
            'in_speech_gap_runs': runs, 'in_speech_gap_s': gap_s,
            'n_voice_runs': len(atk),
            'generator_calls': sum(1 for p in per if p['open']),
            'output_all_zero': bool(not np.any(np.abs(y) > 1e-7))}
