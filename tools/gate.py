#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""RVC Mobile 全链路验收闸门（v0.3.6）

设计目标：把"修 bug → 验证"变成一条命令闭环，不靠人记忆该测什么。

分五层，越靠前越便宜，任何一层失败立即中止（不浪费后面几分钟的构建）：
  L1 静态卫生   —— 空 onClick / 裸 Color(0xFF / 嵌套块注释 / PillShape
  L2 音频数值   —— offline_chain / audio_health_check（PC 侧数值回归，需 /tmp/m 模型）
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
from pathlib import Path

REPO = str(Path(__file__).resolve().parent.parent)
AND = os.path.join(REPO, "android")
SRC = os.path.join(AND, "app/src/main/java/com/rvc/app")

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

    # 2. 裸颜色：配色必须只在 GlassPalette 里定义
    naked = []
    for p in kt_files():
        if os.path.basename(p) in {"GlassPalette.kt"}:
            continue
        n = len(re.findall(r"Color\(0x", read(p)))
        if n:
            naked.append("%s:%d" % (os.path.basename(p), n))
    if naked:
        fails.append("裸 Color(0xFF 违反单一点色: %s" % ", ".join(naked))
    else:
        ok("配色收敛在 GlassPalette（0 处裸色）")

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

    # 3.5. Pill controls must not reintroduce numeric 50dp/99dp corner shortcuts.
    pill_files = {"GlassAppShell.kt", "GlassWidgets.kt", "GlassDesignSystem.kt", "GlassSettingsScreen.kt", "GlassVmicScreen.kt", "GlassModelScreen.kt"}
    pill_bad = []
    for p in kt_files():
        if os.path.basename(p) not in pill_files:
            continue
        for i, line in enumerate(read(p).splitlines(), 1):
            if re.search(r"RoundedCornerShape\(\s*(?:50|99)\.dp\s*\)", line):
                pill_bad.append("%s:%d" % (os.path.basename(p), i))
    if pill_bad:
        fails.append("胶囊必须引用 GlassPalette.PillShape: %s" % ", ".join(pill_bad[:8]))
    else:
        ok("胶囊控件统一引用 PillShape")

    for f in fails:
        bad(f)
    if fails:
        raise Fail("L1 静态卫生")
    print("\n  L1 全部通过")


# ---------------------------------------------------------------- L2 音频数值
def l2_audio():
    head("L2 音频数值回归")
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

    # 【v236 / A4】端到端音频健康检查 —— 回答"输出是不是和输入对应的语音"。
    #
    # 为什么必须新增：offline_chain 只检查"响度量级/基频范围/削波比例"，
    # 这些都是**绝对量**，噪声也能通过。2026-11-16 的 jarray 事故里，
    # 模型收到的是字节流、输出是噪声，但离线检查全绿 —— 因为噪声的
    # RMS 和谱平坦度同样"在范围内"。
    # 本检查的三条断言全是对着**输入↔输出的对应关系**：
    #   ① out_rms/in_rms ≥ 0.20 且 p99.99/rms < 12（不是被爆音撑起的能量）
    #   ② 输入有声块里 f0_voiced ≥30/64 的块 ≥80%（听清的地方它听清了）
    #   ③ |输出f0中位 − 输入f0中位| / 输入f0中位 < 35%（没跑调）
    # 阈值依据逐条写在 tools/audio_health_check.py 文件头。
    if os.path.isfile("/tmp/m/contentvec_fp32.onnx") and \
            os.path.isfile("/tmp/m/hutao_generator_fp32.onnx"):
        rc, out = sh("python3 tools/audio_health_check.py", cwd=REPO, timeout=1800)
        if rc != 0:
            bad("A4 音频健康检查未通过（输出不像与输入对应的语音）")
            print("\n".join(out.strip().splitlines()[-25:]))
            raise Fail("L2 audio_health_check")
        ok("A4 音频健康检查：非静音 / f0覆盖 / f0匹配 三条全 PASS")
    else:
        print("  %s跳过 audio_health_check（/tmp/m 无模型，非缺陷）%s" % (YELLOW, RESET))


# ---------------------------------------------------------- L3 关键防线不变量
def l3_invariants():
    head("L3 关键防线（用血换来的不变量）")
    fails = []

    def _strip_doc(src):
        """剥掉注释与三引号 docstring，保留普通字符串字面量。

        为什么要放在这里（而不是各处内联）：
          检查"某个函数是否真的调用了 ReleaseX"时，注释和 docstring 里
          常会写着"从未 ReleaseAllocator"之类的说明文字，纯 in 判断会被
          自己写的注释骗过（P1-B1 已踩两次）。
          但普通字符串不能剥 —— ORT 函数名本身就是以 'ReleaseEnv' 出现的。
        """
        import io as _io, tokenize as _tk
        out = []
        try:
            for t in _tk.generate_tokens(_io.StringIO(src).readline):
                if t.type == _tk.COMMENT:
                    continue
                if t.type == _tk.STRING and t.string[:3] in ('"""', "'''"):
                    continue
                out.append(t.string)
        except Exception:
            return src
        return " ".join(out)

    def code_only(src):
        """只保留可执行代码：剥掉注释与 docstring，但**保留**普通字符串字面量。

        为什么这么精细：
          · 注释/docstring 必须剥 —— 否则「注释里先提 A、代码里后提 B」会误判顺序。
          · 但普通字符串不能剥 —— ORT 函数名就是以 `'ReleaseEnv'` 这种字面量出现的，
            全剥掉会把调用名一起消灭，门禁就永远失败。
        判据：三引号字符串 = docstring，直接跳过；单引号/双引号 = 普通字面量，保留。
        """
        import io, tokenize as _tok
        out = []
        try:
            for tk in _tok.generate_tokens(io.StringIO(src).readline):
                if tk.type == _tok.COMMENT:
                    continue
                if tk.type == _tok.STRING and tk.string[:3] in ('"""', "'''"):
                    continue
                out.append(tk.string)
        except Exception:
            return src
        return " ".join(out)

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

    # A. 麦克风不得被永久霸占：onStop 必须能让出
    must("setSuspendedByBackground" in act and "setSuspendedByBackground" in vm,
         "后台让出麦克风",
         "onStop 必须调用 setSuspendedByBackground，否则切到微信后麦克风被独占")

    # A2. 主动停止不得被"后台恢复"偷偷覆盖
    must("if (!active) suspendedByBackground = false" in vm,
         "主动停止清除挂起标记",
         "否则用户关掉变声后，回前台会被自动重启（App 自己做主）")

    # A3. 注入开启后清除挂起标记
    # 【v0.4.12a / P1-E】原来用「setInjectRunning 之后 4000 字符」切片，
    # 但后面新增的仲裁器代码把它撑爆了 → 断言失效（不是代码坏了，是断言脆了）。
    # 改成精确取函数体：从 fun setInjectRunning 到下一个顶层 fun。
    _inj_rest = vm.split("fun setInjectRunning", 1)[-1]
    _inj_cut = _inj_rest.find("\n    fun ")
    _inj_body = _inj_rest if _inj_cut < 0 else _inj_rest[:_inj_cut]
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
    must("excludeMixRule" in read(os.path.join(SRC, "inject/WhaleInjectorService.kt")),
         "注入服务用 excludeMixRule 而非 RULE_EXCLUDE_UID",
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

    # J. 后台行为 —— 【v0.4.11a / P1-D 重写】
    #
    #    历史约束（v0.4.1）：后台必须停引擎+停前台服务，否则录音机撞上麦克风占用。
    #    但它把核心场景作废了：变声就是为了在微信/游戏里说话，而那些场景
    #    必然要求 App 在后台继续工作。
    #
    #    真机证据（2026-11-10 07:54，v0.4.10a）：
    #      AppOps: RECORD_AUDIO: foreground
    #      切后台后 ①read rms=0.00000 → 系统给静音
    #      → 静音门全判"没说话" → 引擎输出 np.zeros → UI 报「5 秒无输出」
    #      → 用户以为模型坏了，实际是录音权限被降级
    #
    #    新策略：后台续跑（保前台服务 = 保录音身份）；
    #            "让出麦克风"由用户主动『停止变声』满足，不再靠 onStop 兜底。
    #    因此这里的不变量方向反转，但**保留'必须能释放'这条底线**。
    act = read(os.path.join(SRC, "RvcComposeActivity.kt"))
    must("setSuspendedByBackground(true)" in act,
         "onStop 仍然通知 ViewModel（生命周期事件不能丢）",
         "丢了 onStop 就没有任何「切后台」的感知点，后续策略无从落地")
    # 底线：用户停止变声时必须真的停服务、真的还麦克风（这条永远不能删）
    vm_stop = vm.split("fun setHalActive", 1)[-1].split("fun canStopVoiceNow", 1)[0]
    must("RvcAudioService.stop(getApplication())" in vm_stop,
         "用户停止变声时停前台服务（让出麦克风的唯一出口）",
         "P1-D 之后 onStop 不再兜底释放，如果这里也漏，"
         "foregroundServiceType=microphone 会让系统一直认为本 App 在录音，"
         "录音机永远撞上『麦克风使用中』")
    must("AppAudioPreview.stop()" in vm_stop,
         "用户停止变声时停引擎",
         "同上：这是麦克风真正被 release 的地方")
    must("切换到后台后仍保持变声" in vmkt or "保持前台服务" in vmkt,
         "切后台保持前台服务（后台续跑）",
         "没有前台服务时 AppOps 只给 foreground 录音权限，"
         "AudioRecord 读到全静音 —— 这一条正是上一版用户报"
         "『开启变声了一直喂喂喂它听不见』的根因")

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

    # G. 量程三层仍在
    # PR-D3D：量程换算只在 C 层 rnnoise_jni.c 做一次；Kotlin 层再缩放会双重缩放爆音。
    rnn_jni = read(os.path.join(AND, "app/src/main/cpp/rnnoise_jni.c"))
    must("RNN_SCALE 32768.0f" in rnn_jni and "32768" not in read(os.path.join(SRC, "RNNoiseDenoiser.kt")),
         "RNNoise 量程换算（单层，C 侧）",
         "契约是 int16 ±32768，喂 float 会放大几百倍；两侧都缩放则双重缩放")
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
    # 【v0.4.13a / P0-05】全项目扫描：任何 .kt 都不得自己拼 "su -c"
    #
    # 为什么必须扫全项目而不是只看 VirtualMicEngine：
    #   P1-E 新写的 readRecordActivity() 在 RvcViewModel 里直接
    #     ProcessBuilder("/system/bin/sh","-c","su -c 'dumpsys audio ...'")
    #   → dumpsys 在 Chaquopy 污染下 CANNOT LINK → stdout 空 →
    #     仲裁器永远看不到录音目标 → 按需注入静默失效。
    #   同一个坑 P0-02 修过一次，新代码又踩第二次，所以必须用 gate 兜住全项目。
    stray_su = []
    for p in kt_files():
        for n, ln in enumerate(read(p).splitlines(), 1):
            s = ln.strip()
            if s.startswith(("//", "*", "/*")):
                continue
            # 只抓「在 shell 字符串里自己拼 su -c」：候选路径列表（"su",）不算
            if re.search(r"su\s+-c", ln):
                stray_su.append("%s:%d" % (os.path.basename(p), n))
    must(not stray_su,
         "全项目没有自拼 su -c（一律走 suExec）",
         "裸 su 继承 LD_LIBRARY_PATH → dumpsys/getprop CANNOT LINK → 静默返回空，"
         "功能看起来是「没生效」而不是「报错」，极难排查"
         + ("；发现 %d 处: %r" % (len(stray_su), stray_su[:3]) if stray_su else ""))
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
    #
    #    【v0.4.10a / P1-C】代际状态迁移到 HelperGen（纯 Kotlin，可被真实执行测试）。
    #    因此这里改为在**两边**联合校验：HelperGen 提供状态机，VirtualMicEngine 必须真的
    #    委托给它，而不是各留一份实现。强度不降低 —— 反而多了一条"不得有第二份实现"。
    hg_gen = read(os.path.join(SRC, "HelperGen.kt"))
    must("owner" in hg_gen and "genSeq" in hg_gen and "fun begin" in hg_gen,
         "helper 生命周期有代际号（generation token）",
         "没有代际号时，旧清理任务的迟到请求无法与新会话区分 → 误杀新 helper"
         "（单测用例 A 已复现：helperAlive=false status=false 误杀=1）")
    must("life.begin" in vme or "life.beginAfterCleanup" in vme,
         "VirtualMicEngine 委托 HelperGen 取号（不得有第二份实现）",
         "各留一份实现的话，测的是 HelperGen、跑的是另一份，测试就没意义了")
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
    # 认领必须走 HelperGen.claim（判断与让位同一临界区），且 claim 内部真的做比较
    must("life.claim(gen)" in vme,
         "cleanupHelper 通过 HelperGen.claim 原子认领",
         "自写 synchronized 判断+置0 容易出现 TOCTOU；claim 把两者放进同一临界区")
    must("gen != owner" in hg_gen,
         "claim 在动手前先校验代际",
         "校验必须在 touch stop / rm status 之前，且必须在同一临界区内原子完成")
    must("isOwner(gen)" in vme,
         "startHelper 有 owner 校验点",
         "startHelper 与 release 来自不同线程；不校验会让已作废的启动继续 fork helper"
         "（两个 helper 抢唯一的 LOOP_BACK 策略槽位）")
    # release 必须"一次原子读取" owner：出现两次即说明存在
    # 「先判断非 0 → 再读一次作为清理目标」的两步窗口（假bug3 就是这么注入的）
    rel = vme.split("fun release(", 1)[-1].split('reason = "release")', 1)[0]
    rel_code = "\n".join(
        ln for ln in rel.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    rel_owner_reads = rel_code.count("currentOwner")
    must("synchronized" in rel_code and rel_owner_reads == 1,
         "release() 一次原子读取 owner",
         "分两步读（先判断非 0、再读代际）中间有窗口：新会话刚建立会被当成清理目标 → 误杀。"
         "实测 currentOwner 在该函数**可执行代码**里被读 %d 次（应=1）" % rel_owner_reads)
    must("fo === sinkStream" in vme,
         "write() 失败处理区分代际",
         "旧线程写失败时无条件置 registered=false 会抹掉新会话的存活标志")

    # M. 【v0.4.5 / P0-03】AppAudioPreview 会话代际 + Python 全局状态互斥
    #    onnx_role.py 的推理状态是模块级全局（_ROLE/_ACC/_OUT…），全文件无任何 Lock。
    #    旧实现的 stop() 置 running=false 就返回，旧 worker 可能正卡在 pyOnnxPush()；
    #    随后的 start() 立刻 pyOnnxCreate() 重建同一份全局 → 无保护并发写。
    ap = read(os.path.join(SRC, "AppAudioPreview.kt"))
    ps = read(os.path.join(SRC, "PreviewSession.kt"))
    must("fun begin(" in ps and "ownerSession" in ps,
         "每次 start 领 session 代际号",
         "没有代际号就无法区分「旧 worker 的迟到动作」与「新会话的正常动作」")
    must("fun endIfOwner" in ps,
         "旧会话收尾必须校验代际",
         "旧 worker 无条件 pyOnnxReset() 会把新会话刚 create 好的状态清空 → 突然静音")
    must("PreviewSession.isOwner(sid)" in ap and "while (running)" not in ap,
         "worker 主循环绑定自己的代际",
         "while(running) 会被新 start 重新置真 → 旧 worker 继续跑 → 两个 worker 抢同一个 AudioRecord")
    must("PreviewSession.endIfOwner(sid)" in ap,
         "worker finally 走代际校验收尾",
         "无条件 reset/清字段会破坏新会话（单测用例 1/3/7 已复现）")
    must("join(" in ap,
         "stop/start 会等待旧 worker 退出",
         "不等待则旧线程还在 push 里，新会话已 create —— 并发窗口敞开")
    must("Looper.getMainLooper()" in ap,
         "主线程不 join（防 ANR）",
         "onDestroy/onCleared 在主线程调 stop()，join 3s 必然 ANR（v15 老毛病）")
    # 精确：必须真的拿它做判断，而不是只声明一个 val。
    # start() 与 stop() 各有一处 —— 两处都必须正确（少一处就有一条路径会 ANR）。
    main_checks = ap.count(
        "val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()")
    must(main_checks >= 2,
         "start/stop 两处都用真实主线程判断决定是否 join",
         "实测只有 %d 处；写成 val onMain = false 或漏掉一处，"
         "主线程就会 join 3s → ANR（v15 老毛病）" % main_checks)
    must("stateLock" in ap,
         "资源字段用独立锁，不与 join 共用监视器",
         "持类监视器 join、而被 join 的线程又要拿同一监视器 = 必然死锁")
    # 线程/句柄泄漏：真机实测残留过 28 个 rvc-app-preview 线程。
    # 只 join 一个 worker 字段、只 stop 一个 recorder 字段都盯不住它们。
    # 注意：必须只统计**可执行代码** —— 这些词在注释里也出现，
    # 单纯 "in ap" 会让假bug（删掉实现只留注释）照样通关。
    def code_only(src):
        return "\n".join(
            ln for ln in src.splitlines()
            if not ln.lstrip().startswith(("//", "*", "/*")))

    ap_code = code_only(ap)
    must("liveWorkers" in ap_code and "liveWorkers.values.toList()" in ap_code,
         "跟踪所有存活 worker（不只字段那一个）",
         "真机实测残留 28 个线程；每次 start 只 join 最后一个，其余永远没人收敛")
    must("holders" in ap_code and "reapAllHolders" in ap_code,
         "按代际登记 AudioRecord 并可整体回收",
         "只清 recorder 字段时，旧 worker 阻塞在它自己的 read() 上永远醒不来 —— "
         "它仍握着麦克风，这正是「麦克风被占用」的加剧因素")
    # 必须分别出现在 start() 与 stop() 两个函数体里（只数总次数会被"都在 start 里"骗过）
    start_body = ap_code.split("fun start(", 1)[-1].split("fun stop(", 1)[0]
    stop_body = ap_code.split("fun stop(", 1)[-1]
    # ---- 【v0.4.6 / P1-A】AutoProbe 必须走诊断门禁 ----
    # AutoProbe 由 onCreate 的裸线程触发，与生产 worker 无任何协调。
    # 裸调 create/push/reset 会重建/清空 _ROLE，正在 push 的生产 worker 立刻静音。
    # 只加 `if (!isRunning())` 不够：检查与执行是两步，中间生产可 begin()+create()。
    probe = read(os.path.join(SRC, "AutoProbe.kt"))
    probe_code = "\n".join(
        ln for ln in probe.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    must("DiagLease" in ps and "acquireDiagLease" in ps,
         "诊断租约接口存在",
         "需要与生产 worker 共用同一把 pyLock 的专用入口")
    lease_body = ps.split("class DiagLease", 1)[-1].split("fun acquireDiagLease", 1)[0]
    lease_code = "\n".join(
        ln for ln in lease_body.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    # 生产启动必须拒绝而不是阻塞（阻塞 = 主线程 ANR）
    # 必须真的把它用作 if 条件并伴随拒绝记录 —— 只出现标识符会被
    # "定义还在、判断被改成 if(false)" 骗过（假bug3 就是这么通关的）
    must("if (PreviewSession.isDiagActive())" in ap
         and "PreviewSession.noteStartRejectedByDiag()" in ap,
         "生产启动在诊断进行时明确拒绝（分支真的生效）",
         "在 start() 里阻塞等 6 秒诊断 = ANR；必须拒绝并给可操作提示")
    must("isDiagActive" in ps,
         "提供诊断活跃状态查询",
         "生产需要在任何 Python 操作之前判断")
    must("reapAllHolders()" in start_body and "reapAllHolders()" in stop_body,
         "start 与 stop 都回收全部 AudioRecord",
         "只数总出现次数会被「两处都在 start 里」骗过；stop 少一处就有一条路径留下卡死线程")
    # 硬上限必须真的参与比较（不是只声明一个常量）
    must("MAX_STALE_WORKERS" in ap_code and "pending > MAX_STALE_WORKERS" in ap_code,
         "残留 worker 硬上限真的参与判定",
         "真机 wchan=fastrpc_wait_for_completion 证明 interrupt() 打断不了 NPU 调用；"
         "写成 if(false) 或只声明常量都不会真正拦截，会无限堆积")
    # 停止信号必须与所有权分离（真机双向实测都踩过）：
    #   · stop() 里 abandon(sid)     → worker 循环退出，但 finally 失去收尾权 → Python 永不 reset
    #   · stop() 里什么信号都不发     → 循环条件 isOwner(sid) 永真 → 引擎永不退出、一直占麦克风
    must("requestStop" in ps and "isStopped" in ps,
         "停止信号与所有权分离",
         "用 abandon 做停止会让 finally 失去 reset 权（ONNX session 泄漏）；"
         "不做停止信号则主循环永不退出（真机实测 utime 持续增长、engineRunning 假真矛盾）")
    must("!PreviewSession.isStopped(sid)" in ap_code,
         "worker 主循环检查停止信号",
         "只查 isOwner(sid) 时 stop() 无法让循环退出")
    must("PreviewSession.requestStop(sid)" in ap_code,
         "stop() 真的发出停止信号",
         "只把本地 session 置 0 不改 ownerSession，循环条件仍为真 → 引擎持续运行")
    # begin() 必须清掉旧的停止信号：否则 stop 之后的下一次 start 会被立刻判定为
    # "已要求停止"，worker 一进循环就退出 —— 用户看到的是「点开启毫无反应」。
    # 【P1-A2】取号逻辑收敛到 beginLocked()（begin 与 beginIfNoDiag 共用），
    # 所以停止信号的清理必须在那里检查 —— 不能因为搬了位置就把这条门禁弱化掉。
    next_body = ps.split("private fun beginLocked(", 1)[-1].split("fun ", 1)[0]
    must("stopRequested = 0" in next_body,
         "取号时清掉旧的停止信号",
         "不清则 stop→start 后新会话秒退，表现为「点开启没反应」（单测用例 12）")
    begin_fn_body = ps.split("fun begin(", 1)[-1].split("fun ", 1)[0]
    must("beginLocked()" in begin_fn_body,
         "begin() 复用统一的取号实现",
         "begin 与 beginIfNoDiag 各写一份取号逻辑必然漂移（一处改了另一处忘）")

    # ---- 【v0.4.7 / P1-A2】生产取号与诊断租约的原子性 ----
    # 时间线 C（已用 CountDownLatch 确定性复现 5/5）：
    #   start() 先在 L148 读 isDiagActive() → 数秒窗口（reap + join(3000) + 上限检查）
    #   → 诊断抢到租约 → begin() 无条件写 ownerSession
    #   → diagActive=true 且 ownerSession!=0，诊断 reset 把生产 _ROLE 清成 None。
    # 修法：查 diagActive 与写 ownerSession 必须在**同一个 gateLock 临界区**内完成。
    must("fun beginIfNoDiag()" in ps,
         "提供原子取号入口 beginIfNoDiag()",
         "两段式（先 isDiagActive 再 begin）之间夹着 join(3000)，"
         "窗口有数秒 —— 诊断完全可以在中间抢到租约")
    beginif_body = ps.split("fun beginIfNoDiag(", 1)[-1].split("fun ", 1)[0]
    beginif_code = "\n".join(
        ln for ln in beginif_body.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    must("synchronized(lock)" in beginif_code and "diagActive" in beginif_code,
         "beginIfNoDiag 在同一把锁内检查 diagActive",
         "检查与写入分开 = 仍是两段式，时间线 C 依旧成立")
    must("return@synchronized null" in beginif_code or "return null" in beginif_code,
         "beginIfNoDiag 在诊断活跃时拒绝并返回 null",
         "拒绝必须是返回值，不能靠调用方另查一次")
    # 生产启动必须真的用这个入口
    must("PreviewSession.beginIfNoDiag()" in ap_code,
         "AppAudioPreview.start 用 beginIfNoDiag 取号",
         "仍用 PreviewSession.begin() 等于放弃 P1-A2 的全部保护")
    # ownerSession 的所有写点都必须在 gateLock 下（不能一半 @Synchronized 一半 gateLock）
    abandon_body = ps.split("fun abandon(", 1)[-1].split("fun ", 1)[0]
    abandon_code = "\n".join(
        ln for ln in abandon_body.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    must("synchronized(lock)" in abandon_code,
         "abandon 的 ownerSession 读写也在同一把锁下",
         "用 @Synchronized（this 监视器）与 beginIfNoDiag 的 gateLock 是两把锁 —— "
         "「判 ownerSession==sid 再清零」就不再原子，可能清掉别人刚写入的新代际")
    # 诊断租约必须带令牌 + 持锁后复核（不能只看一个会过期的布尔值）。
    # 必须检查**令牌真的参与了 py() 的判定**，而不是"字段名还在文件里"——
    # 假bug5 把 diagToken 从判定里摘掉、只留字段名，纯 "in" 检查就被骗过了。
    must("DiagLease internal constructor(private val token: Int)" in ps,
         "诊断租约携带自己的令牌",
         "租约必须是带号的对象，不能是共享布尔值")
    must("diagToken == token" in lease_code,
         "DiagLease.stillValid/close 真的比对了令牌",
         "只留字段名不算：判定若不比对令牌，旧租约的迟到调用就会冒充新租约")
    must("ownerSession != 0" in ps.split("fun acquireDiagLease", 1)[-1],
         "acquireDiagLease 在已有生产会话时拒绝发租约",
         "不拒绝就会出现诊断与生产会话并发")

    # N. 【v0.4.10a / P1-C】注入通道启动的代际生命周期
    #    v0.4.4～v0.4.9a 的真实 bug：startHelper 里
    #        val gen = beginSession()               // ownerGen = gen
    #        cleanupHelper(gen, "前置清场")          // 认领即让位 → ownerGen = 0
    #    后台线程随后 isOwner(gen) 恒 false → 三处 return@Thread 全部命中
    #    → onState 永不回调 → _injectOpening 永不复位 → 开关永久禁用。
    #    真机 vmic_diag.log 里有 8 条 "启动作废：…（gen=1）"。
    hg = read(os.path.join(SRC, "HelperGen.kt"))
    must("object P1_CLifecycleTest" not in hg and "class HelperGen" in hg,
         "代际状态机是可测的独立类（非 Android 依赖）",
         "VirtualMicEngine 是 Android object，JVM 上编不过；"
         "不抽出来就只能测同构模型，真实调用顺序永远覆盖不到 —— "
         "P0-01 就是这么漏掉注入通道 100% 起不来的")
    must("fun beginAfterCleanup" in hg,
         "存在「先清场、后领号」的原子入口",
         "这是注入通道能启动的唯一正确顺序：先 begin 再 cleanup 会把自己的号清掉")
    # 反向核心：beginAfterCleanup 内部必须先 detach+cleanup，最后才 begin
    bac = hg.split("fun beginAfterCleanup", 1)[-1]
    bac_body = "\n".join(
        ln for ln in bac.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    _i_det = bac_body.find("detach()")
    _i_clean = bac_body.find("cleanup(")
    _i_begin = bac_body.find("begin()")
    must(0 <= _i_det < _i_clean < _i_begin,
         "beginAfterCleanup 顺序为 detach -> cleanup -> begin",
         "实测位置 detach@%d cleanup@%d begin@%d；"
         "顺序错则要么把自己的号清掉（注入打不开），"
         "要么在清场期间被 release 误杀新一代" % (_i_det, _i_clean, _i_begin))

    vme_code = _strip_doc(vme)
    # startHelper 绝不能再出现"先 beginSession 再 cleanupHelper(同一 gen)"的写法
    sh = vme_code.split("fun startHelper(", 1)[-1].split("fun installHelper", 1)[0]
    must("beginAfterCleanup" in sh,
         "startHelper 走 beginAfterCleanup（先清场后领号）",
         "直接 beginSession() 后再 cleanup 是 v0.4.9a 的死因")
    seq_bad = re.search(r"beginSession\(\)\s*;?\s*(?:[A-Za-z_]\w*\s*=\s*)?cleanup", sh)
    must(seq_bad is None,
         "startHelper 内没有「先领号再清场」的顺序",
         "该顺序会让 cleanup 的认领语义把刚领到的代际清成 0 → "
         "isOwner(gen) 恒 false → onState 永不回调 → UI 永久建立中"
         + ("；实际匹配到 %r" % (seq_bad.group(0) if seq_bad else "")))
    # 每条退出路径都必须经过终态闸门
    must("finishStart(" in sh,
         "startHelper 的出口统一走 finishStart",
         "三处 return@Thread 若绕过终态回调，UI 的 _injectOpening 就永不复位")
    must(sh.count("finishStart(") == 1,
         "startHelper 只在汇合点调用一次 finishStart",
         "多处调用会让同一请求重复回调；实测 %d 处（应=1）" % sh.count("finishStart("))
    # 三处取消点必须置 cancelled，且不能自己调 onState
    # 只数真实代码行：注释里也写着 "三处 return@Thread"，纯 grep 会数到 5
    ret_thread = [
        ln for ln in sh.splitlines()
        if "return@Thread" in ln
        and not ln.lstrip().startswith(("//", "*", "/*"))
    ]
    must(len(ret_thread) == 3,
         "startHelper 仍有 3 处 owner 作废提前返回",
         "实测 %d 处；删掉说明放弃了 P0-01 的并发保护" % len(ret_thread))
    must(sh.count("cancelled = true") >= 3,
         "每处 owner 作废都标记 cancelled",
         "不标记的话，作废会被 UI 当成「启动失败」显示给用户，"
         "而真实情况是新请求正在正常进行")

    # 终态判定必须复用同一份实现（生产与测试共用，不能各写一份）
    must("fun ticketOutcome" in hg,
         "终态判定在 HelperGen.ticketOutcome（生产与测试共用）",
         "各写一份的话，测试通过也证明不了生产行为")
    must("life.ticketOutcome(" in vme_code or "ticketOutcome(ticket" in vme_code,
         "VirtualMicEngine.finishStart 复用 ticketOutcome",
         "否则 gate 测的是一份、跑的是另一份")
    must("StartOutcome.SUPPRESSED" in vme_code,
         "重复终态被显式抑制",
         "后台线程有多条出口，不去重会让提示语闪两下，"
         "迟到的旧请求还会覆盖新请求的状态")
    must("ERR_SUPERSEDED" in vme_code,
         "被取代的请求使用统一文案",
         "各写各的文案会让用户分不清「启动失败」与「被新请求取代」")

    # ViewModel 侧必须有请求序号闸门
    must("injectReqSeq" in vm and "isLatest" in vm,
         "ViewModel 用请求序号丢弃迟到的旧回调",
         "旧请求晚一步回调会把新请求的「正在建立」覆盖成「创建失败」")
    must("invalidateAll" in vm or "incrementAndGet()" in vm.split("fun setInjectRunning", 1)[-1],
         "关闭通道时作废在途请求",
         "否则关闭瞬间正在跑的建立请求晚一步回调，会把通道重新标成已开启")

    # O. 【v0.4.11a / P1-D】后台续跑 + 假状态清零
    #    历史反复：v0.4.1 为"让出麦克风"在 onStop 里把引擎+注入+前台服务全停掉，
    #    结果核心场景（微信里说话）直接作废。真机证据（2026-11-10 07:54）：
    #      AppOps: RECORD_AUDIO: foreground
    #      切后台后 ①read rms=0.00000 → 系统给静音 → 静音门全判"没说话"
    #      → 引擎输出 np.zeros → UI 报「5 秒无输出」→ 用户以为模型坏了
    vm_bg = vm.split("fun setSuspendedByBackground", 1)[-1].split("fun resumeFromBackground", 1)[0]
    vm_bg_code = "\n".join(
        ln for ln in vm_bg.splitlines()
        if not ln.lstrip().startswith(("//", "*", "/*")))
    must("RvcAudioService.start" in vm_bg_code,
         "切后台时启动/保持前台服务",
         "没有前台服务时 AppOps 只给 foreground 录音权限，"
         "AudioRecord 读到的全是静音 —— 用户在微信里说话对方什么都听不到")
    must("AppAudioPreview.stop()" not in vm_bg_code,
         "切后台不得停引擎",
         "变声的存在意义就是在别的 App 里说话；后台停引擎等于把核心功能作废")
    must("setInjectRunning(false)" not in vm_bg_code,
         "切后台不得关注入通道",
         "同上：注入是给目标 App 供声的通路，后台关掉就没声音了")

    # helper 的轨数必须真的解析，不能拿一个恒为 0 的本地字段糊弄 UI
    must("trackCountReported" in vme,
         "解析 helper 回报的真实注入轨数",
         "Kotlin 侧 tracks 字段从不赋值，恒为 0；"
         "UI 显示「已注册 0 条注入轨」会让用户误判注入没建立")
    must("tracks=(\\\\d+)" in vme or "tracks=(\\d+)" in vme,
         "status 里的 tracks=N 被正则提取",
         "helper 的 status 一直是 READY tracks=%d port=%d，Kotlin 从未解析")
    must("trackCountReported = -1" in vme,
         "helper 释放时轨数失效",
         "不重置会让 UI 沿用上一轮的数字，而实际一条都没有")

    # 后台静音必须与"被占用/无权限"分开报，否则用户会去查错的方向
    ap_code = _strip_doc(ap)
    must("IMPORTANCE_FOREGROUND" in ap_code,
         "输入熔断区分前台/后台",
         "后台被系统静音与前台被占用是两种完全不同的处置方式，"
         "混报会让用户反复检查权限却永远修不好")
    # 光有 IMPORTANCE_FOREGROUND 不够 —— 假bug 只要把结果硬编码成 true 就能骗过。
    # 必须验证 fg 真的**参与分支**：既要有 fg 的真分支，也要有 else 分支。
    must(re.search(r"if\s*\(\s*fg\s*\)", ap_code) is not None
         and re.search(r"if\s*\(\s*fg\s*\)[\s\S]{0,400}?else", ap_code) is not None,
         "前台/后台走不同的提示分支",
         "只算出 fg 却不用它分支（或硬编码 fg=true），"
         "用户切后台时仍会看到『被其他 App 占用』的错误归因")
    must("仅前台" in ap,
         "后台静音给出明确的系统限制说明",
         "文案要直指「系统把录音限制为仅前台」，不能让用户以为模型坏了")

    # P. 【v0.4.12a / P1-E】按需注入仲裁
    #    旧行为：用户一开注入就注册 6 条 mix 并常驻，不管有没有人在录音。
    #    用户诉求：只在目标 App 真正录音时接管，其余时间把麦克风还回去。
    ia = read(os.path.join(SRC, "InjectArbiter.kt"))
    must("object InjectArbiter" in ia,
         "按需注入决策是独立的纯 Kotlin 类",
         "放在 ViewModel 里就只能靠设备验证；抽出来后能在 JVM 上真跑用例")
    must("fun parse(" in ia and "fun replay(" in ia,
         "能解析并重放 RecordActivityMonitor",
         "真机 dumpsys audio 的录音事件是唯一权威的「谁在录」来源（实测含 uid/包名/源/静音）")
    must("fun decide(" in ia,
         "决策与执行分离",
         "决策必须可被 40+ 条用例钉死，否则又是「看代码觉得对」")
    must("uid != selfUid" in ia,
         "自己永不作注入目标",
         "把自己当目标会让自己的采集也被接管 → 读到静音（正是"
         "「喂喂喂它听不见」的机制）。这条是硬底线，任何重构都不能删")
    must("isIgnorable" in ia,
         "输入法/键盘被排除在目标之外",
         "搜狗输入法实测 5 秒一轮录音，若当目标会造成策略被反复重建")
    must("graceMs" in ia,
         "目标停止后有冷却期",
         "微信发完一句话就松手，立刻注销会导致下一句收不到变声")

    must("InjectArbiter.replay(" in vm and "InjectArbiter.decide(" in vm,
         "ViewModel 使用仲裁器决策（不得另写一套）",
         "另写一套等于测的和跑的不是同一份代码")
    # 光有字符串不够 —— 假 bug 只要把 decide 的结果丢掉、另赋一个固定值就能骗过。
    # 必须验证「action 直接来自 decide」这一形态，而不只是两段字符串都存在。
    _arb = vm.split("private suspend fun tickArbiter", 1)[-1]
    _arb_cut = _arb.find("\n    private fun ")
    _arb_body = _arb if _arb_cut < 0 else _arb[:_arb_cut]
    must(re.search(r"val\s+action\s*=\s*InjectArbiter\.decide\(", _arb_body) is not None,
         "tickArbiter 的 action 直接来自 decide（不得覆盖）",
         "先 decide 再把结果换成一个固定值，等于仲裁从未生效")
    must("when (action)" in _arb_body,
         "tickArbiter 真的消费 decide 的返回值",
         "只调用不消费等于没做仲裁")
    must("InjectArbiter.Action.Open ->" in _arb_body
         and "InjectArbiter.Action.Close ->" in _arb_body,
         "Open / Close 两个分支都有实际动作",
         "缺任一分支就会出现「该开不开」或「该关不关」")
    must("startArbiter()" in vm and "stopArbiter()" in vm,
         "仲裁器有明确的启停",
         "没有 stop 的话变声关闭后它仍在后台反复跑 su（每次都可能触发 KSU 授权判定）")
    must("lastActiveMs" in vm,
         "记录最近一次有目标的时间",
         "不记录的话无法实现冷却期，只能在目标一停就立刻注销")
    must("setInjectAuto" in vm,
         "按需注入有用户开关",
         "用户必须能选择「常驻（省事）」还是「按需（不打扰别人）」")

    # Q. 【v0.4.14a / P1-F】默认不得覆盖 MIC(1) 源，兜底路径也不许偷偷放回去
    #
    # 背景（真机取证 11:31:27）：
    #   registerAudioPolicy ... Mix:0..5-Typ:r-Rul:2
    #   6 条 CAPTURE_PRESET mix 里包含 preset=1(MIC)。
    #   MIC 是最主流的一类录音源（微信语音/系统录音机都用它），
    #   默认覆盖它 = 默认接管这些 App 的麦克风数据源，冲突面最大。
    #
    # 查的是「代码里还有没有写死的全开默认值」—— 光靠 UI 标签约束不住，
    # 因为兜底分支（空集合、presetList 空列表）会静默把 MIC 加回去，
    # 用户在界面上根本看不出来。
    vme = read(os.path.join(SRC, "VirtualMicEngine.kt"))
    must('MIC(1,' in vme and "defaultOn: Boolean" in vme,
         "Target 带 defaultOn 开关",
         "没有这个字段就没法区分「默认覆盖」和「可选覆盖」")
    must(re.search(r"MIC\(1,[^)]*false\)", vme) is not None,
         "MIC(1) 默认不覆盖（defaultOn=false）",
         "MIC 同时被微信语音和系统录音机使用，默认覆盖它冲突面最大")
    must('"1,6,7,9,5,10"' not in vme,
         "presetList 没有硬编码全开字面量",
         "空列表兜底成 1,6,7,9,5,10 会把 MIC 静默加回来，UI 上看不出来")

    # 注意：下面几条必须检查「兜底表达式本身」，不能只查名字在不在。
    # 反向验证抓出过真实漏检：只要 "DEFAULT_TARGETS" 这个名字还出现在文件里，
    # 就算把 ifEmpty { DEFAULT_TARGETS } 改成 ifEmpty { Target.entries } 也照样通过
    # —— 那种检查等于没查。

    # presetList 的兜底必须落到 DEFAULT_TARGETS，不能是 Target.entries 全量
    pl = re.search(r"private fun presetList\([^)]*\)[^{]*\{(.*?)\n    \}",
                   vme, re.S)
    pl_body = pl.group(1) if pl else ""
    must("DEFAULT_TARGETS" in pl_body,
         "presetList 空列表兜底用 DEFAULT_TARGETS",
         "presetList 是传给 root helper 的最终 preset 串；"
         "兜底退回全量就等于把 MIC 重新覆盖上，且 UI 完全看不出来")
    must("Target.entries" not in pl_body,
         "presetList 兜底不得退回 Target.entries（全量）",
         "Target.entries 含 MIC(1)；用户清空勾选时会被静默加回来")

    # RvcViewModel 的空集合兜底必须落到 FALLBACK_TARGETS，不能是 Target.entries
    #
    # 必须锚定到「注入目标」那一行。整个文件里有多个 ifEmpty（soc/uid 等），
    # 取第一个会拿到 RoleManager.effectiveSoc().ifEmpty { null } —— 检查错对象，
    # 于是真正的兜底改了也不会报（反向验证抓出过这个假通过）。
    fb = re.search(r"_injectTargets\.value\.ifEmpty\s*\{([^}]*)\}", vm)
    fb_body = fb.group(1) if fb else ""
    must(bool(fb_body),
         "注入目标集合存在 ifEmpty 兜底分支",
         "找不到 _injectTargets.value.ifEmpty 说明兜底逻辑被挪走或改名，"
         "本项检查失锚，需要同步更新 gate")
    must("FALLBACK_TARGETS" in fb_body,
         "注入目标的空集合兜底用 FALLBACK_TARGETS",
         "ifEmpty 退回全量会在用户清空勾选时把 MIC 重新覆盖上")
    must("Target.entries" not in fb_body,
         "注入目标兜底不得退回 Target.entries（全量）",
         "Target.entries 含 MIC(1)；用户清空勾选时会被静默加回来")
    must("ALL_TARGETS" not in vm,
         "不存在「全量兜底」的诱惑性常量",
         "留着 ALL_TARGETS 会让后续改动很容易又退回全开")

    # FALLBACK_TARGETS 必须真的等于 DEFAULT_TARGETS，而不是各自维护一份
    must(re.search(r"FALLBACK_TARGETS[^=]*=\s*\n?\s*VirtualMicEngine\.DEFAULT_TARGETS", vm)
         is not None,
         "FALLBACK_TARGETS 直接引用 DEFAULT_TARGETS",
         "两处各写一份集合，改一处漏一处就会不一致")

    # P. 【v0.4.13a / P0-04】init 块不得引用「声明在它之后」的属性
    #
    # 真机事故（v0.4.12a 打开即闪退）：
    #   Kotlin 的 init 块按**声明顺序**执行。init 在第 68 行调了
    #   restoreInjectAuto()，而它写的 `_injectAuto` 声明在第 1202 行 ——
    #   init 执行时字段仍是 null，`.value =` 直接 NPE，进程启动就崩。
    #
    #   编译期完全不报（非空类型、字段尚未赋值是运行时的事），
    #   只有真机冷启动才暴露。所以必须静态拦住：
    #   init 块（含它直接调用的同类私有函数）能碰到的属性，
    #   声明行号必须早于 init 块本身。
    for p in kt_files():
        src = read(p)
        lines = src.splitlines()
        base = os.path.basename(p)
        # 收集类体内声明的属性：名字 -> 声明行号（1-based）
        prop_line = {}
        for i, ln in enumerate(lines, 1):
            m = re.match(
                r"\s*(?:@\w+\s+)?(?:private\s+|internal\s+|protected\s+|public\s+)*"
                r"(?:val|var)\s+([A-Za-z_]\w*)\s*[:=]", ln)
            if m:
                prop_line.setdefault(m.group(1), i)
        if not prop_line:
            continue
        # 函数名 -> (起始行, 结束行)，只做同类内的一层展开
        fn_span = {}
        for i, ln in enumerate(lines, 1):
            m = re.match(r"\s*(?:@\w+\s+)?(?:private\s+|internal\s+|protected\s+)*"
                         r"fun\s+([A-Za-z_]\w*)\s*\(", ln)
            if m:
                fn_span.setdefault(m.group(1), [i, i])
        fn_names = list(fn_span.keys())
        for i, ln in enumerate(lines, 1):
            for name in fn_names:
                if re.search(r"\b%s\s*\(" % re.escape(name), ln):
                    fn_span[name][1] = max(fn_span[name][1], i)
        for i, ln in enumerate(lines, 1):
            if not re.match(r"\s*init\s*\{", ln):
                continue
            # init 块文本（到块结束：简单按缩进 + 大括号配平）
            depth = ln.count("{") - ln.count("}")
            j = i  # 0-based 下一行
            body = [ln]
            while depth > 0 and j < len(lines):
                body.append(lines[j])
                depth += lines[j].count("{") - lines[j].count("}")
                j += 1
            text = "\n".join(body)
            # 一层展开：把 init 里直接调用的私有函数体也算进来
            for name in fn_names:
                if re.search(r"\b%s\s*\(" % re.escape(name), text):
                    a, b = fn_span[name]
                    if a > i:  # 只看声明在 init 之后的函数，避免越界
                        text += "\n" + "\n".join(lines[a - 1:min(b + 1, len(lines))])
            touched = set(re.findall(r"\b_[A-Za-z]\w*\b", text))
            late = sorted(
                (prop_line[n], n) for n in touched
                if n in prop_line and prop_line[n] > i)
            must(not late,
                 "%s init 块不引用后声明的属性" % base,
                 "Kotlin 按声明顺序初始化：init(第 %d 行) 用到 %s（声明在第 %s 行）"
                 "→ 该字段此刻仍是 null，写 .value 必然 NPE，表现为「打开即闪退」。"
                 "修法：把 init 块移到类尾" % (
                     i, late[0][1] if late else "", late[0][0] if late else ""))

    if fails:
        raise Fail("L3 (%d 项)" % len(fails))
    print("\n  L3 全部通过")


def _has(s, pattern):
    return re.search(pattern, s) is not None


# ------------------------------------------------- L3.5 生命周期真实执行测试
def l35_lifecycle():
    """【v0.4.10a / P1-C】用 kotlinc 编一段 driver，跑真实的 HelperGen。

    为什么必须真的跑一遍而不只是静态匹配：
      P0-01 的教训 —— 静态检查看到 "beginSession" "isOwner" 全都在，
      测试也全绿，但**真实调用顺序**是错的（begin 之后立刻 cleanup
      把自己的号清掉），结果注入通道 100% 起不来。
      这类错误只有"把生产类真跑起来"才能发现。
    """
    head("L3.5 helper 生命周期真实执行")
    fails = []

    # gradle 自带的 kotlinc 组件（与项目 Kotlin 2.0.21 一致，不额外下载）
    gd = os.environ.get("GATE_GRADLE_LIB", "")
    if not gd or not os.path.isdir(gd):
        print("  %s跳过 kotlinc 真实执行（未设 GATE_GRADLE_LIB 或目录不存在，非致命）；UI 静态检查照常跑%s" % (YELLOW, RESET))
    else:
        cp = ":".join(os.path.join(gd, j) for j in (
            "kotlin-compiler-embeddable-2.0.21.jar",
            "kotlin-stdlib-2.0.21.jar",
            "kotlin-reflect-2.0.21.jar",
            "kotlin-script-runtime-2.0.21.jar",
            "kotlin-daemon-embeddable-2.0.21.jar",
            "trove4j-1.0.20200330.jar",
            "kotlinx-coroutines-core-jvm-1.6.4.jar",
            "annotations-24.0.1.jar",
        ))
        stdlib = ":".join(os.path.join(gd, j) for j in
                          ("kotlin-stdlib-2.0.21.jar", "annotations-24.0.1.jar"))
        work = "/tmp/p1c_gate"
        sh("rm -rf %s && mkdir -p %s" % (work, work))
        out_jar = os.path.join(work, "hg.jar")

        env = ("export JAVA_HOME=%s; export PATH=$JAVA_HOME/bin:$PATH; " % os.environ["JAVA_HOME"]
               if os.environ.get("JAVA_HOME") else "")
        rc, out = sh(env + "java -Xmx768m -cp '%s' "
                           "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib "
                           "-classpath '%s' -d '%s' '%s' '%s' '%s'" % (
                               cp, stdlib, out_jar,
                               os.path.join(SRC, "HelperGen.kt"),
                               os.path.join(SRC, "RootHelperScripts.kt"),
                               os.path.join(REPO, "tools", "P1_CLifecycleTest.kt")),
                     timeout=600)
        if rc != 0:
            fails.append("HelperGen + P1_CLifecycleTest 编译失败: %s" % out.strip()[-400:])
        else:
            ok("HelperGen + 测试编译通过")
            rc2, out2 = sh(env + "java -cp '%s:%s' com.rvc.app.P1_CLifecycleTest"
                           % (out_jar, stdlib), timeout=600)
            if "RESULT=P1_C_PASS" in out2:
                n = out2.count("  PASS  ")
                ok("生命周期真实执行 %d 项全过" % n)
            else:
                fails.append("生命周期测试失败:\n%s" % out2.strip()[-1200:])

        # ---- P1-E 按需注入仲裁（同一把 kotlinc，独立产物）----
        ia_jar = os.path.join(work, "ia.jar")
        rc3, out3 = sh(env + "java -Xmx768m -cp '%s' "
                             "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib "
                             "-classpath '%s' -d '%s' '%s' '%s'" % (
                                 cp, stdlib, ia_jar,
                                 os.path.join(SRC, "InjectArbiter.kt"),
                                 os.path.join(REPO, "tools", "P1_E_ArbiterTest.kt")),
                       timeout=600)
        if rc3 != 0:
            fails.append("InjectArbiter + P1_E_ArbiterTest 编译失败: %s" % out3.strip()[-400:])
        else:
            ok("InjectArbiter + 测试编译通过")
            rc4, out4 = sh(env + "java -cp '%s:%s' com.rvc.app.P1_E_ArbiterTest"
                           % (ia_jar, stdlib), timeout=600)
            if "RESULT=P1_E_PASS" in out4:
                n = out4.count("  PASS  ")
                ok("按需注入仲裁真实执行 %d 项全过" % n)
            else:
                fails.append("按需注入仲裁测试失败:\n%s" % out4.strip()[-1200:])

    # ---- Compose 原生 1:1 UI：防已踩过的 UI 回归 ----
    # 这不是审美断言，而是两个已出现过的功能性故障：
    #   ① LazyRow item 横轴无限约束 + fillMaxWidth(fraction) 会真机崩溃；
    #   ② “恢复预设”只改 UI 局部状态，底层引擎参数未恢复。
    model_ui = read(os.path.join(SRC, "GlassModelScreen.kt"))
    # 网页 `.mc` 同时有 78% 宽、4:5 和 max-height:330 三个约束；窄屏可直接
    # 用 cardWidth，宽屏会由 cardHeight 回推 bounded 宽度。两种显式受限写法
    # 都是有效复刻，不能再因只接受旧变量名把正确的 4:5 修复挡在 Gate 外。
    has_legacy_width = "val cardWidth = maxWidth * 0.78f" in model_ui and \
        ".width(cardWidth)" in model_ui
    # 允许紧凑化时降低 4:5 卡片上限（仍必须保留受限父容器的 78% 计算），
    # 但不能放宽到任意宽度而丢失窄屏测量防线。
    has_bounded_width = "val baseCardWidth = maxWidth * 0.78f" in model_ui and \
        re.search(r"val cardWidth = minOf\(baseCardWidth, (?:1[2-9][0-9]|2[0-6][0-9])\.dp\)", model_ui) is not None and \
        ".width(cardWidth)" in model_ui
    if not (has_legacy_width or has_bounded_width):
        fails.append("GlassModelScreen: 轮播卡未在受限父容器计算明确 78% 宽度")
    elif ".fillMaxWidth(0.78f)" in model_ui:
        fails.append("GlassModelScreen: LazyRow 内仍存在 fillMaxWidth(0.78f) 无限约束风险")
    else:
        ok("模型轮播使用受限容器的明确 78% 卡片宽度")

    restore_anchor = model_ui.split('Text("恢复预设"', 1)
    restore_body = restore_anchor[1].split('})', 1)[0] if len(restore_anchor) > 1 else ""
    if not all(x in restore_body for x in (
        "vm.setDebugKey", "vm.setDebugRms", "vm.setDebugIdx", "vm.setDebugProt")):
        fails.append("GlassModelScreen: 恢复预设未完整写回四项真实引擎参数")
    else:
        ok("模型恢复预设完整写回四项真实引擎参数")

    if "VoiceProfileDialog(" not in model_ui or "PresetStore.saveAuto" not in model_ui or \
            "showProfile = true" not in model_ui:
        fails.append("GlassModelScreen: 按我的声音调校未直连真实录音分析与预设保存")
    else:
        ok("模型页按我的声音调校直连真实录音分析与预设保存")

    shell_ui = read(os.path.join(SRC, "GlassAppShell.kt"))
    settings_ui = read(os.path.join(SRC, "GlassSettingsScreen.kt"))
    if "vm.glassReduceMotion.collectAsStateWithLifecycle()" not in shell_ui or \
            "vm.setGlassReduceMotion" not in settings_ui:
        fails.append("玻璃 UI: 减弱动效未通过 ViewModel StateFlow 实时生效")
    else:
        ok("减弱动效通过 ViewModel StateFlow 实时生效")

    widgets_ui = read(os.path.join(SRC, "GlassWidgets.kt"))
    if "if (reduceMotion)" not in widgets_ui or "staticBlob" not in widgets_ui or \
            "tween(if (reduceMotion)" in widgets_ui:
        fails.append("玻璃 UI: 减弱动效仍以高频无限动画模拟静止，存在耗电回归")
    else:
        ok("减弱动效使用静态极光，不保留高频无限动画")

    if "androidx.compose.runtime.LaunchedEffect(running)" not in widgets_ui or \
            "bi = FloatArray(N + 2)" not in widgets_ui:
        fails.append("玻璃 UI: 引擎停止后 WaveCanvas 仍可能保留逐帧循环")
    else:
        ok("引擎停止后 WaveCanvas 取消逐帧循环并归零")

    # 原型壳替代旧总线页后仍必须接起全局真实状态源；否则 UI 虽能编译，
    # 但 root/吞吐/RMS 永远停在初始值，属于“假真实数据”。
    if "vm.refreshGuard()" not in shell_ui or "vm.startInjectStats()" not in shell_ui or \
            "vm.stopInjectStats()" not in shell_ui:
        fails.append("GlassAppShell: 未托管 root 守卫与实时统计生命周期")
    else:
        ok("原生壳托管 root 守卫与实时统计生命周期")

    rack_ui = read(os.path.join(SRC, "GlassRackScreen.kt"))
    vmic_ui = read(os.path.join(SRC, "GlassVmicScreen.kt"))
    if "enabled: Boolean = true" not in rack_ui or \
            ".clickable(enabled = enabled)" not in rack_ui or \
            "GlassSwitch(on = false, enabled = false" not in vmic_ui:
        fails.append("玻璃 UI: 禁用状态的开关仍可能可点但没有实际动作")
    else:
        ok("禁用状态的开关不可点击，不保留空动作")

    bus_ui = read(os.path.join(SRC, "GlassBusScreen.kt"))
    settings_ui = read(os.path.join(SRC, "GlassSettingsScreen.kt"))
    vm_ui = read(os.path.join(SRC, "RvcViewModel.kt"))
    if "inferenceBlockMs" not in bus_ui or "inferenceBlockMs" not in settings_ui or \
            "_inferenceBlockMs.value = AppAudioPreview.lastBlockMs" not in vm_ui:
        fails.append("玻璃 UI: 推理耗时未统一连接真实实时状态流")
    elif 'FlowNode("〜", "变声", "0.22s"' in bus_ui:
        fails.append("GlassBusScreen: 变声节点仍写死 0.22s")
    else:
        ok("总线/设置推理耗时统一使用真实实时状态流")

    # ---- RVC Mobile.html 五页原型 → Compose 真操作映射 ----
    # 防止视觉重构时悄悄把页面退回“只有样子”的 demo。这里检查的是关键
    # 控件确实抵达既有业务入口，而非只检查文字是否存在。
    screens = {
        "GlassBusScreen.kt": ("GlassBusScreen", "vm.setHalActive", "vm.inputLevel", "vm.outputLevel"),
        "GlassModelScreen.kt": ("GlassModelScreen", "vm.setCurrentRole", "vm.setDebugKey", "VoiceProfileDialog"),
        "GlassRackScreen.kt": ("GlassRackScreen", "vm.setRackEnabled", "vm.setHighpassHz", "vm.setEqGain", "vm.setCompRatio"),
        "GlassVmicScreen.kt": ("GlassVmicScreen", "vm.setInjectTargets", "vm.setInjectRunning", "vm.selfTestInject"),
        "GlassSettingsScreen.kt": ("GlassSettingsScreen", "vm::setGlassSkin", "vm.setGlassThemeMode", "vm.setGlassReduceMotion"),
    }
    ui_missing = []
    for fn, required in screens.items():
        body = read(os.path.join(SRC, fn))
        absent = [token for token in required if token not in body]
        if absent:
            ui_missing.append("%s 缺 %s" % (fn, ", ".join(absent)))
    shell_required = ("GlassBusScreen", "GlassModelScreen", "GlassRackScreen",
                      "GlassVmicScreen", "GlassSettingsScreen")
    absent_shell = [token for token in shell_required if token not in shell_ui]
    if ui_missing or absent_shell:
        fails.append("原生五页真实交互映射不完整: %s%s" % (
            "; ".join(ui_missing),
            ("; GlassAppShell 缺 " + ", ".join(absent_shell)) if absent_shell else "",
        ))
    else:
        ok("原生五页关键控件均连接真实 ViewModel/引擎入口")

    # v61 真机曾因 "%.{}f" 被 Java Formatter 解成非法 precision=123 而
    # 模型页崩溃。动态精度必须以 "%.") + dec + "f" 的合法形式构造。
    all_kt = "\n".join(read(p) for p in kt_files())
    if "%.{}f" in all_kt or '"%.{"' in all_kt:
        fails.append("Kotlin 存在非法动态格式串 %.{}f（会触发 IllegalFormatPrecisionException）")
    elif '"%." + dec + "f"' not in model_ui or '"%." + dec + "f"' not in rack_ui:
        fails.append("Glass 滑块未使用已验证的合法动态精度格式串")
    else:
        ok("Glass 动态精度格式串合法，防止 IllegalFormatPrecisionException")

    if "?: 1300" in settings_ui:
        fails.append("GlassSettingsScreen: 延迟读值异常时伪造 1.3s，不符合真实数据")
    else:
        ok("设置延迟无真实读值时显示 —，不伪造 1.3s")

    for f in fails:
        bad(f)
    if fails:
        raise Fail("L3.5 生命周期")
    print("\n  L3.5 全部通过")


# ---------------------------------------------------------------- L4 编译
def l4_build():
    head("L4 编译")
    env = ("export JAVA_HOME=%s; export PATH=$JAVA_HOME/bin:$PATH; " % os.environ["JAVA_HOME"]
           if os.environ.get("JAVA_HOME") else "")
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
    env = ("export JAVA_HOME=%s; export PATH=$JAVA_HOME/bin:$PATH; " % os.environ["JAVA_HOME"]
           if os.environ.get("JAVA_HOME") else "")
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
        l35_lifecycle()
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
