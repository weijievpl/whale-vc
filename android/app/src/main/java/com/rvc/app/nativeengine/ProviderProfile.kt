/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * T-108 N2（Astra v0.9.6 规格 3.1「先证明生成器在哪里执行」）：解析 ORT profiling JSON，判定生成器的实际放置（纯 JVM）。
 *
 * - 只取 `cat=Node`、`ph=X`、名字以 `_kernel_time` 结尾的完成事件，按 `args.provider` 归类；
 *   以 `cat=Session`、`name=model_run` 的完成事件划 run 边界，排除 Session / 栅栏与边界外的事件；
 * - 按 provider + node_index（缺失时用名字）去重得「融合执行单元」，另报每次 run 的调用数与 CPU / QNN 时长；
 * - 分类：QNN = 0 且 CPU > 0 → [Placement.CPU_ONLY]；两者都有 → [Placement.MIXED]；QNN > 0 且未观测到 CPU 核 →
 *   [Placement.QNN_ONLY_OBSERVED]；缺文件、缺 provider、未知 EP、空事件、无法关联 run、有 run 没有节点事件 → [Placement.UNKNOWN]。
 * - 只在有执行证据时才允许显示 NPU 参与：UNKNOWN / CPU_ONLY 一律不标 NPU。
 */
object ProviderProfile {
    enum class Placement { CPU_ONLY, MIXED, QNN_ONLY_OBSERVED, UNKNOWN }

    const val QNN = "QNNExecutionProvider"
    const val CPU = "CPUExecutionProvider"
    const val MAX_BYTES = 8L * 1024 * 1024

    data class Result(
        val placement: Placement,
        val runs: Int = 0,
        val qnnUnits: Int = 0,
        val cpuUnits: Int = 0,
        val qnnCallsPerRun: Float = 0f,
        val cpuCallsPerRun: Float = 0f,
        val qnnUs: Long = 0L,
        val cpuUs: Long = 0L,
        val reason: String = "",
    ) {
        /** 有执行证据表明 NPU 参与（才允许标 NPU）。 */
        val npuEvidence: Boolean get() = placement == Placement.MIXED || placement == Placement.QNN_ONLY_OBSERVED

        fun summary(): String = when (placement) {
            Placement.UNKNOWN -> "放置未知（$reason）"
            else -> "${placement.name} · run $runs · QNN 融合单元 $qnnUnits / CPU 核 $cpuUnits · QNN ${qnnUs / 1000}ms / CPU ${cpuUs / 1000}ms"
        }
    }

    fun unknown(reason: String) = Result(Placement.UNKNOWN, reason = reason)

    fun parseFile(file: File?): Result {
        if (file == null || !file.isFile) return unknown("缺 profile 文件")
        if (file.length() <= 0) return unknown("profile 为空")
        if (file.length() > MAX_BYTES) return unknown("profile 超过 ${MAX_BYTES / 1024 / 1024} MiB")
        return parse(runCatching { file.readText() }.getOrElse { return unknown("profile 不可读") })
    }

    fun parse(json: String): Result {
        val arr = runCatching { JSONArray(json) }.getOrElse { return unknown("profile 不是 JSON 数组") }
        data class Run(val start: Long, val end: Long)
        val runs = ArrayList<Run>()
        val nodes = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optString("ph") != "X") continue
            when (e.optString("cat")) {
                "Session" -> if (e.optString("name") == "model_run") {
                    val ts = e.optLong("ts", -1L)
                    val dur = e.optLong("dur", -1L)
                    if (ts >= 0 && dur >= 0) runs += Run(ts, ts + dur)
                }
                "Node" -> if (e.optString("name").endsWith("_kernel_time")) nodes += e
            }
        }
        if (runs.isEmpty()) return unknown("没有 model_run 边界")
        if (nodes.isEmpty()) return unknown("没有节点执行事件")
        val perRunCalls = IntArray(runs.size)
        val qnnUnits = HashSet<String>()
        val cpuUnits = HashSet<String>()
        var qnnCalls = 0
        var cpuCalls = 0
        var qnnUs = 0L
        var cpuUs = 0L
        val seen = HashSet<String>()
        for (e in nodes) {
            val ts = e.optLong("ts", -1L)
            val run = runs.indexOfFirst { ts >= it.start && ts <= it.end }
            if (run < 0) continue
            val args = e.optJSONObject("args") ?: return unknown("节点事件缺 args")
            val provider = args.optString("provider")
            if (provider.isEmpty()) return unknown("节点事件缺 provider")
            if (provider != QNN && provider != CPU) return unknown("未知执行器 $provider")
            val unit = "$provider|" + (if (args.has("node_index")) args.opt("node_index").toString() else e.optString("name"))
            // 同一 run 内的重复事件只计一次。
            if (!seen.add("$run|$unit|$ts")) continue
            perRunCalls[run]++
            val dur = e.optLong("dur", 0L).coerceAtLeast(0L)
            if (provider == QNN) { qnnUnits += unit; qnnCalls++; qnnUs += dur } else { cpuUnits += unit; cpuCalls++; cpuUs += dur }
        }
        if (perRunCalls.any { it == 0 }) return unknown("有 run 没有关联到节点事件")
        val placement = when {
            qnnUnits.isEmpty() && cpuUnits.isNotEmpty() -> Placement.CPU_ONLY
            qnnUnits.isNotEmpty() && cpuUnits.isNotEmpty() -> Placement.MIXED
            qnnUnits.isNotEmpty() -> Placement.QNN_ONLY_OBSERVED
            else -> return unknown("没有可归类的节点")
        }
        return Result(
            placement, runs.size, qnnUnits.size, cpuUnits.size,
            qnnCalls.toFloat() / runs.size, cpuCalls.toFloat() / runs.size, qnnUs, cpuUs,
        )
    }

    fun encode(r: Result): String = JSONObject().apply {
        put("placement", r.placement.name); put("runs", r.runs); put("qnnUnits", r.qnnUnits); put("cpuUnits", r.cpuUnits)
        put("qnnCallsPerRun", r.qnnCallsPerRun.toDouble()); put("cpuCallsPerRun", r.cpuCallsPerRun.toDouble())
        put("qnnUs", r.qnnUs); put("cpuUs", r.cpuUs); put("schema", QnnCacheKey.SCHEMA)
    }.toString()

    /** 读回已落盘的放置证据；UNKNOWN 从不落盘，损坏 / schema 不符视为没有证据。 */
    fun decode(text: String?): Result? = runCatching {
        val o = JSONObject(text ?: return null)
        if (o.getInt("schema") != QnnCacheKey.SCHEMA) return null
        val p = Placement.valueOf(o.getString("placement"))
        if (p == Placement.UNKNOWN) return null
        Result(p, o.getInt("runs"), o.getInt("qnnUnits"), o.getInt("cpuUnits"), o.getDouble("qnnCallsPerRun").toFloat(),
            o.getDouble("cpuCallsPerRun").toFloat(), o.getLong("qnnUs"), o.getLong("cpuUs"))
    }.getOrNull()

    /** 引擎显示的后端：只有有证据才写 NPU；无证据一律 CPU。 */
    fun backendLabel(r: Result?): String = when (r?.placement) {
        Placement.QNN_ONLY_OBSERVED -> "NPU"
        Placement.MIXED -> "NPU+CPU"
        else -> "CPU"
    }
}
