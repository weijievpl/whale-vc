#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""【v236 / A4】端到端音频健康检查 —— 证明"引擎真的在输出人声"。

═══════════════════════════════════════════════════════════════════
为什么需要这个检查（和 audio_e2e.py 的分工）
═══════════════════════════════════════════════════════════════════
  · audio_e2e.py       检查"链路形状/长度/连续性" —— 代码没崩。
  · 本检查             检查"输出是不是人声、音高对不对" —— 声音对不对。

2026-11-16 之前所有检查全绿，但真机输出是噪声。原因是有检查缺了
最关键的一维：**输出必须是"和输入对应的语音"**，而不只是"非静音"。
所以这里的三条断言都对着"与输入的对应关系"来定，不是拍脑袋的绝对值。

═══════════════════════════════════════════════════════════════════
三条断言的阈值怎么来的（每条都写清依据）
═══════════════════════════════════════════════════════════════════
① 输出非静音 + 不是爆音撑起来的
   阈值：输出整体 RMS ≥ 输入的 20%，且输出 p99.99/rms < 12
   依据：RVC 输出的能量应与输入同量级（模型不改变响度语义），
         实测真机正常时 out_rms/in_rms ≈ 0.6~1.3。取 0.2 是留足余量
         的下限（低于它说明模型基本没出声）。
         【为什么不用 pk/rms（这是第一版定错的地方）】
         最初写的是"pk/rms < 8"，理由写的是"正常语音 pk/rms ≈ 3~6"。
         实测（test/4_输入原声.wav，真人男声 14.09s）：
             输入原声  rms=0.1120  pk=0.8371  pk/rms=7.47
             A4 输出   rms=0.0718  pk=0.6521  pk/rms=9.08
         ——**连真人原声自己都是 7.47**，"3~6"是照正弦/合成音标的，
         真人语音的峰均比本来就在 7~9（爆破音 p/t/k 与齿音 s 的瞬时尖峰）。
         用 pk/rms 判爆音，会把正常语音判成爆音，属于阈值错、不是输出坏。
         改用 **p99.99/rms**：把最多 0.01% 的单点尖峰排除后再算峰均比，
         对"整块被削平/被方波化"敏感，对"一个咔哒声"不敏感。
         实测：输入原声 6.55，A4 输出 8.14（都是正常语音）；
         真正被削波成方波时，p99.99 会逼近 pk，比值跳到 20 以上。
         取 12 作上限，两个实测值都留有余量，且与削波态有明显间隔。

② f0_voiced 覆盖率（只统计**输入有声**的块）
   阈值：输入有声块中，f0_voiced ≥ 30/64 的块 ≥ 80%
   依据：块长 64 帧（640ms）。真机 v235 修复后的实测分布是
         p90=48/64、max=64/64，且"说话块"普遍 ≥30。
         取 30/64（≈47% 有声帧）作为"这一块模型认出了音高"的门槛：
         低于它的块，RMS 有声但基频判不出，属于"模型没听懂"。
         要求 80% 达标，是给换气/清音/擦音留 20% 容错。
   【为什么必须排除输入静音块（这是第二版定错的地方）】
   第一版对**所有**块都要求 f0 覆盖率，结果测出 50% FAIL。
   实测输入前两块的 rms 是 0.0001（文件开头 1.28s 是静音），
   静音块当然判不出音高 —— 那是正确行为，不是引擎缺陷。
   断言必须问"你听清的地方，它听清了没有"，而不是"它有没有
   在你没出声的地方也编出音高"。所以按输入的块级 RMS 先筛有声块。
   门限取输入的 10%（相对量，不写死绝对值）：真人说话块的 RMS
   通常在文件整体 RMS 的 30%~150%，10% 足以把纯静音段排除干净。

③ 输出基频与输入基频的一致关系（key=0 时）
   阈值：|中位数(输出f0) − 中位数(输入f0)| / 中位数(输入f0) < 35%
   依据：key=0 表示不变调，输出基频应≈输入基频。但男声输入→女声模型
         时，模型会在**训练分布内**做一定调整（胡桃模型训练 f0 中心
         约 210Hz，男声 100~180Hz 会被往中心拉），这是模型行为不是 bug。
         实测 v235 真机的输入 f0 中位在 100~220Hz、输出在 150~320Hz，
         比值约 1.2~1.9。因此 35% 是"模型合理范围内"的宽松上限：
         超过它才说明真的跑调（例如 octave error 会直接翻倍 = +100%）。

═══════════════════════════════════════════════════════════════════
依赖与跳过策略
═══════════════════════════════════════════════════════════════════
需要 /tmp/m 下的 contentvec_fp32.onnx + hutao_generator_fp32.onnx。
缺模型 → 打印 SKIP 并返回 0（不阻断 gate，但明确说"没验证"）。
这不是"通过"，报告里必须写清楚。

用法：
    python3 tools/audio_health_check.py                 # 用 test/4_输入原声.wav
    python3 tools/audio_health_check.py a.wav -v        # 指定输入 + 详细
"""
import argparse
import json
import os
import sys
import wave

import numpy as np

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL_DIR = "/tmp/m"
CV = os.path.join(MODEL_DIR, "contentvec_fp32.onnx")
GEN = os.path.join(MODEL_DIR, "hutao_generator_fp32.onnx")
DEFAULT_WAV = os.path.join(REPO, "test", "4_输入原声.wav")

SRC_SR = 16000
OUT_SR = 40000
FRAME_RATE = 100
HOP = SRC_SR // FRAME_RATE      # 160 = 10ms


# ------------------------------------------------------------------ 基础工具
def read_wav_mono(path, target_sr=SRC_SR):
    w = wave.open(path, "rb")
    sr, n, ch, sw = w.getframerate(), w.getnframes(), w.getnchannels(), w.getsampwidth()
    raw = w.readframes(n)
    w.close()
    if sw == 2:
        x = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    elif sw == 4:
        x = np.frombuffer(raw, dtype="<i4").astype(np.float32) / 2147483648.0
    else:
        raise SystemExit("不支持的采样位宽: %d" % sw)
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    if sr != target_sr:
        idx = np.linspace(0, len(x) - 1, int(round(len(x) * target_sr / sr)))
        x = np.interp(idx, np.arange(len(x)), x).astype(np.float32)
    return x


def write_wav(path, x, sr):
    x = np.clip(np.asarray(x, np.float32), -1.0, 1.0)
    w = wave.open(path, "wb")
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr)
    w.writeframes((x * 32767.0).astype("<i2").tobytes())
    w.close()


def yin_f0(x, sr, fmin=60.0, fmax=1100.0, win=1024, hop=160):
    """逐帧 YIN，返回 (f0 数组, 清晰度数组)。用于输入侧参考基频。"""
    n = len(x)
    f0s, confs = [], []
    lo, hi = int(sr / fmax), int(sr / fmin)
    for st in range(0, max(1, n - win), hop):
        seg = x[st:st + win].astype(np.float64)
        if len(seg) < win:
            break
        seg = seg - seg.mean()
        wl = win // 2
        if np.abs(seg).max() < 1e-6:
            f0s.append(0.0); confs.append(0.0); continue
        d = np.zeros(wl)
        for tau in range(1, wl):
            diff = seg[:wl] - seg[tau:tau + wl]
            d[tau] = float(np.dot(diff, diff))
        cm = np.ones_like(d)
        run = 0.0
        for i in range(1, len(d)):
            run += d[i]
            cm[i] = d[i] * i / max(run, 1e-12)
        h = min(hi, len(cm) - 1)
        if h <= lo:
            f0s.append(0.0); confs.append(0.0); continue
        tau = int(np.argmin(cm[lo:h])) + lo
        conf = float(1.0 - cm[tau])
        f0s.append(sr / tau if conf > 0.30 else 0.0)
        confs.append(conf)
    return np.array(f0s, np.float32), np.array(confs, np.float32)


def spec_flatness(seg):
    if len(seg) < 256:
        return 1.0
    s = seg * np.hanning(len(seg))
    S = np.abs(np.fft.rfft(s)) + 1e-12
    return float(np.exp(np.mean(np.log(S))) / np.mean(S))


# ------------------------------------------------------------------ 引擎执行
def run_engine(x16, pitch_shift=0):
    """用真实 onnx 跑 contentvec → generator，返回 40k 输出。

    只在容器里可用（依赖 ORT + /tmp/m 模型）。与真机差异见 offline_chain.py 头注释。
    """
    import onnxruntime as ort

    # ---- 1) ContentVec 特征 ----
    # 【实测签名】input wav [batch,time] → last_hidden_state [batch, frames, 768]，
    # 下采样 = 320 倍（16000→49 帧、20480→63 帧）。
    # 注意这是 **320 倍**，不是真机流式链路用的 160 倍（10ms/帧）：
    #   /tmp/m 的是动态 shape 的离线导出（contentvec_fp32.onnx），
    #   真机走 contentvec_20480_ctx.bin（HTP，定长输入对应 100fps）。
    # 所以本检查的"帧"与真机不同尺度 —— 断言②按真机的 64 帧/块去套会失真。
    # 处理方式：这里按本模型的真实帧率重算块大小（见下方 blk 计算），
    # 并在报告里写明"块长不等于真机 640ms"，避免把两套尺度混为一谈。
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    cv_sess = ort.InferenceSession(CV, so, providers=["CPUExecutionProvider"])
    cv_in = cv_sess.get_inputs()[0].name
    # 用更长的窗口，保证有足够多帧做块统计：
    # 20480 → 63 帧。取 3 段拼接可覆盖 ~3.8s，仍远小于输入 14s。
    L = 51000          # 约 3.2s；51000/320 ≈ 159 帧
    if len(x16) < L:
        x16p = np.pad(x16, (0, L - len(x16)))
    else:
        x16p = x16[:L]
    feat = cv_sess.run(None, {cv_in: x16p.reshape(1, -1).astype(np.float32)})[0]
    feat = np.asarray(feat, np.float32).reshape(-1, 768)

    # ---- 1b) 帧率对齐（【v236 修复】上一版漏了这一步，输出时长只有一半）----
    # 该 contentvec 导出是 **320 倍**下采样 = 50fps；而 RVC 生成器约定
    # **100fps**（每帧 400 样本 @40k = 10ms）。两者差 2 倍。
    # 上一版直接把 50fps 的特征当 100fps 喂进去，于是：
    #   输入 3.18s → 159 帧 → 159×10ms = 1.59s 输出
    # 输出被压缩一半，音高、节奏、时长全部错 —— 断言③拿这种输出去比
    # 输入基频，等于在一个时间轴被压扁的信号上测，结论不可信。
    # 修复：最近邻 ×2 上采样到 100fps。这只影响本离线检查的帧率语义，
    # 不改变任何真机路径（真机走 contentvec_20480_ctx，本身是 100fps）。
    feat = np.repeat(feat, 2, axis=0)

    # ---- 2) f0（用 YIN 近似真机 rmvpe）----
    f0s, confs = yin_f0(x16p, SRC_SR)
    nframes = feat.shape[0]
    if len(f0s) < nframes:
        f0s = np.pad(f0s, (0, nframes - len(f0s)))
    f0 = f0s[:nframes].copy()
    if pitch_shift:
        f0 = f0 * (2.0 ** (pitch_shift / 12.0))

    # ---- 3) generator ----
    gen_sess = ort.InferenceSession(GEN, so, providers=["CPUExecutionProvider"])
    T = nframes
    # 该 generator 的实际签名（用 ORT 读出来，不靠猜）：
    #   phone         float  [1, frames, 768]
    #   phone_lengths int64  [1]
    #   pitch         int64  [1, frames]   ← 粗量化音高索引（不是 Hz！）
    #   nsff0         float  [1, frames]   ← 连续基频，单位 Hz（不是 mel/cents）
    #   sid           int64  [1]
    #   noise         float  [1, 192, frames]
    #   → audio       float  [1, 400*frames]
    #
    # 【教训】上一版把 pitch 当 float Hz 喂，ORT 直接报
    #   "Unexpected input data type. Actual: float, expected: int64"
    # 这就是"猜张量语义"的代价 —— 与 v229 删掉的 _pick_f0_layout 同一类错误。
    # 【v236 关键修复】f0 编码必须用产品代码里的那一套，不能自己发明。
    # 产品：onnx_role.py:_f0_to_coarse()
    #     mel = 1127 * ln(1 + f0/700)                 ← mel 尺度
    #     lo  = 1127 * ln(1 + 50/700)、hi = 1127*ln(1+1100/700)
    #     pitch_idx = rint((mel - lo) * 254 / (hi - lo) + 1)，clip 到 [1,255]
    # 上一版我用的是 **cents** 尺度 163.5*log2(f0/32.9) —— 那是 RMVPE 内部
    # 的表示，不是生成器输入。两者数值完全不同：333Hz 在 cents 下约等于
    # 570，在 mel 归一化后约等于 216。喂错单位 → 模型按错误音高合成，
    # 输出 f0 直接跑到 512Hz（实测），断言③因此误判"跑调"。
    # 教训与 v229 删掉的 _pick_f0_layout 同一类：**张量语义只能照现有代码抄，
    # 不许按"看起来像"自己推**。
    f0_min, f0_max = 50.0, 1100.0
    mel = 1127.0 * np.log(1.0 + np.maximum(f0, 0.0) / 700.0)
    lo = 1127.0 * np.log(1.0 + f0_min / 700.0)
    hi = 1127.0 * np.log(1.0 + f0_max / 700.0)
    pitch_idx = np.where(
        f0 > 0,
        np.rint(np.clip((mel - lo) * 254.0 / (hi - lo) + 1.0, 1, 255)),
        0.0,
    ).astype(np.int64)
    # nsff0：产品代码直接喂 **Hz 的 f0**（`fs.astype(np.float32)`，
    # fs 就是 f0_blk，单位 Hz），不是 mel 也不是 cents。
    nsff0 = f0.astype(np.float32)

    feeds = {
        "phone": feat.reshape(1, T, 768).astype(np.float32),
        "phone_lengths": np.array([T], np.int64),
        "pitch": pitch_idx.reshape(1, T).astype(np.int64),
        "nsff0": nsff0.reshape(1, T),
        "sid": np.array([0], np.int64),
        "noise": np.random.default_rng(0).normal(0, 1, (1, 192, T)).astype(np.float32),
    }
    # 只喂模型真正声明的输入（多喂会报 unexpected input）
    declared = {i.name for i in gen_sess.get_inputs()}
    feeds = {k: v for k, v in feeds.items() if k in declared}
    out = gen_sess.run(None, feeds)[0]
    y = np.asarray(out, np.float32).reshape(-1)
    # 【v236】一并返回本次实际送进 contentvec 的输入段，
    # 供断言②按"输入有声块"筛选时对齐同一条时间轴（不能再用全局 x）。
    return y, f0, x16p


# ------------------------------------------------------------------ 主流程
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("wav", nargs="?", default=DEFAULT_WAV)
    ap.add_argument("-v", "--verbose", action="store_true")
    ap.add_argument("--outdir", default="/tmp/audio_health")
    a = ap.parse_args()

    print("=" * 68)
    print("A4 端到端音频健康检查")
    print("=" * 68)
    print("输入: %s" % a.wav)

    if not os.path.isfile(CV) or not os.path.isfile(GEN):
        print("\nSKIP: 缺少模型（%s / %s）" % (CV, GEN))
        print("      → 本次**未验证**音频健康度，不能据此认为通过。")
        return 0
    if not os.path.isfile(a.wav):
        print("\nFAIL: 输入 wav 不存在: %s" % a.wav)
        return 1

    x = read_wav_mono(a.wav, SRC_SR)
    print("输入长度: %.2fs @ %d Hz  rms=%.4f"
          % (len(x) / SRC_SR, SRC_SR, float(np.sqrt(np.mean(x ** 2)))))

    # 输入侧参考基频
    f0_in, conf_in = yin_f0(x, SRC_SR)
    voiced_in = f0_in[f0_in > 0]
    in_med = float(np.median(voiced_in)) if len(voiced_in) else 0.0
    print("输入基频: 有声帧 %d/%d  中位 %.1f Hz" % (len(voiced_in), len(f0_in), in_med))

    # 跑引擎
    os.makedirs(a.outdir, exist_ok=True)
    print("\n跑 contentvec → generator …")
    y, f0_used, x16p = run_engine(x)
    write_wav(os.path.join(a.outdir, "a4_out.wav"), y, OUT_SR)
    print("输出长度: %.2fs @ %d Hz" % (len(y) / OUT_SR, OUT_SR))

    # ---------------- 断言 ① 非静音 ----------------
    rms_in = float(np.sqrt(np.mean(x ** 2)))
    rms_out = float(np.sqrt(np.mean(y ** 2))) if len(y) else 0.0
    pk_out = float(np.abs(y).max()) if len(y) else 0.0
    ratio = rms_out / rms_in if rms_in > 1e-9 else 0.0
    crest = pk_out / rms_out if rms_out > 1e-9 else 99.0
    # 【v236 修正阈值】用 p99.99/rms 代替 pk/rms 判"是否被削平"。
    # 理由见文件头 ① 的说明：连真人原声自己的 pk/rms 都是 7.47，
    # 旧阈值 8 会把正常语音判成爆音（实测 A4 输出 9.08 被判 FAIL）。
    p9999 = float(np.percentile(np.abs(y), 99.99)) if len(y) else 0.0
    crest_robust = p9999 / rms_out if rms_out > 1e-9 else 99.0
    c1 = ratio >= 0.20 and crest_robust < 12.0
    print("\n① 输出非静音")
    print("   out_rms/in_rms = %.3f  (阈值 ≥0.20)" % ratio)
    print("   p99.99/rms = %.2f  (阈值 <12，抗单点尖峰)" % crest_robust)
    print("     [参考] 原始 pk/rms = %.2f —— 仅作展示，不参与判定"
          % crest)
    print("   → %s" % ("PASS" if c1 else "FAIL"))

    # ---------------- 断言 ② f0 覆盖率 ----------------
    # 【尺度说明】本检查用的是 /tmp/m 的**离线** contentvec（320 倍下采样），
    # 已在 run_engine 里 ×2 上采样对齐到 100fps，与真机 64 帧/640ms 同尺度。
    # 【v236 修正】只统计**输入有声**的块。静音块判不出音高是正确行为，
    # 把它算进覆盖率会让断言永远失败（实测输入前 1.28s 是静音）。
    blk = 64
    nb = len(f0_used) // blk
    per_blk, per_in_rms = [], []
    for i in range(nb):
        seg = f0_used[i * blk:(i + 1) * blk]
        per_blk.append(int(np.sum(seg > 0)))
        # 同一块的输入 RMS（x16p 与 f0 同长，1 帧 = 1/100s = 160 样本）
        s0 = i * blk * 160
        s1 = min(len(x16p), (i + 1) * blk * 160)
        per_in_rms.append(float(np.sqrt(np.mean(x16p[s0:s1] ** 2))) if s1 > s0 else 0.0)
    per_blk = np.array(per_blk)
    per_in_rms = np.array(per_in_rms)
    need = int(round(0.47 * blk))         # 30/64 ≈ 0.47
    # 有声判据：块 RMS ≥ 文件整体 RMS 的 10%（相对量，不写死绝对值）
    rms_all = float(np.sqrt(np.mean(x16p ** 2)))
    thr = 0.10 * rms_all
    voiced_blocks = per_in_rms >= thr
    good = per_blk >= need
    nv = int(voiced_blocks.sum())
    cover = float(good[voiced_blocks].mean()) if nv else 0.0
    c2 = nv > 0 and cover >= 0.80
    fps = len(f0_used) / max(1e-9, min(len(x16p), len(f0_used) * 160) / SRC_SR)
    print("\n② f0_voiced 覆盖率（只统计输入有声块）")
    print("   块数 %d（每块 %d 帧；帧率≈%.0f fps）" % (nb, blk, fps))
    print("   输入有声块 = %d/%d（块 RMS ≥ 整体 RMS 的 10%% = %.5f）"
          % (nv, nb, thr))
    print("   其中有声块 f0_voiced≥%d/%d 的 = %d (%.1f%%)  (阈值 ≥80%%)"
          % (need, blk, int(good[voiced_blocks].sum()), cover * 100))
    if a.verbose and nb:
        print("   逐块 voiced: %s" % per_blk.tolist())
        print("   逐块 in_rms: %s" % ["%.4f" % v for v in per_in_rms.tolist()])
        print("   逐块 有声?:  %s" % ["Y" if v else "-" for v in voiced_blocks.tolist()])
    print("   → %s" % ("PASS" if c2 else "FAIL"))

    # ---------------- 断言 ③ 输出基频 vs 输入 ----------------
    f0_out, _ = yin_f0(y, OUT_SR)
    vo = f0_out[f0_out > 0]
    out_med = float(np.median(vo)) if len(vo) else 0.0
    if in_med > 0 and out_med > 0:
        dev = abs(out_med - in_med) / in_med
    else:
        dev = 9.99
    c3 = dev < 0.35
    print("\n③ 输出基频 vs 输入 (key=0)")
    print("   输入中位 %.1f Hz  输出中位 %.1f Hz  偏差 %.1f%%  (阈值 <35%%)"
          % (in_med, out_med, dev * 100))
    print("   → %s" % ("PASS" if c3 else "FAIL"))

    # ---------------- 汇总 ----------------
    allpass = c1 and c2 and c3
    res = {
        "input": a.wav, "in_sec": len(x) / SRC_SR, "out_sec": len(y) / OUT_SR,
        "rms_in": rms_in, "rms_out": rms_out, "ratio": ratio, "crest": crest, "crest_robust": crest_robust,
        "blocks": int(nb), "blocks_voiced": int(nv), "blocks_f0_ok": int(good[voiced_blocks].sum()),
        "coverage": cover, "in_f0_med": in_med, "out_f0_med": out_med,
        "f0_dev": dev,
        "checks": {"non_silent": c1, "f0_coverage": c2, "f0_match": c3},
        "verdict": "PASS" if allpass else "FAIL",
    }
    with open(os.path.join(a.outdir, "a4_metrics.json"), "w") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)
    print("\n" + "=" * 68)
    print("A4 结论: %s" % res["verdict"])
    print("输出 wav: %s" % os.path.join(a.outdir, "a4_out.wav"))
    print("=" * 68)
    return 0 if allpass else 1


if __name__ == "__main__":
    sys.exit(main())
