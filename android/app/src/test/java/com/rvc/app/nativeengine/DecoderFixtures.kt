/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.DecoderShape
import com.rvc.app.pthimport.PthImport
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipFile

/** T-189 单测共用：安装包里的真实模板，配上通道很少的随机权重。 */
internal object DecoderFixtures {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private const val SPEAKER_WIDTH = 4

    fun kitBytes(leaf: String) = ZipFile(kit).use { z -> z.getInputStream(z.getEntry(leaf)).use { it.readBytes() } }

    /** 结构是真的，通道数缩小：第一层 32，后面 32、16、16…… */
    fun small(base: String): DecoderShape = DecoderShape.of(base)!!.let { real ->
        DecoderShape(real.sampleRate, 8, 32, real.stages.mapIndexed { i, s -> s.copy(channels = if (i == 0) 32 else 16) })
    }

    /** 按配方里的名字造权重，形状由结构推出来；[shape] 之外的层（编码器、流）不造。 */
    fun weights(base: String, shape: DecoderShape): Map<String, OnnxReference.Tensor> {
        val random = java.util.Random(189)
        fun draw(vararg dims: Int, size: Double) = OnnxReference.Tensor(dims.toList(), FloatArray(dims.fold(1, Int::times)) { (random.nextGaussian() * size).toFloat() })
        val rows = PthImport.parsePlan(kitBytes("${base}_L35.plan").toString(Charsets.UTF_8)).rows.filter { it.kind == 'R' }
        return rows.filter { it.name.startsWith("n.dec.") || it.name == "n.emb_g.weight" }.associate { row ->
            val parts = row.name.removePrefix("n.dec.").split('.')
            val bias = parts.last() == "bias"
            fun out(stage: Int) = if (stage < 0) shape.first else shape.stages[stage].channels
            row.name to when {
                row.name == "n.emb_g.weight" -> draw(3, SPEAKER_WIDTH, size = 1.0)
                parts[0] == "m_source" -> if (bias) draw(1, size = 0.05) else OnnxReference.Tensor(listOf(1, 1), floatArrayOf(1.7f))
                parts[0] == "cond" -> if (bias) draw(shape.first, size = 0.05) else draw(shape.first, SPEAKER_WIDTH, 1, size = 0.1)
                parts[0] == "conv_pre" -> if (bias) draw(shape.first, size = 0.05) else draw(shape.first, shape.features, 7, size = 1 / Math.sqrt(7.0 * shape.features))
                parts[0] == "conv_post" -> draw(1, out(shape.stages.size - 1), 7, size = 0.5 / Math.sqrt(7.0 * out(shape.stages.size - 1)))
                parts[0] == "ups" -> parts[1].toInt().let { i -> val s = shape.stages[i]; if (bias) draw(s.channels, size = 0.05) else draw(out(i - 1), s.channels, s.taps, size = 1.2 / Math.sqrt(out(i - 1) * s.taps.toDouble() / s.up)) }
                parts[0] == "noise_convs" -> parts[1].toInt().let { i -> val taps = row.dims.last(); if (bias) draw(out(i), size = 0.05) else draw(out(i), 1, taps, size = 3 / Math.sqrt(taps.toDouble())) }
                else -> { val c = out(parts[1].toInt() / 3); if (bias) draw(c, size = 0.05) else draw(c, c, row.dims.last(), size = 0.45 / Math.sqrt(c * row.dims.last().toDouble())) }
            }
        }
    }

    fun resampler(base: String): FloatArray {
        val constant = OnnxPieces(ByteBuffer.wrap(kitBytes("${base}_L35_f32.onnx")))
        if ("rs.weight" !in constant.constants) return FloatArray(0)
        return constant.values("rs.weight").asFloatBuffer().let { b -> FloatArray(b.remaining()) { b.get() } }
    }
}
