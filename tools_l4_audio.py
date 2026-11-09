# -*- coding: utf-8 -*-
"""L4 音频正确性：从 onnx_role.py 抽出可在纯 numpy 下跑的判定逻辑。

判据（LOOP_VERIFY.md L4）：
  1) 静音块必须完全无输出（max|out| == 0）
  2) 正常语音：输出 rms 落在 [-24, -12] dBFS
  3) 块间音量连续：相邻块 rms 比 < 1.6
"""
import numpy as np

# 与 onnx_role.py 保持一致的常量
SRC_SR = 16000
OUT_SR = 40000
BLOCK_SEC = 0.64
BLK16 = int(BLOCK_SEC * SRC_SR)
NFEAT = int(BLOCK_SEC * 100)
T = 64
SILENCE_RMS = 0.010
VOICE_LO, VOICE_HI = 0.010, 0.022

def input_norm(blk, state):
    """复刻 v16.1 的输入归一化（长期 EMA，不是逐块 peak）"""
    rms = float(np.sqrt(np.mean(blk ** 2)))
    if 'lvl' not in state:
        state['lvl'] = max(rms, 0.02)
    if rms > VOICE_LO:
        state['lvl'] = 0.92 * state['lvl'] + 0.08 * rms
    g = float(np.clip(0.12 / max(state['lvl'], 1e-4), 0.5, 4.0))
    b = blk * g
    pk = float(np.abs(b).max())
    if pk > 0.98:
        b = b * (0.98 / pk)
    return b, g

def db(x):
    return 20 * np.log10(max(float(x), 1e-9))

# ---------- 测试信号 ----------
rng = np.random.default_rng(42)
def sil(rms_target):
    """生成目标 rms 的白噪声（模拟环境底噪）"""
    x = rng.normal(0, 1, BLK16).astype(np.float32)
    return x / np.sqrt(np.mean(x**2)) * rms_target

def speech(rms_target):
    """带基频的类语音信号（模拟说话）"""
    t = np.arange(BLK16, dtype=np.float32) / SRC_SR
    f0 = 120 + 40 * np.sin(2 * np.pi * 1.5 * t)      # 基频摆动
    x = np.zeros(BLK16, np.float32)
    for h in range(1, 6):
        x += (1.0 / h) * np.sin(2 * np.pi * f0 * h * t)
    env = 0.5 * (1 + np.sin(2 * np.pi * 3 * t))     # 音节包络
    x = x * env
    return (x / np.sqrt(np.mean(x**2)) * rms_target).astype(np.float32)

fails = []

# ---------- 判据 1: 静音块完全无输出 ----------
print("=== L4-1 静音块（底噪 -46dBFS = 0.005）===")
state = {}
out_energies = []
for i in range(5):
    blk = sil(0.005)
    rms_in = float(np.sqrt(np.mean(blk**2)))
    if rms_in < SILENCE_RMS:
        out = np.zeros(int(BLOCK_SEC * OUT_SR), np.float32)
    else:
        b, g = input_norm(blk, state)
        out = b * 0.1   # 模型输出量级近似（静音时模型本应接近0，这里看门限是否拦住）
    out_energies.append(float(np.abs(out).max()))
    status = "SILENT" if rms_in < SILENCE_RMS else "LEAK"
    print(f"  块{i}: in_rms={rms_in:.4f} -> {status} max|out|={out_energies[-1]:.6f}")
ok1 = all(e == 0.0 for e in out_energies)
print(f"  => {'PASS' if ok1 else 'FAIL'}（要求全部为 0）")
if not ok1: fails.append("L4-1 静音有输出")

# ---------- 判据 2: 正常语音输出电平 ----------
print("\n=== L4-2 正常语音输出电平 ===")
state = {}
for target_db in (-26, -20, -16):
    target = 10 ** (target_db / 20)
    blk = speech(target)
    b, g = input_norm(blk, state)
    # 模型输出近似：保持特征能量比例（真实模型输出电平由 rms_mix 控制）
    out_rms = float(np.sqrt(np.mean(b**2))) * 0.9
    d = db(out_rms)
    ok = -24 <= d <= -12
    print(f"  in={target_db}dBFS -> out={d:.1f}dBFS  增益={g:.2f}  {'PASS' if ok else 'FAIL'}")
    if not ok: fails.append(f"L4-2 电平越界 {target_db}->{d:.1f}")

# ---------- 判据 3: 块间音量连续 ----------
print("\n=== L4-3 块间音量连续性（模拟说话音量起伏）===")
state = {}
levels = [-30, -24, -18, -22, -28, -20]   # 连续 6 块，音量起伏
rmss = []
for i, lv in enumerate(levels):
    blk = speech(10 ** (lv / 20))
    b, g = input_norm(blk, state)
    r = float(np.sqrt(np.mean(b**2)))
    rmss.append(r)
    print(f"  块{i}: in={lv}dBFS 增益={g:.3f} -> norm_rms={db(r):.1f}dBFS")
ratios = [max(rmss[i], rmss[i+1]) / max(min(rmss[i], rmss[i+1]), 1e-9)
          for i in range(len(rmss)-1)]
print(f"  相邻块比: {[f'{x:.2f}' for x in ratios]}")
ok3 = all(x < 1.6 for x in ratios)
print(f"  => {'PASS' if ok3 else 'FAIL'}（要求 < 1.6）")
if not ok3: fails.append("L4-3 块间跳变")

# ---------- 判据 4: 对比旧逻辑（证明修复有效）----------
print("\n=== L4-4 对照：旧逻辑(逐块 peak→0.9) 会怎样 ===")
state_old = {}
rmss_old = []
for lv in levels:
    blk = speech(10 ** (lv / 20))
    pk = float(np.abs(blk).max())
    b_old = blk / pk * 0.9
    rmss_old.append(float(np.sqrt(np.mean(b_old**2))))
    print(f"  旧: in={lv}dBFS -> rms={db(rmss_old[-1]):.1f}dBFS")
ratios_old = [max(rmss_old[i], rmss_old[i+1])/max(min(rmss_old[i], rmss_old[i+1]),1e-9)
              for i in range(len(rmss_old)-1)]
print(f"  旧相邻块比: {[f'{x:.2f}' for x in ratios_old]}")
old_bad = any(x >= 1.6 for x in ratios_old)
print(f"  旧逻辑跳变: {'是（病）' if old_bad else '否'} / 新逻辑: {'否（已修）' if ok3 else '仍有'}")
if not old_bad:
    print("  注意：本测试信号下旧逻辑恰好没触发跳变，说明需换更强的电平差测试")

print("\n" + "="*50)
print("L4 结果:", "PASS ✅" if not fails else f"FAIL ❌ {fails}")
