"""Debug-only in-App benchmark runner.

This code executes only in the Android Debug APK and is reached through
RvcCore. It deliberately reuses the production onnx_role module's create/push/
flush/reset functions, so it does not implement a second inference chain.
"""
import hashlib
import json
import os
import struct
import time
import traceback
import wave

import numpy as np

BASE = "/sdcard/RVC_UI_Audit/public_benchmark_v1"
MANIFEST = os.path.join(BASE, "dataset_manifest.jsonl")
OUT_ROOT = os.path.join(BASE, "baseline_run", "inapp_debug")
# Round15-cont5: one directory per gate policy, schema-compatible with the
# 116-row development baseline (id/status/block_timings/calls/...).
HIST_ROOT = "/sdcard/RVC_UI_Audit/round15_auto_eval/device_runs"
SINGLE_ID = "fleurs_cmn_hans_cn_10112798408996336578"
THREE_IDS = (
    SINGLE_ID,
    "fleurs_en_us_10235738076911595987",
    "fleurs_ja_jp_10112379500600537933",
)


def _gsv_profile():
    """把 perf 里累计的 gsv 三段耗时摊成每 run 毫秒（诊断用，失败不影响基准）。"""
    try:
        import perf
        out = {}
        for g, v in (perf.REPORT.get("gsv", {}).get("by_graph", {}) or {}).items():
            n = max(1, int(v.get("runs", 0)))
            out[g] = {
                "runs": n,
                "ffi_ms": round(v.get("ffi_s", 0.0) * 1000.0 / n, 2),
                "alloc_ms": round(v.get("alloc_s", 0.0) * 1000.0 / n, 2),
                "execute_ms": round(v.get("execute_s", 0.0) * 1000.0 / n, 2),
                "total_ms": round(v.get("total_s", 0.0) * 1000.0 / n, 2),
            }
        return out
    except Exception as e:
        return {"error": repr(e)}


def _sha(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def _read_wav(path):
    # The frozen FLEURS corpus preserves IEEE_FLOAT RIFF (format=3), which
    # Python 3.12's wave module rejects. Parse RIFF without changing evidence.
    with open(path, "rb") as f:
        raw = f.read()
    if raw[:4] != b"RIFF" or raw[8:12] != b"WAVE":
        raise RuntimeError("not a RIFF/WAVE file")
    pos, fmt, payload = 12, None, None
    while pos + 8 <= len(raw):
        tag = raw[pos:pos + 4]
        size = struct.unpack_from("<I", raw, pos + 4)[0]
        chunk = raw[pos + 8:pos + 8 + size]
        if tag == b"fmt ":
            fmt = struct.unpack_from("<HHIIHH", chunk)
        elif tag == b"data":
            payload = chunk
        pos += 8 + size + (size & 1)
    if fmt is None or payload is None:
        raise RuntimeError("missing fmt or data chunk")
    code, channels, rate, _, _, bits = fmt
    if channels != 1 or rate != 16000:
        raise RuntimeError("unexpected input format %r" % (fmt,))
    if code == 3 and bits == 32:
        return np.frombuffer(payload, "<f4").copy()
    if code == 1 and bits == 16:
        return np.frombuffer(payload, "<i2").astype(np.float32) / 32768.0
    raise RuntimeError("unsupported input format %r" % (fmt,))


def _write_pcm16(path, data, sr=40000):
    with wave.open(path, "wb") as w:
        w.setparams((1, 2, sr, 0, "NONE", "not compressed"))
        w.writeframes((np.clip(data, -1, 1) * 32767).astype("<i2").tobytes())


def _wrap_calls(role):
    counts = {"contentvec_calls": 0, "rmvpe_calls": 0, "generator_calls": 0}
    hub, f0 = role._hub, role._f0

    def counted_hub(value):
        counts["contentvec_calls"] += 1
        return hub(value)

    def counted_f0(value):
        counts["rmvpe_calls"] += 1
        return f0(value)

    role._hub = counted_hub
    role._f0 = counted_f0
    # Generator can be HTP fromhar or ORT generator. Count real run invocations.
    if getattr(role, "gen_htp", False) and getattr(role, "gen_ctx", None) is not None:
        gen_owner = role.gen_ctx
        original = gen_owner.run

        def counted_gen(feeds):
            counts["generator_calls"] += 1
            return original(feeds)

        gen_owner.run = counted_gen
    else:
        gen_owner = role.s_gen
        original = gen_owner.run

        def counted_gen(feeds):
            counts["generator_calls"] += 1
            return original(feeds)

        gen_owner.run = counted_gen

    def restore():
        # gsv's QNN context is cached across role instances. Without restoring
        # this method, each later benchmark sample wraps the previous wrapper
        # and reports inflated generator counts (for example 55 vs 13).
        role._hub = hub
        role._f0 = f0
        gen_owner.run = original

    return counts, restore


# Round15-cont5: gate-policy names understood by this Debug runner only.
# The production engine is NOT modified; adaptive switches an existing
# Debug-only option, and 'adaptive_x5' / 'g6' are recorded as unavailable
# instead of being faked. See GATE_POLICY_NOTES.
GATE_POLICIES = ("current", "adaptive", "adaptive_x5", "g6", "adaptive_g6")
GATE_POLICY_NOTES = {
    "current": "production absolute gate SILENCE_RMS=0.030, 2-block hangover",
    "adaptive": "Round13 RelativeNoiseGate, DBG switch exp_r13_adaptive_gate",
    "adaptive_x5": "NOT RUNNABLE in-App: X5 moves the gate to the output stage, "
                   "which the production engine does not expose. No switch exists; "
                   "reported as UNSUPPORTED_IN_APP rather than simulated.",
    "g6": "Debug-only output-side gate with look-ahead. Runs the SAME production "
          "push/flush with the production gate left at 0.030 (so gated blocks are "
          "dropped exactly as in production), then applies its own 10 ms/200 ms "
          "gain curve with 100 ms look-ahead AFTER flush. This differs from the "
          "offline G6 (which bypasses the production gate); results are therefore "
          "labelled g6_post_gate and are NOT directly comparable to gate_ab3.",
    "adaptive_g6": "Round13 RelativeNoiseGate + the same post-flush look-ahead "
                   "gain (g6_post_gate). This is the App-side counterpart of the "
                   "offline X5/G6 family; the gate itself is the existing Debug "
                   "option exp_r13_adaptive_gate, nothing new.",
}


def _thermal():
    """Read-only temperature sampling. Missing sysfs values stay null."""
    out = {"t": time.time(), "cpu_hal": None, "battery": None, "thermal_status": None}
    try:
        import glob
        vals = {}
        for p in glob.glob("/sys/class/thermal/thermal_zone*"):
            try:
                with open(os.path.join(p, "type")) as f:
                    name = f.read().strip()
                with open(os.path.join(p, "temp")) as f:
                    v = int(f.read().strip())
                vals[name] = v / 1000.0
            except Exception:
                continue
        if vals:
            out["zones"] = vals
            for k, v in vals.items():
                if "cpu" in k.lower() and ("hal" in k.lower() or "mtktscpu" in k.lower()):
                    out["cpu_hal"] = max(out["cpu_hal"] or -1e9, v)
            if out["cpu_hal"] is None:
                out["cpu_hal"] = max(vals.values())
    except Exception:
        pass
    try:
        with open("/sys/class/power_supply/battery/temp") as f:
            out["battery"] = int(f.read().strip()) / 10.0
    except Exception:
        pass
    return out


def _apply_g6(x16, y, delta=0.100, hang=0.300, atk=0.010, rel=0.200, floor_db=-40.0):
    """Debug-only look-ahead output gate applied to the finished 40 kHz stream.

    Activity is taken from the RAW 16 kHz input (20 ms RMS vs a 3x noise floor
    tracked on quiet frames) and widened by 100 ms of look-ahead + 300 ms
    hangover, then smoothed with 10 ms attack / 200 ms release. The gain curve
    is the only thing this adds; it does not touch model weights or parameters.
    """
    n_out = int(len(y) // 400)
    fr = []
    for i in range(n_out):
        seg = x16[i * 320:(i + 1) * 320]
        fr.append(float(np.sqrt(np.mean(seg ** 2))) if len(seg) else 0.0)
    fr = np.asarray(fr, np.float32)
    if not len(fr):
        return y
    nz = np.percentile(fr, 10)
    thr = max(3.0 * float(nz), 0.002)
    act = (fr > thr).astype(np.float32)
    lag = int(round(delta / 0.020)); hold = int(round(hang / 0.020))
    ctrl = np.zeros_like(act)
    for i in range(len(act)):
        j0 = min(len(act), i + lag + 1)
        ctrl[i] = act[max(0, i - hold):j0].max() if j0 > 0 else 0.0
    a = 1 - np.exp(-0.020 / atk); r = 1 - np.exp(-0.020 / rel)
    cur = float(ctrl[0]); g = np.empty_like(ctrl)
    for i, v in enumerate(ctrl):
        cur = cur + (v - cur) * (a if v > cur else r)
        g[i] = cur
    fl = 10 ** (floor_db / 20.0)
    g = fl + (1 - fl) * g
    t = np.arange(len(y)) / 40000.0
    gg = np.interp(t, np.arange(len(g)) * 0.020, g, left=g[0], right=g[-1])
    return (y * gg).astype(np.float32)


def _one(row, model_dir, native_lib_dir, files_dir, out_root, gate_policy="current"):
    import onnx_role as R
    sample_id = row["id"]
    source = os.path.join(BASE, row["path"])
    dest = os.path.join(out_root, sample_id)
    os.makedirs(dest, exist_ok=True)
    input_copy = os.path.join(dest, "input_frozen.wav")
    result = {
        "id": sample_id,
        "language": row["language"],
        "source": source,
        "input_sha256_expected": row["checksum"],
        "execution": "RvcCore -> Chaquopy -> benchmark_runner -> onnx_role.create/push/flush",
        "status": "STARTED",
        "gate_policy": gate_policy,
        "gate_policy_note": GATE_POLICY_NOTES.get(gate_policy, "unknown policy"),
        "warnings": [],
    }
    if gate_policy not in GATE_POLICIES:
        result.update({"status": "UNSUPPORTED_IN_APP", "skipped": True,
                       "error": "unknown gate policy"})
        with open(os.path.join(dest, "result.json"), "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        return result
    started = time.time()
    restore_calls = None
    try:
        result["input_sha256"] = _sha(source)
        if result["input_sha256"] != row["checksum"]:
            raise RuntimeError("frozen input checksum mismatch")
        # A byte-identical copy makes each output directory self-contained
        # without altering or replacing the frozen corpus source.
        with open(source, "rb") as src_f, open(input_copy, "wb") as dst_f:
            dst_f.write(src_f.read())
        result["input_copy_path"] = input_copy
        x16 = _read_wav(source)
        result["input_copy_sha256"] = _sha(input_copy)
        if result["input_copy_sha256"] != result["input_sha256"]:
            raise RuntimeError("input copy checksum mismatch")
        # Match App capture ingestion rate/format: 48k mono float32, 20ms chunks.
        x48 = np.repeat(x16, 3).astype(np.float32)
        R.reset()
        R.set_diagnostic_mode("off")
        # Exact current production snapshot: QNN enabled; 6 threads; key=0,
        # rms_mix=0.25, index=0, CPU F0; gamma/EQ enabled; no model override.
        R.set_f0_backend("cpu")
        # 【诊断】files/block_sec.txt 里的值（如 0.32）用于基准测不同块长。
        try:
            import os as _os3
            _bp = _os3.path.join(files_dir, "block_sec.txt")
            if _os3.path.isfile(_bp):
                _sec = float(open(_bp).read().strip())
                R.set_block_sec(_sec)
        except Exception:
            pass
        # 【诊断】files/parallel_f0.txt：1/0 显式开关 hub 与 f0 并行。
        try:
            import os as _os4
            _pf = _os4.path.join(files_dir, "parallel_f0.txt")
            if _os4.path.isfile(_pf):
                R.set_parallel_f0(open(_pf).read().strip() == "1")
        except Exception:
            pass
        # 【诊断】存在 gen_htp_off.flag 时强制生成器走 ORT，用于 HTP/ORT 音质 A/B。
        try:
            import os as _os2
            _off = _os2.path.isfile(_os2.path.join(files_dir, "gen_htp_off.flag"))
            R.set_gen_htp(not _off)
        except Exception:
            pass
        # 【诊断】files/threads.txt：ORT intra-op 线程数扫描（默认 6）。
        # 只影响 CPU 侧 ORT 会话（ContentVec / rmvpe），模型与权重不动。
        _nthr = 6
        try:
            import os as _os5
            _tp = _os5.path.join(files_dir, "threads.txt")
            if _os5.path.isfile(_tp):
                _nthr = max(1, min(8, int(open(_tp).read().strip())))
        except Exception:
            pass
        R.create(model_dir, native_lib_dir, True, _nthr, 0.0, 0.25,
                 files_dir, None, True, True, True, 0.0,
                 experimental_relative_gate=(gate_policy in ("adaptive", "adaptive_g6")))
        role = R._ROLE
        counts, restore_calls = _wrap_calls(role)
        chunks = []
        for pos in range(0, len(x48), 960):
            out = R.push(np.ascontiguousarray(x48[pos:pos + 960]).tobytes())
            if out:
                chunks.append(np.frombuffer(out, "<f4").copy())
        tail = R.flush()
        if tail:
            chunks.append(np.frombuffer(tail, "<f4").copy())
        y = np.concatenate(chunks) if chunks else np.zeros(0, np.float32)
        if gate_policy in ("g6", "adaptive_g6"):
            # Debug-only look-ahead output gain, applied to the finished stream.
            y = _apply_g6(x16, y)
            result["gate_policy_effective"] = "g6_post_gate"
            result.setdefault("warnings", []).append(
                "G6 gain applied AFTER the production gate; already-dropped blocks stay dropped")
        output = os.path.join(dest, "converted.wav")
        _write_pcm16(output, y)
        all_zero = bool(not np.any(y))
        inferred = len(getattr(role, "blk_rows", []))
        if not counts["contentvec_calls"]:
            status = "GATED_NO_CONTENTVEC"
        elif not counts["rmvpe_calls"]:
            status = "FAILED_NO_RMVPE"
        elif not counts["generator_calls"]:
            status = "FAILED_NO_GENERATOR"
        elif all_zero:
            status = "FAILED_ALL_ZERO_OUTPUT"
        else:
            status = "OK"
        result.update({
            "status": status,
            "input_samples": int(len(x16)),
            "input_duration_s": len(x16) / 16000.0,
            "output_path": output,
            "output_sha256": _sha(output),
            "output_format": "PCM16 mono 40000Hz",
            "output_samples": int(len(y)),
            "output_duration_s": len(y) / 40000.0,
            "output_all_zero": all_zero,
            "output_nonfinite": int(not np.isfinite(y).all()),
            "calls": counts,
            "block_timings": list(getattr(role, "blk_rows", [])),
            # 【诊断】gsv(QNN) 每次 run 的三段分解：ffi(名字/类型查询) /
            # alloc(输出缓冲) / execute(真正进 NPU)。用来判断 fromhar 那 ~76ms
            # 到底是 NPU 慢还是 Python 包装慢——只有 execute 占大头才需要重编 ctx。
            "gsv_profile": _gsv_profile(),
            "inferred_blocks": inferred,
            "engine_info": R.info(),
            "gate_mode_effective": getattr(role, "gate_mode", "?"),
            "gate_open_blocks": int(getattr(role, "gate_open_blocks", 0)),
            "gate_closed_blocks": int(getattr(role, "gate_closed_blocks", 0)),
            "gate_last_rms": float(getattr(role, "gate_last_rms", 0.0)),
            "gate_last_noise": float(getattr(role, "gate_last_noise", 0.0)),
            "gate_last_threshold": float(getattr(role, "gate_last_threshold", 0.0)),
            "gate_inference": (
                "no ContentVec calls: audio was gated before model" if not counts["contentvec_calls"]
                else "entered model"
            ),
        })
    except Exception:
        result.update({"status": "FAILED_EXCEPTION", "traceback": traceback.format_exc()})
    finally:
        result["elapsed_s"] = round(time.time() - started, 3)
        if restore_calls is not None:
            try:
                restore_calls()
            except Exception:
                result.setdefault("warnings", []).append("benchmark call counter restore failed")
        try:
            R.reset()
        except Exception:
            result.setdefault("warnings", []).append("onnx_role.reset failed")
    # Round15-cont5 D1: keep a schema-compatible baseline copy so the 116-row
    # comparison can be aggregated without re-running. Written only on success.
    try:
        if result.get("status") == "OK":
            hist = os.path.join(HIST_ROOT, gate_policy)
            os.makedirs(hist, exist_ok=True)
            with open(os.path.join(hist, sample_id + ".json"), "w", encoding="utf-8") as f:
                json.dump(result, f, ensure_ascii=False, indent=1)
    except Exception:
        result.setdefault("warnings", []).append("baseline copy failed")
    with open(os.path.join(dest, "result.json"), "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
    return result


def run(ids_json, model_dir, native_lib_dir, files_dir, task_id, gate_policy="current"):
    rows = [json.loads(line) for line in open(MANIFEST, encoding="utf-8")]
    ids = tuple(json.loads(ids_json))
    by_id = {row["id"]: row for row in rows}
    missing = [sample_id for sample_id in ids if sample_id not in by_id]
    if missing:
        raise RuntimeError("manifest missing sample ids: %r" % missing)
    out_root = os.path.join(OUT_ROOT, task_id)
    os.makedirs(out_root, exist_ok=True)
    results = [_one(by_id[sample_id], model_dir, native_lib_dir, files_dir, out_root, gate_policy)
               for sample_id in ids]
    root = {
        "task_id": task_id,
        "gate_policy": gate_policy,
        "ok": all(result["status"] == "OK" for result in results),
        "n": len(results),
        "out_root": out_root,
        "statuses": [result["status"] for result in results],
        "results": results,
    }
    with open(os.path.join(out_root, "results.json"), "w", encoding="utf-8") as f:
        json.dump(root, f, ensure_ascii=False, indent=2)
    return json.dumps(root, ensure_ascii=False)


def run_single(model_dir, native_lib_dir, files_dir, task_id):
    return run(json.dumps([SINGLE_ID]), model_dir, native_lib_dir, files_dir, task_id)


def run_three(model_dir, native_lib_dir, files_dir, task_id):
    return run(json.dumps(THREE_IDS), model_dir, native_lib_dir, files_dir, task_id)


def run_development(model_dir, native_lib_dir, files_dir, task_id, gate_policy="current"):
    """Run only the frozen development partition, checkpointing every sample.

    Holdout rows are deliberately never selected here. A task interruption still
    leaves each finished sample's result.json and the root progress.json on
    disk, so a partial run is observable rather than being reported as success.
    """
    rows = [json.loads(line) for line in open(MANIFEST, encoding="utf-8")]
    development = [row for row in rows
                   if row.get("benchmark_partition") == "development"]
    if len(development) != 116:
        raise RuntimeError("expected 116 development samples, found %d" % len(development))
    holdout = [row for row in rows
               if row.get("benchmark_partition") == "holdout"]
    if len(holdout) != 84:
        raise RuntimeError("expected 84 holdout samples, found %d" % len(holdout))

    out_root = os.path.join(OUT_ROOT, task_id)
    os.makedirs(out_root, exist_ok=True)
    # Resume: samples already written for this exact gate policy are skipped, so
    # a thermal stop can be continued without redoing finished work.
    hist = os.path.join(HIST_ROOT, gate_policy)
    results = []
    done_ids = set()
    if os.path.isdir(hist):
        for name in os.listdir(hist):
            if name.endswith(".json"):
                done_ids.add(name[:-5])
    therm_path = os.path.join(out_root, "thermal.jsonl")
    thermal = []
    last_t = 0.0
    stop_reason = None
    for position, row in enumerate(development, 1):
        now = time.time()
        if now - last_t >= 30.0:
            last_t = now
            t = _thermal()
            thermal.append(t)
            with open(therm_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(t) + "\n")
            if t.get("cpu_hal") is not None and t["cpu_hal"] > 85.0:
                stop_reason = "THERMAL_STOP cpu_hal=%.1f" % t["cpu_hal"]
                break
        if row["id"] in done_ids:
            results.append({"id": row["id"], "status": "RESUMED_SKIPPED"})
            continue
        result = _one(row, model_dir, native_lib_dir, files_dir, out_root, gate_policy)
        results.append(result)
        # Atomic replacement prevents a half-written checkpoint if the process
        # is killed while this Debug-only task runs in the background.
        progress = {
            "task_id": task_id,
            "partition": "development",
            "gate_policy": gate_policy,
            "expected_samples": len(development),
            "completed_samples": position,
            "holdout_selected": 0,
            "latest_id": row["id"],
            "latest_status": result["status"],
            "results": results,
        }
        tmp = os.path.join(out_root, "progress.json.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(progress, f, ensure_ascii=False, indent=2)
        os.replace(tmp, os.path.join(out_root, "progress.json"))

    root = {
        "task_id": task_id,
        "partition": "development",
        "gate_policy": gate_policy,
        "stop_reason": stop_reason,
        "thermal_samples": len(thermal),
        "thermal_max_cpu_hal": max([t.get("cpu_hal") or 0.0 for t in thermal] or [0.0]),
        "expected_samples": len(development),
        "completed_samples": len(results),
        "holdout_selected": 0,
        "ok": all(result["status"] == "OK" for result in results),
        "n": len(results),
        "out_root": out_root,
        "statuses": [result["status"] for result in results],
        "results": results,
    }
    with open(os.path.join(out_root, "results.json"), "w", encoding="utf-8") as f:
        json.dump(root, f, ensure_ascii=False, indent=2)
    return json.dumps(root, ensure_ascii=False)
