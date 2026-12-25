/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * Pure-JVM health evaluator for Shizuku (non-root) virtual microphone injection.
 *
 * In Shizuku mode, WhaleInjectorExclusionPolicy intentionally excludes WhaleVC's own UID
 * to prevent self-injection feedback loops, so recording a loopback test tone from inside
 * WhaleVC will never hear the virtual mic. Self-test instead validates the live Shizuku
 * shell service, AudioPolicy registration phase, error field, and output ring health.
 */
internal object ShizukuSelfTestPolicy {
    const val MAX_HEALTHY_OUT_RING_MS = 500

    data class ParsedStatus(
        val bound: Boolean,
        val running: Boolean,
        val phase: String,
        val trackWay: String,
        val outRingMs: Int,
        val error: String,
    )

    fun parseStatusLine(raw: String): ParsedStatus {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "unbound" || trimmed == "no-reply" || trimmed.startsWith("err:")) {
            return ParsedStatus(
                bound = false,
                running = false,
                phase = "OFF",
                trackWay = "",
                outRingMs = -1,
                error = trimmed.ifEmpty { "unbound" },
            )
        }
        val kv = trimmed.split(' ').mapNotNull { token ->
            val idx = token.indexOf('=')
            if (idx <= 0) null else token.substring(0, idx) to token.substring(idx + 1)
        }.toMap()
        return ParsedStatus(
            bound = true,
            running = kv["running"] == "true",
            phase = kv["phase"].orEmpty().ifEmpty { "UNKNOWN" },
            trackWay = kv["trackWay"].orEmpty(),
            outRingMs = kv["outRingMs"]?.toIntOrNull() ?: -1,
            error = kv["err"].orEmpty().ifEmpty { "none" },
        )
    }

    fun evaluate(
        rawStatus: String,
        engineRunning: Boolean,
        coveredTargets: Int,
    ): SelfTestReport {
        val st = parseStatusLine(rawStatus)
        val serviceOk = st.bound && st.running
        val policyOk = engineRunning && st.running && (st.phase == "ARMED" || st.phase == "LIVE") && coveredTargets > 0
        val errorOk = st.bound && (st.error.isBlank() || st.error == "none")
        val ringOk = st.bound && st.outRingMs in 0..MAX_HEALTHY_OUT_RING_MS

        val passed = listOf(serviceOk, policyOk, errorOk, ringOk).count { it }
        // 只列没通过的，说人话；状态原文由调用方留给诊断报告。
        val problems = listOfNotNull(
            when {
                !st.bound -> "没连上 Shizuku"
                !st.running -> "通道没有在运行"
                !policyOk -> "通道还没接好"
                else -> null
            },
            "运行中报过错".takeIf { st.bound && !errorOk },
            (if (st.outRingMs < 0) "读不到延迟" else "延迟偏高").takeIf { st.bound && !ringOk },
        )
        val remedy = if (st.bound) "关掉上面的主开关再打开，然后重新检测" else "看看 Shizuku 是不是还开着，然后重新检测"
        // 卡在哪一步，按步骤的先后算，不按通过了几项算：路由没接好就该标「接好通道」，不该标到延迟上。
        val visibleStage = when {
            !serviceOk -> 0
            !policyOk || !errorOk -> 1
            !ringOk -> 2
            else -> 3
        }
        return SelfTestReport(
            passCount = passed,
            totalCount = 4,
            summary = if (problems.isEmpty()) "四项都正常" else problems.joinToString("，") + "。" + remedy,
            stageReached = visibleStage,
        )
    }
}
