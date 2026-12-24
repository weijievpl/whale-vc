/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.NoticePolicy
import com.rvc.app.NoticeTone
import com.rvc.app.nativeengine.HostNativeBuild
import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：Applio 导出的 .pth 直接能用；用了别的声码器或特征的，转换前就说清楚是哪一项。 */
class ApplioImportTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }

    private fun <R> withPth(root: Map<String, Any?>, half: Boolean = true, block: (PthImport.Pth) -> R): R {
        val dir = createTempDirectory("applio").toFile()
        try {
            return PthImport.openPth(PthFixture.write(File(dir, "voice.pth"), root, half)).use { block(it) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun info(vararg fields: Pair<String, Any?>): PthImport.Info = withPth(mapOf(*fields)) { PthImport.info(it) }
    private fun read(p: PthImport.Pth, plan: String): Map<String, FloatArray> =
        HashMap<String, FloatArray>().also { out -> PthImport.weightsToSink(p, PthImport.parsePlan(plan)) { name, data, _ -> out[name] = data } }

    // ---- 单说话人 ----

    @Test fun aSingleVoiceModelIsFilledUpToTheTemplate() {
        val wanted = ZipFile(kit).use { z ->
            z.getInputStream(z.getEntry("v2_40k_L35.plan")).bufferedReader().readLines().single { it.startsWith("R\t") && it.contains("\temb_g.weight\t") }
        }
        assertTrue("模板要的就是 109 行：$wanted", wanted.endsWith("109,256"))
        for (speakers in listOf(1, 4, 109, 130)) {
            withPth(mapOf("weight" to mapOf("emb_g.weight" to PthFixture.noise(speakers, 256)))) { p ->
                assertEquals(speakers, PthImport.info(p).speakers)
                assertEquals("109 行是 RVC 的固定表，说不出训练了几个人", if (speakers == 109) 0 else speakers, PthImport.info(p).trained)
                val table = read(p, wanted).values.single()
                assertEquals(109 * 256, table.size)
                fun row(i: Int) = table.copyOfRange(i * 256, (i + 1) * 256)
                val source = FloatArray(speakers * 256).also { all ->
                    PthImport.weightsToSink(p, PthImport.parsePlan("R\tx\temb_g.weight\tplain\t$speakers,256")) { _, data, _ -> data.copyInto(all) }
                }
                for (i in 0 until 109) {
                    val from = if (i < speakers) i else 0
                    assertArrayEquals("$speakers 人的模型第 $i 行", source.copyOfRange(from * 256, (from + 1) * 256), row(i), 0f)
                }
            }
        }
    }

    /** 补出来的行不影响声音，前提是模板真的只读第 0 行。 */
    @Test fun everyTemplateReadsOnlyTheFirstVoice() {
        ZipFile(kit).use { z ->
            val graphs = z.entries().toList().filter { it.name.endsWith(".onnx") }
            assertEquals(24, graphs.size)
            for (entry in graphs) {
                val nodes = OnnxGraph.read(z.getInputStream(entry).readBytes()).nodes
                val users = nodes.filter { "n.emb_g.weight" in it.inputs }
                assertEquals("${entry.name} 只有一处用到说话人表", listOf("Gather"), users.map { it.op })
                val index = nodes.single { users.single().inputs[1] in it.outputs }
                assertEquals("Constant", index.op)
                val attribute = OnnxGraph.scan(index.raw).single { it.field == 5 }
                val tensor = OnnxGraph.scan(index.raw, attribute.payloadStart, attribute.end).single { it.field == 5 }
                val raw = OnnxGraph.scan(index.raw, tensor.payloadStart, tensor.end).single { it.field == 9 }
                assertArrayEquals("${entry.name} 取的是第 0 行", ByteArray(8), index.raw.copyOfRange(raw.payloadStart, raw.end))
            }
        }
    }

    // ---- 声码器与特征 ----

    @Test fun otherVocodersAreNamedBeforeAnythingIsConverted() {
        fun refusal(vararg fields: Pair<String, Any?>) = PthConvert.checkAdmissible(info("version" to "v2", "sr" to 40000, *fields))
        val standard = mapOf("dec.conv_pre.weight" to PthFixture.noise(1), "dec.ups.0.weight_g" to PthFixture.noise(1), "dec.resblocks.0.convs1.0.weight_g" to PthFixture.noise(1), "dec.noise_convs.0.weight" to PthFixture.noise(1), "dec.m_source.l_linear.weight" to PthFixture.noise(1))
        assertNull("Applio 的默认声码器", refusal("vocoder" to "HiFi-GAN", "weight" to standard))
        assertNull("老模型没写", refusal("weight" to standard))
        for (name in listOf("RefineGAN", "RingFormer_v1", "APEX-GAN")) {
            val why = refusal("vocoder" to name, "weight" to standard).orEmpty()
            assertTrue("说出是哪一种：$why", why.contains("用的是 $name 声码器"))
            assertTrue("说出在哪里改：$why", why.contains("Applio") && why.contains("把声码器选成 HiFi-GAN"))
            assertEquals("按失败提示显示", NoticeTone.ERROR, NoticePolicy.classify(why))
        }
        val silent = mapOf(
            "dec.mel_conv.weight_g" to " RefineGAN 声码器",
            "dec.upsample_conv_blocks.0.input_conv.weight" to " RefineGAN 声码器",
            "dec.conformers.0.attn.weight" to " RingFormer 声码器",
            "dec.phase_convs.0.weight" to " APEX-GAN 声码器",
            "dec.snakes.0.alpha" to "非标准声码器",
            "dec.resblocks.0.acts1.0.alpha" to "非标准声码器",
        )
        for ((tensor, name) in silent) {
            val why = refusal("weight" to standard + (tensor to PthFixture.noise(1))).orEmpty()
            assertTrue("没写也能从张量认出来：$tensor → $why", why.contains(name))
            assertTrue("写成标准款也骗不过去", refusal("vocoder" to "HiFi-GAN", "weight" to standard + (tensor to PthFixture.noise(1))) == why)
        }
    }

    /** T-133：MRF 款能转了。名字和张量说法不一时看张量，因为选哪套模板由张量决定。 */
    @Test fun mrfIsRecognisedHoweverTheFileNamesIt() {
        val mix = PthTraits.SOURCE_MIX to PthFixture.noise(1, 9)
        val mrf = mapOf("dec.mrfs.0.0.layers.0.conv1.weight_g" to PthFixture.noise(1), mix)
        for (said in listOf("MRF HiFi-GAN", "MRF-HiFi-GAN", "HiFi-GAN", null)) {
            val found = info("version" to "v2", "sr" to 40000, "vocoder" to said, "weight" to mrf)
            assertEquals("写的是 $said", PthTraits.MRF_VOCODER, found.vocoder)
            assertNull(PthConvert.checkAdmissible(found))
        }
        withPth(mapOf("weight" to mrf)) { assertEquals("基频加 8 条泛音", 9, PthTraits.harmonics(it.shapes)) }
        val plain = info("vocoder" to "MRF HiFi-GAN", "weight" to mapOf("dec.resblocks.0.convs1.0.weight_g" to PthFixture.noise(1)))
        assertEquals("名字写错了，权重是标准款", PthTraits.STANDARD_VOCODER, plain.vocoder)

        val convert = HostNativeBuild.appFile("src/main/java/com/rvc/app/pthimport/PthConvert.kt").readText()
        val unpacked = convert.indexOf("PthTemplateKit.extractNeeded(")
        val rewritten = convert.indexOf("MrfTemplate.rewrite(kit, it, harmonics)")
        assertTrue("模板解出来就改，之后每一步用的都是改好的", unpacked in 0 until rewritten && rewritten < convert.indexOf("kit.plan("))
    }

    @Test fun modelsTrainedOnOtherFeaturesAreRefusedWithTheReason() {
        fun refusal(embedder: Any?) = PthConvert.checkAdmissible(info("version" to "v2", "sr" to 48000, "embedder_model" to embedder))
        for (same in listOf("contentvec", "ContentVec", "custom", "", null)) assertNull("$same", refusal(same))
        for (other in listOf("spin", "spin-v2", "chinese-hubert-base", "japanese-hubert-base", "korean-hubert-base")) {
            val why = refusal(other).orEmpty()
            assertTrue(why, why.contains("按 $other 特征训练") && why.contains("ContentVec") && why.contains("选成 contentvec"))
            assertEquals(NoticeTone.ERROR, NoticePolicy.classify(why))
        }
    }

    // ---- 字段写法不同，意思一样 ----

    @Test fun applioWritesTheSameFactsDifferently() {
        val v2 = mapOf("enc_p.emb_phone.weight" to PthFixture.noise(192, 768), "enc_p.emb_pitch.weight" to PthFixture.noise(256, 192))
        val v1 = mapOf("enc_p.emb_phone.weight" to PthFixture.noise(192, 256), "enc_p.emb_pitch.weight" to PthFixture.noise(256, 192))
        assertEquals("采样率写成数字", 40000, info("sr" to 40000).sr)
        assertEquals("采样率写成文字", 48000, info("sr" to "48k").sr)
        assertEquals("音高写成真 / 假", listOf(1, 0), listOf(true, false).map { info("f0" to it).f0 })
        assertEquals("音高写成 0 / 1", listOf(1, 0), listOf(1, 0).map { info("f0" to it).f0 })
        assertEquals("没写就看有没有音高表", 0, info("weight" to v2 - "enc_p.emb_pitch.weight").f0)
        assertEquals(1, info("weight" to v2).f0)
        assertEquals("写着有，权重里却没有，以权重为准", 0, info("f0" to true, "weight" to v2 - "enc_p.emb_pitch.weight").f0)
        assertEquals("版本漏写时看特征宽度", "v2", info("weight" to v2).version)
        assertEquals("v1", info("weight" to v1).version)
        assertEquals("写反了也以张量为准", "v2", info("version" to "v1", "weight" to v2).version)
        assertEquals("不认识的版本不猜", "v3", info("version" to "v3", "weight" to v2).version)
    }

    /** 新版 PyTorch 换了权重归一化两半的名字；还有的工具导出前已经合成一张。三种写法读出来要一样。 */
    @Test fun allThreeWaysOfStoringANormalisedWeightReadTheSame() {
        val g = PthFixture.Weight(2, 1, 1) { listOf(10f, 2f)[it] }
        val v = PthFixture.Weight(2, 1, 2) { listOf(3f, 4f, 0f, 5f)[it] }
        val plan = "R\tn.up\tdec.ups.0.weight\twn\t2,1,2"
        val expected = floatArrayOf(6f, 8f, 0f, 2f)
        val stored = listOf(
            mapOf("dec.ups.0.weight_g" to g, "dec.ups.0.weight_v" to v),
            mapOf("dec.ups.0.parametrizations.weight.original0" to g, "dec.ups.0.parametrizations.weight.original1" to v),
            mapOf("dec.ups.0.weight" to PthFixture.Weight(2, 1, 2) { expected[it] }),
        )
        for (weight in stored) for (half in listOf(true, false)) {
            withPth(mapOf("weight" to weight), half) { p -> assertArrayEquals(weight.keys.toString(), expected, read(p, plan).getValue("n.up"), 1e-6f) }
        }
    }
}
