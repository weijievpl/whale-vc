package com.rvc.app

/** Pure data describing one preset under test; independent of Android engine initialization. */
data class SelfTestTarget(val preset: Int, val label: String)

/** Structured result: no string matching is permitted for the PASS decision. */
data class SelfTestReport(
    val passCount: Int,
    val totalCount: Int,
    val summary: String,
    val stageReached: Int,
) {
    val isFullPass: Boolean get() = totalCount > 0 && passCount == totalCount
    val isPartial: Boolean get() = passCount in 1 until totalCount
    val isFailure: Boolean get() = passCount == 0

    companion object {
        fun fromResults(
            targets: List<SelfTestTarget>,
            results: Map<Int, Double>,
            stageReached: Int,
            prefix: String = "",
        ): SelfTestReport {
            val toneConfirmed = stageReached > 0
            val passCount = targets.count { toneConfirmed && (results[it.preset] ?: Double.NEGATIVE_INFINITY) > RMS_THRESHOLD }
            // 只列没通过的，同一种原因并成一行。测试音没送出去时录到什么都不算数，不逐个列。
            val failed = if (!toneConfirmed) emptyList() else targets.mapNotNull { target ->
                val rms = results[target.preset]
                when {
                    rms == null -> "没有录到结果"
                    rms == -1.0 -> "麦克风没能打开"
                    rms == -2.0 -> "录音出错"
                    rms > RMS_THRESHOLD -> null
                    else -> "没听到测试音"
                }?.let { it to target.label }
            }.groupBy({ it.first }, { it.second }).map { (reason, labels) -> "$reason：${labels.joinToString("、")}" }
            val summary = (listOf(prefix).filter { it.isNotBlank() } + failed).joinToString("\n")
            // 前面走到哪一步就停在哪一步：测试音送出去了、也录到了，只是对不上，就该标最后一步。
            val visibleStage = if (targets.isNotEmpty() && passCount == targets.size) 3 else stageReached.coerceIn(0, 2)
            return SelfTestReport(passCount, targets.size, summary, visibleStage)
        }
        const val RMS_THRESHOLD = 300.0
    }
}
