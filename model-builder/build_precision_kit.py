#!/usr/bin/env python3
# build_precision_kit.py —— 构建机专用：从 APK 内置的 pthkit.zip 生成「精度附图配方」（T-107 F2 / F4）。
#
# 产物（每个配方两项 + 一份清单），供并入 android/app/src/main/assets/pthkit.zip：
#   <recipeId>.plan   配方：保留全部 R 行，每个 R 恰有一个去向 H（FLOAT16）或 F（FLOAT）；混合档无 W/B/A 行
#   <recipeId>.onnx   剥离 initializer 的图骨架（权重由手机端按配方回填），图内常量与类型保留
#   precision_recipes.json  {recipes:[{recipe_id, base, frames, precision, revision, plan_sha256, template_sha256}]}
#
# 只在构建机运行：依赖 onnx、numpy、onnxruntime（与 App 同为 1.22）。APK 只带配方与骨架，不带 Python。
# 本脚本的输出必须先在构建机过 --verify（checker + ORT 推理 + 与纯 FP32 对照）再并入资产；
# 真机还要再走 ModelCheck.dryRunVariant（输入类型 / 浊音探针 / 精确长度）。
#
# 用法：
#   python build_precision_kit.py --pthkit ../android/app/src/main/assets/pthkit.zip \
#       --base v2_40k --frames 35 --precision offline_mix16 --revision 1 --out ./precision_out --verify
#
# 规格出处：Hub reports/2026-12-21-astra-v096-audit-and-audio-npu-spec.md Part 2A（混合 FP16）。
import argparse
import hashlib
import io
import json
import os
import sys
import zipfile

try:
    import numpy as np
    import onnx
    from onnx import TensorProto, helper, numpy_helper
except ImportError as e:  # pragma: no cover - build machine only
    sys.exit(f"需要 onnx / numpy（构建机环境）：{e}")

# ---- 2A 白名单：编码器、flow、解码主干的大卷积 / 矩阵算子 ----
FP16_OPS = {"Conv", "ConvTranspose", "MatMul", "Gemm"}
FP16_PREFIXES = ("/enc_p/", "/flow/", "/dec/conv_pre", "/dec/ups.", "/dec/resblocks.")
# 接口、随机、谐波源、相位、重采样与输出一律保持 FP32
KEEP_FP32_PREFIXES = ("/dec/m_source/", "/rs/", "/dec/conv_post", "/dec/noise_convs.")
KEEP_FP32_OPS = {"RandomNormalLike", "RandomNormal", "RandomUniformLike", "CumSum", "Sin", "Cos", "Resize", "Exp"}


def sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def read_plan(text: str):
    rows = [ln.rstrip("\r").split("\t") for ln in text.splitlines() if ln.strip()]
    kinds = {r[0] for r in rows}
    unknown = kinds - {"R", "W", "B", "A", "F"}
    if unknown:
        raise SystemExit(f"源配方含未识别类型：{sorted(unknown)}")
    return rows


def r_dims(rows):
    return {r[1]: [int(x) for x in r[4].split(",") if x] for r in rows if r[0] == "R"}


def in_whitelist(node) -> bool:
    name = node.name or ""
    if node.op_type not in FP16_OPS or node.op_type in KEEP_FP32_OPS:
        return False
    if any(name.startswith(p) for p in KEEP_FP32_PREFIXES):
        return False
    return any(name.startswith(p) for p in FP16_PREFIXES)


def convert_mix16(graph: onnx.GraphProto, rdims: dict):
    """把白名单算子改成 FP16：权重 / 偏置入 H，激活入口各插一次 Cast(16)，出口一次 Cast(32)，再消掉相邻的 32→16 往返。"""
    consumers = {}
    for n in graph.node:
        for i in n.input:
            consumers.setdefault(i, []).append(n)
    chosen = []
    for n in graph.node:
        if not in_whitelist(n):
            continue
        weights = [i for i in n.input[1:] if i in rdims]
        if not weights:
            continue
        # 同一权重被区外算子共用：首版保守保留 FP32（不造跨精度别名）。
        if any(any(c is not n and not in_whitelist(c) for c in consumers.get(w, [])) for w in weights):
            continue
        chosen.append(n)
    half = set()
    cast16 = {}
    new_nodes = []
    produced16 = {}
    for n in graph.node:
        if n not in chosen:
            new_nodes.append(n)
            continue
        act = n.input[0]
        if act not in cast16:
            out = act + "__f16"
            new_nodes.append(helper.make_node("Cast", [act], [out], to=TensorProto.FLOAT16, name=f"{n.name}/cast_in16"))
            cast16[act] = out
        for w in n.input[1:]:
            if w in rdims:
                half.add(w)
        y = n.output[0]
        y16 = y + "__f16"
        n.input[0] = cast16[act]
        n.output[0] = y16
        new_nodes.append(n)
        new_nodes.append(helper.make_node("Cast", [y16], [y], to=TensorProto.FLOAT, name=f"{n.name}/cast_out32"))
        produced16[y] = y16
    # 往返消除：Cast16(x) 且 x 正是某个 FP16 算子经 Cast32 得到的 → 直接复用 FP16 张量。
    rewired = {}
    for k, v in list(cast16.items()):
        if k in produced16:
            rewired[v] = produced16[k]
    final = []
    for n in new_nodes:
        if n.op_type == "Cast" and n.output and n.output[0] in rewired:
            continue
        for idx, i in enumerate(n.input):
            if i in rewired:
                n.input[idx] = rewired[i]
        final.append(n)
    # 删掉无人消费的 Cast32（图输出仍保留）
    used = {i for n in final for i in n.input} | {o.name for o in graph.output}
    final = [n for n in final if not (n.op_type == "Cast" and n.output[0] not in used)]
    del graph.node[:]
    graph.node.extend(final)
    casts = sum(1 for n in final if n.op_type == "Cast" and (n.name.endswith("/cast_in16") or n.name.endswith("/cast_out32")))
    return half, casts, len(chosen)


def with_placeholders(model: onnx.ModelProto, rdims: dict, half: set, rng):
    m = onnx.ModelProto()
    m.CopyFrom(model)
    have = {i.name for i in m.graph.initializer}
    for name, dims in rdims.items():
        if name in have:
            continue
        arr = (rng.standard_normal(dims) * 0.02).astype(np.float16 if name in half else np.float32)
        m.graph.initializer.append(numpy_helper.from_array(arr, name))
    return m


def strip_initializers(model: onnx.ModelProto, rdims: dict) -> bytes:
    m = onnx.ModelProto()
    m.CopyFrom(model)
    keep = [i for i in m.graph.initializer if i.name not in rdims]
    del m.graph.initializer[:]
    m.graph.initializer.extend(keep)
    return m.SerializeToString()


def verify(f32: onnx.ModelProto, mixed: onnx.ModelProto, rdims: dict, half: set, emb: int, frames: int, out_hz: int):
    import onnxruntime as ort
    rng = np.random.default_rng(0)
    base = with_placeholders(f32, rdims, set(), np.random.default_rng(1))
    cand = with_placeholders(mixed, rdims, half, np.random.default_rng(1))
    onnx.checker.check_model(cand)
    t = 100
    feeds = {
        "phone": (rng.standard_normal((1, t, emb)) * 0.25).astype(np.float32),
        "pitch": np.full((1, t), 105, dtype=np.int64),
        "pitchf": np.full((1, t), 220.0, dtype=np.float32),
    }
    names = {i.name for i in cand.graph.input}
    if "ph0" in names:
        feeds["ph0"] = np.zeros((1, 1, 1), dtype=np.float32)
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    a = ort.InferenceSession(base.SerializeToString(), so, providers=["CPUExecutionProvider"]).run(["audio"], feeds)[0]
    b = ort.InferenceSession(cand.SerializeToString(), so, providers=["CPUExecutionProvider"]).run(["audio"], feeds)[0]
    want = frames * out_hz // 100
    assert b.shape == (1, 1, want), f"输出长度 {b.shape} ≠ 期望 (1,1,{want})"
    assert np.isfinite(b).all(), "输出含 NaN/Inf"
    rel = float(np.linalg.norm(a - b) / max(np.linalg.norm(a), 1e-12))
    print(f"verify ok: len={want} rel_err_vs_f32={rel:.4%}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pthkit", required=True)
    ap.add_argument("--base", required=True, choices=[f"v{v}_{k}k" for v in (1, 2) for k in (32, 40, 48)])
    ap.add_argument("--frames", type=int, required=True, choices=[35, 55])
    ap.add_argument("--precision", required=True, choices=["offline_mix16"])
    ap.add_argument("--revision", type=int, default=1)
    ap.add_argument("--output-hz", type=int, default=48000, help="模板图尾输出率（pthkit 模板为 48k）")
    ap.add_argument("--out", required=True)
    ap.add_argument("--verify", action="store_true")
    a = ap.parse_args()

    stem = f"{a.base}_L{a.frames}"
    with zipfile.ZipFile(a.pthkit) as z:
        leaf = {n.rsplit("/", 1)[-1]: n for n in z.namelist()}
        plan_text = z.read(leaf[f"{stem}.plan"]).decode()
        f32 = onnx.load_model_from_string(z.read(leaf[f"{stem}_f32.onnx"]))
    rows = read_plan(plan_text)
    rdims = r_dims(rows)
    emb = 768 if a.base.startswith("v2") else 256

    mixed = onnx.ModelProto()
    mixed.CopyFrom(f32)
    half, casts, ops = convert_mix16(mixed.graph, rdims)
    if not half:
        raise SystemExit("白名单未命中任何算子：放弃该配方")
    print(f"{stem}: FP16 算子 {ops} 个、H 权重 {len(half)} / {len(rdims)}、Cast {casts} 个")

    recipe_id = f"{a.base}_L{a.frames}_{a.precision}_r{a.revision}"
    plan_out = "".join(f"R\t{r[1]}\t{r[2]}\t{r[3]}\t{r[4]}\n" for r in rows if r[0] == "R")
    plan_out += "".join(f"{'H' if r[1] in half else 'F'}\t{r[1]}\n" for r in rows if r[0] == "R")
    graph_bytes = strip_initializers(mixed, rdims)
    if a.verify:
        verify(f32, mixed, rdims, half, emb, a.frames, a.output_hz)

    os.makedirs(a.out, exist_ok=True)
    with open(os.path.join(a.out, f"{recipe_id}.plan"), "w", newline="\n") as f:
        f.write(plan_out)
    with open(os.path.join(a.out, f"{recipe_id}.onnx"), "wb") as f:
        f.write(graph_bytes)
    manifest_path = os.path.join(a.out, "precision_recipes.json")
    manifest = {"schema": 1, "recipes": []}
    if os.path.exists(manifest_path):
        manifest = json.load(open(manifest_path))
    manifest["recipes"] = [r for r in manifest["recipes"] if r["recipe_id"] != recipe_id] + [{
        "recipe_id": recipe_id, "base": a.base, "frames": a.frames, "precision": a.precision.upper(),
        "revision": a.revision, "plan_sha256": sha256(plan_out.encode()), "template_sha256": sha256(graph_bytes),
    }]
    json.dump(manifest, open(manifest_path, "w"), indent=2, ensure_ascii=False)
    print(f"写出 {recipe_id}.plan / .onnx 与 precision_recipes.json")


if __name__ == "__main__":
    main()
