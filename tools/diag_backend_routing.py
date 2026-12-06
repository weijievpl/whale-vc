#!/usr/bin/env python3
"""推理后端路由的 **AST 静态诊断**。

范围声明（重要）
----------------
本工具只做**源码结构取证**：解析 `onnx_role.py` 的抽象语法树，报告
「哪些 ctx 被尝试加载」「哪些异常分支重置了哪些实例属性」「gen 执行路径
依赖哪些属性」。

它 **不是**运行时模拟，**不是**行为证明：
- 不导入 onnx_role，不创建 QNN/ORT 会话，不执行任何推理。
- 无法证明某个分支在真机上**必然**发生（例如 hubert ctx 是否真的会加载失败）。
- 无法观察原生层（gsv/QNN）对象在 `self.gsv = None` 之后的真实存活状态，
  只能说明 Python 侧仍持有 `gen_ctx` 引用。

用法：
    python3 tools/diag_backend_routing.py            # 人类可读报告
    python3 tools/diag_backend_routing.py --json     # 机器可读
    python3 tools/diag_backend_routing.py --selftest # 用固定 fixture 自检检测逻辑
"""

from __future__ import annotations

import ast
import json
import pathlib
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
SRC = REPO_ROOT / "android/app/src/main/python/onnx_role.py"

# 进入 ctx_status 的 graph 名，由 _ctx_load 的第三个参数决定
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
    """从语法树里提取与后端路由相关的结构事实。"""
    out = {
        "ctx_load_calls": [],
        "except_handlers": [],
        "gen_htp_checks": [],
        "gen_ctx_loads": [],
        "use_htp_checks": [],
        "mode_assignments": [],
        "mode_replace_calls": [],
    }
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and _call_name(node) == "_ctx_load":
            gname = None
            if len(node.args) >= 3 and isinstance(node.args[2], ast.Constant):
                gname = node.args[2].value
            out["ctx_load_calls"].append({"line": node.lineno, "graph": gname})

        if isinstance(node, ast.Call) and _call_name(node) == "replace":
            # 只关心 self.mode.replace(...)
            if isinstance(node.func, ast.Attribute) and \
                    isinstance(node.func.value, ast.Attribute) and \
                    node.func.value.attr == "mode":
                old = node.args[0].value if node.args and isinstance(node.args[0], ast.Constant) else None
                new = node.args[1].value if len(node.args) > 1 and isinstance(node.args[1], ast.Constant) else None
                out["mode_replace_calls"].append(
                    {"line": node.lineno, "old": old, "new": new})

        if isinstance(node, ast.Assign):
            for t in node.targets:
                if isinstance(t, ast.Attribute) and t.attr == "mode":
                    out["mode_assignments"].append(node.lineno)

        if isinstance(node, ast.If) and isinstance(node.test, ast.Attribute):
            if node.test.attr == "gen_htp":
                out["gen_htp_checks"].append(node.lineno)
            elif node.test.attr == "use_htp":
                out["use_htp_checks"].append(node.lineno)

        if isinstance(node, ast.Attribute) and node.attr == "gen_ctx":
            if isinstance(node.ctx, ast.Load):
                out["gen_ctx_loads"].append(node.lineno)

        if isinstance(node, ast.ExceptHandler):
            reset = []
            for sub in ast.walk(node):
                if isinstance(sub, ast.Assign):
                    for t in sub.targets:
                        if isinstance(t, ast.Attribute) and isinstance(t.value, ast.Name) \
                                and t.value.id == "self":
                            reset.append(t.attr)
            out["except_handlers"].append(
                {"line": node.lineno, "resets": sorted(set(reset))})
    return out


def analyse(facts: dict) -> dict:
    graphs = [c["graph"] for c in facts["ctx_load_calls"] if c["graph"]]
    partial = [h for h in facts["except_handlers"]
               if ({"gsv", "use_htp"} & set(h["resets"])) and "gen_htp" not in h["resets"]]
    return {
        "ctx_load_calls": facts["ctx_load_calls"],
        "ctx_ok_denominator_max": len(graphs),
        "ctx_graphs": graphs,
        "partial_fallback_handlers": partial,
        "gen_path_uses_gen_htp": bool(facts["gen_htp_checks"]),
        "gen_path_uses_gen_ctx": bool(facts["gen_ctx_loads"]),
        "mode_replace_calls": facts["mode_replace_calls"],
        "mode_replace_requires_exact_match": all(
            c["old"] is not None for c in facts["mode_replace_calls"]),
    }


def _git_rev() -> str:
    """记录工具运行时的仓库 revision，便于把结论钉到具体提交上。"""
    try:
        import subprocess
        return subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=str(REPO_ROOT),
            stderr=subprocess.DEVNULL, text=True).strip()
    except Exception:
        return "unknown"


def _sha256(path: pathlib.Path) -> str:
    import hashlib
    return hashlib.sha256(path.read_bytes()).hexdigest()


# ---------------------------------------------------------------- self-test

FIXTURE_OK = '''
def f(self):
    self._ctx_load(a, b, 'g1')
    self._ctx_load(a, b, 'g2')
    self._ctx_load(a, b, 'g3')
'''

FIXTURE_FOUR = '''
def f(self):
    self._ctx_load(a, b, 'g1')
    self._ctx_load(a, b, 'g2')
    self._ctx_load(a, b, 'g3')
    self._ctx_load(a, b, 'g4')
'''

FIXTURE_PARTIAL = '''
def f(self):
    try:
        pass
    except Exception:
        self.gsv = None
        self.use_htp = False
    if self.gen_htp:
        gs = self.gen_ctx
'''

FIXTURE_FULL = '''
def f(self):
    try:
        pass
    except Exception:
        self.gen_htp = False
        self.gen_ctx = None
        self.gsv = None
        self.use_htp = False
'''

FIXTURE_REPLACE = '''
def f(self):
    self.mode = 'A'
    self.mode = self.mode.replace('A', 'B')
'''


def run_selftest() -> int:
    """用固定源码 fixture 检验检测逻辑本身是否可靠。

    注意：这只证明「检测器能按规则识别写法」，不证明产品代码在真机上的行为。
    """
    cases = [
        ("三个 ctx 调用 → 分母 3", FIXTURE_OK,
         lambda r: r["ctx_ok_denominator_max"] == 3),
        ("四个 ctx 调用 → 分母 4（检测器不写死 3）", FIXTURE_FOUR,
         lambda r: r["ctx_ok_denominator_max"] == 4),
        ("只重置 gsv/use_htp → 判为部分回退", FIXTURE_PARTIAL,
         lambda r: len(r["partial_fallback_handlers"]) == 1
         and r["gen_path_uses_gen_htp"] and r["gen_path_uses_gen_ctx"]),
        ("四个属性都重置 → 不判部分回退", FIXTURE_FULL,
         lambda r: len(r["partial_fallback_handlers"]) == 0),
        ("mode.replace 字面量被识别", FIXTURE_REPLACE,
         lambda r: len(r["mode_replace_calls"]) == 1
         and r["mode_replace_calls"][0]["old"] == "A"),
    ]
    failed = 0
    print("=" * 62)
    print("diag_backend_routing 自检（fixture 驱动）")
    print("=" * 62)
    for name, src, check in cases:
        r = analyse(collect(ast.parse(src)))
        ok = bool(check(r))
        print("  [%s] %s" % ("PASS" if ok else "FAIL", name))
        failed += 0 if ok else 1
    print()
    print("这是诊断器的 fixture 自测，不是产品路由测试：")
    print("  - 只验证「解析规则能否识别这些写法」，不执行 onnx_role、不建会话")
    print("  - 全绿不代表产品后端路由正确，也不代表任何 fallback 分支在设备上可达")
    print("  - 被测源码: %s sha256=%s…" % (SRC.name, _sha256(SRC)[:16] if SRC.is_file() else "n/a"))
    return 1 if failed else 0


# ---------------------------------------------------------------- report

def main() -> int:
    if "--selftest" in sys.argv:
        return run_selftest()
    if not SRC.is_file():
        print("找不到 %s" % SRC, file=sys.stderr)
        return 2

    report = analyse(collect(ast.parse(SRC.read_text(encoding="utf-8"))))
    report["source"] = str(SRC.relative_to(REPO_ROOT))
    report["repo_revision"] = _git_rev()
    report["source_sha256"] = _sha256(SRC)
    report["scope"] = "AST 静态结构取证；不是运行时模拟，不证明设备上的必然执行"

    if "--json" in sys.argv:
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0

    print("=" * 62)
    print("推理后端路由 · AST 静态诊断")
    print("=" * 62)
    print("源码:", report["source"])
    print("仓库 revision:", report["repo_revision"])
    print("被测源码 sha256:", report["source_sha256"][:16], "…")
    print("范围:", report["scope"])
    print()
    print("[1] _ctx_load 调用点（决定 ctx_ok 的分母）")
    for c in report["ctx_load_calls"]:
        print("    line %-5d graph=%s" % (c["line"], c["graph"]))
    print("    → ctx_ok 分母最大 = %d" % report["ctx_ok_denominator_max"])
    print("    → 未部署的 ctx 不会登记，0/0 与「全部缺失」不可区分")
    print()
    print("[2] 部分回退的异常处理器（重置 gsv/use_htp，但保留 gen_htp）")
    if report["partial_fallback_handlers"]:
        for h in report["partial_fallback_handlers"]:
            print("    line %-5d 重置 = %s" % (h["line"], ", ".join(h["resets"])))
        print("    → Python 侧 gen 仍走 gen_htp/gen_ctx；原生对象是否可用属未验证")
    else:
        print("    无")
    print()
    print("[3] gen 执行路径依赖")
    print("    看 gen_htp:", "是" if report["gen_path_uses_gen_htp"] else "否")
    print("    用 gen_ctx:", "是" if report["gen_path_uses_gen_ctx"] else "否")
    print()
    print("[4] mode 字符串改写")
    for c in report["mode_replace_calls"]:
        print("    line %-5d replace(%r, %r)" % (c["line"], c["old"], c["new"]))
    print("    → 字面量匹配，仅在 mode 恰为该串时生效；不能当作唯一执行态证据")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
