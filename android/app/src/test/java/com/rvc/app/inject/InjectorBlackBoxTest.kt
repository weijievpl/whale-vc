package com.rvc.app.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 注入进程黑匣子：unbound 之后遥测第 6 节仍有最后 30 行日志与死因，绝不出现空白黑盒。 */
class InjectorBlackBoxTest {
    private fun box(shellCap: Int = 200, eventCap: Int = 60) = InjectorBlackBox(shellCap, eventCap, clock = { 0L })

    @Test fun shellMirrorKeepsOnlyNewestLinesWithinCapacity() {
        val b = box(shellCap = 5)
        b.mirrorShell((1..12).map { "L$it" })
        assertEquals(listOf("L8", "L9", "L10", "L11", "L12"), b.shellTail(100))
        assertEquals(listOf("L11", "L12"), b.shellTail(2))
    }

    @Test fun eventsAreBoundedAndTimestamped() {
        val b = box(eventCap = 3)
        repeat(7) { b.event("e$it") }
        val md = b.formatMarkdown()
        assertFalse(md.contains(" e3\n"))
        assertTrue(md.contains(" e4\n") && md.contains(" e6\n"))
        assertTrue(md.contains("关键事件（最近 3 条）"))
    }

    @Test fun formatPrintsLastThirtyShellLinesAndDeathCauseAfterUnbound() {
        val b = box()
        b.mirrorShell((1..80).map { "shell-$it" })
        b.noteDeath("注入服务断开详情：pid=8726 非 App 主动结束")
        val md = b.formatMarkdown()
        assertTrue(md.contains("断连前最后 30 行 shell 日志"))
        assertTrue(md.contains("shell-51\n") && md.contains("shell-80\n"))
        assertFalse(md.contains("shell-50\n"))
        assertTrue(md.contains("最近死因: ") && md.contains("pid=8726 非 App 主动结束"))
        assertEquals("pid=8726", Regex("pid=\\d+").find(b.lastDeath()!!)!!.value)
    }

    @Test fun emptyBoxStillExplainsEveryFieldInsteadOfBlackHole() {
        val md = box().formatMarkdown()
        assertFalse(md.contains("未连接或暂无记录"))
        assertTrue(md.contains("尚未拉起注入进程"))
        assertTrue(md.contains("尚未请求 shell 并发麦"))
        assertTrue(md.contains("无异常断连"))
        assertTrue(md.contains("注入进程从未连上"))
    }

    @Test fun launchAndShellMicSnapshotsKeepLatestAndAlsoLogEvents() {
        val b = box()
        b.noteLaunch("Shizuku 服务端 uid=0 → 路由 SELF_LAUNCH")
        b.noteShellMic("startShellMic → 失败 error=a")
        b.noteShellMic("startShellMic → 成功 token=7")
        val md = b.formatMarkdown()
        assertTrue(md.contains("拉起路径: ") && md.contains("uid=0 → 路由 SELF_LAUNCH"))
        assertTrue(md.lines().first { it.startsWith("- 黑匣子·最近 shell 麦") }.endsWith("成功 token=7"))
        assertTrue(md.contains("关键事件（最近 3 条）"))
    }
}
