package com.rvc.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源码级护栏：dumpsys 录音事件必须使用更大的 su 输出上限，
 * 防止有人把默认 4 KiB 又套回这条会截断 ' rec ' 事件的调用。
 */
class SuOutputLimitSourceGuardTest {
    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $rel，cwd=${File(".").absolutePath}")
    }

    @Test
    fun `dumpsys recording read uses 1 MiB limit`() {
        val vm = source("RvcViewModel.kt")
        assertTrue("dumpsys audio 录音事件应使用 1 MiB 上限", vm.contains("maxOutputBytes = 1 shl 20"))
        assertTrue("应调用 DeviceGuard.suExec", vm.contains("DeviceGuard.suExec("))
    }

    @Test
    fun `suExec default stays 4 KiB`() {
        val dg = source("DeviceGuard.kt")
        assertTrue("suExec 默认上限应为 4 KiB", dg.contains("maxOutputBytes: Int = 4096"))
    }
}
