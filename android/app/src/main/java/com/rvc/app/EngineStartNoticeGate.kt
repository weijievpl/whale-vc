/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 一键变声启动期的提示分流（纯 JVM，可单测；第一波 1b）。
 *
 * 旧流程每次启动都会连弹约 6 条全局提示（加载引擎、角色就绪、机架就绪、管线已启动……），
 * 每条都重新计时，正好盖住用户最想看的延迟数据。现在：
 *  - 启动期（[begin] 起，到三线程管线就绪或 [windowMs] 超时为止）里的信息 / 成功类进度
 *    只写首页 Hero 的状态行（[Route.INLINE]），不弹全局提示；
 *  - 警告 / 失败类（例如机架引擎创建失败、诊断占用音频资源）任何时候都照常弹（[Route.TOAST]）；
 *  - 启动期结束后的运行期事件（输入设备变化、全零熔断、自激降音量……）一律照常弹。
 *
 * onStatus 可能来自音频工作线程：这里只读写一个 @Volatile 字段，无锁、无分配，绝不在那里争锁。
 */
class EngineStartNoticeGate(private val windowMs: Long = STARTUP_WINDOW_MS) {
    enum class Route { INLINE, TOAST }

    @Volatile private var startedAtMs: Long = IDLE

    fun begin(nowMs: Long) {
        startedAtMs = nowMs
    }

    fun end() {
        startedAtMs = IDLE
    }

    fun isStarting(nowMs: Long): Boolean {
        val since = startedAtMs
        return since != IDLE && nowMs - since in 0..windowMs
    }

    fun route(message: String, nowMs: Long): Route {
        if (!isStarting(nowMs)) return Route.TOAST
        val tone = NoticePolicy.classify(message)
        if (tone == NoticeTone.WARN || tone == NoticeTone.ERROR) return Route.TOAST
        if (PIPELINE_READY_MARKER in message) end()
        return Route.INLINE
    }

    companion object {
        const val IDLE = Long.MIN_VALUE
        /** 正常启动 1～5 秒；超时后即便没等到就绪标记也恢复正常弹提示，绝不长期吞掉运行期事件。 */
        const val STARTUP_WINDOW_MS = 15_000L
        /** AppAudioPreview 三线程管线真正跑起来时的最后一条启动进度。 */
        const val PIPELINE_READY_MARKER = "三线程原生音频管线已启动"
        const val STARTING_TEXT = "正在启动变声引擎…"
    }
}
