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
SINGLE_ID = "fleurs_cmn_hans_cn_10112798408996336578"
THREE_IDS = (
    SINGLE_ID,
    "fleurs_en_us_10235738076911595987",
    "fleurs_ja_jp_10112379500600537933",
)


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


def _one(row, model_dir, native_lib_dir, files_dir, out_root):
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
        "warnings": [],
    }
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
        result["input_copy_sha256"] = _sha(input_copy)
        if result["input_copy_sha256"] != result["input_sha256"]:
            raise RuntimeError("input copy checksum mismatch")
        x16 = _read_wav(source)
        # Match App capture ingestion rate/format: 48k mono float32, 20ms chunks.
        x48 = np.repeat(x16, 3).astype(np.float32)
        R.reset()
        R.set_diagnostic_mode("off")
        # Exact current production snapshot: QNN enabled; 6 threads; key=0,
        # rms_mix=0.25, index=0, CPU F0; gamma/EQ enabled; no model override.
        R.set_f0_backend("cpu")
        R.create(model_dir, native_lib_dir, True, 6, 0.0, 0.25,
                 files_dir, None, True, True, True, 0.0)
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
            "inferred_blocks": inferred,
            "engine_info": R.info(),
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
    with open(os.path.join(dest, "result.json"), "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
    return result


def run(ids_json, model_dir, native_lib_dir, files_dir, task_id):
    rows = [json.loads(line) for line in open(MANIFEST, encoding="utf-8")]
    ids = tuple(json.loads(ids_json))
    by_id = {row["id"]: row for row in rows}
    missing = [sample_id for sample_id in ids if sample_id not in by_id]
    if missing:
        raise RuntimeError("manifest missing sample ids: %r" % missing)
    out_root = os.path.join(OUT_ROOT, task_id)
    os.makedirs(out_root, exist_ok=True)
    results = [_one(by_id[sample_id], model_dir, native_lib_dir, files_dir, out_root) for sample_id in ids]
    root = {
        "task_id": task_id,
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


def run_development(model_dir, native_lib_dir, files_dir, task_id):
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
    results = []
    for position, row in enumerate(development, 1):
        result = _one(row, model_dir, native_lib_dir, files_dir, out_root)
        results.append(result)
        # Atomic replacement prevents a half-written checkpoint if the process
        # is killed while this Debug-only task runs in the background.
        progress = {
            "task_id": task_id,
            "partition": "development",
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
