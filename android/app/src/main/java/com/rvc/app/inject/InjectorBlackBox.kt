/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.inject

/**
 * 注入进程黑匣子（App 进程内、纯 JVM，可单测）。
 *
 * 背景：a1fe6ef 真机遥测里注入进程退成 `unbound` 后，第 6 节只剩「未连接或暂无记录」——
 * shell 日志环在注入进程内存里，进程一死就全丢；断连详情 / 死亡诊断只写 logcat，不进遥测。
 *
 * 本类在 App 侧镜像：
 *  - [mirrorShell]：连接期间后台线程每 [SYNC_INTERVAL_MS] 增量拉取的 shell 日志（保留最后 [shellCapacity] 行）；
 *  - [event]：拉起路由 / 进程 uid / shell 麦启动结果 / 断连 / 死亡诊断 / shellmain.log 尾部等关键事件；
 *  - [noteDeath]：最近一次死因。
 * 遥测第 6 节无论是否连着都输出 [formatMarkdown]，断连后仍能看到最后 30 行真实日志与死因。
 *
 * 只在控制线程 / 后台线程 / 采集线程的会话切换点调用（非逐块路径）；锁内只做 ArrayDeque 增删。
 */
internal class InjectorBlackBox(
    private val shellCapacity: Int = 200,
    private val eventCapacity: Int = 60,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val shell = ArrayDeque<String>()
    private val events = ArrayDeque<String>()
    private var lastDeath: String? = null
    private var lastShellMic: String? = null
    private var lastLaunch: String? = null
    private val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)

    private fun stamp(): String = fmt.format(java.util.Date(clock()))

    fun mirrorShell(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            for (l in lines) {
                shell.addLast(l)
                while (shell.size > shellCapacity) shell.removeFirst()
            }
        }
    }

    fun event(msg: String) {
        val line = stamp() + " " + msg
        synchronized(lock) {
            events.addLast(line)
            while (events.size > eventCapacity) events.removeFirst()
        }
    }

    fun noteLaunch(msg: String) {
        synchronized(lock) { lastLaunch = stamp() + " " + msg }
        event(msg)
    }

    fun noteShellMic(msg: String) {
        synchronized(lock) { lastShellMic = stamp() + " " + msg }
        event(msg)
    }

    fun noteDeath(msg: String) {
        synchronized(lock) { lastDeath = stamp() + " " + msg }
        event(msg)
    }

    fun shellTail(n: Int): List<String> = synchronized(lock) { shell.toList().takeLast(n) }

    fun lastDeath(): String? = synchronized(lock) { lastDeath }

    /** 遥测第 6 节的黑匣子小节：始终输出，绝不出现空白黑盒。 */
    fun formatMarkdown(tailLines: Int = TAIL_LINES): String = synchronized(lock) {
        buildString {
            append("- 黑匣子·拉起路径: ").append(lastLaunch ?: "（本次 App 运行尚未拉起注入进程）").append('\n')
            append("- 黑匣子·最近 shell 麦: ").append(lastShellMic ?: "（尚未请求 shell 并发麦）").append('\n')
            append("- 黑匣子·最近死因: ").append(lastDeath ?: "（无异常断连）").append('\n')
            val tail = shell.toList().takeLast(tailLines)
            append("- 黑匣子·断连前最后 ").append(tail.size).append(" 行 shell 日志:\n")
            append("```text\n")
            if (tail.isEmpty()) append("（注入进程从未连上，或连上后尚未产生日志）\n") else tail.forEach { append(it).append('\n') }
            append("```\n")
            append("- 黑匣子·关键事件（最近 ").append(events.size).append(" 条）:\n")
            append("```text\n")
            if (events.isEmpty()) append("（无）\n") else events.forEach { append(it).append('\n') }
            append("```\n")
        }
    }

    companion object {
        const val TAIL_LINES = 30
        const val SYNC_INTERVAL_MS = 2_000L
        val shared = InjectorBlackBox()
    }
}
