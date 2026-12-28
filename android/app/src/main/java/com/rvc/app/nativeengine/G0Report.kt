/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale
import kotlin.math.log10
import org.json.JSONArray
import org.json.JSONObject

/** 误差比信号低多少分贝；完全一样记 300，算出了无效值记 −300。 */
internal fun snrDb(reference: FloatArray, got: FloatArray): Double {
    require(reference.size == got.size) { "长度不一样：${reference.size} / ${got.size}" }
    var signal = 0.0
    var error = 0.0
    for (i in reference.indices) {
        val want = reference[i].toDouble()
        val miss = want - got[i]
        signal += want * want
        error += miss * miss
    }
    if (!signal.isFinite() || !error.isFinite()) return -300.0
    return if (error == 0.0) 300.0 else (10 * log10(signal / error)).coerceIn(-300.0, 300.0)
}

/** 几个线程一起算。 */
internal enum class G0Crew(val key: String, val label: String) { ONE("1", "一颗大核"), TWO("2", "两颗大核"), MIXED("mix", "两颗大核加小核") }

/** 比哪几种算法。 */
internal enum class G0Way(val key: String, val label: String) {
    ORT_INT8("ort8", "ORT 8 位（现在线上用的）"),
    HALF_DIRECT("half", "半精度逐点卷积"),
    HALF_FAST("fast", "半精度快速卷积"),
    ORT_FLOAT("ort32", "ORT 全精度"),
    FLOAT_DIRECT("full", "全精度逐点卷积"),
    FLOAT_FAST("fullfast", "全精度快速卷积"),
}

internal data class G0Timing(val way: G0Way, val crew: G0Crew, val medianMs: Double, val bestMs: Double, val snrDb: Double)

/** 整个合成里每一块各花多少时间，来自 ORT 自己的计时文件。 */
internal class G0Profile(val runs: Int, val totalMs: Double, val parts: List<Share>, val operators: List<Share>) {
    data class Share(val name: String, val ms: Double, val calls: Int)

    companion object {
        private val EVENT = Regex(""""cat"\s*:\s*"(\w+)"""")
        private val TOOK = Regex(""""dur"\s*:\s*(\d+)""")
        private val NAME = Regex(""""name"\s*:\s*"([^"]*)"""")
        private val OPERATOR = Regex(""""op_name"\s*:\s*"([^"]*)"""")
        private val RESIDUAL = Regex("""^/dec/resblocks\.(\d+)/""")
        private const val KERNEL = "_kernel_time"
        private const val WHOLE_RUN = "SequentialExecutor::Execute"

        fun part(node: String): String {
            RESIDUAL.find(node)?.let { return "声码器第 ${it.groupValues[1].toInt() / 3 + 1} 级残差" }
            return when {
                node.startsWith("/dec/") -> "声码器其余"
                node.startsWith("/enc_p/") -> "编码"
                node.startsWith("/flow/") -> "流"
                else -> "其他"
            }
        }

        /** 每行一个事件；一遍跑完才会写出「整遍」那一条，靠它分遍。第一遍要现分配内存，不算。 */
        fun parse(lines: Sequence<String>): G0Profile? {
            class Event(val node: String, val operator: String, val us: Long)
            val runs = ArrayList<List<Event>>()
            var open = ArrayList<Event>()
            for (line in lines) {
                val name = NAME.find(line)?.groupValues?.get(1) ?: continue
                if (name == WHOLE_RUN) { runs += open; open = ArrayList(); continue }
                if (EVENT.find(line)?.groupValues?.get(1) != "Node" || !name.endsWith(KERNEL)) continue
                open += Event(name.removeSuffix(KERNEL), OPERATOR.find(line)?.groupValues?.get(1).orEmpty(), TOOK.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L)
            }
            val counted = (if (runs.size > 1) runs.drop(1) else runs).filter { it.isNotEmpty() }
            if (counted.isEmpty()) return null
            fun shares(key: (Event) -> String) = counted.flatten().groupBy(key)
                .map { (name, events) -> Share(name, events.sumOf { it.us } / 1000.0 / counted.size, events.size / counted.size) }
                .sortedByDescending { it.ms }
            return G0Profile(counted.size, counted.sumOf { run -> run.sumOf { it.us } } / 1000.0 / counted.size, shares { part(it.node) }, shares { it.operator })
        }
    }
}

internal data class G0Result(
    val device: String,
    val chip: String,
    val cores: String,
    /** 位 0 = 半精度，1 = 8 位点积，2 = 8 位矩阵乘，3 = SVE。 */
    val features: Int,
    val voice: String,
    val sampleRate: Int,
    val channels: Int,
    val positions: Int,
    val timings: List<G0Timing>,
    /** 每次处理多少中间数据 → 一颗大核的毫秒数。 */
    val budgets: Map<Int, Double>,
    val budgetBytes: Int,
    /** C++ 全精度与 ORT 全精度差多少：两套独立的代码对得上，下面的误差才有意义。 */
    val referenceDb: Double,
    /** 导入校准用的省内存设置，算出来的结果和默认设置是不是逐比特一样。 */
    val leanMemorySame: Boolean,
    /** 快速卷积的权重占多少、现换要多久。 */
    val fastWeightBytes: Long,
    val fastCompileMs: Double,
    val profile: G0Profile?,
    val heatBefore: Int,
    val heatAfter: Int,
) {
    enum class Verdict { PASS, SLOW, ROUGH, NO_HALF, UNTRUSTED }

    fun timing(way: G0Way, crew: G0Crew): G0Timing? = timings.firstOrNull { it.way == way && it.crew == crew }

    /** 快速卷积比 [than] 快几倍。 */
    fun speedup(crew: G0Crew, than: G0Way = G0Way.HALF_DIRECT): Double? {
        val fast = timing(G0Way.HALF_FAST, crew) ?: return null
        return timing(than, crew)?.let { it.medianMs / fast.medianMs }
    }

    /** 过不过线看一颗大核：多核时还掺着等人的时间。 */
    fun verdict(): Verdict {
        val fast = timing(G0Way.HALF_FAST, G0Crew.ONE)
        return when {
            referenceDb < TRUSTED_DB -> Verdict.UNTRUSTED
            fast == null -> Verdict.NO_HALF
            fast.snrDb <= WANTED_DB -> Verdict.ROUGH
            (speedup(G0Crew.ONE) ?: 0.0) < WANTED_SPEEDUP -> Verdict.SLOW
            else -> Verdict.PASS
        }
    }

    private fun verdictWords(): String {
        val times = "%.2f".format(Locale.US, speedup(G0Crew.ONE) ?: 0.0)
        val db = "%.1f".format(Locale.US, timing(G0Way.HALF_FAST, G0Crew.ONE)?.snrDb ?: 0.0)
        return when (verdict()) {
            Verdict.PASS -> "过线：快速卷积比逐点算快 $times 倍，信噪比 $db dB"
            Verdict.SLOW -> "没过线：快速卷积只快 $times 倍，要 $WANTED_SPEEDUP 倍；信噪比 $db dB"
            Verdict.ROUGH -> "没过线：信噪比只有 $db dB，要高过 ${WANTED_DB.toInt()}；快 $times 倍"
            Verdict.NO_HALF -> "这颗芯片没有半精度指令，两种半精度算法都跳过了"
            Verdict.UNTRUSTED -> "全精度结果和 ORT 对不上（${"%.1f".format(Locale.US, referenceDb)} dB），这次的数不作数"
        }
    }

    private fun headline(): List<String> = listOf(verdictWords()) + G0Crew.entries.mapNotNull { crew ->
        val each = listOf(G0Way.ORT_INT8 to "ORT 8 位", G0Way.HALF_DIRECT to "逐点", G0Way.HALF_FAST to "快速")
            .mapNotNull { (way, short) -> timing(way, crew)?.let { "$short ${ms(it.medianMs)}" } }
        if (each.isEmpty()) null else "${crew.label}：${each.joinToString("，")}"
    }

    fun markdown(): String = buildString {
        append(TITLE).append("\n\n")
        for (line in headline()) append("- ").append(line).append('\n')
        append("\n### 怎么测的\n")
        append("- 手机: ").append(device).append(" / ").append(chip).append('\n')
        append("- CPU: ").append(cores).append('\n')
        append("- 芯片指令: ").append(FEATURES.filterIndexed { bit, _ -> features shr bit and 1 == 1 }.joinToString("、").ifEmpty { "都没有" }).append('\n')
        append("- 内容: 音色 ").append(voice).append("（${sampleRate / 1000}k）声码器第二级残差，$channels 通道 × $positions 个位置，18 层卷积；权重和输入都取自这个音色的真实合成\n")
        append("- 计时: 每种算法和分工轮流跑 3 轮，每轮丢掉第一遍，取中位数；不含进出时的格式转换\n")
        append("- 裁判: C++ 全精度和 ORT 全精度相差 ").append(db(referenceDb)).append("；信噪比都是对 ORT 全精度算的。全精度那几行只当标准答案，没有为速度写\n")
        append("- 发热状态: 开始 $heatBefore，结束 $heatAfter（0 = 正常）\n\n")
        append("| 算法 | 分工 | 中位数 | 最快 | 信噪比 | 快速卷积快几倍 |\n|---|---|---:|---:|---:|---:|\n")
        for (t in timings) {
            val times = if (t.way == G0Way.HALF_DIRECT || t.way == G0Way.ORT_INT8) speedup(t.crew, t.way)?.let { "%.2f".format(Locale.US, it) } ?: "—" else "—"
            append("| ${t.way.label} | ${t.crew.label} | ${ms(t.medianMs)} | ${ms(t.bestMs)} | ${db(t.snrDb)} | $times |\n")
        }
        if (budgets.isNotEmpty()) {
            append("\n- 快速卷积一次处理多少: ").append(budgets.entries.joinToString("，") { "${it.key / 1024} KB ${ms(it.value)}" })
            append("；用的是 ${budgetBytes / 1024} KB\n")
            append("- 快速卷积的权重 ${"%.1f".format(Locale.US, fastWeightBytes / 1048576.0)} MB，换一次摆法 ${ms(fastCompileMs)}\n")
        }
        append("- 导入校准的省内存设置: 结果和默认设置").append(if (leanMemorySame) "逐比特一样" else "不一样，这个设置不能用").append('\n')
        profile?.let { p ->
            append("\n### ORT 各部分用时（整个合成，两颗大核，${p.runs} 遍平均，合计 ${ms(p.totalMs)}）\n")
            for ((title, shares) in listOf("部分" to p.parts, "算子" to p.operators.take(OPERATORS_SHOWN))) {
                append("\n| $title | 用时 | 占比 | 次数 |\n|---|---:|---:|---:|\n")
                for (share in shares) append("| ${share.name} | ${ms(share.ms)} | ${"%.1f".format(Locale.US, share.ms * 100 / p.totalMs)}% | ${share.calls} |\n")
            }
        }
        append("\n```json\n").append(json()).append("\n```\n")
    }

    /** 给脚本读的一行。 */
    fun json(): String = JSONObject().apply {
        put("g0", 1)
        put("device", device)
        put("soc", chip)
        put("features", features)
        put("sr", sampleRate)
        put("channels", channels)
        put("positions", positions)
        put("verdict", verdict().name)
        put("reference_db", round(referenceDb))
        put("lean_memory_same", leanMemorySame)
        put("budget_kb", budgetBytes / 1024)
        put("heat", JSONArray(listOf(heatBefore, heatAfter)))
        put("runs", JSONObject().apply {
            for (t in timings) put("${t.way.key}.${t.crew.key}", JSONObject().put("ms", round(t.medianMs)).put("best", round(t.bestMs)).put("snr", round(t.snrDb)))
        })
        profile?.let { p -> put("ort_ms", JSONObject().apply { put("all", round(p.totalMs)); for (share in p.parts) put(share.name, round(share.ms)) }) }
    }.toString()

    private fun round(value: Double) = Math.round(value * 100) / 100.0
    private fun ms(value: Double) = "%.1f ms".format(Locale.US, value)
    private fun db(value: Double) = if (value >= 300) "完全一样" else "%.1f dB".format(Locale.US, value)

    companion object {
        const val WANTED_SPEEDUP = 1.5
        const val WANTED_DB = 50.0
        /** 两套全精度代码只差在加法的先后，正常在 100 dB 以上。 */
        const val TRUSTED_DB = 90.0
        private const val OPERATORS_SHOWN = 8
        private const val TITLE = "## G0 声码器测速"
        private val FEATURES = listOf("半精度", "8 位点积", "8 位矩阵乘", "SVE")

        /** 报告开头那几句，给开发者页面显示；不是测速报告就返回空。 */
        fun headline(report: String?): List<String> = report?.replace("\r\n", "\n")?.takeIf { it.startsWith(TITLE) }
            ?.lineSequence()?.drop(2)?.takeWhile { it.startsWith("- ") }?.map { it.removePrefix("- ") }?.toList().orEmpty()
    }
}
