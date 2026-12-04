#!/usr/bin/env python3
"""推理后端路由的静态可重复诊断。

目的：把「ctx 被尝试加载 / 加载成功 / 阶段实际执行」三种状态分开取证，
不依赖真机、不导入 onnx_role（它需要 numpy 与 QNN 运行库）。

用法：
    python3 tools/diag_backend_routing.py [--json]

判定依据全部来自源码 AST，不读注释、不做推断。
"""

from __future__ import annotations

import argparse
import ast
import json
import pathlib
import sys

SRC = pathlib.Path(__file__).resolve().parents[1] / "android/app/src/main/python/onnx_role.py"

# 状态串里会进入 ctx_status 的 graph 名（由 _ctx_load 的第三个参数决定）
KNOWN_CTX = {"hutao_fromhar", "hubert_mix_def_t4800", "rmvpe_fp32_64"}


def _call_name(node: ast.AST) -> str | None:
    if isinstance(node, ast.Call):
        f = node.func
        if isinstance(f, ast.Attribute):
            return f.attr
        if isinstance(f, ast.Name):
            return f.id
    return None


def collect(tree: ast.AST) -> dict:
    out = {
        "ctx_load_calls": [],      # (行号, graph 名)
        "except_handlers": [],     # (行号, 被重置的属性)
        "gen_htp_checks": [],      # gen 执行处是否看 gen_htp
        "gen_ctx_use": [],         # gen 执行处是否用 gen_ctx
        "use_htp_checks": [],
        "mode_assignments": [],
    }
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and _call_name(node) == "_ctx_load":
            gname = None
            if len(node.args) >= 3 and isinstance(node.args[2], ast.Constant):
                gname = node.args[2].value
            out["ctx_load_calls"].append({"line": node.lineno, "graph": gname})

        if isinstance(node, ast.Assign):
            for t in node.targets:
                if isinstance(t, ast.Attribute) and t.attr == "mode":
                    out["mode_assignments"].append(node.lineno)

        if isinstance(node, ast.If) and isinstance(node.test, ast.Attribute):
            attr = node.test.attr
            if attr == "gen_htp":
                out["gen_htp_checks"].append(node.lineno)
            elif attr == "use_htp":
                out["use_htp_checks"].append(node.lineno)

        if isinstance(node, ast.Attribute) and node.attr == "gen_ctx":
            if isinstance(node.ctx, ast.Load):
                out["gen_ctx_use"].append(node.lineno)

        if isinstance(node, ast.ExceptHandler):
            reset = []
            for sub in ast.walk(node):
                if isinstance(sub, ast.Assign):
                    for t in sub.targets:
                        if isinstance(t, ast.Attribute) and isinstance(t.value, ast.Name) \
                                and t.value.id == "self":
                            reset.append(t.attr)
            out["except_handlers"].append({"line": node.lineno, "resets": sorted(set(reset))})
    return out


def main() -> int:
    if not SRC.is_file():
        print("找不到 %s" % SRC, file=sys.stderr)
        return 2
    tree = ast.parse(SRC.read_text(encoding="utf-8"))
    facts = collect(tree)

    graphs = [c["graph"] for c in facts["ctx_load_calls"] if c["graph"]]
    max_ctx = len(graphs)

    # 找出「重置了 gsv/use_htp 但没有重置 gen_htp」的异常处理器
    partial_fallback = []
    for h in facts["except_handlers"]:
        r = set(h["resets"])
        if ({"gsv", "use_htp"} & r) and "gen_htp" not in r:
            partial_fallback.append(h)

    report = {
        "source": str(SRC.relative_to(SRC.parents[3])),
        "ctx_load_calls": facts["ctx_load_calls"],
        "ctx_ok_denominator_max": max_ctx,
        "known_ctx_graphs": sorted(KNOWN_CTX),
        "partial_fallback_handlers": partial_fallback,
        "gen_path_uses_gen_htp": bool(facts["gen_htp_checks"]),
        "gen_path_uses_gen_ctx": bool(facts["gen_ctx_use"]),
        "mode_assignment_lines": facts["mode_assignments"],
        "conclusions": {
            "ctx_ok_can_exceed_3": max_ctx > 3,
            "hubert_failure_keeps_gen_on_htp": bool(partial_fallback)
            and bool(facts["gen_htp_checks"]),
        },
    }

    if "--json" in sys.argv:
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0

    print("=" * 62)
    print("推理后端路由静态诊断")
    print("=" * 62)
    print("源码:", report["source"])
    print()
    print("[1] _ctx_load 调用点（决定 ctx_ok 的分母）")
    for c in report["ctx_load_calls"]:
        print("    line %-5d graph=%s" % (c["line"], c["graph"]))
    print("    → ctx_ok 分母最大 = %d（不是 4）" % max_ctx)
    print()
    print("[2] 部分回退的异常处理器（重置 gsv/use_htp 但保留 gen_htp）")
    if partial_fallback:
        for h in partial_fallback:
            print("    line %-5d 重置 = %s" % (h["line"], ", ".join(h["resets"])))
        print("    → gen 仍按 gen_htp/gen_ctx 走 fromhar HTP")
    else:
        print("    无")
    print()
    print("[3] gen 执行路径依赖")
    print("    看 gen_htp:", "是" if report["gen_path_uses_gen_htp"] else "否")
    print("    用 gen_ctx :", "是" if report["gen_path_uses_gen_ctx"] else "否")
    print()
    print("[4] 结论")
    print("    ctx_ok 分母最大 = %d → %s" % (
        max_ctx,
        "文档若写 4/4 即为错误" if max_ctx < 4 else "与 4 一致",
    ))
    print("    hubert/rmvpe 失败后 gen 仍在 HTP :",
          "是（mode 与实际执行不一致）" if report["conclusions"]["hubert_failure_keeps_gen_on_htp"] else "否")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
