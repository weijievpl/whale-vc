/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuSelfTestPolicyTest {
    @Test
    fun armedOnDemandShizukuInjectorPassesAllFourChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=ARMED trackWay=manual-LL outRingMs=0 err=none",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertTrue(report.isFullPass)
        assertEquals(4, report.passCount)
        assertEquals(4, report.totalCount)
        assertEquals(3, report.stageReached)
        assertEquals("四项都正常", report.summary)
    }

    @Test
    fun liveShizukuInjectorWithHealthyRingPassesAllFourChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=LIVE trackWay=manual-LL outRingMs=50 err=none",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertTrue(report.isFullPass)
        assertEquals(4, report.passCount)
        assertEquals("四项都正常", report.summary)
    }

    @Test
    fun unboundShizukuServiceFailsCompletely() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "unbound",
            engineRunning = false,
            coveredTargets = 6,
        )
        assertTrue(report.isFailure)
        assertEquals(0, report.passCount)
        assertEquals(0, report.stageReached)
        assertEquals("没连上 Shizuku。看看 Shizuku 是不是还开着，然后重新检测", report.summary)
    }

    @Test
    fun shizukuErrorAndExcessiveBacklogFailThoseSpecificChecks() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=LIVE trackWay=manual-LL outRingMs=980 err=policy_denied",
            engineRunning = true,
            coveredTargets = 6,
        )
        assertFalse(report.isFullPass)
        assertTrue(report.isPartial)
        assertEquals(2, report.passCount)
        assertEquals("报过错，卡在「接好通道」", 1, report.stageReached)
        assertEquals("运行中报过错，延迟偏高。关掉上面的主开关再打开，然后重新检测", report.summary)
    }

    @Test
    fun zeroCoveredTargetsFailsAudioPolicyRouteCheck() {
        val report = ShizukuSelfTestPolicy.evaluate(
            rawStatus = "running=true phase=ARMED trackWay=manual-LL outRingMs=20 err=none",
            engineRunning = true,
            coveredTargets = 0,
        )
        assertTrue(report.isPartial)
        assertEquals(3, report.passCount)
        assertEquals("只差路由也标在「接好通道」上，不标到延迟上", 1, report.stageReached)
        assertEquals("通道还没接好。关掉上面的主开关再打开，然后重新检测", report.summary)
    }

    /** 上屏的只有没通过的几项，说人话；状态原文进诊断报告和自检文件，查问题的人还看得到。 */
    @Test
    fun onlyProblemsReachTheScreenAndTheRawLineReachesTheReport() {
        fun check(raw: String, targets: Int = 6) = ShizukuSelfTestPolicy.evaluate(raw, engineRunning = true, coveredTargets = targets)
        val stopped = check("running=false phase=OFF trackWay= outRingMs=20 err=none")
        assertEquals("通道没有在运行。关掉上面的主开关再打开，然后重新检测", stopped.summary)
        assertEquals("第一步就没过", 0, stopped.stageReached)
        val slow = check("running=true phase=LIVE trackWay=manual-LL outRingMs=980 err=none")
        assertEquals("只有延迟不对，前两步打勾", 2, slow.stageReached)
        assertEquals("读不到延迟。关掉上面的主开关再打开，然后重新检测", check("running=true phase=LIVE trackWay=manual-LL err=none").summary)
        for (raw in listOf("", "unbound", "no-reply", "err:dead object", "running=true phase=LIVE outRingMs=980 err=policy_denied", "running=false phase=OFF outRingMs=-1 err=x")) {
            val text = check(raw).summary
            assertTrue(text, PlainWords.isPlain(text) && text.none { it in "✅❌ℹ" } && !text.contains("\n"))
        }
        val vm = java.io.File("src/main/java/com/rvc/app/RvcViewModel.kt").readText().replace("\r\n", "\n")
        val test = vm.substringAfter("suspend fun selfTestInject(): SelfTestReport {").substringBefore("\n    }\n")
        assertEquals("两种通道都留下原始读数", 2, Regex("if \\(!report\\.isFullPass\\) RvcDiagnostics\\.record\\(\"通道自检：").findAll(test).count())
        assertTrue(test.contains("writeText(\"\$rawStatus\\n\${report.summary}\")"))
    }
}
