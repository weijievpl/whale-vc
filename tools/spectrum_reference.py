#!/usr/bin/env python3
"""T-226：两种频谱前端的独立参考（NumPy 双精度，按 torchaudio / librosa 的公式写，不看 Kotlin 和 C++ 的实现）。

    python3 tools/spectrum_reference.py > android/app/src/test/resources/t226_spectrum.tsv

声音全部用整数和双精度四则运算造，三种语言算出来逐位相同，所以只存答案、不存声音。
每行：前端、声音、帧、频带、值。
"""
import numpy as np

RATE = 16_000


# ---- 声音：和 SpectrumSignals.kt、whale_spectrum_selftest.cpp 里的同名函数一一对应

def lcg(n, seed):
    out, x = np.empty(n), seed
    for i in range(n):
        x = (x * 1_103_515_245 + 12_345) & 0x7FFFFFFF
        out[i] = x / 1_073_741_824.0 - 1.0
    return out


def tone(n):
    out, a, b = np.empty(n), 0.0, 0.03
    for i in range(n):
        out[i] = a
        a, b = b, 1.9925 * b - a
    return out


def speech(n):
    """一串间隔会变的脉冲，经过三个共振峰；中间断开 0.2 秒，开头和结尾有渐变。"""
    noise = lcg(n, 77)
    poles = ((1.90, 0.93), (1.62, 0.90), (0.75, 0.85))
    state = [[0.0, 0.0] for _ in poles]
    out, wait = np.zeros(n), 0
    for i in range(n):
        push = 0.002 * noise[i]
        if wait == 0:
            push += 1.0
            wait = 70 + (i // 1_600) % 5 * 9
        wait -= 1
        total = 0.0
        for (c, r), s in zip(poles, state):
            now = push + c * s[0] - r * s[1]
            s[1], s[0] = s[0], now
            total += now
        ramp = min(1.0, i / 2_000.0, (n - 1 - i) / 2_000.0)
        out[i] = 0.0 if 9_600 <= i < 12_800 else 0.04 * ramp * total
    return out


def signals(n):
    noise = lcg(n, 12_345)
    return {
        "silence": np.zeros(n),
        "tone": tone(n),
        "noise": 0.5 * noise,
        "full": np.where(np.arange(n) // 37 % 2 == 0, 1.0, -1.0),
        "faint": 0.00001 * noise,
        "offset": 0.3 + 0.01 * noise,
    }


# ---- 前端

def astra_mel(pcm):
    """AstraF0 mel.py：MelSpectrogram(n_fft=1024, hop=160, center, reflect, slaney, 20–8000 Hz)，幅度带 1e-6 下限，取自然对数。"""
    x = pcm.astype(np.float32).astype(np.float64)
    frames = len(x) // 160 + 1
    if len(x) < 513:
        x = np.pad(x, (0, 513 - len(x)))
    x = np.pad(x, 512, mode="reflect")
    window = 0.5 * (1.0 - np.cos(2.0 * np.pi * np.arange(1024) / 1024))
    spectrum = np.fft.rfft(np.stack([x[j * 160:j * 160 + 1024] * window for j in range(frames)]))
    magnitude = np.sqrt(spectrum.real ** 2 + spectrum.imag ** 2 + 1e-6)

    def hz_to_mel(f):
        return np.where(f >= 1000.0, 15.0 + np.log(np.maximum(f, 1e-9) / 1000.0) * 27.0 / np.log(6.4), f * 3.0 / 200.0)

    def mel_to_hz(m):
        return np.where(m >= 15.0, 1000.0 * np.exp(np.log(6.4) / 27.0 * (m - 15.0)), 200.0 / 3.0 * m)

    edges = mel_to_hz(np.linspace(hz_to_mel(np.float64(20.0)), hz_to_mel(np.float64(8000.0)), 130))
    ramps = edges[:, None] - np.linspace(0.0, 8000.0, 513)[None, :]
    width = np.diff(edges)
    bank = np.maximum(0.0, np.minimum(-ramps[:-2] / width[:-1, None], ramps[2:] / width[1:, None]))
    bank *= (2.0 / (edges[2:] - edges[:-2]))[:, None]
    return np.log(np.maximum(magnitude @ bank.T, 1e-5))


def kaldi_fbank(pcm):
    """torchaudio.compliance.kaldi.fbank(num_mel_bins=80, dither=0, snip_edges=True)，再减掉整句平均。"""
    x = pcm.astype(np.float32).astype(np.float64)
    frames = 1 + (len(x) - 400) // 160
    strided = np.stack([x[j * 160:j * 160 + 400] for j in range(frames)])
    strided = strided - strided.mean(axis=1, keepdims=True)
    strided = strided - 0.97 * np.concatenate([strided[:, :1], strided[:, :-1]], axis=1)
    strided = strided * (0.5 - 0.5 * np.cos(2.0 * np.pi * np.arange(400) / 399)) ** 0.85
    power = np.abs(np.fft.rfft(strided, n=512)) ** 2

    def mel(f):
        return 1127.0 * np.log(1.0 + f / 700.0)

    low, high = mel(20.0), mel(8000.0)
    step = (high - low) / 81
    left = low + np.arange(80)[:, None] * step
    at = mel(16_000.0 / 512 * np.arange(256))[None, :]
    bank = np.maximum(0.0, np.minimum((at - left) / step, (left + 2 * step - at) / step))
    out = np.log(np.maximum(power[:, :256] @ bank.T, np.finfo(np.float32).eps))
    return out - out.mean(axis=0, keepdims=True)


def main():
    cases = [("astra", name, astra_mel(pcm)) for name, pcm in signals(16_320).items()]
    cases.append(("astra", "short", astra_mel(0.5 * lcg(300, 12_345))))
    cases.append(("astra", "speech", astra_mel(speech(26_240))))
    cases += [("fbank", name, kaldi_fbank(pcm)) for name, pcm in signals(24_000).items()]
    cases.append(("fbank", "speech", kaldi_fbank(speech(24_000))))
    pick = np.random.default_rng(226)
    for front, name, table in cases:
        spots = pick.choice(table.size, size=min(160, table.size), replace=False)
        for spot in sorted(spots):
            frame, band = divmod(int(spot), table.shape[1])
            print(f"{front}\t{name}\t{frame}\t{band}\t{table[frame, band]:.9f}")


if __name__ == "__main__":
    main()
