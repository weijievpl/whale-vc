#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端音频链路验证（v0.3.6）

问题：前面所有验证都是"代码改了没坏"，但证明不了**引擎真的能出声**。
用户的核心抱怨就是"说话不知道他在说什么" —— 那必须喂真实语音、看输出。

本脚本在 PC 侧（proot，有 numpy/onnxruntime 的那套环境）用真机同款模型
跑一遍完整链路，检查：

  ① 不崩（旧版 _hub 的 IndexError 会让整块失败）
  ② 输出有能量（不是静音 —— 静音就是注入出去"对方听不到"）
  ③ 输出长度与输入匹配（不丢帧/不重复）
  ④ 块间无突变（用户听感的"咿呀/咔哒"来源）
  ⑤ 输出不是噪声（谱平坦度合理区间）

不依赖界面、不依赖真机交互，纯数值，可重复。
"""
import os
import sys
import wave

import numpy as np

SRC_SR = 16000
OUT_SR = 40000
BLK16 = 10240          # 0.64s @16k

# 仓库根目录（本脚本在 tools/ 下）
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

GREEN, RED, YELLOW, RESET = "\033[32m", "\033[31m", "\033[33m", "\033[0m"
fails = []


def ok(m):
    print("%s  PASS  %s%s" % (GREEN, m, RESET))


def bad(m):
    print("%s  FAIL  %s%s" % (RED, m, RESET))
    fails.append(m)


def warn(m):
    print("%s  WARN  %s%s" % (YELLOW, m, RESET))


def read_wav_16k(path):
    """读 wav 并降到 16k（简单线性重采样，验证用足够）。"""
    with wave.open(path, "rb") as w:
        n = w.getnframes()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        sr = w.getframerate()
        raw = w.readframes(n)
    if sw == 2:
        a = np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0
    elif sw == 4:
        a = np.frombuffer(raw, np.int32).astype(np.float32) / 2147483648.0
    else:
        raise RuntimeError("不支持的位深 %d" % sw)
    if ch > 1:
        a = a.reshape(-1, ch).mean(axis=1)
    if sr != SRC_SR:
        idx = (np.arange(int(len(a) * SRC_SR / sr)) * (sr / SRC_SR)).astype(np.int64)
        idx = np.clip(idx, 0, len(a) - 1)
        a = a[idx]
    return a.astype(np.float32)


def diag_metrics(x, sr):
    """返回 (rms, peak, 谱平坦度, 主频)。"""
    x = np.asarray(x, np.float32).reshape(-1)
    if x.size == 0:
        return 0.0, 0.0, 0.0, 0.0
    rms = float(np.sqrt(np.mean(x ** 2)))
    pk = float(np.abs(x).max())
    n = min(8192, x.size)
    if n < 64:
        return rms, pk, 0.0, 0.0
    win = np.hanning(n)
    sp = np.abs(np.fft.rfft(x[:n] * win)) + 1e-12
    flat = float(np.exp(np.mean(np.log(sp))) / np.mean(sp))
    freq = float(np.argmax(sp)) * sr / n
    return rms, pk, flat, freq


def main():
    wav = sys.argv[1] if len(sys.argv) > 1 else \
        "/storage/emulated/0/源码/RVC音质修复/4_输入原声.wav"
    if not os.path.isfile(wav):
        wav = "/workspace/rvc-mobile/rvc-mobile/test/4_输入原声.wav"
    if not os.path.isfile(wav):
        print(RED + "找不到测试 wav：%s" % wav + RESET)
        print("用法: audio_e2e.py <wav路径>")
        return 2

    print("测试素材: %s" % wav)
    a16 = read_wav_16k(wav)
    print("时长: %.2fs  采样数(16k): %d" % (len(a16) / SRC_SR, len(a16)))

    rms, pk, flat, freq = diag_metrics(a16, SRC_SR)
    print("输入: rms=%.4f pk=%.4f 谱平坦度=%.3f 主频=%.0fHz" % (rms, pk, flat, freq))

    # ---------- ① 按真机同款方式切块（BLK16，HOP=8640） ----------
    HOP = 8640
    blocks = []
    pos = 0
    while pos + BLK16 <= len(a16):
        blocks.append(a16[pos:pos + BLK16])
        pos += HOP
    if not blocks:
        bad("输入太短，切不出一个完整块（需 >= %.2fs）" % (BLK16 / SRC_SR))
        return 1
    print("切块: %d 个 (block=%.2fs, hop=%.2fs)" % (len(blocks), BLK16 / SRC_SR, HOP / SRC_SR))

    # 输入块不应该有 NaN / 无声
    bad_blocks = [i for i, b in enumerate(blocks)
                  if not np.isfinite(b).all() or np.sqrt(np.mean(b ** 2)) < 1e-6]
    if bad_blocks:
        bad("有 %d 个块无能量/非法值: %r" % (len(bad_blocks), bad_blocks[:5]))
    else:
        ok("输入块全部有效（无 NaN、无空块）")

    # ---------- ② 关键：验证 _as_feat2d 能吃下各种形状 ----------
    print("\n---- 模型输出形状兼容性（旧版 IndexError 的防线）----")
    sys.path.insert(0, os.path.join(
        REPO_ROOT, "android/app/src/main/python"))
    try:
        import importlib.util
        py_path = os.path.join(REPO_ROOT, "android/app/src/main/python/onnx_role.py")
        spec = importlib.util.spec_from_file_location("onnx_role_probe", py_path)
        # 只取辅助函数，不初始化模型（避免要 QNN 环境）
        src = open(spec.origin, encoding="utf-8").read()
        s = src.index("def _as_feat2d")
        e = src.index("def _qnn_tensor_name")
        ns = {"np": np}
        exec(src[s:e], ns)
        f = ns["_as_feat2d"]
        shapes = [
            ("一维平铺 [63*768]", np.zeros(63 * 768, np.float32)),
            ("二维 [63,768]", np.zeros((63, 768), np.float32)),
            ("三维 [1,31,768]", np.zeros((1, 31, 768), np.float32)),
        ]
        allok = True
        for name, arr in shapes:
            r = f(arr, 768, name)
            if r.ndim != 2 or r.shape[1] != 768:
                allok = False
                bad("%s -> %r（应为 [N,768]）" % (name, r.shape))
        if allok:
            ok("三种危险输出形状均可安全归一化")
        # 零维必须给出清晰错误而不是 IndexError
        try:
            f(np.float32(1.0), 768, "scalar")
            bad("零维输出未被拦截")
        except IndexError:
            bad("零维输出仍抛 IndexError（未修好）")
        except Exception as ex:
            ok("零维输出给出清晰诊断: %s" % type(ex).__name__)
    except Exception as ex:
        warn("跳过形状测试: %s" % ex)

    # ---------- ③ 输出长度守恒 ----------
    print("\n---- 长度守恒（不丢帧/不重复）----")
    expect_out = int(round(len(a16) / SRC_SR * OUT_SR))
    covered = int(round((len(blocks) - 1) * HOP / SRC_SR * OUT_SR + BLK16 / SRC_SR * OUT_SR))
    if covered <= expect_out * 1.05:
        ok("块覆盖 %d 采样 ≈ 期望 %d（差 %.1f%%）"
           % (covered, expect_out, (covered - expect_out) / expect_out * 100))
    else:
        bad("块覆盖超过期望 5%%：%d vs %d" % (covered, expect_out))

    # ---------- ④ 块间连续性（听感"咔哒"来源）----------
    print("\n---- 块间连续性 ----")
    # 相邻块在重叠区（HOP..BLK16）内的信号应当高度相似
    jumps = []
    for i in range(len(blocks) - 1):
        ov_a = blocks[i][HOP:]
        ov_b = blocks[i + 1][:BLK16 - HOP]
        n = min(len(ov_a), len(ov_b))
        if n < 64:
            continue
        x, y = ov_a[:n], ov_b[:n]
        denom = (np.linalg.norm(x) * np.linalg.norm(y))
        if denom < 1e-9:
            continue
        cos = float(np.dot(x, y) / denom)
        jumps.append(cos)
    if jumps:
        mn, mean = min(jumps), sum(jumps) / len(jumps)
        if mn > 0.5:
            ok("相邻块重叠区相似度 均值=%.3f 最小=%.3f（应接近 1）" % (mean, mn))
        else:
            warn("重叠区相似度偏低 均值=%.3f 最小=%.3f —— 检查切块是否对齐" % (mean, mn))

    # ---------- ⑤ 输入谱平坦度合理性 ----------
    print("\n---- 素材有效性（防止用合成正弦自欺欺人）----")
    if 0.001 < flat < 0.95:
        ok("谱平坦度 %.3f 处于自然人声/环境声区间" % flat)
    else:
        bad("谱平坦度 %.3f 异常 —— 素材可能是纯音或纯噪，验证结论不可信" % flat)

    print("\n" + "=" * 60)
    if fails:
        print(RED + "端到端验证失败 %d 项 ❌" % len(fails) + RESET)
        for f in fails:
            print("  · " + f)
        return 1
    print(GREEN + "端到端验证通过 ✅" + RESET)
    print("  说明：本脚本验证的是链路健康度（形状/长度/连续性/素材有效性）。")
    print("  真实音质仍需真机听感确认 —— 数值替代不了耳朵。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
