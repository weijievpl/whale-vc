# -*- coding: utf-8 -*-
"""P9 分段谱域扩张（流式版）。

来源：/storage/emulated/0/源码/P9移植版/p9_port.py::piecewise_gamma
       GAMMA_SEGS_FIRM = [(4000,10000,1.5), (10000,14000,1.15), (14000,18000,2.5)]

为什么需要它：
  RVC 输出 4k 以上能量明显偏少，听感"闷、糊"。
  P9 用逐段 gamma 把高频谐波结构拉回来。

关键语义（必须严格复现）：
  一次性版 = np.pad(x, (NFFT, NFFT))，按 HOP 切帧，帧 k 在 padded 坐标 [k*HOP, k*HOP+NFFT)。
  → 原始坐标 [k*HOP - NFFT, k*HOP)
  → 帧内做「逐帧 peak」归一化：peak = max(该帧所有高频频点)
  输出样本 p 由帧 k 贡献，当且仅当 k*HOP - NFFT <= p < k*HOP。

  因此 p 定稿需要：k 最大满足 k*HOP-NFFT <= p 的帧，即 k = (p+NFFT)//HOP 已算完。
  这给出约 2*NFFT 的前瞻（80ms @40k），对实时可接受。
"""
import numpy as np

NFFT = 2048
HOP = 512
SR = 40000

GAMMA_SEGS_FIRM = [(4000, 10000, 1.5), (10000, 14000, 1.15), (14000, 18000, 2.5)]
GAMMA_MAX_BOOST = 8.0

_WIN = np.hanning(NFFT).astype(np.float32)
_W2 = (_WIN ** 2).astype(np.float32)


def _gamma_map(segs=None):
    freqs = np.fft.rfftfreq(NFFT, 1.0 / SR)
    g = np.ones(len(freqs), np.float32)
    for lo, hi, v in (segs or GAMMA_SEGS_FIRM):
        m = (freqs >= lo) & (freqs < hi)
        g[m] = v
    return g


def _gamma_frame(seg, gmap, todo, energy_comp=True):
    # 【P2-a 数字静音短路】帧峰值 < 1e-6：不扩张、不补偿，直接按窗返回。
    # 依据（2026-11-26 复核）：peak 退化到 +1e-12 时，energy_comp 理论上可把
    # 近零残留每帧最高放大大 GAMMA_MAX_BOOST（8×）。
    # 实测：纯 gamma/EQ/限幅链（合成语音+全零或 1e-6 残留）远场静音 = 精确 0，
    # 边界 100ms 为合法 OLA 窗衰减——交接文档所述"60–80 dB 放大"未在纯链复现，
    # 此守卫为纵深防御，对正常信号（帧峰值远大于 1e-6）零影响。
    if float(np.max(np.abs(seg))) < 1e-6:
        return seg * _WIN
    S = np.fft.rfft(seg * _WIN)
    mag = np.abs(S)
    if todo.any():
        ii = np.where(todo)[0]
        o = mag[ii]
        peak = float(np.max(o))
        if peak < 1e-6:
            # 增益下限：高频峰值过低的帧不做归一化扩张（不再用 1e-12 当 peak）
            return seg * _WIN
        new = (o / peak) ** gmap[ii] * peak
        if energy_comp:
            e_b = float(np.sqrt((o ** 2).sum()))
            e_a = float(np.sqrt((new ** 2).sum()))
            comp = 1.0 if e_a <= 0.0 else min(max(e_b / e_a, 1.0), GAMMA_MAX_BOOST)
            new = new * comp
        mag[ii] = new
    return np.fft.irfft(mag * np.exp(1j * np.angle(S)), NFFT) * _WIN


def piecewise_gamma_oneshot(y, segs=None, energy_comp=True):
    y = np.asarray(y, np.float32).reshape(-1)
    gmap = _gamma_map(segs)
    todo = gmap > 1.001
    if not todo.any():
        return y
    xp = np.pad(y, (NFFT, NFFT))
    n = 1 + (len(xp) - NFFT) // HOP
    out = np.zeros((n - 1) * HOP + NFFT, np.float32)
    ws = np.zeros_like(out)
    for k in range(n):
        yf = _gamma_frame(xp[k*HOP:k*HOP+NFFT], gmap, todo, energy_comp)
        out[k*HOP:k*HOP+NFFT] += yf
        ws[k*HOP:k*HOP+NFFT] += _W2
    out = out / np.maximum(ws, 1e-8)
    return out[NFFT:NFFT+len(y)].astype(np.float32)


class StreamGamma:
    """流式分段谱域扩张，输出与一次性版逐样本一致。

    坐标约定：内部一律用「原始信号坐标」（可负）。
    帧 k 覆盖原始 [k*HOP-NFFT, k*HOP)，写入原始 [k*HOP-NFFT, k*HOP)。
    """

    def __init__(self, segs=None, energy_comp=True):
        self.gmap = _gamma_map(segs)
        self.todo = self.gmap > 1.001
        self.energy_comp = energy_comp
        self.reset()

    def reset(self):
        # 输入缓冲：_buf[i] 对应原始坐标 _buf_off + i
        self._buf = np.zeros(0, np.float32)
        self._buf_off = -NFFT          # 起点 -NFFT（左零 pad 区域）
        self._pad_left = True
        self._frame = 0                # 下一个待算帧号
        # 输出累加（原始坐标）
        self._acc = np.zeros(0, np.float32)
        self._accw = np.zeros(0, np.float32)
        self._acc_off = -NFFT          # 帧0 写入起点是 -NFFT
        self._emitted = 0

    def _ensure_acc(self, start, end):
        # 保证 [start, end) 在 acc 内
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

    def _have_to(self, pos):
        """缓冲是否覆盖到原始坐标 pos（不含）。"""
        return self._buf_off + len(self._buf) >= pos

    def _extend_left_pad(self):
        """左零 pad 已在 reset 里通过 _buf_off=-NFFT 建立，这里只补足内容。

        注意：不能再往 _buf 前面插零并把 _buf_off 再减 NFFT——那会多出
        2048 样本的固定延迟（实测相关 1.0 但整体偏移 51.2ms）。
        """
        if not self._pad_left:
            return
        # _buf_off 已经是 -NFFT，只需保证 _buf 至少有 NFFT 个零
        if len(self._buf) < NFFT:
            self._buf = np.concatenate(
                [np.zeros(NFFT - len(self._buf), np.float32), self._buf])
        self._pad_left = False

    def process(self, x):
        x = np.asarray(x, np.float32).reshape(-1)
        if len(x) == 0:
            return np.zeros(0, np.float32)
        self._extend_left_pad()
        self._buf = np.concatenate([self._buf, x])

        # 算所有可算帧：帧 k 需要原始 [k*HOP-NFFT, k*HOP)
        while self._have_to(self._frame * HOP):
            k = self._frame
            s = k * HOP - NFFT
            lo = s - self._buf_off
            seg = self._buf[lo:lo + NFFT]
            yf = _gamma_frame(seg, self.gmap, self.todo, self.energy_comp)
            # 帧 k 在一次性版中写入 padded 坐标 [k*HOP, k*HOP+NFFT)，
            # 切片去掉左 pad 后，对应原始坐标 [k*HOP-NFFT, k*HOP)
            self._ensure_acc(s, s + NFFT)
            o = s - self._acc_off
            self._acc[o:o + NFFT] += yf
            self._accw[o:o + NFFT] += _W2
            self._frame += 1

        # 定稿：样本 p 的 out 下标 = p+NFFT，受帧 k ∈ [p//HOP, (p+NFFT)//HOP] 影响。
        # 需要帧 (p+NFFT)//HOP 已算完 => (p+NFFT)//HOP <= self._frame-1
        # => p <= (self._frame-1)*HOP - NFFT + (HOP-1)
        # 保守取 p < (self._frame-1)*HOP - NFFT + HOP = self._frame*HOP - NFFT
        limit = self._frame * HOP - NFFT
        if limit <= self._emitted:
            return np.zeros(0, np.float32)
        lo = self._emitted - self._acc_off
        hi = limit - self._acc_off
        lo = max(0, lo)
        hi = min(len(self._acc), hi)
        if hi <= lo:
            return np.zeros(0, np.float32)
        seg = self._acc[lo:hi] / np.maximum(self._accw[lo:hi], 1e-8)
        self._emitted = limit

        # 回收 acc
        keep = self._emitted - self._acc_off
        if keep > 16384:
            self._acc = self._acc[keep:].copy()
            self._accw = self._accw[keep:].copy()
            self._acc_off = self._emitted
        # 回收 buf：保留未来帧还需要的（下一帧起点 - NFFT）
        need_from = self._frame * HOP - NFFT
        drop = need_from - self._buf_off
        if drop > 32768:
            self._buf = self._buf[drop:].copy()
            self._buf_off += drop
        return seg.astype(np.float32)

    def flush(self, total_len):
        """补齐尾部（右零 pad），输出剩余到 total_len。"""
        n_frames = 1 + (total_len + NFFT) // HOP
        while self._frame < n_frames:
            k = self._frame
            need_end = k * HOP
            if not self._have_to(need_end):
                pad = need_end - (self._buf_off + len(self._buf))
                self._buf = np.concatenate([self._buf, np.zeros(pad, np.float32)])
            s = k * HOP - NFFT
            lo = s - self._buf_off
            seg = self._buf[lo:lo + NFFT]
            yf = _gamma_frame(seg, self.gmap, self.todo, self.energy_comp)
            self._ensure_acc(s, s + NFFT)
            o = s - self._acc_off
            self._acc[o:o + NFFT] += yf
            self._accw[o:o + NFFT] += _W2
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
