#!/usr/bin/env python3
# Read-only pipeline benchmark for the backend audit.
#
# Measures the real ONNX graphs used by the app, with the same block sizes the
# runtime uses, on CPUExecutionProvider inside PRoot (no NPU). It never touches
# product code, models, or prefs.
#
#   hubert768v2 : 0.64 s block  -> 10240 samples @16k  (and 20480 for the 2-block context)
#   rmvpe       : log-mel segment
#   hutao       : phone[1,64,768] + pitch + nsff0
#
# Usage: python3 tools/audit_pipeline_bench.py --models .audit_model_tmp -n 20
import argparse
import json
import statistics
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort

BLOCK_SEC = 0.64
SR16 = 16000
BLK16 = int(BLOCK_SEC * SR16)          # 10240
HOP16 = BLK16 - 1600                  # 8640 = BLK16 - 0.1s crossfade
FRAMES = 64                           # 0.64 s @ 100 fps


def stats(xs):
    xs = list(xs)
    s = sorted(xs)
    return {
        "n": len(xs),
        "p50_ms": round(statistics.median(xs), 2),
        "p95_ms": round(s[min(len(s) - 1, int(round(0.95 * len(s))) - 1)], 2),
        "max_ms": round(max(xs), 2),
        "min_ms": round(min(xs), 2),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default=".audit_model_tmp")
    ap.add_argument("-n", type=int, default=20)
    args = ap.parse_args()
    base = Path(args.models)

    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    so.log_severity_level = 3

    def session(name):
        t = time.perf_counter()
        s = ort.InferenceSession(str(base / name), so, providers=["CPUExecutionProvider"])
        return s, (time.perf_counter() - t) * 1000.0

    out = {"device": "PRoot on SM8750 (aarch64), CPUExecutionProvider only",
           "ort": ort.__version__, "numpy": np.__version__,
           "block_sec": BLOCK_SEC, "blk16": BLK16, "hop16": HOP16}

    hub, hub_create = session("hubert768v2.onnx")
    out["hubert_create_ms"] = round(hub_create, 2)
    out["hubert_providers"] = hub.get_providers()
    out["hubert_inputs"] = [[i.name, i.shape, i.type] for i in hub.get_inputs()]
    out["hubert_outputs"] = [[o.name, o.shape, o.type] for o in hub.get_outputs()]

    rmv, rmv_create = session("rmvpe.onnx")
    out["rmvpe_create_ms"] = round(rmv_create, 2)
    out["rmvpe_providers"] = rmv.get_providers()
    out["rmvpe_inputs"] = [[i.name, i.shape, i.type] for i in rmv.get_inputs()]
    out["rmvpe_outputs"] = [[o.name, o.shape, o.type] for o in rmv.get_outputs()]

    gen, gen_create = session("hutao.onnx")
    out["hutao_create_ms"] = round(gen_create, 2)
    out["hutao_providers"] = gen.get_providers()
    out["hutao_inputs"] = [[i.name, i.shape, i.type] for i in gen.get_inputs()]
    out["hutao_outputs"] = [[o.name, o.shape, o.type] for o in gen.get_outputs()]

    # deterministic pseudo-speech input (no randomness across runs)
    rng = np.random.default_rng(7)
    t = np.arange(BLK16, dtype=np.float32) / SR16
    audio16 = (0.12 * np.sin(2 * np.pi * 180 * t)
               + 0.05 * np.sin(2 * np.pi * 360 * t)
               + 0.01 * rng.standard_normal(BLK16)).astype(np.float32)

    # warmup (ORT graph optimisation / arena)
    hub.run(None, {"source": audio16[None, None, :]})
    rmv.run(None, {"input": np.zeros((1, 128, 256), np.float32)})
    gen.run(None, {
        "phone": np.zeros((1, FRAMES, 768), np.float32),
        "phone_lengths": np.array([FRAMES], np.int64),
        "pitch": np.zeros((1, FRAMES), np.int64),
        "nsff0": np.full((1, FRAMES), 200.0, np.float32),
        "sid": np.array([0], np.int64),
    })

    hub_ms, rmv_ms, gen_ms = [], [], []
    for _ in range(args.n):
        t0 = time.perf_counter()
        hub.run(None, {"source": audio16[None, None, :]})
        hub_ms.append((time.perf_counter() - t0) * 1000)

        t0 = time.perf_counter()
        rmv.run(None, {"input": np.zeros((1, 128, 256), np.float32)})
        rmv_ms.append((time.perf_counter() - t0) * 1000)

        t0 = time.perf_counter()
        gen.run(None, {
            "phone": np.frombuffer(rng.standard_normal(FRAMES * 768).astype(np.float32).tobytes(),
                                   np.float32).reshape(1, FRAMES, 768),
            "phone_lengths": np.array([FRAMES], np.int64),
            "pitch": np.full((1, FRAMES), 1, np.int64),
            "nsff0": np.full((1, FRAMES), 200.0, np.float32),
            "sid": np.array([0], np.int64),
        })
        gen_ms.append((time.perf_counter() - t0) * 1000)

    out["hubert"] = stats(hub_ms)
    out["rmvpe"] = stats(rmv_ms)
    out["hutao"] = stats(gen_ms)
    total_p50 = out["hubert"]["p50_ms"] + out["rmvpe"]["p50_ms"] + out["hutao"]["p50_ms"]
    out["total_p50_ms"] = round(total_p50, 2)
    out["rtf_p50"] = round(total_p50 / (BLOCK_SEC * 1000), 3)
    out["budget_ms"] = BLOCK_SEC * 1000
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
