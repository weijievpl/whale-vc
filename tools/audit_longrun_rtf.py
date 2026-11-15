#!/usr/bin/env python3
# Read-only long-run RTF trend for the backend audit (CPU path, PRoot).
# Runs the generator graph repeatedly for N seconds and records per-iteration
# latency + host CPU temperature/frequency sampled from sysfs, so we can see
# whether throughput degrades (throttling) over a sustained load.
#
# Usage: python3 tools/audit_longrun_rtf.py --models .audit_model_tmp --seconds 300
import argparse
import json
import os
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort

BLOCK_SEC = 0.64
FRAMES = 64
TEMP_PATHS = [
    "/sys/class/thermal/thermal_zone0/temp",
    "/sys/class/thermal/thermal_zone1/temp",
]
FREQ_GLOB = "/sys/devices/system/cpu/cpufreq/policy0/scaling_cur_freq"


def read_int(path):
    try:
        with open(path) as f:
            return int(f.read().strip())
    except Exception:
        return None


def cpu_temp_c():
    vals = [read_int(p) for p in TEMP_PATHS]
    vals = [v / 1000.0 for v in vals if v]
    return max(vals) if vals else None


def cpu_freq_mhz():
    v = read_int(FREQ_GLOB)
    return round(v / 1000.0) if v else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default=".audit_model_tmp")
    ap.add_argument("--seconds", type=float, default=300.0)
    ap.add_argument("--out", default="docs/audit_evidence/q4_longrun_rtf.jsonl")
    args = ap.parse_args()

    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    so.log_severity_level = 3
    gen = ort.InferenceSession(str(Path(args.models) / "hutao.onnx"), so,
                               providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(11)
    phone = rng.standard_normal((1, FRAMES, 768)).astype(np.float32)
    pitch = np.full((1, FRAMES), 1, np.int64)
    nsff0 = np.full((1, FRAMES), 200.0, np.float32)
    feed = {"phone": phone, "phone_lengths": np.array([FRAMES], np.int64),
            "pitch": pitch, "nsff0": nsff0, "sid": np.array([0], np.int64)}
    gen.run(None, feed)  # warmup

    t_start = time.time()
    i = 0
    path = args.out
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        while time.time() - t_start < args.seconds:
            t0 = time.perf_counter()
            gen.run(None, feed)
            ms = (time.perf_counter() - t0) * 1000.0
            rec = {
                "t_s": round(time.time() - t_start, 1),
                "iter": i,
                "ms": round(ms, 1),
                "rtf": round(ms / (BLOCK_SEC * 1000.0), 3),
                "cpu_temp_c": cpu_temp_c(),
                "cpu_freq_mhz": cpu_freq_mhz(),
            }
            f.write(json.dumps(rec) + "\n")
            f.flush()
            i += 1
    print(json.dumps({"iterations": i, "out": path,
                      "first_ms": None, "note": "see jsonl"}))


if __name__ == "__main__":
    main()
