#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""离线全链路音频验证台（v0.3.7）

目的：用**真实模型**跑一遍 contentvec → generator，把输出落成 wav。
这是唯一能证明"引擎真的在输出人声"的方式 —— 之前所有验证都只是
"代码没崩"，证明不了声音对不对。

与真机的差异（明确列出，不含糊）：
  · ContentVec：真机走 QNN HTP ctx（定长 10240/20480），这里走 ORT 动态 shape
    → 特征本身同构（ctx 就是从同一个 onnx 编的），差别在帧数与精度
  · f0：真机走 rmvpe HTP；这里没有独立 ONNX，用自相关法提取
    → 音高轮廓会有少量差异，但足以判断"音高对不对、有没有跑调"
  · generator：同一份 onnx（真机是 fromhar ctx），输入 7 个张量对齐

输出：
  out_<name>.wav      —— 直听
  metrics.json        —— 客观指标（基频、谱质心、能量、静音段）

用法:
  python3 tools/offline_chain.py [输入wav] [--out 输出目录]
"""
import argparse
import json
import os
import sys
import wave

import numpy as np

SRC_SR = 16000
OUT_SR = 40000
FRAME_RATE = 100          # 特征帧率
HOP_16K = SRC_SR // FRAME_RATE   # 160 样本 = 10ms

MODEL_DIR = "/tmp/m"


# ---------------------------------------------------------------- 读 wav
def read_wav(path, target_sr=SRC_SR):
    with wave.open(path, "rb") as w:
        n, ch, sw, sr = w.getnframes(), w.getnchannels(), w.getsampwidth(), w.getframerate()
        raw = w.readframes(n)
    if sw == 2:
        a = np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0
    elif sw == 4:
        a = np.frombuffer(raw, np.int32).astype(np.float32) / 2147483648.0
    else:
        raise RuntimeError("不支持的位深 %d" % sw)
    if ch > 1:
        a = a.reshape(-1, ch).mean(axis=1)
    if sr != target_sr:
        idx = np.arange(int(len(a) * target_sr / sr)) * (sr / target_sr)
        a = a[np.clip(idx.astype(np.int64), 0, len(a) - 1)]
    return np.ascontiguousarray(a, np.float32)


def write_wav(path, x, sr):
    x = np.asarray(x, np.float32)
    x = np.clip(x, -1.0, 1.0)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes((x * 32767).astype(np.int16).tobytes())


# ---------------------------------------------------------------- f0 提取
def f0_autocorr(x, sr=SRC_SR, fmin=60.0, fmax=1100.0, hop=HOP_16K, win=1024):
    """自相关基频提取（够用的替代品，用于判断音高轮廓是否正确）。

    返回每 hop 一个值（fps=100），无声处为 0。
    """
    n_frames = max(1, (len(x) - win) // hop + 1)
    out = np.zeros(n_frames, np.float32)
    tmin = int(sr / fmax)
    tmax = int(sr / fmin)
    for i in range(n_frames):
        seg = x[i * hop: i * hop + win]
        if len(seg) < win:
            break
        seg = seg - seg.mean()
        e = float(np.dot(seg, seg))
        if e < 1e-7:
            continue
        ac = np.correlate(seg, seg, mode="full")[win - 1:]
        lo, hi = tmin, min(tmax, len(ac) - 1)
        if hi <= lo:
            continue
        k = lo + int(np.argmax(ac[lo:hi]))
        # 归一化置信度：峰/零延迟
        if ac[0] > 1e-9 and ac[k] / ac[0] > 0.30:
            out[i] = sr / k
    return out


def f0_to_coarse(f0, f0_min=50.0, f0_max=1100.0, mel_bins=256):
    """与 onnx_role._f0_to_coarse 同构：Hz → mel → 量化到 0..255。"""
    f0 = np.asarray(f0, np.float32).copy()
    uv = f0 <= 0
    f0[uv] = 1.0
    mel = 1127.0 * np.log(1.0 + f0 / 700.0)
    mel_min = 1127.0 * np.log(1.0 + f0_min / 700.0)
    mel_max = 1127.0 * np.log(1.0 + f0_max / 700.0)
    q = (mel - mel_min) / (mel_max - mel_min) * (mel_bins - 1)
    q = np.clip(q, 0, mel_bins - 1).astype(np.int64)
    q[uv] = 0
    return q


# ---------------------------------------------------------------- 指标
def metrics(x, sr, tag):
    """客观指标。**必须测最响的那一秒**，不能测开头 ——
    开口前的静音段会让谱平坦度趋近 1.0（纯噪声底），
    据此判定"输出是噪声"是测量错误（我在这里误判过一轮）。"""
    x = np.asarray(x, np.float32).reshape(-1)
    if x.size == 0:
        return {"tag": tag, "empty": True}

    # 先按 100ms 分帧算能量，找最响的 1 秒窗口
    fr = max(1, sr // 100)
    nf = x.size // fr
    if nf >= 10:
        frms = np.sqrt(np.mean(x[:nf * fr].reshape(nf, fr) ** 2, axis=1))
        w = 10                                    # 10 帧 = 1s
        if nf > w:
            conv = np.convolve(frms, np.ones(w) / w, "valid")
            i0 = int(np.argmax(conv))
        else:
            i0 = 0
        seg = x[i0 * fr:(i0 + w) * fr]
        win_start = round(i0 * fr / sr, 2)
    else:
        seg = x
        win_start = 0.0

    rms = float(np.sqrt(np.mean(seg ** 2)))
    pk = float(np.abs(seg).max())
    clip = float(np.mean(np.abs(seg) > 0.985))
    n = min(16384, seg.size)
    win = np.hanning(n)
    sp = np.abs(np.fft.rfft(seg[:n] * win)) + 1e-10
    freqs = np.fft.rfftfreq(n, 1.0 / sr)
    centroid = float((sp * freqs).sum() / sp.sum())
    flat = float(np.exp(np.mean(np.log(sp))) / np.mean(sp))

    # 全段静音占比
    if nf >= 1:
        allfr = np.sqrt(np.mean(x[:nf * fr].reshape(nf, fr) ** 2, axis=1))
        silence = float(np.mean(allfr < 0.01))
    else:
        silence = 0.0

    f0 = f0_autocorr(x, sr)
    voiced = f0[f0 > 0]
    return {
        "tag": tag,
        "win_start_s": win_start,
        "rms": round(rms, 5),
        "peak": round(pk, 5),
        "clip_ratio": round(clip, 6),
        "spectral_centroid_hz": round(centroid, 1),
        "spectral_flatness": round(flat, 4),
        "silence_ratio": round(silence, 3),
        "f0_median_hz": round(float(np.median(voiced)) if voiced.size else 0.0, 1),
        "f0_voiced_ratio": round(float(np.mean(f0 > 0)), 3),
    }


# ---------------------------------------------------------------- 主流程
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("wav", nargs="?", default=None)
    ap.add_argument("--out", default="/workspace/rvc-mobile/rvc-mobile/out_chain")
    ap.add_argument("--max-sec", type=float, default=8.0, help="只跑前 N 秒（CPU 慢）")
    args = ap.parse_args()

    candidates = [
        args.wav,
        "/workspace/rvc-mobile/rvc-mobile/test/4_输入原声.wav",
        "/storage/emulated/0/源码/RVC音质修复/4_输入原声.wav",
    ]
    src = next((p for p in candidates if p and os.path.isfile(p)), None)
    if not src:
        print("找不到输入 wav")
        return 2
    os.makedirs(args.out, exist_ok=True)

    print("输入:", src)
    a16 = read_wav(src)
    n = int(args.max_sec * SRC_SR)
    a16 = a16[:min(len(a16), n)]
    print("处理时长: %.2fs (%d 样本 @16k)" % (len(a16) / SRC_SR, len(a16)))

    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    so.log_severity_level = 3

    print("\n[1/4] 加载 ContentVec ...")
    cv = ort.InferenceSession(os.path.join(MODEL_DIR, "contentvec_fp32.onnx"),
                              so, providers=["CPUExecutionProvider"])
    print("[2/4] 加载 generator ...")
    gen = ort.InferenceSession(os.path.join(MODEL_DIR, "hutao_generator_fp32.onnx"),
                               so, providers=["CPUExecutionProvider"])

    print("[3/4] 提取 f0（自相关）...")
    f0 = f0_autocorr(a16, SRC_SR)
    # 帧率对齐到 100fps，与特征同长
    print("      f0 帧数=%d  有声占比=%.1f%%  中位=%.0fHz"
          % (len(f0), 100.0 * np.mean(f0 > 0),
             np.median(f0[f0 > 0]) if np.any(f0 > 0) else 0))

    print("[4/4] ContentVec 推理 ...")
    feats = cv.run(["last_hidden_state"], {"wav": a16[None, :]})[0]  # [1,T50,768]
    T50 = int(feats.shape[1])
    print("      特征 shape=%s  (50fps)" % (feats.shape,))
    # 【关键】ContentVec 输出 50fps，generator 要 100fps → 每帧重复 2 次。
    # 这一步漏了就会得到"时长只有一半、音高全错"的输出 —— 必须与
    # onnx_role._hub 的 np.repeat(emb, 2) 完全一致。
    feats100 = np.repeat(feats[0], 2, axis=0)          # [T100,768]
    T = int(feats100.shape[0])
    print("      → 上采样到 100fps: %d 帧" % T)

    # ---- f0 帧率也是 100fps，与特征同长 ----
    if len(f0) < T:
        f0 = np.pad(f0, (0, T - len(f0)))
    f0 = f0[:T]

    pitch = f0_to_coarse(f0)[None, :]                    # [1,T] int64
    nsff0 = np.ascontiguousarray(f0[None, :], np.float32)  # [1,T] float32
    feed = {
        "phone": np.ascontiguousarray(feats100[None, :, :], np.float32),
        "phone_lengths": np.array([T], np.int64),
        "pitch": pitch,
        "nsff0": nsff0,
        "sid": np.array([0], np.int64),
        # 噪声：真机用固定 _NOISE_Z / noise_breath；这里用固定 seed 保证可复现
        "noise": np.random.RandomState(1234).randn(1, 192, T).astype(np.float32),
    }
    audio = gen.run(["audio"], feed)[0].reshape(-1).astype(np.float32)
    print("      输出 shape=%s  时长=%.2fs" % (audio.shape, len(audio) / OUT_SR))

    write_wav(os.path.join(args.out, "out_raw.wav"), audio, OUT_SR)
    write_wav(os.path.join(args.out, "in_ref.wav"), a16, SRC_SR)

    m_in = metrics(a16, SRC_SR, "input_16k")
    m_out = metrics(audio, OUT_SR, "output_40k")
    print("\n---- 输入 ----")
    for k, v in m_in.items():
        print("  %-22s %s" % (k, v))
    print("---- 输出 ----")
    for k, v in m_out.items():
        print("  %-22s %s" % (k, v))

    # ---- 判定 ----
    print("\n" + "=" * 64)
    fails = []
    if m_out["rms"] < 0.005:
        fails.append("输出近乎静音（rms=%.4f）—— 引擎没真正出声" % m_out["rms"])
    if m_out["clip_ratio"] > 0.02:
        fails.append("输出削波比例 %.1f%% 过高" % (m_out["clip_ratio"] * 100))
    if m_out["spectral_flatness"] > 0.6:
        fails.append("输出谱平坦度 %.3f 偏高 —— 听起来像噪声不像人声"
                     % m_out["spectral_flatness"])
    if m_out["f0_voiced_ratio"] < 0.15:
        fails.append("输出有声帧占比 %.0f%% 过低 —— 几乎没有音高，可能只有噪声"
                     % (m_out["f0_voiced_ratio"] * 100))
    # 音高范围合理性（人声 60~500Hz，超范围说明跑调）
    f0m = m_out["f0_median_hz"]
    if f0m and not (55 <= f0m <= 800):
        fails.append("输出中位基频 %.0fHz 超出人声范围 —— 音高错了" % f0m)

    if fails:
        print("\033[31m离线链路检查未通过 ❌\033[0m")
        for f in fails:
            print("  · " + f)
    else:
        print("\033[32m离线链路通过 ✅ 输出是人声量级的信号\033[0m")

    with open(os.path.join(args.out, "metrics.json"), "w", encoding="utf-8") as f:
        json.dump({"input": m_in, "output": m_out, "fails": fails},
                  f, ensure_ascii=False, indent=2)
    print("\n产物目录: %s" % args.out)
    print("  out_raw.wav  ← 直接听这个")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
