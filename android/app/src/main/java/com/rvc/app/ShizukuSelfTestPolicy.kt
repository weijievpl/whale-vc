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

        val checks = listOf(serviceOk, policyOk, errorOk, ringOk)
        val passed = checks.count { it }
        val phaseLabel = when (st.phase) {
            "ARMED" -> "ARMED 待命（目标 App 开麦自动接管）"
            "LIVE" -> "LIVE 实时注入中"
            else -> st.phase
        }
        val trackLabel = if (st.trackWay.isNotBlank()) " · 轨道 ${st.trackWay}" else ""
        val lines = buildList {
            add("Shizuku 免 Root 通道健康核验")
            add(if (serviceOk) "✅ Shizuku 注入进程 (uid=2000)：已连接且运行中" else "❌ Shizuku 注入进程：未连接或未运行（${st.error}）")
            add(if (policyOk) "✅ AudioPolicy 虚拟麦路由：$phaseLabel（覆盖 $coveredTargets 类$trackLabel）" else "❌ AudioPolicy 虚拟麦路由：未就绪（phase=${st.phase}，覆盖 $coveredTargets 类）")
            add(if (errorOk) "✅ 通道异常检测：无错误" else "❌ 通道异常检测：${st.error}")
            add(if (ringOk) "✅ 注入环缓冲：${st.outRingMs} ms（低延迟健康）" else "❌ 注入环缓冲异常：${st.outRingMs} ms")
            add("ℹ 防自激隔离已排除本应用自身（不录回自身测试音），请切微信/语音软件开麦实测变声。")
            add("通过 $passed/4 项")
        }
        val visibleStage = when {
            passed == 0 -> 0
            passed == 4 -> 3
            else -> passed.coerceIn(1, 2)
        }
        return SelfTestReport(
            passCount = passed,
            totalCount = 4,
            summary = lines.joinToString("\n"),
            stageReached = visibleStage,
        )
    }
}
