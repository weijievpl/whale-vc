package com.rvc.app.pthimport

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T-107 F2（规格 2A）：binary16 写入、严格配方、流式 initializer、混合图拼装、附图模板取用、干跑判定。 */
class HalfWriterTest {
    private fun bits(f: Float) = Half.fromFloat(f).toInt() and 0xffff

    @Test fun binary16BoundariesRoundToNearestEven() {
        assertEquals(0x0000, bits(0f))
        assertEquals("负零保号", 0x8000, bits(-0f))
        assertEquals(0x3c00, bits(1f))
        assertEquals(0xc000, bits(-2f))
        assertEquals(0x2e66, bits(0.1f))
        assertEquals("最大有限值", 0x7bff, bits(65504f))
        assertEquals("65519 仍舍入到 65504", 0x7bff, bits(65519f))
        assertEquals("最小正规数", 0x0400, bits(Math.scalb(1f, -14)))
        assertEquals("最小次正规数", 0x0001, bits(Math.scalb(1f, -24)))
        assertEquals("恰好一半：舍入到偶数 0", 0x0000, bits(Math.scalb(1f, -25)))
        assertEquals("过半：进到 1", 0x0001, bits(Math.scalb(1.5f, -25)))
        assertEquals("最大次正规数", 0x03ff, bits(Math.scalb(1023f, -24)))
        assertEquals("1 + 2^-11 恰为一半：偶数舍入不进位", 0x3c00, bits(1f + Math.scalb(1f, -11)))
        assertEquals("1 + 3·2^-11：偶数舍入进位", 0x3c02, bits(1f + Math.scalb(3f, -11)))
        for (v in listOf(65520f, 1e5f, -1e9f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            try {
                Half.fromFloat(v)
                fail("不可表示必须拒绝：$v")
            } catch (_: Half.Unrepresentable) {
            }
        }
        for (v in listOf(0f, 1f, -2f, 65504f, Math.scalb(1f, -24), 0.333251953125f)) {
            assertEquals("往返 $v", v, Half.toFloat(Half.fromFloat(v)), 0f)
        }
    }

    @Test fun writerIsLittleEndianAndChunkingDoesNotChangeBytes() {
        val one = ByteArrayOutputStream().also { Half.writeLE(floatArrayOf(1f, -2f), it) }.toByteArray()
        assertArrayEquals("小端：0x3c00 → 00 3c", byteArrayOf(0x00, 0x3c, 0x00, 0xc0.toByte()), one)
        val data = FloatArray(20_011) { ((it * 37) % 2001 - 1000) / 333f }
        val whole = ByteArrayOutputStream().also { Half.writeLE(data, it, chunk = data.size) }.toByteArray()
        for (chunk in listOf(1, 7, 4096, 8192)) {
            assertArrayEquals("分块 $chunk 与整张量逐字节等价", whole, ByteArrayOutputStream().also { Half.writeLE(data, it, chunk) }.toByteArray())
        }
        assertEquals(data.size * 2, whole.size)
    }

    private fun f32Bytes(a: FloatArray) = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(a) }.array()
    private fun f16Bytes(a: FloatArray) = ByteArrayOutputStream().also { Half.writeLE(a, it) }.toByteArray()

    @Test fun streamingInitializersMatchTheLegacyProtobufBytes() {
        for (dims in listOf(listOf(3), listOf(192, 768, 1), listOf(1, 1), emptyList())) {
            val n = dims.fold(1) { a, b -> a * b }
            val data = FloatArray(n) { (it % 17) / 7f - 1f }
            val float = ByteArrayOutputStream().also { InitializerWriter.writeFloat(it, "n.dec.w", dims, data) }.toByteArray()
            assertArrayEquals("FLOAT $dims", PthImport.initMsg("n.dec.w", 1, dims, f32Bytes(data)), float)
            val half = ByteArrayOutputStream().also { InitializerWriter.writeHalf(it, "名字.w", dims, data) }.toByteArray()
            assertArrayEquals("FLOAT16 $dims", PthImport.initMsg("名字.w", 10, dims, f16Bytes(data)), half)
        }
        try {
            InitializerWriter.write(ByteArrayOutputStream(), "x", 1, listOf(2), 8) { it.write(ByteArray(4)) }
            fail("声明字节数与实际不符必须报错")
        } catch (_: IllegalStateException) {
        }
    }

    private val mixedPlan = "R\ta\ta\tdirect\t2,3\nR\tb\tb\tdirect\t4\nH\ta\nF\tb\n"

    @Test fun strictPlanRejectsEverythingAnOldReaderWouldMisread() {
        val plan = PrecisionPlan.parseStrict(mixedPlan)
        assertEquals(mapOf('R' to 2, 'H' to 1, 'F' to 1), PrecisionPlan.counts(plan))
        assertFalse("纯 H/F 跳过校准", PrecisionPlan.needsCalibration(plan))
        val bad = mapOf(
            "未识别类型" to mixedPlan + "Q\tc\n",
            "H/F 互斥" to mixedPlan + "F\ta\n",
            "重复" to mixedPlan + "H\ta\n",
            "R 缺去向" to "R\ta\ta\tdirect\t2\n",
            "去向缺 R" to mixedPlan + "H\tzzz\n",
            "维度非法" to "R\ta\ta\tdirect\t2,x\nF\ta\n",
            "零维" to "R\ta\ta\tdirect\t0\nF\ta\n",
            "字段不足" to "R\ta\ta\nF\ta\n",
            "偏置配对不是量化权重" to "R\tw\tw\td\t2\nR\tb\tb\td\t2\nF\tw\nB\tb\tact\tw\nA\tact\n",
            "量化轴越界" to "R\tw\tw\td\t2\nW\tw\t3\n",
        )
        for ((why, text) in bad) {
            try {
                PrecisionPlan.parseStrict(text)
                fail("应拒绝：$why")
            } catch (_: PrecisionPlan.InvalidPlan) {
            }
        }
        assertEquals("旧读者把 H 行当不存在：所以新配方只能经 extractFor 按新文件名取用", 0,
            PthImport.parsePlan(mixedPlan).rows.count { it.kind == 'H' })
    }

    @Test fun everyShippedTemplatePlanPassesTheStrictParser() {
        val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
        ZipFile(kit).use { z ->
            val plans = z.entries().toList().filter { it.name.endsWith(".plan") }
            assertEquals("12 套模板（v1/v2 × 32/40/48k × L35/L55）", 12, plans.size)
            for (e in plans) {
                val plan = PrecisionPlan.parseStrict(z.getInputStream(e).readBytes().toString(Charsets.UTF_8))
                val c = PrecisionPlan.counts(plan)
                val fiveStage = e.name.contains("v1_32k") || e.name.contains("v1_48k")
                val want = if (fiveStage) mapOf('R' to 393, 'W' to 171, 'B' to 170, 'A' to 312, 'F' to 52)
                    else mapOf('R' to 353, 'W' to 152, 'B' to 151, 'A' to 277, 'F' to 50)
                assertEquals("${e.name} 的 R/W/B/A/F 计数（与 Astra 规格表一致）", want, c)
            }
        }
    }

    @Test fun mixedBuildStreamsHalfAndFloatByRecipe() {
        val dir = Files.createTempDirectory("t107-f2-mix").toFile()
        try {
            val plan = PrecisionPlan.parseStrict(mixedPlan)
            val tpl = File(dir, "tpl.onnx").apply { writeBytes(byteArrayOf(8, 1, 0x12, 0)) }
            val a = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f)
            val b = floatArrayOf(0.5f, -0.5f, 1e-3f, 7f)
            val out = File(dir, "out.onnx")
            PthImport.buildMixed(plan, { sink -> sink.onWeight("a", a, listOf(2, 3)); sink.onWeight("b", b, listOf(4)) }, tpl, out)
            val want = ByteArrayOutputStream().apply {
                write(tpl.readBytes())
                write(PthImport.initMsg("a", 10, listOf(2, 3), f16Bytes(a)))
                write(PthImport.initMsg("b", 1, listOf(4), f32Bytes(b)))
            }.toByteArray()
            assertArrayEquals("模板 + H(FLOAT16) + F(FLOAT)", want, out.readBytes())
            try {
                PthImport.buildMixed(plan, { sink -> sink.onWeight("a", a, listOf(2, 3)) }, tpl, out)
                fail("缺权重必须报错")
            } catch (_: IllegalArgumentException) {
            }
            try {
                PthImport.buildMixed(plan, { sink -> sink.onWeight("a", floatArrayOf(1e6f, 0f, 0f, 0f, 0f, 0f), listOf(2, 3)); sink.onWeight("b", b, listOf(4)) }, tpl, out)
                fail("权重超出 FP16：放弃该配方")
            } catch (_: Half.Unrepresentable) {
            }
            try {
                PthImport.buildMixed(PrecisionPlan.parseStrict("R\tw\tw\td\t2\nW\tw\t0\n"), { }, tpl, out)
                fail("QDQ 配方不能走混合拼装")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun recipeKitIsTakenOnlyWhenBothDigestsMatch() {
        val dir = Files.createTempDirectory("t107-f2-kit").toFile()
        try {
            val planBytes = mixedPlan.toByteArray()
            val graphBytes = byteArrayOf(1, 2, 3, 4, 5)
            val key = RecipeKey("v2_40k", 35, Precision.OFFLINE_MIX16, 1, sha(graphBytes), sha(planBytes))
            fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bo ->
                ZipOutputStream(bo).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
            }.toByteArray()
            val good = zip("pthkit/v2_40k_L35.plan" to "R\tx\n".toByteArray(), "pthkit/${key.recipeId}.plan" to planBytes, "pthkit/${key.recipeId}.onnx" to graphBytes)
            val kit = PthTemplateKit.extractFor(ByteArrayInputStream(good), key, File(dir, "a"))
            assertNotNull(kit)
            assertArrayEquals(planBytes, kit!!.plan.readBytes())
            assertEquals("只解出命中的两项", 2, File(dir, "a").listFiles()!!.size)
            val tampered = zip("${key.recipeId}.plan" to planBytes, "${key.recipeId}.onnx" to byteArrayOf(9))
            assertNull("模板摘要不符", PthTemplateKit.extractFor(ByteArrayInputStream(tampered), key, File(dir, "b")))
            assertTrue("不留残余", File(dir, "b").listFiles()!!.isEmpty())
            assertNull("APK 没带这个配方", PthTemplateKit.extractFor(ByteArrayInputStream(zip("x.plan" to planBytes)), key, File(dir, "c")))
            assertNull("基础 QDQ 不走附图取用", PthTemplateKit.extractFor(ByteArrayInputStream(good), RecipeKey.qdq(35, "v2_40k"), File(dir, "d")))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun variantDryRunChecksTypesVoicedProbeAndExactLength() {
        assertEquals(16_800L, ModelCheck.expectedAudioLength(35, 48_000))
        assertEquals(26_400L, ModelCheck.expectedAudioLength(55, 48_000))
        assertEquals(14_000L, ModelCheck.expectedAudioLength(35, 40_000))
        assertEquals(11_200L, ModelCheck.expectedAudioLength(35, 32_000))
        val (phone, pitch, pitchf) = ModelCheck.voicedProbe(768)
        assertEquals(100 * 768, phone.size)
        assertTrue("特征非零", phone.any { it != 0f } && phone.all { it.isFinite() })
        assertTrue("有声音高", pitch.all { it > 0 } && pitchf.all { it == ModelCheck.PROBE_PITCH_HZ })
        assertArrayEquals("确定性", phone, ModelCheck.voicedProbe(768).first, 0f)
        val n = 16_800
        val shape = longArrayOf(1, 1, n.toLong())
        val ok = FloatArray(n) { ((it % 13) - 6) / 100f }
        assertNull(ModelCheck.checkAudio(shape, ok, 16_800).problem)
        assertNotNull("长度差一点也拒绝（在截长补短之前）", ModelCheck.checkAudio(longArrayOf(1, 1, 16_799), ok.copyOf(16_799), 16_800).problem)
        assertNotNull("浊音探针输出全零", ModelCheck.checkAudio(shape, FloatArray(n), 16_800).problem)
        assertNotNull("NaN", ModelCheck.checkAudio(shape, ok.copyOf().also { it[5] = Float.NaN }, 16_800).problem)
        assertNull("基础图干跑不查全零（零输入）", ModelCheck.checkAudio(shape, FloatArray(n), null).problem)
        val types = mapOf("phone" to "FLOAT", "pitch" to "INT64", "pitchf" to "FLOAT")
        assertNull(ModelCheck.checkInputTypes(types, hasPh0 = false))
        assertNotNull("锁相图缺 ph0", ModelCheck.checkInputTypes(types, hasPh0 = true))
        assertNull(ModelCheck.checkInputTypes(types + ("ph0" to "FLOAT"), hasPh0 = true))
        assertNotNull("pitch 不是 INT64", ModelCheck.checkInputTypes(types + ("pitch" to "INT32"), hasPh0 = false))
        assertNotNull("多出输入", ModelCheck.checkInputTypes(types + ("ph0" to "FLOAT"), hasPh0 = false))
    }
}
