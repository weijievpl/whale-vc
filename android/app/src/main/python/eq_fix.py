# -*- coding: utf-8 -*-
"""输出端频响校正（流式，纯 numpy）。

为什么需要：
  与 P9 官方同输入对比（14s 真人语音），我的输出频响：
      我的   0-1k=50.47% 1-3k=45.35% 3-6k=3.01% 6-8k=0.63% 8-14k=0.52%
      P9官方 0-1k=47.23% 1-3k=48.00% 3-6k=3.72% 6-8k=0.74% 8-14k=0.30%
  8k 以上多 73%（听感就是"杂音、毛刺、像没降噪"），1-3k 人声核心少 2.65pt。

  校正后（g1 参数，最终采用）：
      0-1k=48.48% 1-3k=48.06% 3-6k=2.71% 6-8k=0.54% 8-14k=0.22%
      （P9 官方：47.23 / 48.00 / 3.72 / 0.74 / 0.30）
  毛刺指标（二阶差分）从 0.01913 降到 0.01484，比 P9 官方的 0.01568 还低。

实现：STFT 域分频段增益，跨块保留 OLA 尾部，与整段处理逐样本一致。
"""
import numpy as np

NFFT = 2048
HOP = 512
SR = 40000

# 频段增益（dB）。数值来自与 P9 官方同输入对比反推。
EQ_GAINS = [
    (0, 1000, 0.0),
    (1000, 3000, 0.5),
    (3000, 6000, -0.3),
    # 【实验】原为 -1.2 / -4.0 / -10.0：那是在"AGC 块级阶跃造成宽带毛刺"时期
    # 反向压出来的补偿。阶跃已由 AGC 斜坡修掉，且实测 HTP 在 6kHz 以上本就
    # 少约 40%，继续压会让声音发闷。此处改为不压（最顶部轻微收一点）。
    # 实测标定（真机 HTP vs 离线 ORT，FLEURS 同段）：
    #   原 -1.2/-4.0/-10.0 → 6-12k 0.587×、12-20k 0.574×（偏闷）
    #   全 0             → 6-12k 1.125×、12-20k 1.465×（偏亮）
    #   取中间值，目标 ≈1.0（即贴近模型本声）
    # 【HTP 高频标定】真机 HTP 在 6kHz 以上本就比 ORT 少约 40%，而旧值
    # (-1.2/-4.0/-10.0) 是在"AGC 块级阶跃造成宽带毛刺"时期反向压出来的补偿。
    # 阶跃已由 AGC 斜坡修掉，旧值会把声音压闷。
    # 网格搜索（以离线 ORT 渲染为基准、在真机 HTP 输出上套曲线）得到：
    #   旧值   → 6-12k 0.59×、12-20k 0.57×（闷）
    #   全放开 → 6-12k 1.13×、12-20k 1.47×（亮）
    #   本组   → 6-12k 0.91×、12-20k 1.02×（最接近模型本声）
    (6000, 8000, 0.0),
    (8000, 14000, -1.5),
    (14000, 20000, -8.0),
]

_WIN = np.hanning(NFFT).astype(np.float32)
_W2 = (_WIN ** 2).astype(np.float32)


def _gain_curve(gains=None, sr=SR, nfft=NFFT):
    freqs = np.fft.rfftfreq(nfft, 1.0 / sr)
    db = np.zeros(len(freqs), np.float32)
    for lo, hi, g in (gains or EQ_GAINS):
        m = (freqs >= lo) & (freqs < hi)
        db[m] = g
    g = 10 ** (db / 20.0)
    k = 9
    ker = np.ones(k) / k
    return np.convolve(np.pad(g, (k // 2, k // 2), mode="edge"), ker, mode="valid")


def eq_oneshot(y, gains=None):
    """一次性整段 EQ（离线校验用）。"""
    y = np.asarray(y, np.float32).reshape(-1)
    if len(y) == 0:
        return y
    g = _gain_curve(gains)
    xp = np.pad(y, (NFFT, NFFT))
    n = 1 + (len(xp) - NFFT) // HOP
    idx = np.arange(NFFT)[None, :] + HOP * np.arange(n)[:, None]
    S = np.fft.rfft(xp[idx] * _WIN[None, :], axis=1).T
    S2 = S * g[:, None]
    yf = np.fft.irfft(S2.T, NFFT, axis=1) * _WIN[None, :]
    out = np.zeros((n - 1) * HOP + NFFT, np.float32)
    ws = np.zeros_like(out)
    for i in range(n):
        out[i*HOP:i*HOP+NFFT] += yf[i]
        ws[i*HOP:i*HOP+NFFT] += _W2
    out = out / np.maximum(ws, 1e-8)
    return out[NFFT:NFFT+len(y)].astype(np.float32)


class StreamEQ:
    """流式分频段 EQ，输出与 eq_oneshot 逐样本一致。

    帧 k 覆盖原始 [k*HOP-NFFT, k*HOP)，输出样本 p 由帧
    k ∈ [p//HOP, (p+NFFT)//HOP] 贡献 → 需要约 2*NFFT 前瞻（51ms @40k）。
    """

    def __init__(self, gains=None):
        self.g = _gain_curve(gains)
        self.reset()

    def reset(self):
        self._buf = np.zeros(0, np.float32)
        self._buf_off = -NFFT
        self._padded = False
        self._frame = 0
        self._acc = np.zeros(0, np.float32)
        self._accw = np.zeros(0, np.float32)
        self._acc_off = -NFFT
        self._emitted = 0

    def _ensure_acc(self, start, end):
        if start < self._acc_off:
            g = self._acc_off - start
            self._acc = np.concatenate([np.zeros(g, np.float32), self._acc])
            self._accw = np.concatenate([np.zeros(g, np.float32), self._accw])
            self._acc_off = start
        cur = self._acc_off + len(self._acc)
        if end > cur:
            g = end - cur
            self._acc = np.concatenate([self._acc, np.zeros(g, np.float32)])
            self._accw = np.concatenate([self._accw, np.zeros(g, np.float32)])

    def _do_frame(self, k):
        s = k * HOP - NFFT
        lo = s - self._buf_off
        seg = self._buf[lo:lo + NFFT] * _WIN
        S = np.fft.rfft(seg) * self.g
        yf = np.fft.irfft(S, NFFT) * _WIN
        self._ensure_acc(s, s + NFFT)
        o = s - self._acc_off
        self._acc[o:o + NFFT] += yf
        self._accw[o:o + NFFT] += _W2

    def process(self, x):
        x = np.asarray(x, np.float32).reshape(-1)
        if len(x) == 0:
            return np.zeros(0, np.float32)
        if not self._padded:
            self._buf = np.concatenate([np.zeros(NFFT, np.float32), self._buf])
            self._padded = True
        self._buf = np.concatenate([self._buf, x])

        while self._buf_off + len(self._buf) >= self._frame * HOP:
            self._do_frame(self._frame)
            self._frame += 1

        limit = self._frame * HOP - NFFT
        if limit <= self._emitted:
            return np.zeros(0, np.float32)
        lo = max(0, self._emitted - self._acc_off)
        hi = min(len(self._acc), limit - self._acc_off)
        if hi <= lo:
            return np.zeros(0, np.float32)
        seg = self._acc[lo:hi] / np.maximum(self._accw[lo:hi], 1e-8)
        self._emitted = limit

        keep = self._emitted - self._acc_off
        if keep > 16384:
            self._acc = self._acc[keep:].copy()
            self._accw = self._accw[keep:].copy()
            self._acc_off = self._emitted
        need_from = self._frame * HOP - NFFT
        drop = need_from - self._buf_off
        if drop > 32768:
            self._buf = self._buf[drop:].copy()
            self._buf_off += drop
        return seg.astype(np.float32)

    def flush(self, total_len):
        n_frames = 1 + (total_len + NFFT) // HOP
        while self._frame < n_frames:
            k = self._frame
            need = k * HOP
            have = self._buf_off + len(self._buf)
            if have < need:
                self._buf = np.concatenate([self._buf, np.zeros(need - have, np.float32)])
            self._do_frame(k)
            self._frame += 1
        if total_len <= self._emitted:
            return np.zeros(0, np.float32)
        lo = max(0, self._emitted - self._acc_off)
        hi = min(len(self._acc), total_len - self._acc_off)
        if hi <= lo:
            return np.zeros(0, np.float32)
        seg = self._acc[lo:hi] / np.maximum(self._accw[lo:hi], 1e-8)
        self._emitted = total_len
        return seg.astype(np.float32)
