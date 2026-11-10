#!/usr/bin/env python3
"""P1-C 反向验证：逐条注入假 bug，确认 gate 必须失败。

为什么要做：gate 全绿只说明"当前代码满足断言"，不能说明断言真的有效。
如果断言写得松（比如只匹配一个必然出现的字符串），假 bug 也能过 ——
P1-B1 就踩过"注释里写着从未 ReleaseAllocator，于是检查被自己的说明骗过"。

每条用例：备份文件 → 注入假 bug → 跑 gate --fast → 断言非 0 退出 → 还原。
"""
import os
import shutil
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
SRC = os.path.join(REPO, "android/app/src/main/java/com/rvc/app")
HG = os.path.join(SRC, "HelperGen.kt")
VME = os.path.join(SRC, "VirtualMicEngine.kt")
VM = os.path.join(SRC, "RvcViewModel.kt")
BAK = "/tmp/p1c_revbak"

CASES = []


def case(name, path, old, new, note=""):
    CASES.append((name, path, old, new, note))


# ---- 1. 把 beginAfterCleanup 的顺序改回"先领号再清场"（v0.4.9a 的原 bug）----
case(
    "假bug1 恢复 v0.4.9a 的错误顺序（begin 在 cleanup 之前）",
    HG,
    """    fun beginAfterCleanup(cleanup: (staleGen: Int) -> Unit): Int {
        val stale = detach()
        if (stale != 0) cleanup(stale)
        return begin()
    }""",
    """    fun beginAfterCleanup(cleanup: (staleGen: Int) -> Unit): Int {
        val g = begin()
        val stale = detach()
        if (stale != 0) cleanup(stale)
        return g
    }""",
)

# ---- 2. 删掉"先清场"这一步（旧 helper 会占住 LOOP_BACK 槽位）----
case(
    "假bug2 跳过清场（只领号不清上一代）",
    HG,
    "        if (stale != 0) cleanup(stale)",
    "        // 假bug: 故意不清场",
)

# ---- 3. 让 claim 无条件成功（放弃代际门禁 = 旧代际能杀新 helper）----
case(
    "假bug3 claim 无条件成功（代际门禁失效）",
    HG,
    """        if (gen == 0 || gen != owner) {
            false
        } else {
            owner = 0
            true
        }""",
    """        owner = 0
        true""",
)

# ---- 4. 终态去重失效（同一请求可重复回调 UI）----
case(
    "假bug4 终态去重失效（tryFinish 恒 true）",
    HG,
    "        fun tryFinish(): Boolean = fired.compareAndSet(false, true)",
    "        fun tryFinish(): Boolean { fired.set(true); return true }",
)

# ---- 5. "成功但已被取代"仍谎报成功（会留下孤儿 helper）----
case(
    "假bug5 成功但已被取代仍报成功（留下孤儿 helper）",
    HG,
    "        if (ok && !stillOwner) return StartOutcome.DELIVER_CANCELLED",
    "        // 假bug: 不检查是否仍持有 owner",
)

# ---- 6. startHelper 绕过 beginAfterCleanup（回到手工顺序）----
case(
    "假bug6 startHelper 绕过 beginAfterCleanup",
    VME,
    """        val gen = life.beginAfterCleanup { stale ->
            cleanupDetached(stale, reason = "startHelper 前置清场")
        }""",
    """        val gen = beginSession()
        cleanupHelper(gen, reason = "startHelper 前置清场")""",
)

# ---- 7. 三处取消点不标记 cancelled（作废会被当成"启动失败"）----
case(
    "假bug7 取消点不标记 cancelled（作废被当成失败）",
    VME,
    """                    err = "已被更新的启动请求取代（gen=$gen）"
                    diag("启动作废：$err")
                    cancelled = true
                    return@Thread""",
    """                    err = "已被更新的启动请求取代（gen=$gen）"
                    diag("启动作废：$err")
                    return@Thread""",
)

# ---- 8. 出口绕过 finishStart（UI 永久"建立中"= 原始故障）----
case(
    "假bug8 出口绕过 finishStart（UI 永久建立中）",
    VME,
    "            finishStart(gen, ticket, ok, err, cancelled, onState)",
    "            // 假bug: 不做终态收尾",
)

# ---- 9. ViewModel 不再校验请求序号（旧回调覆盖新状态）----
case(
    "假bug9 ViewModel 丢弃请求序号校验",
    VM,
    "            val latest = injectReqSeq.isLatest(req)",
    "            val latest = true",
)

# ---- 10. 关闭通道时不作废在途请求（会把通道重新标成已开启）----
case(
    "假bug10 关闭通道不作废在途请求",
    VM,
    "            injectReqSeq.invalidateAll()",
    "            // 假bug: 不作废",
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
    for f in (HG, VME, VM):
        shutil.copy2(f, os.path.join(BAK, os.path.basename(f)))

    print("=== 基线：gate 必须通过 ===")
    rc, out = run_gate()
    if rc != 0:
        print(out[-3000:])
        print("基线不通过，反向验证无意义 —— 中止")
        return 2
    print("基线 PASS (rc=0)\n")

    results = []
    for name, path, old, new, note in CASES:
        src = open(path, encoding="utf-8").read()
        if old not in src:
            results.append((name, "SKIP(锚点未找到)"))
            print("  SKIP  %s —— 锚点未找到" % name)
            continue
        open(path, "w", encoding="utf-8").write(src.replace(old, new, 1))
        try:
            rc, out = run_gate()
            caught = rc != 0
            results.append((name, "CAUGHT" if caught else "MISSED"))
            print("  %s  %s" % ("CAUGHT" if caught else "MISSED", name))
            if not caught:
                print(out[-1500:])
        finally:
            for f in (HG, VME, VM):
                shutil.copy2(os.path.join(BAK, os.path.basename(f)), f)

    # 还原后必须重新通过
    print("\n=== 还原后：gate 必须重新通过 ===")
    rc, out = run_gate()
    restored_ok = rc == 0
    print("还原后 %s (rc=%d)" % ("PASS" if restored_ok else "FAIL", rc))

    missed = [n for n, r in results if r == "MISSED"]
    skipped = [n for n, r in results if r.startswith("SKIP")]
    print("\n=== 汇总：%d 条注入，%d 条被拦截，%d 条漏检，%d 条跳过 ===" % (
        len(results), sum(1 for _, r in results if r == "CAUGHT"), len(missed), len(skipped)))
    if missed:
        for n in missed:
            print("  ! 漏检: %s" % n)
        print("RESULT=P1_C_REVERSE_FAIL")
        return 1
    if skipped:
        for n in skipped:
            print("  ! 跳过: %s" % n)
        print("RESULT=P1_C_REVERSE_INCOMPLETE")
        return 1
    if not restored_ok:
        print("RESULT=P1_C_REVERSE_RESTORE_FAIL")
        return 1
    print("RESULT=P1_C_REVERSE_PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
