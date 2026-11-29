#!/usr/bin/env python3
"""对拍体系：我们的引擎 vs RVC 原版实时语义参考（嫁接 mobile-rvc rt_pipeline 调度）。

参考侧：realtime_gui.audio_callback 语义（块滑动/extra 前瞻/SOLA 交叉淡化/rms 包络），
        模型图用我们已有的官方 ONNX（contentvec_fp32 / rmvpe / hutao_generator_fp32）。
我方侧：onnx_role.push 全链路（自研 gate/AGC/gamma/EQ 可开关）。
对齐：全局互相关找最佳滞后，重叠区算波形相关/对数谱距离/能量包络相关。
单进程跑完全部变体后退出（内存纪律）。
"""
import sys, os, wave, json, math
sys.path.insert(0, "/workspace/rvc-mobile/rvc-mobile/android/app/src/main/python")
sys.path.insert(0, "/workspace/rvc-mobile/rvc-mobile/tools")
import opt_ort_shim
onnx_role = opt_ort_shim.install()
import numpy as np
import onnxruntime as ort

MD = "/workspace/rvc-mobile/rvc-mobile/.audit_model_tmp"
WAV_IN = "/sdcard/RVC_UI_Audit/ab/rvc_c1_input_48k.wav"
OUT_JSON = "/workspace/handover/parity_result.json"

def load_wav_mono48k(p):
    w = wave.open(p, "rb"); sr = w.getframerate()
    a = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768.0
    nch = w.getnchannels(); w.close()
    if nch > 1:
        a = a.reshape(-1, nch).mean(axis=1)
    return sr, a

# ---------------------------------------------------------------- 参考侧
class RefVC:
    """realtime_gui 语义（嫁接自 mobile-rvc rt_pipeline.py, MIT），f0 换 rmvpe。"""
    F0_MIN, F0_MAX = 50.0, 1100.0

    def __init__(self, block_time=0.64, crossfade=0.05, extra=2.5, deterministic=True):
        so = ort.SessionOptions(); so.intra_op_num_threads = 4
        mk = lambda p: ort.InferenceSession(p, so, providers=["CPUExecutionProvider"])
        self.cv = mk(os.path.join(MD, "contentvec_fp32.onnx"))
        self.rmvpe = mk("/sdcard/models/胡桃/rmvpe.onnx")
        self.gen = mk(os.path.join(MD, "hutao_generator_fp32.onnx"))
        self.basis = onnx_role._mel_basis()
        self.sr = 48000; self.tgt_sr = 40000; self.upp = 400
        self.p_block, self.p_xf, self.p_extra = block_time, crossfade, extra
        zc = self.zc = 480
        r = lambda t: int(np.round(t * self.sr / zc)) * zc
        self.block_frame = r(block_time)
        self.bf16 = 160 * self.block_frame // zc
        self.xf_frame = r(crossfade)
        self.sola_b = min(self.xf_frame, 4 * zc)
        self.sola_s = zc
        self.extra_frame = r(extra)
        n = self.extra_frame + self.xf_frame + self.sola_s + self.block_frame
        self.in48 = np.zeros(n, np.float32)
        self.in16 = np.zeros(160 * n // zc, np.float32)
        self.rms_buf = np.zeros(4 * zc, np.float32)
        # SOLA 在 40k 输出域做（参考实现先重采样回 48k 再 SOLA，本实现直接 40k）
        self.bf40 = int(round(self.block_frame * self.tgt_sr / self.sr))
        self.sb40 = max(1, int(round(self.sola_b * self.tgt_sr / self.sr)))
        self.ss40 = max(1, int(round(self.sola_s * self.tgt_sr / self.sr)))
        self.sola_buf = np.zeros(self.sb40, np.float32)
        self.skip_head = self.extra_frame // zc
        self.ret_len = (self.block_frame + self.sola_b + self.sola_s) // zc
        fi = np.sin(0.5 * np.pi * np.linspace(0, 1, self.sb40, dtype=np.float32)) ** 2
        self.fade_in, self.fade_out = fi.astype(np.float32), (1 - fi).astype(np.float32)
        self.cache_pitch = np.zeros(1024, np.int64)
        self.cache_pitchf = np.zeros(1024, np.float32)
        self.deterministic = deterministic
        self.f0_mel_min = 1127 * np.log(1 + self.F0_MIN / 700)
        self.f0_mel_max = 1127 * np.log(1 + self.F0_MAX / 700)
        self.threshold = -60.0   # 关门（原版默认 -60，等于不门）

    def _rmvpe_f0(self, x16):
        mel = onnx_role._stft_mag(x16.astype(np.float32), self.basis)
        nm = (mel.shape[1] // 4) * 4
        f0s = []
        # rmvpe 只接受 time=32/64：按 64 帧分窗解码后拼接
        STEP = 64
        for s0 in range(0, max(nm, 1), STEP):
            seg = mel[:, s0:s0 + STEP]
            if seg.shape[1] < 4:
                break
            if seg.shape[1] != STEP:
                seg = np.pad(seg, ((0, 0), (0, STEP - seg.shape[1])))
            prob = self.rmvpe.run(None, {"input": np.ascontiguousarray(seg[None], np.float32)})[0]
            prob = prob.reshape(-1, 360)[:seg.shape[1]]
            f0s.append(onnx_role._f0_decode(prob, thred=0.03))
        f0 = np.concatenate(f0s) if f0s else np.zeros(1, np.float32)
        return f0[:nm].astype(np.float32)

    def _f0_post(self, f0, key):
        uv = f0 == 0
        if np.any(~uv):
            f0[uv] = np.interp(np.where(uv)[0], np.where(~uv)[0], f0[~uv])
        f0 = (f0 * pow(2, key / 12)).astype(np.float32)
        fm = (1127 * np.log(1 + f0 / 700)).astype(np.float32)
        pos = fm > 0
        fm[pos] = (fm[pos] - self.f0_mel_min) * 254 / (self.f0_mel_max - self.f0_mel_min) + 1
        fm[fm <= 1] = 1; fm[fm > 255] = 255
        return np.round(fm).astype(np.int64), f0

    def _infer(self):
        x = self.in16
        feats = self.cv.run(None, {"wav": x[None].astype(np.float32)})[0][0]
        feats = np.concatenate([feats, feats[-1:]], 0)
        p_len = len(x) // 160
        n16 = self.bf16 + 800
        f0 = self._rmvpe_f0(x[-n16:])
        pitch, pitchf = self._f0_post(f0, 0.0)
        shift = self.bf16 // 160
        self.cache_pitch[:-shift] = self.cache_pitch[shift:].copy()
        self.cache_pitchf[:-shift] = self.cache_pitchf[shift:].copy()
        self.cache_pitch[4 - len(pitch):] = pitch[3:-1]
        self.cache_pitchf[4 - len(pitch):] = pitchf[3:-1]
        cp = self.cache_pitch[-p_len:]
        cpf = self.cache_pitchf[-p_len:]
        phone = np.repeat(feats, 2, axis=0)[:p_len]
        rl = self.ret_len
        nsff0 = cpf[self.skip_head:self.skip_head + rl].astype(np.float32)
        noise = (np.zeros((1, 192, rl), np.float32) if self.deterministic
                 else np.random.default_rng(1234).standard_normal((1, 192, rl)).astype(np.float32))
        audio = self.gen.run(None, {
            "phone": phone[self.skip_head:self.skip_head + rl][None].astype(np.float32),
            "phone_lengths": np.array([rl], np.int64),
            "pitch": cp[self.skip_head:self.skip_head + rl][None],
            "nsff0": nsff0[None],
            "sid": np.array([0], np.int64),
            "noise": noise,
        })[0].reshape(-1)[:rl * self.upp]
        return audio.astype(np.float32)

    def process_block(self, indata):
        zc, bf = self.zc, self.block_frame
        indata = indata.astype(np.float32).copy()
        if self.threshold > -60:
            indata = np.append(self.rms_buf, indata)
            rms = onnx_role  # 门在原版阈值 -60 下不启用；保留占位
            indata = indata[2 * zc:]
        self.in48[:-bf] = self.in48[bf:].copy()
        self.in48[-len(indata):] = indata
        self.in16[:-self.bf16] = self.in16[self.bf16:].copy()
        # 线性重采样 48k→16k（参考侧重简便；两侧同源音频）
        seg = self.in48[-len(indata) - 2 * zc:]
        n16 = int(len(seg) * 16000 / 48000)
        res = np.interp(np.linspace(0, len(seg) - 1, n16), np.arange(len(seg)), seg).astype(np.float32)
        self.in16[-160 * (len(indata) // zc + 1):] = res[160:]
        wav = self._infer()
        # 响度混合 rms_mix_rate=0 → 不做
        sb, ss, bf = self.sb40, self.ss40, self.bf40
        ci = wav[:sb + ss]
        nom = np.correlate(ci, self.sola_buf, mode="valid")
        den = np.sqrt(np.correlate(ci * ci, np.ones(sb, np.float32), mode="valid") + 1e-8)
        off = int(np.argmax(nom / den))
        wav = wav[off:].copy()
        wav[:sb] = wav[:sb] * self.fade_in + self.sola_buf * self.fade_out
        self.sola_buf[:] = wav[bf:bf + sb]
        return wav[:bf].astype(np.float32)

# ---------------------------------------------------------------- 指标
def align_corr(a, b, lo=-60000, hi=60000, step=250, c0=40000, n=120000):
    a = a - a.mean(); b = b - b.mean()
    best = (0, -2.0)
    for lag in range(lo, hi + 1, step):
        i0 = c0 + lag
        if i0 < 0 or i0 + n > len(b) or c0 + n > len(a):
            continue
        A = a[c0:c0 + n]; B = b[i0:i0 + n]
        r = float(np.dot(A, B) / (np.linalg.norm(A) * np.linalg.norm(B) + 1e-9))
        if r > best[1]: best = (lag, r)
    return best

def metrics(a, b, lag):
    n = 120000; c0 = 40000
    i0 = c0 + lag
    if i0 < 0 or i0 + n > len(b): return {}
    A = a[c0:c0 + n]; B = b[i0:i0 + n]
    corr = float(np.corrcoef(A, B)[0, 1])
    FA = np.abs(np.fft.rfft(A * np.hanning(n))); FB = np.abs(np.fft.rfft(B * np.hanning(n)))
    lsd = float(np.linalg.norm(np.log(FA + 1e-3) - np.log(FB + 1e-3)) / np.linalg.norm(np.log(FA + 1e-3)))
    snr = float(10 * np.log10(np.sum(A ** 2) / (np.sum((A - B) ** 2) + 1e-9)))
    return {"corr": round(corr, 4), "lsd": round(lsd, 4), "snr_db": round(snr, 2)}

# ---------------------------------------------------------------- 主流程
def main():
    sr, x = load_wav_mono48k(WAV_IN)
    n = min(len(x), int(7.0 * 48000))
    x = x[:n]
    CH = 960  # 20ms @48k
    out = {}

    # ---- 参考侧（0.64 块，确定性零噪声，gate 关，index 关，rms_mix 关） ----
    ref = RefVC(block_time=0.64, deterministic=True)
    rf = []
    for i in range(0, len(x) - ref.block_frame + 1, ref.block_frame):
        rf.append(ref.process_block(x[i:i + ref.block_frame]))
    ref_out = np.concatenate(rf)
    np.save("/workspace/handover/parity_ref.npy", ref_out)
    print("ref blocks done:", len(ref_out), flush=True)

    # ---- 我方变体 ----
    variants = [
        ("full",  dict(gamma=True,  denoise=True,  eq=True,  rms=0.25, gate="0.030")),
        ("minimal", dict(gamma=False, denoise=False, eq=False, rms=0.0,  gate="0.0")),
    ]
    os.environ["RVC_NOISE_ZEROS"] = "1"
    for tag, cfg in variants:
        os.environ["RVC_SILENCE_RMS"] = cfg["gate"]
        onnx_role.create(MD, "/workspace/rvc-mobile/rvc-mobile/android/app/src/main/jniLibs/arm64-v8a",
                         use_qnn=False, threads=4, pitch=0.0, rms_mix=cfg["rms"], files_dir=MD,
                         soc=None, gamma=cfg["gamma"], denoise=cfg["denoise"], eq=cfg["eq"], index_rate=0.0)
        pos = 0
        ob = []
        while pos < n:
            ob.append(onnx_role.push(x[pos:pos + CH])); pos += CH
        ob.append(onnx_role.flush())
        o = np.frombuffer(b"".join(ob), np.float32)
        lag, r = align_corr(ref_out, o)
        m = metrics(ref_out, o, lag)
        m.update({"lag": lag, "align_corr": round(r, 4)})
        out[tag] = m
        np.save(f"/workspace/handover/parity_{tag}.npy", o)
        print(tag, m, flush=True)

    json.dump(out, open(OUT_JSON, "w"), ensure_ascii=False, indent=1)
    print("saved", OUT_JSON, flush=True)

if __name__ == "__main__":
    main()
