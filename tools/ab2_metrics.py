#!/usr/bin/env python3
"""第十轮 AB2 的可复用客观音频指标。"""
import numpy as np


def boundary_spike_ratio(x, boundary, radius=200):
    """边界单样本跳变 / 边界附近普通跳变中位数。

    大于 3 表示该已知拼接边界的跳变明显高于其本地波形正常变化。
    """
    x = np.asarray(x, np.float32).reshape(-1)
    if boundary <= 0 or boundary >= len(x):
        raise ValueError("boundary out of range")
    jump = float(abs(x[boundary] - x[boundary - 1]))
    lo, hi = max(1, boundary - radius), min(len(x) - 1, boundary + radius)
    local = np.abs(np.diff(x[lo - 1:hi + 1]))
    return jump / max(float(np.median(local)), 1e-12)
