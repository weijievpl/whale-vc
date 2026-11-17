#!/usr/bin/env python3
"""R1/R5 raw dump 离线分析：不猜布局，枚举并量化每一种排列。

输入由 App 进程的 onnx_role.{f0_ab_dump_raw,contentvec_ab_dump_raw} 生成。
本脚本不运行 QNN，不修改模型；只读 raw + manifest，写 analysis.json / txt。
"""
import argparse
import json
from pathlib import Path
import numpy as np


def cosine(a, b):
    a = np.asarray(a, np.float64).reshape(-1)
    b = np.asarray(b, np.float64).reshape(-1)
    n = min(len(a), len(b))
    if not n:
        return float("nan")
    a, b = a[:n], b[:n]
    return float(a @ b / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-12))


def f0(d):
    """分析 64*360 raw；所有变换明确列举，不根据结果选择。"""
    m = json.loads((d / "manifest_from_ui.json").read_text())
    rows = []
    for r in m.get("blocks", []):
        tag = "blk%03d" % r["blk"]
        hp = np.fromfile(d / ("htp_%s.f32" % tag), "<f4")
        cp = np.fromfile(d / ("cpu_%s.f32" % tag), "<f4")
        if hp.size != 64 * 360 or cp.size != 64 * 360:
            rows.append({"blk": r["blk"], "error": "元素数非 64*360", "htp": int(hp.size), "cpu": int(cp.size)})
            continue
        # CPU ONNX shape 被 manifest 记录为 [1,64,360]：标准 T,B。
        c = cp.reshape(64, 360)
        candidates = {
            "linear_TB": hp.reshape(64, 360),
            "linear_BT_transpose": hp.reshape(360, 64).T,
            "reverse_time": hp.reshape(64, 360)[::-1],
            "reverse_bin": hp.reshape(64, 360)[:, ::-1],
            "transpose_reverse_time": hp.reshape(360, 64).T[::-1],
        }
        item = {"blk": r["blk"], "cpu_max_p50": float(np.median(c.max(1))),
                "cpu_argmax": [int(x) for x in np.argmax(c, 1)]}
        for name, h in candidates.items():
            # 整体余弦 + 按帧余弦中位 + argmax 完全相同率 + 最大概率分布
            fc = np.array([cosine(c[i], h[i]) for i in range(64)])
            item[name] = {
                "cos": cosine(c, h), "frame_cos_p50": float(np.median(fc)),
                "argmax_agree": float(np.mean(np.argmax(c, 1) == np.argmax(h, 1))),
                "htp_max_p50": float(np.median(h.max(1))),
            }
        rows.append(item)
    return {"kind": "f0", "source": str(d), "rows": rows,
            "rule": "所有候选重排均被报告；脚本不选取任何一种作为正式布局"}


def cv(d):
    m = json.loads((d / "manifest_from_ui.json").read_text())
    h = np.fromfile(d / "htp_embed.f32", "<f4")
    c = np.fromfile(d / "cpu_embed.f32", "<f4")
    hn, cn = h.size // 768, c.size // 768
    h, c = h[:hn*768].reshape(hn, 768), c[:cn*768].reshape(cn, 768)
    n = min(hn, cn)
    per = np.array([cosine(h[i], c[i]) for i in range(n)])
    return {"kind": "contentvec", "source": str(d), "manifest": m,
            "frames_htp": hn, "frames_cpu": cn, "aligned_frames": n,
            "cos_mean": float(per.mean()), "cos_p10": float(np.percentile(per, 10)),
            "cos_p50": float(np.median(per)), "cos_p90": float(np.percentile(per, 90)),
            "max_abs": float(np.max(np.abs(h[:n] - c[:n])))}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("kind", choices=["f0", "cv"])
    ap.add_argument("dir", type=Path)
    a = ap.parse_args()
    result = f0(a.dir) if a.kind == "f0" else cv(a.dir)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    (a.dir / "analysis.json").write_text(text)
    print(text)


if __name__ == "__main__":
    main()
