#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""P1-F 反向验证：把「MIC 默认不覆盖」的保护逐个破坏，gate 必须全部拦住。

为什么值得单独验证：
    v0.4.14a 之前的默认值是「全开（含 preset=1 MIC）」。真机取证
    11:31:27 看到注册的正是 6 条 CAPTURE_PRESET mix —— 其中 preset=1
    覆盖了微信语音/系统录音机最常用的那类源。
    现在默认关掉它，但代码里有三条路径都可能把它悄悄加回来：
      1. Target.MIC.defaultOn 改回 true
      2. presetList() 空列表兜底硬编码 "1,6,7,9,5,10"
      3. RvcViewModel 空集合兜底退回全量
    这三条都必须能被静态检查抓到，否则「默认不含 MIC」只是纸面承诺。
"""
import os
import shutil
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
SRC = os.path.join(REPO, "android/app/src/main/java/com/rvc/app")
VME = os.path.join(SRC, "VirtualMicEngine.kt")
VM = os.path.join(SRC, "RvcViewModel.kt")
BAK = "/tmp/p1f_revbak"


def gate():
    """返回 (是否通过, 输出)。rc==0 才算通过。"""
    p = subprocess.run([sys.executable, os.path.join(REPO, "tools/gate.py"), "--fast"],
                       capture_output=True, text=True, cwd=REPO, timeout=1800)
    return p.returncode == 0, p.stdout + p.stderr


# (名称, 文件, 原文, 替换)
CASES = [
    (
        "假bug1 MIC 改回默认覆盖",
        VME,
        'MIC(1, "普通麦克风（微信语音/录音机，冲突面最大）", false)',
        'MIC(1, "普通麦克风（微信语音/录音机，冲突面最大）", true)',
    ),
    (
        "假bug2 presetList 兜底退回全开",
        VME,
        'val effective = targets.ifEmpty { DEFAULT_TARGETS }',
        'val effective = targets.ifEmpty { Target.entries.toList() }',
    ),
    (
        "假bug3 空集合兜底退回全量",
        VM,
        'val targets = _injectTargets.value.ifEmpty { FALLBACK_TARGETS.toSet() }',
        'val targets = _injectTargets.value.ifEmpty { VirtualMicEngine.Target.entries.toSet() }',
    ),
]


def main():
    shutil.rmtree(BAK, ignore_errors=True)
    os.makedirs(BAK, exist_ok=True)
    files = (VME, VM)
    for f in files:
        shutil.copy2(f, os.path.join(BAK, os.path.basename(f)))

    print("=== 基线：gate 必须通过 ===")
    ok, out = gate()
    if not ok:
        print(out[-3000:])
        print("基线不通过 —— 中止")
        return 2
    print("基线 PASS\n")

    results = []
    for name, path, old, new in CASES:
        src = open(path, encoding="utf-8").read()
        if old not in src:
            results.append((name, "SKIP"))
            print("  SKIP    %s —— 锚点未找到" % name)
            continue
        open(path, "w", encoding="utf-8").write(src.replace(old, new, 1))
        try:
            ok, out = gate()
            caught = not ok
            results.append((name, "CAUGHT" if caught else "MISSED"))
            print("  %s  %s" % ("CAUGHT " if caught else "MISSED ", name))
            if not caught:
                print(out[-1200:])
        finally:
            for f in files:
                shutil.copy2(os.path.join(BAK, os.path.basename(f)), f)

    print("\n=== 还原后：gate 必须重新通过 ===")
    ok, out = gate()
    print("还原后 %s" % ("PASS" if ok else "FAIL"))
    if not ok:
        print(out[-2000:])

    miss = [n for n, r in results if r == "MISSED"]
    skip = [n for n, r in results if r == "SKIP"]
    hit = sum(1 for _, r in results if r == "CAUGHT")
    print("\n=== 汇总：%d 条注入，%d 条拦截，%d 条漏检，%d 条跳过 ===" %
          (len(results), hit, len(miss), len(skip)))
    good = (not miss and not skip and ok)
    print("RESULT=%s" % ("P1_F_REVERSE_PASS" if good else "P1_F_REVERSE_FAIL"))
    return 0 if good else 1


if __name__ == "__main__":
    sys.exit(main())
