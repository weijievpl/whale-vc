#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""验证 F50 三张数组的滚动窗口：数值等价 + 内存有界。

【关键设计】与 _sine_window_equiv_test 一致 —— **从生产源码抽取真实代码**，
不自己维护一份实现。否则把生产代码改坏了测试照样 PASS。

被抽取的：RVCStream._trim_f50（裁剪逻辑）
REF 侧：把 _trim_f50 变成空操作，得到"无界版"对照。
另外验证写入侧用局部下标 b0l（我实测踩过的坑：用绝对号会无限误扩容）。
"""
import ast
import os
import re
import textwrap

import numpy as np

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(REPO, "android/app/src/main/python/rvc_stream.py")

WIN, R, B = 61, 12, 37
KEEP = 512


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


def compile_trim(method_src, noop):
    body = method_src
    if noop:
        # 把函数体替换成 return，模拟"未修复"
        lines = body.splitlines()
        head = lines[0]
        body = head + "\n        return\n"
    src = "import numpy as np\n" + textwrap.dedent(body) + "\n"
    mod = {}
    exec(compile(src, "<extracted>", "exec"), mod)
    return mod["_trim_f50"]


def compile_write(src_text):
    """从生产源码抽取 _ensure_hubert 里的 F50 写入段真实执行。

    只取 b0/b0l/grow/赋值那几行 —— 不含 gsv.init/_execute（需要 QNN）。
    """
    # 定位 b0 = self.blk_done * 14 到 self.F50m[b0l:b0l + 14] = fb
    start = src_text.index("            b0 = self.blk_done * 14")
    end = src_text.index("            self.blk_done += 1", start)
    seg = src_text[start:end]
    code = textwrap.dedent(seg)
    body = "def _write(self, blk_done, fb):\n" + textwrap.indent(code, "    ")
    body = body.replace("self.blk_done * 14", "blk_done * 14")
    mod = {"np": np}
    exec(compile("import numpy as np\n" + body, "<write>", "exec"), mod)
    return mod["_write"]


class Sim:
    """复刻 _ensure_hubert / _phone_window 中与 F50 索引相关的逻辑"""

    def __init__(self, keep_frames=KEEP):
        self.F50_KEEP_FRAMES = keep_frames
        self.F50m = np.zeros((0, 768), np.float32)
        self.F50raw = np.zeros((0, 768), np.float32)
        self.F50_mixed = np.zeros(0, np.bool_)
        self._f50_base = 0
        self.blk_done = 0
        self.R, self.WIN = R, WIN

    def write_block(self, blk_done, fb, trim_fn, write_fn):
        """调用**生产源码抽取出来的**写入段"""
        write_fn(self, blk_done, fb)
        trim_fn(self)

    def window(self, s0):
        """与 _phone_window 一致"""
        nf50 = self.F50m.shape[0]
        idxw = np.round((np.arange(s0 - self.R, s0 - self.R + self.WIN)) / 2.0).astype(int)
        idxw = (idxw - self._f50_base).clip(0, nf50 - 1)
        return self.F50m[idxw].copy(), self.F50raw[idxw].copy()


def main():
    src = open(SRC, encoding="utf-8").read()
    trim_src, rng = extract_method(src, "RVCStream", "_trim_f50")
    print(f"已从生产源码抽取 _trim_f50（第 {rng[0]}–{rng[1]} 行）")

    trim_new = compile_trim(trim_src, noop=False)
    trim_noop = compile_trim(trim_src, noop=True)
    write_fn = compile_write(src)          # 写入段也来自生产源码

    # 写入侧必须用局部下标 —— 静态确认
    has_b0l = "b0l = b0 - self._f50_base" in src
    print(f"生产源码写入侧使用局部下标 b0l: {has_b0l}")

    blocks = 1200
    rnd = np.random.RandomState(3)
    ref, new = Sim(), Sim()
    mism = 0
    maxrows = 0

    for bi in range(blocks):
        fb = rnd.randn(14, 768).astype(np.float32)
        ref.write_block(bi, fb, trim_noop, write_fn)   # 无界对照
        new.write_block(bi, fb, trim_new, write_fn)    # 生产实现
        maxrows = max(maxrows, new.F50m.shape[0])
        s0 = bi * B
        a1, a2 = ref.window(s0)
        b1, b2 = new.window(s0)
        if not (np.array_equal(a1, b1) and np.array_equal(a2, b2)):
            if mism < 3:
                print(f"  [DIFF] block {bi} s0={s0}")
            mism += 1

    print(f"块数: {blocks}")
    print(f"REF(无裁剪) 行数: {ref.F50m.shape[0]:6d} ≈ {ref.F50m.nbytes*2/1048576:6.1f} MB")
    print(f"NEW(生产实现) 行数: {new.F50m.shape[0]:6d} (峰值 {maxrows}) ≈ {new.F50m.nbytes*2/1024:.0f} KB")
    print(f"NEW _f50_base: {new._f50_base}")
    print(f"数值不一致块数: {mism}")

    bounded = maxrows <= KEEP + 14
    trimmed = new._f50_base > 0
    effective = len(ref.F50m) > len(new.F50m) * 2     # 裁剪确实起了作用

    if not trimmed:
        print("\n  [FAIL] _f50_base 未前进 —— 生产代码没有真正裁剪")
    if not bounded:
        print(f"\n  [FAIL] 终态行数 {maxrows} 超过上限 {KEEP}+14")
    if not effective:
        print("\n  [FAIL] 对照组未体现无界增长，裁剪可能未生效")
    if not has_b0l:
        print("\n  [FAIL] 写入侧未用局部下标 b0l，裁剪后会无限误扩容")

    ok = (mism == 0) and bounded and trimmed and effective and has_b0l
    print("\n结论:", "PASS —— 窗口内容一致且内存有界" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
