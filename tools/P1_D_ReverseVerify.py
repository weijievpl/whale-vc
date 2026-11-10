#!/usr/bin/env python3
"""P1-D 反向验证：后台续跑 / 轨数回报 / 静音归因 三组不变量。

每条用例：备份 → 注入假 bug → 跑 gate --fast → 断言非 0 → 还原。
"""
import os
import shutil
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
SRC = os.path.join(REPO, "android/app/src/main/java/com/rvc/app")
VME = os.path.join(SRC, "VirtualMicEngine.kt")
VM = os.path.join(SRC, "RvcViewModel.kt")
AP = os.path.join(SRC, "AppAudioPreview.kt")
BAK = "/tmp/p1d_revbak"

CASES = []


def case(name, path, old, new):
    CASES.append((name, path, old, new))


# ---- 1. 恢复 v0.4.1 的"切后台就自杀"（核心场景作废）----
case(
    "假bug1 切后台停掉前台服务（回到 v0.4.1 的行为）",
    VM,
    "        runCatching { RvcAudioService.start(getApplication()) }\n"
    "        _notice.value = \"已切到后台：变声继续运行（前台服务常驻，麦克风权限保持）\"",
    "        runCatching { RvcAudioService.stop(getApplication()) }\n"
    "        _notice.value = \"已切到后台\"",
)

# ---- 2. 切后台停引擎（同上，直接作废功能）----
case(
    "假bug2 切后台停引擎",
    VM,
    "        runCatching { RvcAudioService.start(getApplication()) }\n"
    "        _notice.value = \"已切到后台：变声继续运行（前台服务常驻，麦克风权限保持）\"",
    "        if (engineOn) AppAudioPreview.stop()\n"
    "        runCatching { RvcAudioService.start(getApplication()) }",
)

# ---- 3. 用户停止变声时不再释放麦克风（录音机永远撞上）----
case(
    "假bug3 停止变声时不释放麦克风",
    VM,
    "                runCatching { RvcAudioService.stop(getApplication()) }\n"
    "                _halActive.value = false",
    "                _halActive.value = false",
)

# ---- 4. 不解析 helper 回报的轨数（UI 恒显示 0 条）----
case(
    "假bug4 不解析 helper 回报的轨数",
    VME,
    "                        trackCountReported = Regex(\"tracks=(\\\\d+)\")\n"
    "                            .find(txt)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1",
    "                        // 假bug: 不解析",
)

# ---- 5. helper 释放后不重置轨数（UI 沿用旧数字）----
case(
    "假bug5 helper 释放后不重置轨数",
    VME,
    "        trackCountReported = -1\n"
    "        runCatching { sinkStream?.close() }",
    "        runCatching { sinkStream?.close() }",
)

# ---- 6. 输入熔断不区分前台/后台（用户去查错方向）----
case(
    "假bug6 输入熔断不区分前台/后台（两路合一）",
    AP,
    """                                if (fg) {
                                    // 前台还全零 → 才是真正的"被别的 App 占用 / 无权限"
                                    "麦克风连续 5 秒读到全零 —— 采集端被其他应用占用或权限被拒，" +
                                        "已自动关闭注入并恢复原始麦克风。请确认没有别的 App 正在录音。"
                                } else {
                                    // 后台全零 → 系统限制，不是故障。说清楚，别让用户去查权限。
                                    "已切到后台：系统把本应用的录音限制为「仅前台」，" +
                                        "读到的是静音，因此自动关闭了注入。" +
                                        "需要在使用微信/游戏时变声，请保持前台服务开启后再试。"
                                }""",
    """                                "麦克风连续 5 秒读到全零 —— 采集端被其他应用占用或权限被拒，" +
                                    "已自动关闭注入并恢复原始麦克风。"，
""",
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
    files = (VME, VM, AP)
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
                print(out[-1200:])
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
        print("RESULT=P1_D_REVERSE_FAIL")
        return 1
    print("RESULT=P1_D_REVERSE_PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
