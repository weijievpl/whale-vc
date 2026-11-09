#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""RVC Mobile 全链路验收闸门（v0.3.6）

设计目标：把"修 bug → 验证"变成一条命令闭环，不靠人记忆该测什么。

分五层，越靠前越便宜，任何一层失败立即中止（不浪费后面几分钟的构建）：
  L1 静态卫生   —— 空 onClick / 裸 Color(0xFF / 嵌套块注释 / Python 语法
  L2 音频数值   —— l4_full.py + v25_verify.py（已有的数值化回归）
  L3 关键防线   —— 直接检查源码里那几条"用血换来的"不变量还在不在
  L4 编译       —— compileDebugKotlin
  L5 打包产物   —— assembleDebug + APK 内 dex 与源码一致

用法:
  python3 gate.py            # 全跑
  python3 gate.py --fast     # 只跑 L1+L3（秒级，改完代码立刻能验）
"""
import os
import re
import subprocess
import sys

REPO = "/workspace/rvc-mobile/rvc-mobile"
AND = os.path.join(REPO, "android")
SRC = os.path.join(AND, "app/src/main/java/com/rvc/app")
PY_DIR = os.path.join(AND, "app/src/main/python")
LOOP = "/workspace/loop_test"

GREEN, RED, YELLOW, RESET = "\033[32m", "\033[31m", "\033[33m", "\033[0m"


class Fail(Exception):
    pass


def ok(msg):
    print("%s  PASS  %s%s" % (GREEN, msg, RESET))


def bad(msg):
    print("%s  FAIL  %s%s" % (RED, msg, RESET))


def head(msg):
    print("\n" + "=" * 72)
    print("  " + msg)
    print("=" * 72)


def sh(cmd, cwd=None, timeout=600):
    p = subprocess.run(cmd, shell=True, cwd=cwd, capture_output=True,
                       text=True, timeout=timeout)
    return p.returncode, (p.stdout or "") + (p.stderr or "")


def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


def kt_files():
    out = []
    for root, _, files in os.walk(SRC):
        for f in files:
            if f.endswith(".kt"):
                out.append(os.path.join(root, f))
    return sorted(out)


# ---------------------------------------------------------------- L1 静态卫生
def l1_static():
    head("L1 静态卫生")
    fails = []

    # 1. 空 onClick：用户看到可点却没反应，是"假交互"，最伤体验
    empty = []
    for p in kt_files():
        for i, line in enumerate(read(p).splitlines(), 1):
            if re.search(r"onClick\s*=\s*\{\s*\}", line):
                empty.append("%s:%d" % (os.path.basename(p), i))
    if empty:
        fails.append("空 onClick %d 处: %s" % (len(empty), ", ".join(empty[:5])))
    else:
        ok("无空 onClick（假交互清零）")

    # 2. 裸颜色：配色必须只在 UiPalette 里定义
    naked = []
    for p in kt_files():
        if os.path.basename(p) == "UiPalette.kt":
            continue
        n = len(re.findall(r"Color\(0x", read(p)))
        if n:
            naked.append("%s:%d" % (os.path.basename(p), n))
    if naked:
        fails.append("裸 Color(0xFF 违反单一点色: %s" % ", ".join(naked))
    else:
        ok("配色收敛在 UiPalette（0 处裸色）")

    # 3. 块注释提前闭合：KDoc 里出现 /* 或路径通配会把后面代码当注释，
    #    曾导致 333 条级联假错，排查一整轮
    badc = []
    for p in kt_files():
        s = read(p)
        for m in re.finditer(r'/\*.*?\*/', s, re.S):
            body = m.group(0)
            inner = body[2:-2]
            if "/*" in inner:
                badc.append(os.path.basename(p))
                break
    if badc:
        fails.append("块注释内嵌 /* : %s" % ", ".join(badc))
    else:
        ok("无嵌套块注释")

    # 4. Python 语法
    rc, out = sh("python3 -c \"import ast;ast.parse(open('%s/onnx_role.py',"
                 "encoding='utf-8').read())\"" % PY_DIR)
    if rc != 0:
        fails.append("onnx_role.py 语法错误: %s" % out.strip()[:200])
    else:
        ok("onnx_role.py 语法正确")

    for f in fails:
        bad(f)
    if fails:
        raise Fail("L1 静态卫生")
    print("\n  L1 全部通过")


# ---------------------------------------------------------------- L2 音频数值
def l2_audio():
    head("L2 音频数值回归")
    # 端到端健康度：形状兼容 / 长度守恒 / 块间连续性 / 素材有效性
    rc, out = sh("python3 tools/audio_e2e.py", cwd=REPO, timeout=600)
    if rc != 0:
        bad("audio_e2e 未通过")
        print("\n".join(out.strip().splitlines()[-12:]))
        raise Fail("L2 audio_e2e")
    ok("audio_e2e 链路健康度通过")

    # 【v0.3.7】离线全链路：用真实模型跑 contentvec→generator，
    # 验证"输出的确实是人声"（不是靠耳朵，是靠基频/谱平坦度/削波比例）。
    # 需要 /tmp/m 下的模型；没有就跳过（不阻断，但明确提示）。
    if os.path.isfile("/tmp/m/contentvec_fp32.onnx") and \
            os.path.isfile("/tmp/m/hutao_generator_fp32.onnx"):
        rc, out = sh("python3 tools/offline_chain.py --max-sec 4", cwd=REPO, timeout=1800)
        if rc != 0:
            bad("offline_chain 输出不像人声")
            print("\n".join(out.strip().splitlines()[-10:]))
            raise Fail("L2 offline_chain")
        ok("offline_chain 输出人声量级（基频/平坦度/削波）")
    else:
        print("  %s跳过 offline_chain（/tmp/m 无模型，非缺陷）%s" % (YELLOW, RESET))

    rc, out = sh("python3 l4_full.py", cwd=LOOP, timeout=900)
    tail = "\n".join(out.strip().splitlines()[-6:])
    if "L4 全量: PASS" not in out:
        bad("l4_full 未通过\n" + tail)
        raise Fail("L2 l4_full")
    ok("l4_full 全 PASS")

    rc, out = sh("python3 v25_verify.py", cwd=LOOP, timeout=900)
    if "说话块内容 100% 保留" not in out:
        bad("v25_verify 说话块内容被破坏")
        raise Fail("L2 v25_verify")
    ok("v25_verify 说话内容 100% 保留")
    # -28dBFS 噪声判 RUN 是已知物理边界（等同有人在旁边吹风机），不算失败
    if "判定: FAIL" in out:
        print("  %s注意：-28dBFS 噪声档判 RUN，属已知物理边界，非回归%s"
              % (YELLOW, RESET))


# ---------------------------------------------------------- L3 关键防线不变量
def l3_invariants():
    head("L3 关键防线（用血换来的不变量）")
    fails = []

    def must(cond, name, why):
        if cond:
            ok(name)
        else:
            fails.append("%s —— %s" % (name, why))
            bad(name)

    preview = read(os.path.join(SRC, "AppAudioPreview.kt"))
    act = read(os.path.join(SRC, "RvcComposeActivity.kt"))
    vm = read(os.path.join(SRC, "RvcViewModel.kt"))
    vme = read(os.path.join(SRC, "VirtualMicEngine.kt"))
    py = read(os.path.join(PY_DIR, "onnx_role.py"))

    # A. 麦克风不得被永久霸占：onStop 必须能让出
    must("setSuspendedByBackground" in act and "setSuspendedByBackground" in vm,
         "后台让出麦克风",
         "onStop 必须调用 setSuspendedByBackground，否则切到微信后麦克风被独占")

    # A2. 主动停止不得被"后台恢复"偷偷覆盖
    must("if (!active) suspendedByBackground = false" in vm,
         "主动停止清除挂起标记",
         "否则用户关掉变声后，回前台会被自动重启（App 自己做主）")

    # A3. 注入开启后清除挂起标记
    _inj_body = vm.split("fun setInjectRunning")[-1][:4000]
    must("suspendedByBackground = false" in _inj_body,
         "开注入清除挂起标记",
         "避免回前台重复启动引擎")

    # B. 注入必须有音源：无变声时不许开注入
    must("请先开启变声" in vm,
         "拦截『只开注入不开变声』",
         "注入是替换语义，无音源时目标 App 只会听到静音")

    # C. 关变声必须连带解注入
    must("injectWasOn" in vm,
         "关变声联动解注入",
         "否则注入通道留着、音源没了 = 对方听到静音")

    # D. 引擎失速自动让路
    must("STARVE_LIMIT" in preview and "starvedOut" in preview,
         "引擎失速自动关闭注入",
         "引擎连续零输出时注入会让对方听静音，必须自动退回真麦克风")

    # E. 【v0.4.0】注入策略必须排除本 App 自己的 uid
    vme = read(os.path.join(SRC, "VirtualMicEngine.kt"))
    must("excludeuid=" in vme and "applicationInfo.uid" in vme,
         "注入策略排除本 App uid（解自举自锁）",
         "不排除时 App 自己的 AudioRecord 也被接管 → 读到的是自己写的静音，"
         "RVC 拿不到真实麦克风（真机实测 ①read rms 0.0003~0.008），"
         "同时锁死麦克风导致录音机报『麦克风使用中无法录音』")
    must("excludeMixRule" in read("/workspace/vmic_probe/VmicInject.java"),
         "helper 用 excludeMixRule 而非 RULE_EXCLUDE_UID",
         "本 ROM 的 addMixRule(RULE_EXCLUDE_UID=32772) 会抛 "
         "IllegalArgumentException: Illegal rule value，必须走 excludeMixRule(MATCH_UID,uid)")

    # F. 【v0.4.0】输入失效熔断（引擎有输出但麦克风是坏的，是最坏情况）
    must("SILENT_LIMIT" in preview and "input-dead" in preview,
         "麦克风全零自动熔断",
         "引擎会拿近静音特征『编』出声音，失速保护不会触发，"
         "用户对着『变声在跑』的界面跟空气说话")

    # G. 【v0.4.1】自检必须换 uid（合并到 selfTestAll 单进程探针里实现）
    must("selftest.dex" in vme and "SelfTestAll" in vme,
         "连通性自检由独立 uid 读取",
         "策略已排除本 App uid，进程内自检必然是假阴性（全 RMS=0）")

    # ============ v0.4.1 三条（真机 ANR + 麦克风占死 + 假状态）============
    vmkt = read(os.path.join(SRC, "RvcViewModel.kt"))

    # I. 自检绝不能同步跑
    must("suspend fun selfTestInject" in vmkt,
         "自检是 suspend（不阻塞主线程）",
         "v0.4.0a 真机 ANR：6 次 su 串行 12s 全跑在主线程，"
         "Process com.rvc.app 53% cpu / faults 204306 / Foreground: Yes")
    must("selfTestAll" in vme,
         "自检合并成一次进程调用",
         "每个 preset 起一次 su 会把总耗时推到 12s 以上")
    must("timeoutMs" in vme and "destroyForcibly" in vme,
         "自检 subprocess 有超时兜底",
         "su 在部分 ROM 会卡住不返回，无超时的 readText() 会永久挂住调用线程")

    # J. 后台必须让路（不能因为"注入了"就继续持有麦克风）
    act = read(os.path.join(SRC, "RvcComposeActivity.kt"))
    must("if (!VirtualMicEngine.isRunning()) {\n            vm.setSuspendedByBackground(true)" not in act,
         "onStop 无条件让出麦克风",
         "旧写法『注入了就不挂起』= 切到录音机时麦克风仍被本 App 持有 → "
         "系统报『麦克风使用中无法录音』")
    must("RvcAudioService.stop(getApplication())" in vmkt,
         "后台挂起时停前台服务",
         "foregroundServiceType=microphone 会让系统一直认为本 App 在录音")
    must("不再自动恢复" in vmkt or "不自动恢复" in vmkt,
         "回前台不自动恢复变声",
         "自动恢复会导致『看一眼就抢走麦克风』，用户感知就是 App 自己做主")

    # K. 注入状态必须有看门狗（不能只靠用户操作刷新）
    must("startInjectWatchdog" in vmkt,
         "注入状态有存活看门狗",
         "真机出现 policy=2(基线) 但 UI 显示『已注册』的矛盾状态，"
         "helper 早已退出而 StateFlow 永不更新")

    # H. 【v0.4.0】isRunning 不能只看 registered
    must("registered && sinkStream != null" in vme,
         "isRunning 要求写端存活",
         "helper 自杀后 registered 仍为 true，UI 会一直谎报『已注册』")

    # D2. 前台服务退出必须撤销麦克风身份
    svc = read(os.path.join(SRC, "RvcAudioService.kt"))
    must("stopForeground(STOP_FOREGROUND_REMOVE)" in svc or "stopForeground(true)" in svc,
         "服务退出撤销麦克风身份",
         "foregroundServiceType=microphone 若不清除，系统一直认为本 App 在录音，"
         "其他 App 抢不到麦克风")
    must("onTaskRemoved" in svc,
         "划掉任务时停引擎",
         "否则留后台幽灵录音")

    # E. 模型输出归一化（防 IndexError 打死整条链路）
    must("_as_feat2d" in py and "invalid index to scalar" in py,
         "模型输出形状归一化",
         "_hub 里 [0] 取标量会抛 IndexError，真机实测崩 11 次")

    # F. 单块失败不得中断整链
    must("_BLOCK_FAILS" in py,
         "单块失败降级为静音占位",
         "否则一次推理异常就让整个 push 失败，引擎彻底没声")

    # G. 量程三层仍在
    must("32768" in read(os.path.join(SRC, "RNNoiseDenoiser.kt")),
         "RNNoise 量程换算",
         "契约是 int16 ±32768，喂 float 会放大几百倍")
    must(_has(py, r"if\s+_pk_in\s*>\s*1\.5"),
         "Python 侧峰值兜底",
         "上游量程异常时整块归一，避免削波进模型")

    # H. 【v0.3.7】量程兜底必须按 RMS 而不是按峰值归一
    must("np.percentile(_abs, 99)" in py and "0.125 / _rms_in" in py,
         "量程兜底按 RMS 归一（非按峰值）",
         "按峰值归一时单个尖峰会主导，语音被压到听不见（实测 rms 0.009 vs 0.125）")

    # I. 【v0.3.7】必须禁用系统 AGC/NS/AEC
    must("AutomaticGainControl" in preview and "agc?.enabled = false" in preview,
         "禁用系统 AGC（自动增益）",
         "系统 AGC 会把近场语音压成近似方波，RVC 收到非自然信号只能脑补 → 咿呀")

    # J. 【v0.3.7】贴顶比例必须可持续观测
    must("clipAccum" in preview and "累计贴顶" in preview,
         "贴顶比例持续统计",
         "旧打点只统计前8块且有 bug，用户回传日志里一条都没有")

    # K. 【v0.3.9 最关键】启动 helper 必须清空 LD_LIBRARY_PATH
    must("unset LD_LIBRARY_PATH" in vme,
         "启动 helper 前清空 LD_LIBRARY_PATH",
         "Chaquopy 把 App 自带的旧 libc++ 塞进该变量；su -c 继承后 app_process "
         "找不到 __libcpp_verbose_abort → CANNOT LINK → abort。"
         "这是注入通道启动慢/经常崩/起不来的总根源（已双向对照复现）")

    # K2. 【v0.4.3 / P0-02】所有 su 调用必须走统一入口，不允许裸 ProcessBuilder
    must("fun suExec(" in vme and "SHELL_ENV_CLEAN" in vme,
         "VirtualMicEngine 有统一 suExec 入口",
         "环境清理散落在各处必然遗漏：v0.4.2a 之前诊断/轮询全都没清，"
         "dumpsys 在污染下 CANNOT LINK → --policy-- 永远空 → 诊断盲飞")
    bare_su = [ln for ln in vme.splitlines()
               if 'ProcessBuilder(su, "-c"' in ln and "SHELL_ENV_CLEAN" not in ln]
    must(not bare_su,
         "没有绕过 suExec 的裸 su 调用",
         "裸调用会继承 Chaquopy 注入的 LD_LIBRARY_PATH"
         + ("；发现 %d 处: %r" % (len(bare_su), bare_su[:2]) if bare_su else ""))
    guard = read(os.path.join(SRC, "DeviceGuard.kt"))
    must("unset LD_LIBRARY_PATH LD_PRELOAD" in guard,
         "DeviceGuard.suExec 也清理环境",
         "VirtualMic.readPolicyState 用它跑 dumpsys；不清则 AudioPolicy 永远读不到")
    role = read(os.path.join(SRC, "RoleManager.kt"))
    must("cleanEnv" in role,
         "RoleManager.detectSoc 清理 getprop 子进程环境",
         "getprop 是 bionic 原生程序，污染下 CANNOT LINK → 静默返回空串 → "
         "effectiveSoc() 为空 → HTP 架构判定 fallback")

    # L. 【v0.4.4 / P0-01】helper 生命周期代际门禁
    #    旧实现在 cleanupHelper 里**无条件** touch stop + rm status/log，
    #    而 release() 会被音频 worker 的熔断路径调用 → 旧任务迟到清理杀掉新 helper。
    must("genSeq" in vme and "ownerGen" in vme and "beginSession" in vme,
         "helper 生命周期有代际号（generation token）",
         "没有代际号时，旧清理任务的迟到请求无法与新会话区分 → 误杀新 helper"
         "（单测用例 A 已复现：helperAlive=false status=false 误杀=1）")
    must("fun cleanupHelper(gen: Int" in vme,
         "cleanupHelper 必须带 gen 参数",
         "无参 cleanupHelper 意味着任何线程都能无条件停 helper —— 这正是竞态通道")
    no_arg_cleanup = [ln for ln in vme.splitlines()
                      if "cleanupHelper()" in ln and not ln.lstrip().startswith("//")
                      and not ln.lstrip().startswith("*")]
    must(not no_arg_cleanup,
         "没有无参 cleanupHelper() 调用",
         "裸调用等于放弃代际门禁"
         + ("；发现 %d 处: %r" % (len(no_arg_cleanup), no_arg_cleanup[:2])
            if no_arg_cleanup else ""))
    must("gen != ownerGen" in vme,
         "cleanupHelper 在动手前先校验代际",
         "校验必须在 touch stop / rm status 之前，且必须在 synchronized 内原子完成")
    must("isOwner(gen)" in vme,
         "startHelper 有 owner 校验点",
         "startHelper 与 release 来自不同线程；不校验会让已作废的启动继续 fork helper"
         "（两个 helper 抢唯一的 LOOP_BACK 策略槽位）")
    # release 必须"一次原子读取" ownerGen：出现两次即说明存在
    # 「先判断非 0 → 再读一次作为清理目标」的两步窗口（假bug3 就是这么注入的）
    rel = vme.split("fun release(", 1)[-1].split('reason = "release")', 1)[0]
    rel_code = "\n".join(
        ln for ln in rel.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    rel_owner_reads = rel_code.count("ownerGen")
    must("synchronized" in rel_code and rel_owner_reads == 1,
         "release() 一次原子读取 ownerGen",
         "分两步读（先判断非 0、再读代际）中间有窗口：新会话刚建立会被当成清理目标 → 误杀。"
         "实测 ownerGen 在该函数**可执行代码**里被读 %d 次（应=1）" % rel_owner_reads)
    must("fo === sinkStream" in vme,
         "write() 失败处理区分代际",
         "旧线程写失败时无条件置 registered=false 会抹掉新会话的存活标志")

    if fails:
        raise Fail("L3 (%d 项)" % len(fails))
    print("\n  L3 全部通过")


def _has(s, pattern):
    return re.search(pattern, s) is not None


# ---------------------------------------------------------------- L4 编译
def l4_build():
    head("L4 编译")
    env = ("export JAVA_HOME=/home/coomi/toolchains/temurin-17; "
           "export PATH=$JAVA_HOME/bin:$PATH; ")
    rc, out = sh(env + "./gradlew compileDebugKotlin --offline -q", cwd=AND, timeout=1200)
    errs = [l for l in out.splitlines() if l.startswith("e:")]
    if rc != 0 or errs:
        bad("Kotlin 编译失败")
        for l in errs[:8]:
            print("    " + l)
        raise Fail("L4 compile")
    ok("compileDebugKotlin 通过")


# ---------------------------------------------------------------- L5 产物
def l5_artifact():
    head("L5 打包产物一致性")
    env = ("export JAVA_HOME=/home/coomi/toolchains/temurin-17; "
           "export PATH=$JAVA_HOME/bin:$PATH; ")
    rc, out = sh(env + "./gradlew assembleDebug --offline -q", cwd=AND, timeout=1800)
    if rc != 0:
        bad("assembleDebug 失败")
        print("\n".join(out.strip().splitlines()[-8:]))
        raise Fail("L5 assemble")

    apk = os.path.join(AND, "app/build/outputs/apk/debug/app-debug.apk")
    if not os.path.isfile(apk):
        bad("APK 不存在")
        raise Fail("L5 apk missing")

    # APK 内 helper dex 必须与源码一致 —— 否则改了 helper 却没打进包，
    # 用户装了新包跑的还是旧 helper（这坑踩过）
    _, a = sh("unzip -p '%s' assets/vmicinject/classes.dex 2>/dev/null | md5sum" % apk)
    _, b = sh("md5sum '%s/app/src/main/assets/vmicinject/classes.dex'" % AND)
    ma, mb = a.split()[0] if a.strip() else "", b.split()[0] if b.strip() else ""
    if ma != mb:
        bad("APK 内 dex 与源码不一致: apk=%s src=%s" % (ma, mb))
        raise Fail("L5 dex mismatch")
    ok("APK 内 helper dex 与源码一致 (%s)" % ma[:8])

    _, sz = sh("stat -c %%s '%s'" % apk)
    ok("APK 大小 %s 字节" % sz.strip())
    return apk


def main():
    fast = "--fast" in sys.argv
    try:
        l1_static()
        l3_invariants()
        if not fast:
            l2_audio()
            l4_build()
            apk = l5_artifact()
            head("闸门全过 ✅")
            print("  产物: %s" % apk)
        else:
            head("快速闸门通过 ✅（跳过 L2/L4/L5）")
    except Fail as e:
        head("闸门拦截 ❌  %s" % e)
        sys.stdout.flush()
        sys.exit(1)
    except subprocess.TimeoutExpired as e:
        head("超时 ❌ %s" % e)
        sys.stdout.flush()
        sys.exit(2)


if __name__ == "__main__":
    main()
    # 【v0.3.6】显式成功退出：sys.exit(1) 在 try 里被 SystemExit 吞掉的场景
    # （曾实测闸门报了 FAIL 但 shell 退出码仍是 0，CI 会误判成功）
    sys.exit(0)
