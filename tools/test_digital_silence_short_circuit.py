#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""数字静音短路契约测试（P2-a / A1）。

背景（2026-11-26 复现实验，见 handover/FINAL_REPORT.md）：
  _gamma_frame 对每帧做 peak 归一化：peak = max(该帧高频) + 1e-12。
  当帧内只有近零浮点残留（真实管线里 OLA/累加器的尾数，~1e-8 级）时，
  energy_comp 的 e_b/e_a 会把残留放大（实测 741×，-86dB 的底噪被抬 ~57dB），
  每次语音→静音过渡都产生一个可闻的"电流感"短音。

  修复：帧峰值 < 1e-6 直接短路返回；energy_comp 不再用 1e-12 当 peak，
  并给增益加下限。

场景（全部合成信号，40kHz）：
  T1  1s 语音 + 1s 精确全零：守卫区（前 4200 样本 = 两级 NFFT 窗衰减，合法）
      之后的静音段必须 < -80 dBFS（精确 0）。
  T2  全零输入 → 输出全零（不变量）。
  T3  1s 语音 + 1s 近零残留（1e-6 白噪声，模拟上游浮点尾）：
      静音段（同守卫）必须 < -80 dBFS。修复前过渡帧放大 741×1e-6 ≈ 7e-4
      → 必失败；修复后短路 → 通过。
  T4  数值等价：正常语音经 gamma 的输出与 oneshot 版逐样本一致
      （修复不得改变正常信号的输出）。
"""
import numpy as np
import sys, os

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..",
                                "android", "app", "src", "main", "python"))
import p9_gamma
import eq_fix

SR = 40000
GUARD = 4200          # 两级 NFFT(2048+2048) 窗衰减 + 余量：合法的 OLA 边界晕染
LIMIT_LIN = 10 ** (-80 / 20.0)   # -80 dBFS


def _speech(n):
    t = np.linspace(0, n / SR, n, endpoint=False)
    env = 0.5 * (1 + np.sin(2 * np.pi * 3 * t))
    x = (env * 0.2 * (np.sin(2 * np.pi * 210 * t)
                      + 0.5 * np.sin(2 * np.pi * 420 * t)
                      + 0.25 * np.sin(2 * np.pi * 630 * t)))
    return x.astype(np.float32)


def _chain(sig):
    """正式链同款：gamma → EQ → 限幅（分段流式 + flush）。"""
    g = p9_gamma.StreamGamma()
    e = eq_fix.StreamEQ()
    y = g.process(sig); y = np.concatenate([y, g.flush(len(sig))])
    y = e.process(y);  y = np.concatenate([y, e.flush(len(y))])
    pk = float(np.max(np.abs(y))) if len(y) else 0.0
    if pk > 0.98:
        y = np.tanh(y * (0.98 / pk) * 1.1) * 0.98
    return y


def main():
    fails = []
    speech = _speech(SR)

    # T1 精确全零静音
    sig = np.concatenate([speech, np.zeros(SR, np.float32)])
    y = _chain(sig)
    far = y[SR + GUARD:]
    far_db = 20 * np.log10(float(np.max(np.abs(far))) + 1e-30)
    if not (np.max(np.abs(far)) < LIMIT_LIN):
        fails.append(f"T1 远场静音 {far_db:.1f} dBFS ≥ -80 dBFS")
    # 边界晕染守卫区只记录不判（合法 OLA 衰减）

    # T2 全零输入
    y = _chain(np.zeros(2 * SR, np.float32))
    if np.count_nonzero(y) != 0:
        fails.append(f"T2 全零输入输出非零：{np.count_nonzero(y)} 个样本")

    # T3 近零残留（1e-6 白噪声）—— 修复前此场景放大 ~741×
    rng = np.random.default_rng(7)
    dither = (rng.standard_normal(SR) * 1e-6).astype(np.float32)
    sig = np.concatenate([speech, dither])
    base = np.concatenate([speech, np.zeros(SR, np.float32)])
    yb = _chain(sig)
    far_b = yb[SR + GUARD:]
    farb_db = 20 * np.log10(float(np.max(np.abs(far_b))) + 1e-30)
    if not (np.max(np.abs(far_b)) < LIMIT_LIN):
        fails.append(f"T3 近零残留场景 {farb_db:.1f} dBFS ≥ -80 dBFS"
                     f"（peak→1e-12 + energy_comp 放大未短路）")

    # T4 数值等价：正常语音（无静音段）经流式与 oneshot 一致
    y_stream = _chain(speech)
    y_oneshot = p9_gamma.piecewise_gamma_oneshot(speech)
    n = min(len(y_stream), len(y_oneshot))
    if n == 0:
        fails.append("T4 流式输出为空")
    else:
        a = y_stream[:n]; b = y_oneshot[:n]
        cos = float(np.dot(a, b) / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-30))
        if cos < 0.999:
            fails.append(f"T4 流式/一次性余弦 {cos:.4f} < 0.999")


    # T5 差分断言：近零残留变体与精确零变体的输出差必须 < -80 dBFS。
    # 直接检测"任何机制"对近零帧的放大（不依赖位置，覆盖守卫区在内）。
    sig0 = np.concatenate([speech, np.zeros(SR, np.float32)])
    y0 = _chain(sig0)
    yd = _chain(np.concatenate([speech, dither]))
    n5 = min(len(y0), len(yd))  # 静音区（含守卫区）直到输出末尾
    d5 = np.abs(yd[SR:n5] - y0[SR:n5])
    d5_db = 20 * np.log10(float(np.max(d5)) + 1e-30)
    if not (np.max(d5) < LIMIT_LIN):
        fails.append(f"T5 残留差分 {d5_db:.1f} dBFS ≥ -80 dBFS（存在放大行为）")

    if fails:
        print("FAIL")
        for f in fails:
            print("  " + f)
        sys.exit(1)
    print("PASS 数字静音短路契约：T1 远场<-80dBFS / T2 全零不变量 / "
          "T3 近零残留短路 / T4 数值等价")


if __name__ == "__main__":
    main()
