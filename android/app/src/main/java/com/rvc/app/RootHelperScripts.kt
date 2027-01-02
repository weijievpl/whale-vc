/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * Root 注入通道交给 `su` 跑的清场脚本，和启动注入进程之前先读进去的环境变量（纯 JVM）。
 * 单测用真的 `sh` 跑这些脚本，`proc` 换成一个造出来的目录。
 */
internal object RootHelperScripts {

    /** 单引号里什么都不展开；值里自己带的单引号拆出来写。 */
    fun quoted(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    // ---------------------------------------------------------------- 找进程

    /**
     * 挨个看进程，是注入进程就做一次 [hit]：名字（comm）是 main，命令行里又有 VmicInject，两样都对才算，
     * 跑脚本的 shell 自己名字是 sh，不会被算进去。
     *
     * 名字用 shell 自带的 read 读。以前每个进程都起一次 `cat`，小米 15 Pro 上 1,020 个进程看一遍要 10.1 秒，
     * 换成 read 是 0.23 秒（T-231 实机）；只有名字对上的那几个才用 tr 看命令行。
     * 进程随时会退出，读不到就看下一个；要先关掉错误输出再打开文件，不然「打不开」那一句还是会漏出来。
     */
    private fun scan(name: String, hit: String, proc: String): String =
        "$name() { for p in $proc/[0-9]*; do " +
            "read -r nm 2>/dev/null < \"\$p/comm\" || continue; " +
            "[ \"\$nm\" = main ] || continue; " +
            "c=\$(tr '\\0' ' ' 2>/dev/null < \"\$p/cmdline\"); " +
            "case \"\$c\" in *VmicInject*) $hit;; esac; done; return 1; }; "

    /** `alive`：还有没有注入进程。 */
    fun alive(proc: String = PROC): String = scan("alive", "return 0", proc)

    /** `force`：有几个强杀几个。 */
    fun force(proc: String = PROC): String = scan("force", "kill -9 \"\${p##*/}\" 2>/dev/null", proc)

    /** 失败诊断用：每个还活着的注入进程报一行。 */
    fun report(proc: String = PROC): String = scan("report", "echo \"alive \${p##*/}\"", proc) + "report; "

    // ---------------------------------------------------------------- 清场

    /**
     * 启动之前：请上一次留下的注入进程自己退，退不掉才强杀，然后删掉它留下的状态和日志。
     * 本来就没有残留时不等，直接往下走。[bootLog] 也在这里删：留着的话，很久以前的一句 `Killed` 会一直混在新的失败原因里。
     */
    fun setup(dir: String, status: String, log: String, bootLog: String, proc: String = PROC): String {
        val stop = quoted("$dir/stop")
        return alive(proc) + force(proc) +
            "touch $stop 2>/dev/null; " +
            "if alive; then " +
            "for i in 1 2 3 4 5 6 7 8; do alive || break; sleep 0.2; done; " +
            forceIfStillThere() + "fi; " +
            "rm -f ${quoted(status)} ${quoted(log)} ${quoted(bootLog)} $stop; " +
            "for i in 1 2 3 4 5 6; do [ -e $stop ] || break; rm -f $stop; sleep 0.12; done; " +
            "rm -f $stop"
    }

    /**
     * 关闭通道：先撤销还没用掉的启动许可（[revoke]），再请注入进程自己退，退不掉才强杀。
     * 音频策略随进程一起释放，所以要看着它真的没了。最后一定要删掉 stop，不然下一次启动起来就退。
     */
    fun teardown(dir: String, revoke: String, stopOwn: String, proc: String = PROC): String {
        val stop = quoted("$dir/stop")
        return alive(proc) + force(proc) + revoke +
            "touch $stop 2>/dev/null; " +
            "for i in 1 2 3 4 5 6 7 8 9 10 11 12; do alive || break; sleep 0.25; done; " +
            stopOwn + forceIfStillThere() +
            "rm -f $stop ${quoted("$dir/inject.fifo")} 2>/dev/null; " +
            "for i in 1 2 3 4 5 6; do [ -e $stop ] || exit 0; rm -f $stop; sleep 0.12; done; " +
            "rm -f $stop"
    }

    private fun forceIfStillThere(): String =
        "if alive; then force; sleep 0.5; for i in 1 2 3 4 5 6; do alive || break; sleep 0.2; done; fi; "

    // ---------------------------------------------------------------- 环境变量

    /** `su` 起的 shell 里没有这些；少了 BOOTCLASSPATH，app_process 连系统自己的类都找不到。 */
    val ENV_NAMES: List<String> = listOf(
        "ANDROID_ROOT", "ANDROID_ASSETS", "ANDROID_DATA", "ANDROID_STORAGE",
        "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        "EXTERNAL_STORAGE", "ASEC_MOUNTPOINT",
        "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH",
    )

    /** [text] 是写进 env.sh 的内容；[borrowed] 是这台手机没给、只好用安装包里旧值的那几项。 */
    class HelperEnv(val text: String, val own: Int, val borrowed: List<String>) {
        fun describe(): String = "取自本机 $own 项" + if (borrowed.isEmpty()) "" else "，旧值补 ${borrowed.joinToString("、")}"
    }

    /**
     * 照这台手机此刻的环境变量写 env.sh。应用进程的环境是系统给的，类路径一定和当前系统对得上。
     *
     * 以前直接用安装包里那一份，里面是旧系统的 BOOTCLASSPATH；Android 17 换过一批 jar，照旧的找就是
     * `NoClassDefFoundError: Class not found using the boot class loader`，注入进程一起来就被杀。
     * 现在只有 [device] 给不出来的那几项，才从 [asset]（安装包里那一份）补。
     */
    fun env(device: (String) -> String?, asset: String): HelperEnv {
        val old = asset.lineSequence()
            .map { it.trim().removePrefix("export ") }
            .filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val borrowed = ArrayList<String>()
        var own = 0
        val text = StringBuilder()
        for (name in ENV_NAMES) {
            val mine = device(name)?.takeIf { it.isNotBlank() }
            val value = mine ?: old[name]?.takeIf { it.isNotBlank() } ?: continue
            if (mine != null) own++ else borrowed += name
            text.append("export ").append(name).append('=').append(quoted(value)).append('\n')
        }
        return HelperEnv(text.toString(), own, borrowed)
    }

    private const val PROC = "/proc"
}
