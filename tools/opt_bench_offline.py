#!/usr/bin/env python3
"""离线全管线 benchmark（proot ORT-CPU shim，与端上同一份 onnx_role）。

以 App 同款 20ms 粒度把 48k WAV 喂进 push()，得到：
  - 每阶段每块耗时（t_hub / t_f0 / t_gen / t_sgen / t_fromhar）
  - 端到端墙钟 RTF（离线 CPU，仅做相对比较；gen 走 ORT 慢路径，不代表端上）
  - 输出 WAV（40k），供模式间音质对比
"""
import sys, os, time, wave, argparse
sys.path.insert(0, "/workspace/rvc-mobile/rvc-mobile/android/app/src/main/python")
sys.path.insert(0, "/workspace/rvc-mobile/rvc-mobile/tools")
import opt_ort_shim
onnx_role = opt_ort_shim.install()
import numpy as np

ap = argparse.ArgumentParser()
ap.add_argument("--wav", default="/sdcard/RVC_UI_Audit/ab/rvc_c1_input_48k.wav")
ap.add_argument("--seconds", type=float, default=6.0)
ap.add_argument("--tag", default="base")
ap.add_argument("--out-wav", default=None)
ap.add_argument("--json-out", default=None)
args = ap.parse_args()

MODEL_DIR = "/workspace/rvc-mobile/rvc-mobile/.audit_model_tmp"
NATIVE_LIB = "/workspace/rvc-mobile/rvc-mobile/android/app/src/main/jniLibs/arm64-v8a"

onnx_role.create(MODEL_DIR, NATIVE_LIB, use_qnn=False, threads=6,
                        pitch=0.0, rms_mix=0.75, files_dir=MODEL_DIR, soc=None,
                        gamma=True, denoise=False, eq=True, index_rate=0.0)

w = wave.open(args.wav, "rb")
sr, nch, sw = w.getframerate(), w.getnchannels(), w.getsampwidth()
raw = w.readframes(w.getnframes())
w.close()
a = np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0
if nch > 1:
    a = a.reshape(-1, nch).mean(axis=1)
if sr != 48000:
    x = np.linspace(0, len(a) - 1, int(len(a) * 48000 / sr))
    a = np.interp(x, np.arange(len(a)), a).astype(np.float32)

n = min(len(a), int(args.seconds * 48000))
CH = 960  # 20ms @48k，与端上喂入粒度一致

# 预热 1.5s
warm_end = min(n, 48000 * 3 // 2)
pos = 0
while pos < warm_end:
    onnx_role.push(a[pos:pos + CH]); pos += CH
role = onnx_role._ROLE
role.t_hub = role.t_f0 = role.t_gen = role.t_sgen = role.t_fromhar = 0.0
out_bytes = []
t0 = time.time()
while pos < n:
    out_bytes.append(onnx_role.push(a[pos:pos + CH]))
    pos += CH
out_bytes.append(onnx_role.flush())
wall = time.time() - t0
dur_s = (n - warm_end) / 48000.0

cnt = max(1, onnx_role._ROLE.n_blk)
per = {k: getattr(role, k) / cnt * 1000.0
       for k in ("t_hub", "t_f0", "t_gen", "t_sgen", "t_fromhar")}
res = {
    "tag": args.tag, "audio_s": round(dur_s, 2),
    "wall_s": round(wall, 2), "rtf_wall": round(wall / dur_s, 3),
    "blocks": cnt,
    "stage_ms_per_block": {k: round(v, 1) for k, v in per.items()},
    "dropped": int(onnx_role._DROPPED),
}
print(res, flush=True)
if args.out_wav:
    ob = b"".join(out_bytes)
    o = np.frombuffer(ob, np.float32)
    ww = wave.open(args.out_wav, "wb")
    ww.setnchannels(1); ww.setsampwidth(2); ww.setframerate(40000)
    ww.writeframes((np.clip(o, -1, 1) * 32767).astype(np.int16).tobytes())
    ww.close()
    print("wav ->", args.out_wav, len(o) / 40000.0, "s", flush=True)
if args.json_out:
    import json
    json.dump(res, open(args.json_out, "w"), ensure_ascii=False, indent=1)
