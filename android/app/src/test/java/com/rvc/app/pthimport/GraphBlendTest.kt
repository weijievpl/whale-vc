/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.nativeengine.DecoderFixtures
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-239：几份 8 位模型按份额调成一份。用安装包里的真实模板和导入时真正的写法造模型。 */
class GraphBlendTest {
    @get:Rule val folder = TemporaryFolder()
    private val fixtures by lazy { BlendFixtures(folder.newFolder()) }
    private val base = "v2_48k"
    private val plan = PthImport.parsePlan(DecoderFixtures.kitBytes("${base}_L35.plan").toString(Charsets.UTF_8))
    private fun names(kind: Char) = plan.rows.filter { it.kind == kind }.map { it.name }

    private fun model(seed: Long, tier: String = "L35", base: String = this.base, dead: String? = null): File =
        fixtures.generator(folder.newFile(), base, tier, fixtures.weights(base, seed), seed, dead)

    private fun blend(vararg parts: Pair<File, Double>, sameTier: List<Boolean> = parts.map { true }): BlendReading = BlendReading(
        folder.newFile().also { out -> out.outputStream().use { GraphBlend(parts.map { it.first }, parts.map { it.second }.toDoubleArray(), sameTier).write(it) } },
    )

    @Test fun aVoiceMixedWithItselfDoesNotChangeByASingleByte() {
        val file = model(1)
        val before = BlendReading(file)
        val after = blend(file to 0.3, file to 0.7)
        assertEquals(before.pieces.constants.keys, after.pieces.constants.keys)
        for (name in before.pieces.constants.keys) assertEquals(name, before.raw(name), after.raw(name))
        assertEquals("图一个节点不少", before.pieces.nodes.map { it.name }, after.pieces.nodes.map { it.name })
        assertEquals(before.pieces.inputs.keys, after.pieces.inputs.keys)
    }

    @Test fun everyWeightIsTheWeightedSumOfItsSources() {
        val a = model(1)
        val b = model(2)
        val (x, y) = BlendReading(a) to BlendReading(b)
        val mixed = blend(a to 0.3, b to 0.7)
        fun near(name: String, step: (Int) -> Float, read: BlendReading.(String) -> FloatArray) {
            val (p, q) = x.read(name) to y.read(name)
            val got = mixed.read(name)
            assertEquals(name, p.size, got.size)
            for (k in got.indices) assertEquals("$name[$k]", 0.3f * p[k] + 0.7f * q[k], got[k], step(k) * 0.51f + 1e-6f)
        }
        assertEquals(152, names('W').size)
        for (name in names('W')) {
            val scale = mixed.floats("${name}_scale")
            val inner = mixed.weight(name).size / scale.size
            near(name, { scale[it / inner] }) { weight(it) }
        }
        for (name in names('B')) mixed.floats("${name}_quantized_scale").let { scale -> near(name, { scale[it] }) { bias(it) } }
        for (name in names('F')) near(name, { 0f }) { floats(it) }
    }

    @Test fun biasesKeepTheScaleTheConvolutionExpects() {
        val mixed = blend(model(1) to 0.5, model(2) to 0.2, model(3) to 0.3)
        for (row in plan.rows.filter { it.kind == 'B' }) {
            val activation = mixed.floats("${row.src}_scale")[0]
            val weight = mixed.floats("${row.algo}_scale")
            assertArrayEquals(row.name, FloatArray(weight.size) { activation * weight[it] }, mixed.floats("${row.name}_quantized_scale"), 0f)
        }
    }

    @Test fun activationsHoldWhatEverySourceHeld() {
        val dead = names('A').first { "/dec/" in it }
        val sources = listOf(model(1, dead = dead), model(2), model(3))
        val readings = sources.map(::BlendReading)
        val mixed = blend(*sources.map { it to 1.0 / 3 }.toTypedArray())
        for (name in names('A')) {
            val (low, high) = mixed.range(name)
            val step = (high - low) / 255
            val alive = readings.filterIndexed { i, _ -> name != dead || i > 0 }.map { it.range(name) }
            assertEquals("$name 的下限", alive.minOf { it.first }, low, step)
            assertEquals("$name 的上限", alive.maxOf { it.second }, high, step)
        }
        assertTrue("从没动过的那个写着 0 到 255，不能当真", mixed.range(dead).second < 10f)
        val (real, zero) = PthImport.activationScale(0f, 255f)
        assertTrue("真的正好 0 到 255 的，和从没动过的分得开，也还装得下", real > 1f && (255 - zero) * real >= 255f)
        assertEquals(1f to 0, PthImport.activationScale(0f, 0f))
    }

    @Test fun moreOfAVoiceBringsEveryWeightCloserToIt() {
        val a = model(1)
        val b = model(2)
        val target = BlendReading(b)
        val checked = names('W').filter { ".dec." in ".$it" }.take(20) + "n.dec.ups.0.weight"
        fun BlendReading.any(name: String) = if (name in names('F')) floats(name) else weight(name)
        var before = Double.MAX_VALUE
        for (share in listOf(0.1, 0.3, 0.5, 0.7, 0.9)) {
            val mixed = blend(a to 1 - share, b to share)
            val away = checked.sumOf { name -> mixed.any(name).zip(target.any(name)) { p, q -> abs(p - q).toDouble() }.sum() }
            assertTrue("$share 时离得更近", away < before * 0.95)
            before = away
        }
    }

    @Test fun voicesBuiltDifferentlyAreRefusedWithAReason() {
        val mine = model(1)
        for (other in listOf(model(2, base = "v2_40k"), model(2, base = "v1_48k"), model(2, tier = "L55"))) {
            val said = assertThrows(BlendRefused::class.java) { blend(mine to 0.5, other to 0.5) }.message.orEmpty()
            assertTrue(said, said.startsWith("这几个音色的内部结构不一样"))
        }
    }

    @Test fun theOtherTierCanLendItsWeights() {
        val long = model(2, tier = "L55")
        val mixed = blend(model(1) to 0.5, long to 0.5, sameTier = listOf(true, false))
        val straight = blend(model(1) to 0.5, model(2) to 0.5)
        for (name in names('F') + names('W').map { "${it}_quantized" }) assertEquals(name, straight.raw(name), mixed.raw(name))
        assertEquals("图还是第一份那一档", straight.pieces.nodes.map { straight.pieces.read(it.body).toList() }, mixed.pieces.nodes.map { mixed.pieces.read(it.body).toList() })
    }

    @Test fun itStopsAsSoonAsItIsTold() {
        var steps = 0
        val out = ByteArrayOutputStream()
        assertThrows(PthImportCancelled::class.java) {
            GraphBlend(listOf(model(1), model(2)), doubleArrayOf(0.5, 0.5)).write(out) { done -> assertTrue(done in 0f..1f); if (++steps == 40) throw PthImportCancelled() }
        }
        assertEquals(40, steps)
    }

    /** 同一份 .pth 做出来的快速声码器和 8 位模型是一个声音；调过色以后也得是。 */
    @Test fun theFastDecoderStaysTheSameVoiceAsTheModel() {
        val weights = listOf(1L, 2L).map { fixtures.weights(base, it) }
        val shares = doubleArrayOf(0.35, 0.65)
        val packs = weights.map { checkNotNull(DecoderPack.open(fixtures.decoder(folder.newFolder(), base, it))) }
        val graph = GraphBlend(weights.mapIndexed { i, w -> fixtures.generator(folder.newFile(), base, "L35", w, i + 1L) }, shares)
        assertNull("写完才知道是哪个音色", graph.voice)
        graph.write(ByteArrayOutputStream())
        val made = folder.newFile()
        DecoderPack.blend(packs, shares, graph.voice!!, graph.speakerShift()!!, made)
        val got = DecoderPack.open(made)!!
        assertTrue("整个文件的摘要是新算的", DecoderPack.intact(made, got))

        // 裁判：先把 .pth 里的浮点权重调好，再照导入那样做一份。
        val summed = weights[0].mapValues { (name, w) -> BlendFixtures.Weight(w.dims, FloatArray(w.data.size) { (shares[0] * w.data[it] + shares[1] * weights[1].getValue(name).data[it]).toFloat() }) }
        val wanted = DecoderPack.open(fixtures.decoder(folder.newFolder(), base, summed))!!
        assertEquals("认得出是同一个音色", wanted.voice, got.voice)
        for (at in got.halvesAt until got.data.remaining() step 2) {
            assertEquals("第 $at 字节", Half.toFloat(wanted.data.getShort(at)), Half.toFloat(got.data.getShort(at)), 5e-3f)
        }
        for (at in got.floatsAt until got.floatsAt + 4 * got.shape.floats step 4) assertEquals(wanted.data.getFloat(at), got.data.getFloat(at), 1e-6f)
        val naive = folder.newFile().also { DecoderPack.blend(packs, shares, graph.voice!!, FloatArray(got.shape.first), it) }
        assertTrue("不补那一项，第一层就差得远", DecoderPack.open(naive)!!.let { plain ->
            (got.halvesAt until got.data.remaining() step 2).maxOf { abs(Half.toFloat(wanted.data.getShort(it)) - Half.toFloat(plain.data.getShort(it))) } > 0.01f
        })
    }

    @Test fun aFastDecoderMixedWithItselfStaysTheSame() {
        val pack = DecoderPack.open(fixtures.decoder(folder.newFolder(), base, fixtures.weights(base, 1)))!!
        val made = folder.newFile()
        val mark = ByteArray(32) { pack.data.get(128 + it) }
        DecoderPack.blend(listOf(pack, pack, pack), doubleArrayOf(0.2, 0.5, 0.3), mark, FloatArray(pack.shape.first), made)
        assertArrayEquals(ByteArray(pack.data.remaining()) { pack.data.get(it) }, made.readBytes())
        val other = DecoderPack.open(fixtures.decoder(folder.newFolder(), "v2_40k", fixtures.weights("v2_40k", 1)))!!
        assertThrows(DecoderPack.Unfit::class.java) { DecoderPack.blend(listOf(pack, other), doubleArrayOf(0.5, 0.5), mark, FloatArray(pack.shape.first), folder.newFile()) }
    }
}
