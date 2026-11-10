#!/usr/bin/env python3
"""P1-E 反向验证：按需注入仲裁的关键约束是否真的被守住。

重点验证那条最要命的：**自己永不作目标**。
如果它失效，App 会把自己的采集也接管 → 读到静音 → 「喂喂喂它听不见」。
"""
import os
import shutil
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
SRC = os.path.join(REPO, "android/app/src/main/java/com/rvc/app")
IA = os.path.join(SRC, "InjectArbiter.kt")
VM = os.path.join(SRC, "RvcViewModel.kt")
BAK = "/tmp/p1e_revbak"

CASES = []


def case(name, path, old, new):
    CASES.append((name, path, old, new))


# ---- 1. 把自己也当目标 → 自锁静音（最严重）----
case(
    "假bug1 不再排除自己（自锁静音）",
    IA,
    "                r.uid != selfUid &&\n                !isIgnorable(r.pkg)",
    "                !isIgnorable(r.pkg)",
)

# ---- 2. 不过滤输入法（策略被反复重建）----
case(
    "假bug2 不过滤输入法",
    IA,
    "                !isIgnorable(r.pkg)",
    "                true",
)

# ---- 3. 去掉冷却期（微信发完一句就断）----
case(
    "假bug3 去掉冷却期（目标一停就关）",
    IA,
    "            return if (nowMs - lastActiveMs >= graceMs) {",
    "            return if (true) {",
)

# ---- 4. "not silenced" 误判（解析 bug，已由用例抓到过）----
case(
    "假bug4 'not silenced' 误判为被静音",
    IA,
    '                tok == "silenced" && (i == 0 || tokens[i - 1] != "not") -> silenced = true',
    '                tok == "silenced" -> silenced = true',
)

# ---- 5. 目标音频源变化时不重建（换了 App 就失效）----
case(
    "假bug5 音频源变化不重建策略",
    IA,
    "        if (presets != openPresets) {",
    "        if (false) {",
)

# ---- 6. 按需关闭时仍强开（用户关不掉）----
case(
    "假bug6 按需关闭仍强开注入",
    IA,
    '        if (!enabled) {\n            return if (open) Action.Close("按需注入已关闭") else Action.Keep("未启用")',
    '        if (!enabled) {\n            return Action.Keep("未启用")',
)

# ---- 7. ViewModel 不用仲裁器（自己另写一套）----
case(
    "假bug7 ViewModel 绕过仲裁器",
    VM,
    "        val action = InjectArbiter.decide(",
    "        val action: Any = InjectArbiter.Action.Keep(\"假bug\"); run { if (false) InjectArbiter.decide(",
)


def run_gate():
    p = subprocess.run(
        [sys.executable, os.path.join(REPO, "tools/gate.py"), "--fast"],
        capture_output=True, text=True, cwd=REPO, timeout=1800,
    )
    return p.returncode, p.stdout + p.stderr


def main():
    shutil.rmtree(BAK, ignore_errors=True)
    os.makedirs(BAK, exist_ok=True)
    files = (IA, VM)
    for f in files:
        shutil.copy2(f, os.path.join(BAK, os.path.basename(f)))

    print("=== 基线：gate 必须通过 ===")
    rc, out = run_gate()
    if rc != 0:
        print(out[-3000:])
        print("基线不通过 —— 中止")
        return 2
    print("基线 PASS (rc=0)\n")

    results = []
    for name, path, old, new in CASES:
        src = open(path, encoding="utf-8").read()
        if old not in src:
            results.append((name, "SKIP"))
            print("  SKIP  %s —— 锚点未找到" % name)
            continue
        open(path, "w", encoding="utf-8").write(src.replace(old, new, 1))
        try:
            rc, out = run_gate()
            caught = rc != 0
            results.append((name, "CAUGHT" if caught else "MISSED"))
            print("  %s  %s" % ("CAUGHT" if caught else "MISSED", name))
            if not caught:
                print(out[-1000:])
        finally:
            for f in files:
                shutil.copy2(os.path.join(BAK, os.path.basename(f)), f)

    print("\n=== 还原后：gate 必须重新通过 ===")
    rc, out = run_gate()
    restored = rc == 0
    print("还原后 %s (rc=%d)" % ("PASS" if restored else "FAIL", rc))

    missed = [n for n, r in results if r == "MISSED"]
    skipped = [n for n, r in results if r == "SKIP"]
    print("\n=== 汇总：%d 条注入，%d 条拦截，%d 漏检，%d 跳过 ===" % (
        len(results), sum(1 for _, r in results if r == "CAUGHT"), len(missed), len(skipped)))
    if missed or skipped or not restored:
        for n in missed:
            print("  ! 漏检: %s" % n)
        for n in skipped:
            print("  ! 跳过: %s" % n)
        print("RESULT=P1_E_REVERSE_FAIL")
        return 1
    print("RESULT=P1_E_REVERSE_PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
