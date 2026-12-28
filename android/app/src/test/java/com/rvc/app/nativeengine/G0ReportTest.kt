/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class G0ReportTest {
    private fun timing(way: G0Way, crew: G0Crew, ms: Double, snr: Double) = G0Timing(way, crew, ms, ms * 0.9, snr)

    private fun result(fastMs: Double = 200.0, fastSnr: Double = 55.0, referenceDb: Double = 130.0, half: Boolean = true, profile: G0Profile? = null) = G0Result(
        device = "Xiaomi 2210", chip = "MT6877V", cores = "cpu6 cpu7", features = 3, voice = "demo", sampleRate = 40_000, channels = 128, positions = 5500,
        timings = listOfNotNull(
            timing(G0Way.ORT_INT8, G0Crew.ONE, 330.0, 31.0),
            timing(G0Way.HALF_DIRECT, G0Crew.ONE, 400.0, 52.0).takeIf { half },
            timing(G0Way.HALF_FAST, G0Crew.ONE, fastMs, fastSnr).takeIf { half },
            timing(G0Way.ORT_FLOAT, G0Crew.ONE, 800.0, 300.0),
            timing(G0Way.ORT_INT8, G0Crew.TWO, 180.0, 31.0),
            timing(G0Way.HALF_DIRECT, G0Crew.TWO, 210.0, 52.0).takeIf { half },
            timing(G0Way.HALF_FAST, G0Crew.TWO, fastMs * 0.55, fastSnr).takeIf { half },
        ),
        budgets = if (half) mapOf(262_144 to 240.0, 1_048_576 to 200.0) else emptyMap(), budgetBytes = 1_048_576, referenceDb = referenceDb, leanMemorySame = true,
        fastWeightBytes = 20L shl 20, fastCompileMs = 90.0, profile = profile, heatBefore = 0, heatAfter = 1,
    )

    @Test fun theLineIsBothFastEnoughAndCleanEnough() {
        assertEquals(G0Result.Verdict.PASS, result().verdict())
        assertEquals("正好 1.5 倍算过", G0Result.Verdict.PASS, result(fastMs = 400.0 / 1.5).verdict())
        assertEquals(G0Result.Verdict.SLOW, result(fastMs = 270.0).verdict())
        assertEquals("信噪比要高过 50，正好 50 不算", G0Result.Verdict.ROUGH, result(fastSnr = 50.0).verdict())
        assertEquals(G0Result.Verdict.NO_HALF, result(half = false).verdict())
        assertEquals("标准答案对不上时，再快也不作数", G0Result.Verdict.UNTRUSTED, result(referenceDb = 40.0).verdict())
        assertEquals(2.0, result().speedup(G0Crew.ONE)!!, 1e-9)
        assertEquals(1.65, result().speedup(G0Crew.ONE, G0Way.ORT_INT8)!!, 1e-9)
        assertNull("没测过的分工不给数", result().speedup(G0Crew.MIXED))
    }

    @Test fun theReportReadsForPeopleAndForScripts() {
        val report = result().markdown()
        val lines = G0Result.headline(report)
        assertEquals(listOf("过线：快速卷积比逐点算快 2.00 倍，信噪比 55.0 dB", "一颗大核：ORT 8 位 330.0 ms，逐点 400.0 ms，快速 200.0 ms", "两颗大核：ORT 8 位 180.0 ms，逐点 210.0 ms，快速 110.0 ms"), lines)
        assertEquals("存过一遍换了换行也认得", lines, G0Result.headline(report.replace("\n", "\r\n")))
        val json = JSONObject(report.substringAfter("```json\n").substringBefore("\n```"))
        assertEquals("PASS", json.getString("verdict"))
        assertEquals(200.0, json.getJSONObject("runs").getJSONObject("fast.1").getDouble("ms"), 1e-9)
        assertEquals(52.0, json.getJSONObject("runs").getJSONObject("half.2").getDouble("snr"), 1e-9)
        assertEquals(1024, json.getInt("budget_kb"))
        assertTrue("没有半精度也写得出报告", G0Result.headline(result(half = false).markdown()).first().contains("跳过"))
        assertEquals("不是测速报告就什么都不显示", emptyList<String>(), G0Result.headline("## 别的\n\n- 一行\n"))
        assertEquals(emptyList<String>(), G0Result.headline(null))
    }

    /** ORT 1.22 的 profiler.cc 就是这么写的：一行一个事件，一遍跑完才写整遍那一条。 */
    @Test fun theOrtProfileIsSplitByPartAndTheFirstRunIsDropped() {
        fun kernel(node: String, op: String, us: Int) =
            """{"cat" : "Node","pid" :1,"tid" :2,"dur" :$us,"ts" :10,"ph" : "X","name" :"${node}_kernel_time","args" : {"op_name" : "$op","input_type_shape" : [{"float":[1,2]}],"node_index" : "7"}},"""
        fun run(scale: Int) = listOf(
            kernel("/enc_p/encoder/attn/MatMul", "MatMul", 1000 * scale),
            kernel("/flow/enc/Conv", "QLinearConv", 2000 * scale),
            kernel("/dec/resblocks.4/convs1.0/Conv", "QLinearConv", 6000 * scale),
            kernel("/dec/resblocks.3/Add", "Add", 1000 * scale),
            kernel("/dec/ups.1/ConvTranspose", "ConvTranspose", 500 * scale),
            """{"cat" : "Session","pid" :1,"tid" :2,"dur" :${9500 * scale},"ts" :10,"ph" : "X","name" :"SequentialExecutor::Execute","args" : {}},""",
            """{"cat" : "Session","pid" :1,"tid" :2,"dur" :${9900 * scale},"ts" :10,"ph" : "X","name" :"model_run","args" : {}},""",
        )
        val log = listOf("[", """{"cat" : "Session","pid" :1,"tid" :2,"dur" :5,"ts" :1,"ph" : "X","name" :"model_loading_uri","args" : {}},""") + run(50) + run(1) + run(3) + "]"
        val profile = G0Profile.parse(log.asSequence())!!
        assertEquals("第一遍慢，不算进平均", 2, profile.runs)
        assertEquals(21.0, profile.totalMs, 1e-9)
        assertEquals(G0Profile.Share("声码器第 2 级残差", 14.0, 2), profile.parts.first())
        assertEquals(listOf("流", "编码", "声码器其余"), profile.parts.drop(1).map { it.name })
        assertEquals(G0Profile.Share("QLinearConv", 16.0, 2), profile.operators.first())
        assertNull("没有节点就没有结论", G0Profile.parse(sequenceOf("[", "]")))
        assertTrue(result(profile = profile).markdown().contains("| 声码器第 2 级残差 | 14.0 ms | 66.7% | 2 |"))
    }

    @Test fun signalToNoiseHandlesTheEnds() {
        val x = floatArrayOf(1f, -2f, 3f)
        assertEquals(300.0, snrDb(x, x.copyOf()), 0.0)
        assertEquals(40.0, snrDb(x, FloatArray(3) { x[it] * 1.01f }), 0.01)
        assertEquals("算出无效值是最差的结果，不是最好的", -300.0, snrDb(x, floatArrayOf(1f, Float.NaN, 3f)), 0.0)
    }
}
