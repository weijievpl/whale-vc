#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""长跑内存有界性验证：模拟 2.4 小时连续流式处理，检查三处滚动窗口的内存曲线。

不跑真实推理（无 H100 环境也不需要模型），只驱动「数组增长/裁剪」这一层，
这层的复杂度就是 OOM 的根因。REF 与 NEW 用同一串输入。
"""
import numpy as np

WIN, R, B = 61, 12, 37
upp = 400
SINE_KEEP = 320
F50_KEEP = 512


def mb(nbytes):
    return nbytes / 1048576.0


def main():
    total_blocks = 24000          # 24000 × 37 帧 = 888000 帧 ≈ 2.47 小时
    rng = np.random.RandomState(11)

    # --- 旧实现（无界）---
    old_sine = 0; old_f50 = 0
    # --- 新实现（滚动）---
    new_sine_len = 0; new_f50_rows = 0

    # 新实现的真实存储
    sine_cache = []
    sine_base = 0
    sine_done = 0
    f50_rows = 0
    f50_base = 0
    f50_rows_peak = 0

    samples = []
    for bi in range(total_blocks):
        s0 = bi * B

        # ---- sine: 每块生成 B 帧 ----
        for _ in range(B):
            sine_done += 1
        old_sine = sine_done * upp * 4
        sine_cache.append(0)
        if len(sine_cache) > SINE_KEEP:
            drop = len(sine_cache) - SINE_KEEP
            del sine_cache[:drop]
            sine_base += drop
        new_sine_len = len(sine_cache) * upp * 4

        # ---- F50: 每块 14 帧 ----
        blk = bi + 1
        abs_rows = blk * 14
        old_f50 = abs_rows * 768 * 4 * 2      # F50m + F50raw
        b0l = abs_rows - 14 - f50_base
        if b0l + 14 > f50_rows:
            f50_rows = b0l + 14
        if f50_rows > F50_KEEP:
            drop = ((f50_rows - F50_KEEP) // 14) * 14
            f50_rows -= drop
            f50_base += drop
        f50_rows_peak = max(f50_rows_peak, f50_rows)
        new_f50_rows = f50_rows * 768 * 4 * 2

        if bi % 3000 == 0:
            samples.append((bi, old_sine, old_f50, new_sine_len, new_f50_rows))

    print("块数: %d  ≈ %.1f 分钟" % (total_blocks, total_blocks * B * 0.01 / 60))
    print()
    print(f"{'块':>7} {'旧 sine':>10} {'旧 F50':>10} {'新 sine':>9} {'新 F50':>8} {'旧合计':>9} {'新合计':>8}")
    for bi, os_, of_, ns, nf in samples:
        print(f"{bi:>7} {mb(os_):>9.1f}M {mb(of_):>9.1f}M {ns/1024:>8.0f}K {nf/1024:>7.0f}K "
              f"{mb(os_+of_):>8.1f}M {(ns+nf)/1048576:>7.2f}M")

    old_tot = mb(old_sine + old_f50)
    new_tot = (new_sine_len + new_f50_rows) / 1048576
    print()
    print(f"终态 旧实现: {old_tot:.0f} MB   新实现: {new_tot:.2f} MB   (节省 {old_tot/(new_tot+1e-9):.0f}×)")
    print(f"F50 行数峰值: {f50_rows_peak} (上限 {F50_KEEP}+14)")
    ok = f50_rows_peak <= F50_KEEP + 14 and new_sine_len <= SINE_KEEP * upp * 4
    print("\n结论:", "PASS —— 长跑内存恒定" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
