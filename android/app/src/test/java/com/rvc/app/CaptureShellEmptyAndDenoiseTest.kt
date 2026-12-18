package com.rvc.app

import com.rvc.app.inject.InjectMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审查 B02：shell 麦克风持续空拉取时，应在第 25 次回退本地麦克风，而不是第 20 次被本地零读策略判死停机。
 * 审查 B03：RNNoise 攒帧不足时不得先送原声、凑满后再送降噪结果（同一段声音重复交付）。
 */
class CaptureShellEmptyAndDenoiseTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    /** 照抄采集循环里 shell 分支的顺序：先判回退，否则空拉取交给读策略。 */
    private fun runEmptyShellPulls(maxPulls: Int): Pair<Int?, List<String>> {
        val failures = mutableListOf<String>()
        var parks = 0
        val policy = CaptureReadPolicy(park = { parks++ }, fail = { failures += it })
        var consecutive = 0
        for (i in 1..maxPulls) {
            val pulled = 0
            if (pulled == 0) consecutive++
            val fallback = ShellMicHandoffPolicy.shouldFallbackToLocalMic(
                usingShellMic = true,
                injectMode = InjectMode.SHIZUKU,
                injectRunning = true,
                shizukuBound = true,
                pullResult = pulled,
                consecutiveEmptyPulls = consecutive,
            )
            if (fallback) return i to failures
            policy.onEmptyShellPull()
        }
        assertEquals(maxPulls, parks)
        return null to failures
    }

    @Test fun emptyShellPullsFallBackAtTwentyFiveWithoutFatalStop() {
        val (fallbackAt, failures) = runEmptyShellPulls(40)
        assertEquals(ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS, fallbackAt)
        assertTrue("空拉取不得触发采集失败：$failures", failures.isEmpty())
    }

    @Test fun localZeroReadsStillFailAtTwenty() {
        val failures = mutableListOf<String>()
        val policy = CaptureReadPolicy(park = {}, fail = { failures += it })
        val thrown = runCatching { repeat(20) { policy.onRead(0) } }.exceptionOrNull()
        assertTrue("本地 AudioRecord 连续零读仍按原策略判失败", thrown is IllegalStateException)
        assertEquals(1, failures.size)
    }

    @Test fun denoiserZeroMeansStillBufferingSoNothingIsDeliveredTwice() {
        assertTrue(CaptureDenoiseDelivery.useDenoised(0))
        assertTrue(CaptureDenoiseDelivery.useDenoised(480))
        assertFalse("native 不可用才退回原声", CaptureDenoiseDelivery.useDenoised(-1))

        // 用 480 点攒帧模型跑不规则读长：交付量 + 内部余量 必须恒等于输入量（样点守恒）。
        val reads = intArrayOf(240, 240, 960, 100, 700, 1, 479, 960, 333)
        var fill = 0
        var input = 0
        var delivered = 0
        for (n in reads) {
            input += n
            val total = fill + n
            val m = (total / 480) * 480
            fill = total - m
            delivered += if (CaptureDenoiseDelivery.useDenoised(m)) m else n
            assertEquals("第 $input 点处不守恒", input, delivered + fill)
        }
    }

    @Test fun captureLoopWiresBothRules() {
        val preview = src("AppAudioPreview.kt")
        val tail = preview.substringAfter("if (sess.stopping) break\n").substringBefore("var s = 0.0; var pk = 0.0")
        val shell = tail.indexOf("if (usingShellMic && n == 0) { readPolicy.onEmptyShellPull(); continue }")
        val local = tail.indexOf("if (!readPolicy.onRead(n)) continue")
        assertTrue("空拉取在本地零读策略之前分流", shell >= 0 && local > shell)
        assertTrue(preview.contains("if (CaptureDenoiseDelivery.useDenoised(m)) {"))
        assertFalse(preview.contains("if (m > 0) {\n                            block = rnnOut"))
    }
}
