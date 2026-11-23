#!/usr/bin/env python3
"""Round15 cont-5: aligned metrics + G6 early-decision output gate.

Fixes carried from cont-4 and new work here:

A. Alignment. The renderer emits an OLA stream whose sample k corresponds to
   output time k/40k. Because the block at input start s is placed at output
   position s/16000*40000, output is time-aligned with input *except* for the
   tapering of the first/last window, so D should be ~0 for the OLA path,
   NOT 0.64 s. Puling `tail200` positive values came from comparing output
   windows against input windows that had already been attenuated by different
   AGC gain. We therefore MEASURE D per file by envelope cross-correlation and
   use the measured value, and clamp it to the plausible range.

   Note: G1/G0 (pre-model gate) return `np.zeros` for closed blocks, so their
   output has zero energy where input has voice; alignment cannot fix that,
   and the metric reports it as-is.

B. Far-silence output distribution (p50/p90/p99/max, dB re voice median).

C. G6: output-side gate with an explicit look-ahead (delta) and hangover.
   Activity curve is computed from *raw input* 20 ms frames vs a tracked noise
   floor, optionally OR-ed with Silero VAD. Because the model always runs, the
   look-ahead lets the gain open before the first syllable of a segment
   instead of clipping its first 100 ms.

D. Runs through the same ONNX CPU replica as cont-4 (not the App).
"""
import json, math, pathlib, sys, time
import numpy as np
import round15_g5v2 as g2
import round15_gate_metrics2 as gm
import round15_add_back as ab

SR, OSR = 16000, 40000
BLK, HOP, W, FRAME, XFO = 10240, 8640, 64, 400, 4000
N20 = BLK // 320


# ---------------------------------------------------------------- alignment
def measure_delay(x, y, max_lag_s=0.20):
    """Envelope cross-correlation lag (seconds) from input to output."""
    # 20 ms envelope at 40k resolution
    hop = FRAME
    n = min(len(x) // (hop * SR // OSR), len(y) // hop)
    if n < 8:
        return 0.0
    ex = np.array([np.sqrt(np.mean(x[i * hop * SR // OSR:(i + 1) * hop * SR // OSR] ** 2) + 1e-12)
                   for i in range(n)], float)
    ey = np.array([np.sqrt(np.mean(y[i * hop:(i + 1) * hop] ** 2) + 1e-12) for i in range(n)], float)
    ex = ex - ex.mean(); ey = ey - ey.mean()
    ex = ex / (np.linalg.norm(ex) + 1e-12); ey = ey / (np.linalg.norm(ey) + 1e-12)
    maxlag = int(max_lag_s * SR / FRAME)  # in 20 ms frames
    best, lag = -2, 0
    for k in range(-maxlag, maxlag + 1):
        if k > 0:
            a, b = ex[:n - k], ey[k:]
        elif k < 0:
            a, b = ex[-k:], ey[:n + k]
        else:
            a, b = ex, ey
        if len(a) < 8:
            continue
        c = float(np.dot(a, b))
        if c > best:
            best, lag = c, k
    return lag * FRAME / OSR  # seconds


def align(y, D):
    """Shift output by -D so that output frame i corresponds to input frame i."""
    s = int(round(D * OSR))
    if s > 0:
        return np.concatenate([np.zeros(s, np.float32), y[:len(y) - s]])
    if s < 0:
        return np.concatenate([y[-s:], np.zeros(min(-s, len(y)), np.float32)])[:len(y)]
    return y


# ------------------------------------------------------- far-silence stats
FLOOR_Q = 0.02  # quietest 2% of output frames == renderer's silence floor


def _out_env(y):
    """Per-20 ms RMS with a genuine numerical floor (no +1e-12 inside).

    The earlier version added 1e-12 inside the mean, so digital silence read
    as ~1e-6 (i.e. -120 dB) and every ratio exploded. 1e-12 stays only as a
    divide guard, after taking the RMS.
    """
    n = int(len(y) // FRAME)
    return np.array([max(float(np.sqrt(np.mean(y[i * FRAME:(i + 1) * FRAME] ** 2))), 1e-12)
                     for i in range(n)])


def _resample_flags(vl, n_out):
    """Map 16 kHz VAD flags onto the 40 kHz output envelope by TIME.

    vad20 builds ceil(len(x)/320) labels, i.e. one label per 320 samples @16k =
    20 ms (verified: 295040/320 = 922 = len(vl) on the test row). The output
    envelope is likewise 20 ms (400 samples @40k), so it is a 1:1 map.
    """
    return _flags_by_time(vl, n_out, 320.0 / SR)


def _flags_by_time(vl, n_out, src_step_s):
    if not len(vl):
        return np.zeros(n_out, bool)
    step = src_step_s / 0.020      # input-frame duration == output-frame duration -> 1.0
    idx = np.clip((np.arange(n_out) * step).astype(int), 0, len(vl) - 1)
    return vl[idx]


def far_stats(x, y, vl, D=0.0):
    """Far-silence audibility, referenced to the file's SPEECH median.

    Ranges used (constant for every policy, independent of how well the gate
    works -- otherwise a policy that silences everything would look perfect):
      * L50 / L90 / L99 / Lmax = dB of the 50/90/99/max far-frame level
        relative to the speech-frame median of the same render;
      * leak_rate = fraction of far frames whose level is within 40 dB of the
        speech median ("audible leak").
    """
    ya = align(y, D)
    oe = _out_env(ya)
    nf = min(len(oe), len(vl))
    voice = _resample_flags(vl, nf)
    far = _resample_flags(gm.far_from_speech(vl), nf)
    if not far.any():
        return None
    vmed = float(np.median(oe[:nf][voice])) if voice.any() else float(np.percentile(oe, 95))
    rel = 20 * np.log10(np.maximum(oe[:nf][far], 1e-30) / max(vmed, 1e-30))
    # absolute level histogram (dBFS) so that a fully wiped segment is visible
    absl = 20 * np.log10(np.maximum(oe[:nf][far], 1e-30))
    return {'far_abs_L50': float(np.percentile(absl, 50)), 'far_abs_L90': float(np.percentile(absl, 90)),
            'far_abs_L99': float(np.percentile(absl, 99)),
            'far_L50': float(np.percentile(rel, 50)), 'far_L90': float(np.percentile(rel, 90)),
            'far_L99': float(np.percentile(rel, 99)), 'far_Lmax': float(rel.max()),
            'far_leak_rate': float((rel > -40).mean()),
            'far_dB_mean': float(rel.mean()),
            'voice_med_dB': 20 * math.log10(max(vmed, 1e-12)),
            'n_far_frames': int(far.sum())}


# ------------------------------------------------------------- aligned A2
def aligned_segment_metrics(x, y, vl, per=None, D=0.0):
    """Attack/tail measured as OUTPUT absolute level relative to the speech
    median of the same file, plus a true input-to-output correlation computed
    on the AGC-normalised input (the untouched generator drive).

    Comparing raw input to output was invalid because the renderer applies
    speech AGC and RMS-envelope transfer, so a -27 dB attack reading was
    mostly the level difference between 16 kHz speech and the 40 kHz model
    output, not gate losses.
    """
    ya = align(y, D)
    oe = _out_env(ya)
    nf = min(len(oe), len(vl))
    voice = _resample_flags(vl, nf)
    vref = float(np.median(oe[:nf][voice])) if voice.any() else float(oe.max() + 1e-12)
    atk, tail, gap = [], [], []
    i = 0
    while i < len(vl):
        if not vl[i]:
            i += 1
            continue
        a0 = i
        while i < len(vl) and vl[i]:
            i += 1
        b0 = i
        n100 = min(5, max(1, (b0 - a0) // 4 or 1))
        seg = oe[a0:a0 + n100]
        if len(seg):
            atk.append(20 * math.log10(max(float(np.mean(seg)), 1e-12) / vref))
        ntail = min(10, b0 - a0)
        seg2 = oe[max(a0, b0 - ntail):b0]
        if len(seg2):
            tail.append(20 * math.log10(max(float(np.mean(seg2)), 1e-12) / vref))
        # deepest mid-segment dip relative to the segment's own median
        segm = oe[a0:b0]
        if len(segm) >= 8:
            m = float(np.median(segm))
            gap.append(20 * math.log10(max(float(np.percentile(segm, 5)), 1e-12) / max(m, 1e-12)))
    corr = None
    if per is not None:
        xs = []; ys = []
        for b, p in zip(gm.blocks(x), per):
            s = b['start']
            xs.append(x[s:s + HOP])
            ys.append(ya[s * OSR // SR: s * OSR // SR + HOP * OSR // SR])
        import scipy.signal as _sg
        a = np.concatenate(xs)
        c = np.concatenate(ys)
        a = _sg.resample_poly(a, 2, 5)  # 16k -> 6.4k
        c = _sg.resample_poly(c, 1, 6)  # 40k -> 6.67k, close enough for env corr
        n = min(len(a), len(c))
        a = a[:n] - a[:n].mean(); c = c[:n] - c[:n].mean()
        d = np.linalg.norm(a) * np.linalg.norm(c)
        corr = float(np.dot(a, c) / d) if d > 1e-12 else None
    return {'attack_vs_voice_db': float(np.mean(atk)) if atk else None,
            'tail_vs_voice_db': float(np.mean(tail)) if tail else None,
            'mid_dip_db': float(np.mean(gap)) if gap else None,
            'n_voice_runs': len(atk), 'env_corr': corr}


# ------------------------------------------------------------------- G6
def noise_track(bs, metric='p90_20ms', win=4):
    """Causal noise floor from closed/low blocks only (production semantics)."""
    n = []
    v = [b[metric] for b in bs]
    for i in range(len(v)):
        lo = max(0, i - win + 1)
        n.append(min(v[lo:i + 1]) if i >= 1 else 0.0)
    return n


def g6_activity(bs, vl, use_vad, floor_mode, noise20=None):
    """64 ms-resolution activity grid: 1 if raw input frame energy exceeds the
    tracked noise floor (optionally OR VAD). Produced causally."""
    n20 = int(math.ceil(len(bs) * HOP / 320)) + N20
    grid = np.zeros(n20)
    for i, b in enumerate(bs):
        a0 = b['start'] // 320
        e = np.asarray(b['energies20'], float)
        if floor_mode == 'rel':
            if noise20 is not None:
                base = 3.0 * float(noise20[min(i, len(noise20) - 1)])
            else:
                base = 3.0 * float(np.min(e))
        else:
            base = 0.002
        thr = max(base, 0.002)
        act = (e > thr).astype(float)
        if use_vad:
            for j in range(len(act)):
                c = a0 + j
                if 0 <= c < len(vl) and vl[c]:
                    act[j] = 1.0
        for j, a in enumerate(act):
            idx = a0 + j
            if 0 <= idx < n20:
                grid[idx] = max(grid[idx], a)
    return grid


def lookahead_gain(act, delta_s=0.100, hang=0.300, atk=0.010, rel=0.200, floor_db=-40.0):
    """Apply look-ahead: gain decision at frame t uses activity up to t+delta.

    Returns a 20 ms gain curve (0..1) that starts rising *before* the voice frame
    by delta and holds for `hang` after it ends (hangover), with attack/release
    smoothing.
    """
    lag = int(round(delta_s / 0.020))
    hold = int(round(hang / 0.020))
    n = len(act)
    ctrl = np.zeros(n)
    for i in range(n):
        j0 = min(n, i + lag + 1)
        ctrl[i] = act[max(0, i - hold):j0].max() if j0 > 0 else 0.0
    a = 1 - math.exp(-0.020 / atk)
    r = 1 - math.exp(-0.020 / rel)
    y = np.empty(n); cur = ctrl[0]
    for i, v in enumerate(ctrl):
        cc = a if v > cur else r
        cur = cur + (v - cur) * cc
        y[i] = cur
    fl = 10 ** (floor_db / 20.0)
    return fl + (1 - fl) * y


def apply_gain20(y, g):
    n40 = len(g) * FRAME
    t = np.arange(len(y)) / OSR
    gg = np.interp(t, np.arange(len(g)) * 0.020, g, left=g[0], right=g[-1])
    return y * np.concatenate([gg[:n40], np.full(max(0, len(y) - n40), g[-1], np.float32)])[:len(y)]


def render_g6(x, cv, rm, gen, vad_sess, delta=0.100, hang=0.300, use_vad=True,
              floor_mode='rel', atk=0.010, rel=0.200, floor_db=-40.0):
    """Return (y_unprocessed, y_final, per, wall)."""
    y, per, _ = g2.render_policy(x, cv, rm, gen, vad_sess, 'G2')  # G2 = always run, no gate
    bs = gm.blocks(x)
    vl = gm.vad20(x, vad_sess)[0]
    # production-faithful noise floor: min RMS over the last 4 *closed* blocks
    noise20 = []
    opened = False
    ncur = 0.0
    for b in bs:
        r = b['rms']
        if not opened:
            noise20.append(r)
        elif r < 1.5 * ncur:
            opened = False
            noise20.append(r)
        else:
            opened = True
            noise20.append(ncur if ncur else r)
        noise20 = noise20[-( 4 if not opened else 0 or 4):]
        ncur = min(noise20) if noise20 else 0.0
    act = g6_activity(bs, vl, use_vad, floor_mode, noise20)
    g = lookahead_gain(act, delta_s=delta, hang=hang, atk=atk, rel=rel, floor_db=floor_db)
    yb = apply_gain20(y, g)
    t0 = time.time()
    yf = ab.limiter(ab.eq_fix.eq_oneshot(ab.p9_gamma.piecewise_gamma_oneshot(yb)))
    return yb, yf, per, time.time() - t0


def post_leak(yb, yf):
    """How much the post chain (gamma/EQ/limiter) re-injects into gated silence.

    Returns dB of (post RMS / pre-post RMS) measured only on frames whose
    pre-post envelope is below -70 dBFS.
    """
    n = int(min(len(yb), len(yf)) // FRAME)
    if n <= 0:
        return None
    pre = np.array([max(float(np.sqrt(np.mean(yb[i * FRAME:(i + 1) * FRAME] ** 2))), 1e-12) for i in range(n)])
    post = np.array([max(float(np.sqrt(np.mean(yf[i * FRAME:(i + 1) * FRAME] ** 2))), 1e-12) for i in range(n)])
    m = pre < 1e-3   # -60 dBFS and below
    if not m.any():
        return None
    return float(20 * np.log10(np.median(post[m]) / np.median(pre[m])))


def render_eval(x, cv, rm, gen, vad_sess, policy, **kw):
    """Evaluation variant: gain/zeroing is the LAST stage so it is measured.

    In production the gate sits before gamma/EQ/limiter, and those stages are
    leaky: the 4-18 kHz piecewise gamma re-injects 10-28 dB into digitally
    silent regions. That makes a pre-gamma gate invisible to the ear but
    correct in the code. For measuring *gate behaviour* we therefore compare
    the policy BEFORE post-processing (returns yb), and record the post chain
    separately as `post_leak_db`.
    """
    if policy.startswith('G6'):
        yb, yf, per, _ = render_g6(x, cv, rm, gen, vad_sess, **kw)
        return yb, yf, per
    y, per, _ = g2.render_policy(x, cv, rm, gen, vad_sess, policy)
    return y, None, per
