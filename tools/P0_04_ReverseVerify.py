#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""P0-04/P0-05 反向验证。

P0-04（打开即闪退）：init 在第 68 行调 restoreInjectAuto()，
  而它写的 _injectAuto 声明在第 1202 行 → 字段当时是 null → NPE。
  编译期不报，只有冷启动崩。

P0-05（按需注入静默失效）：readRecordActivity() 自拼 `su -c 'dumpsys audio'`，
  继承 Chaquopy 注入的 LD_LIBRARY_PATH → CANNOT LINK → stdout 空 →
  仲裁器永远看不到录音目标 → 策略永不注册。

两个都必须能被 gate 静态拦住。
"""
import os
import shutil
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
SRC = os.path.join(REPO, "android/app/src/main/java/com/rvc/app")
VM = os.path.join(SRC, "RvcViewModel.kt")


def sh(cmd):
    p = subprocess.run(cmd, shell=True, cwd=REPO,
                       capture_output=True, text=True, timeout=900)
    return p.returncode, p.stdout + p.stderr


def gate_ok():
    """返回 (是否通过, 输出)。注意 rc==0 才是通过 —— 不能直接拿 rc 当布尔。"""
    rc, out = sh("python3 tools/gate.py --fast")
    return rc == 0, out


GOOD_HEAD = """    private val _roles = MutableStateFlow<List<RoleInfo>>(emptyList())
    val roles: StateFlow<List<RoleInfo>> = _roles.asStateFlow()
"""

FAKE_HEAD = GOOD_HEAD + """
    init {
        AppAudioPreview.useOnnxRole = _engineOnnx.value
        restoreInjectAuto()
        refreshRoles()
        refreshCatalogRoles()
    }
"""

TAIL_ANCHOR = "    // ============ 【v0.4.13a / P0-04】初始化必须放在类尾 ============"


def inject_init_order(src):
    """假bug1：init 移回类头（位于 _injectAuto 之前）。"""
    if GOOD_HEAD not in src:
        return None, "GOOD_HEAD 锚点未找到"
    bad = src.replace(GOOD_HEAD, FAKE_HEAD, 1)
    i = bad.find(TAIL_ANCHOR)
    if i < 0:
        return None, "尾部锚点未找到"
    j = bad.find("    }\n", bad.find("init {", i))
    if j < 0:
        return None, "尾部 init 结束未找到"
    return bad[:i] + bad[j + len("    }\n"):], None


GOOD_RRA = """            val (_, txt) = DeviceGuard.suExec(
                "timeout 3 dumpsys audio 2>/dev/null | " +
                    "sed -n \\"/Events log: recording activity/,/AudioDeviceBroker/p\\""
            )
            txt"""

FAKE_RRA = """            val p = ProcessBuilder(
                "/system/bin/sh", "-c",
                "su -c 'dumpsys audio 2>/dev/null'"
            ).redirectErrorStream(true).start()
            val txt = p.inputStream.bufferedReader().readText()
            p.waitFor()
            txt"""


def inject_bare_su(src):
    """假bug2：readRecordActivity 退回自拼 su -c。"""
    if GOOD_RRA not in src:
        return None, "suExec 锚点未找到"
    return src.replace(GOOD_RRA, FAKE_RRA, 1), None


def main():
    if not os.path.isfile(VM):
        print("缺少 RvcViewModel.kt"); return 2
    bak = VM + ".p0b.bak"
    shutil.copy2(VM, bak)
    results = []
    try:
        ok, out = gate_ok()
        print("=== 基线 ===")
        print("基线 %s" % ("PASS" if ok else "FAIL"))
        if not ok:
            print(out[-2500:]); return 1

        orig = open(bak, encoding="utf-8").read()

        # 假bug1：init 顺序
        bad, err = inject_init_order(orig)
        if bad is None:
            print("  跳过 假bug1 init 顺序（%s）" % err)
            results.append(("假bug1 init 顺序", None))
        else:
            open(VM, "w", encoding="utf-8").write(bad)
            ok1, out1 = gate_ok()
            hit = (not ok1) and ("init 块不引用后声明的属性" in out1)
            print("  %s 假bug1 init 移回类头（属性声明之前）" %
                  ("CAUGHT " if hit else "MISSED "))
            results.append(("假bug1 init 顺序", hit))

        # 假bug2：自拼 su -c
        bad2, err2 = inject_bare_su(orig)
        if bad2 is None:
            print("  跳过 假bug2 自拼 su（%s）" % err2)
            results.append(("假bug2 自拼 su", None))
        else:
            open(VM, "w", encoding="utf-8").write(bad2)
            ok2, out2 = gate_ok()
            hit2 = (not ok2) and ("全项目没有自拼 su -c" in out2)
            print("  %s 假bug2 readRecordActivity 退回裸 su -c" %
                  ("CAUGHT " if hit2 else "MISSED "))
            results.append(("假bug2 自拼 su", hit2))
    finally:
        shutil.copy2(bak, VM)
        os.remove(bak)

    ok3, out3 = gate_ok()
    print("\n=== 还原后 ===")
    print("还原后 %s" % ("PASS" if ok3 else "FAIL"))
    if not ok3:
        print(out3[-2000:])

    done = [r for r in results if r[1] is not None]
    hit = sum(1 for r in done if r[1])
    miss = len(done) - hit
    skip = len(results) - len(done)
    print("\n=== 汇总：%d 条注入，%d 条拦截，%d 条漏检，%d 条跳过 ===" %
          (len(done), hit, miss, skip))
    good = (miss == 0 and ok3 and len(done) > 0)
    print("RESULT=%s" % ("P0_04_P0_05_REVERSE_PASS" if good
                         else "P0_04_P0_05_REVERSE_FAIL"))
    return 0 if good else 1


if __name__ == "__main__":
    sys.exit(main())
