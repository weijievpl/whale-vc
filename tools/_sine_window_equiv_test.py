#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""验证 _sine_cache 滚动窗口：数值等价 + 内存有界。

【关键设计】不复制逻辑，而是**从生产源码 rvc_stream.py 里真实抽取**
      `_sine_window` 的方法体来执行。否则测试自己维护一份正确实现，
      把生产代码改坏了它照样 PASS（我第一版就踩了这个坑，反向验证抓出来的）。

REF 侧：把源码里的裁剪语句动态去掉，得到"无界版"作对照。
"""
import ast
import os
import re
import sys

import numpy as np

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(REPO, "android/app/src/main/python/rvc_stream.py")

WIN, R, B = 61, 12, 37

TRIM_BLOCK = re.compile(
    r"[ \t]*if len\(self\._sine_cache\) > self\.SINE_KEEP_FRAMES:\n"
    r"[ \t]*drop = len\(self\._sine_cache\) - self\.SINE_KEEP_FRAMES\n"
    r"[ \t]*del self\._sine_cache\[:drop\]\n"
    r"[ \t]*self\._sine_base \+= drop\n")


def extract_method(src_text, cls_name, meth_name):
    tree = ast.parse(src_text)
    for node in ast.walk(tree):
        if isinstance(node, ast.ClassDef) and node.name == cls_name:
            for item in node.body:
                if isinstance(item, ast.FunctionDef) and item.name == meth_name:
                    lines = src_text.splitlines(keepends=True)
                    return "".join(lines[item.lineno - 1:item.end_lineno]), \
                           (item.lineno, item.end_lineno)
    raise SystemExit("找不到 %s.%s" % (cls_name, meth_name))


def compile_runner(method_src, strip_trim):
    """把方法源码编译成独立模块里的函数，规避 exec 闭包/内建问题。"""
    body = method_src
    if strip_trim:
        body, n = TRIM_BLOCK.subn("            pass\n", body)
        if n == 0:
            print("  [WARN] 未找到裁剪语句，REF 侧与 NEW 侧相同（无法证明差异）")
    # 去掉 @staticmethod 之类装饰器不影响；直接把 def 提到顶层（需要去缩进）
    import textwrap
    src = "import numpy as np\n" + textwrap.dedent(body) + "\n"
    mod = {}
    exec(compile(src, "<extracted>", "exec"), mod)
    return mod["_sine_window"]


class Sim:
    """提供 _sine_window 需要的最小状态（字段名与生产一致）"""

    def __init__(self):
        self.SINE_KEEP_FRAMES = 320
        self._sine_done_frames = 0
        self._sine_rad_acc = 0.0
        self._sine_cache = []
        self._sine_base = 0
        self._rand_ini = None
        self._sine_rng = np.random.RandomState(0)
        self.R, self.WIN = R, WIN
        self.f0_i = np.zeros(0, np.float32)
        self.f0_up_key = 0
        self.sine_params = {
            "sampling_rate": 40000, "sine_amp": 0.1, "noise_std": 0.003,
            "voiced_threshold": 1.0, "upp": 400, "harmonic_num": 0,
            "linear_weight": [0.5], "linear_bias": [0.0],
        }


def main():
    src = open(SRC, encoding="utf-8").read()
    method_src, rng = extract_method(src, "RVCStream", "_sine_window")
    has_trim = bool(TRIM_BLOCK.search(method_src))
    print(f"已从生产源码抽取 _sine_window（第 {rng[0]}–{rng[1]} 行，{len(method_src)} 字节）")
    print(f"生产源码含裁剪语句: {has_trim}")

    fn_new = compile_runner(method_src, strip_trim=False)
    fn_ref = compile_runner(method_src, strip_trim=True)

    FRAMES = 24000
    f0 = np.zeros(FRAMES + WIN + 10, np.float32)
    for i in range(0, len(f0), 50):
        f0[i:i + 50] = 180.0 if (i // 50) % 2 == 0 else 0.0
    f0 += np.random.RandomState(7).randn(len(f0)).astype(np.float32) * 2.0
    f0[f0 < 0] = 0

    ref, new = Sim(), Sim()
    ref.f0_i = f0
    new.f0_i = f0

    nblk = FRAMES // B
    maxcache = 0
    mism = 0
    for bi in range(nblk):
        s0 = bi * B
        a = fn_ref(ref, s0)
        c = fn_new(new, s0)
        maxcache = max(maxcache, len(new._sine_cache))
        if not np.array_equal(a, c):
            if mism < 3:
                print(f"  [DIFF] block {bi}: max|diff|={np.abs(a - c).max()}")
            mism += 1

    print(f"块数: {nblk}")
    print(f"REF(无裁剪) cache: {len(ref._sine_cache):6d} 帧 ≈ {len(ref._sine_cache)*400*4/1048576:6.1f} MB")
    print(f"NEW(生产实现) cache: {len(new._sine_cache):6d} 帧 (峰值 {maxcache}) ≈ {len(new._sine_cache)*400*4/1024:.0f} KB")
    print(f"NEW _sine_base: {new._sine_base}")
    print(f"数值不一致块数: {mism}")

    trimmed = new._sine_base > 0
    bounded = maxcache <= new.SINE_KEEP_FRAMES
    if not has_trim:
        print("\n  [FAIL] 生产源码 _sine_window 里没有裁剪语句")
    else:
        # 有裁剪时，无界对照组的 cache 必须明显更大 —— 证明裁剪真的在起作用
        if len(ref._sine_cache) <= len(new._sine_cache) * 2:
            print("\n  [FAIL] 对照组未体现无界增长，裁剪可能没生效")
            has_trim = False
    if not trimmed:
        print("\n  [FAIL] _sine_base 未前进 —— 生产代码没有真正裁剪")
    if not bounded:
        print(f"\n  [FAIL] cache 峰值 {maxcache} 超过上限 {new.SINE_KEEP_FRAMES}")

    ok = (mism == 0) and trimmed and bounded and has_trim
    print("\n结论:", "PASS —— 数值 bitwise 一致且内存有界" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
