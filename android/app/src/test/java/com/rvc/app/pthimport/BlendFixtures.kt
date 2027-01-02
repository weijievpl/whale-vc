/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import com.rvc.app.nativeengine.DecoderFixtures
import com.rvc.app.nativeengine.FaissIvfIndex
import com.rvc.app.nativeengine.OnnxPieces
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/** T-239 单测共用：安装包里的真实模板、导入时真正的写法，配上很小的随机权重，装成一个个音色。 */
internal class BlendFixtures(private val work: File) {
    class Weight(val dims: List<Int>, val data: FloatArray)

    private var files = 0
    private fun scratch() = File(work, "scratch-${files++}")

    /** 一个音色的全部权重。声码器的形状照真的缩小，别的每张只留几个数；同一个 [seed] 出来的一样。 */
    fun weights(base: String, seed: Long): Map<String, Weight> {
        val random = Random(seed)
        val plan = PthImport.parsePlan(DecoderFixtures.kitBytes("${base}_L35.plan").toString(Charsets.UTF_8))
        val decoder = DecoderFixtures.weights(base, DecoderFixtures.small(base))
        return plan.rows.filter { it.kind == 'R' }.associate { row ->
            val dims = decoder[row.name]?.dims?.toList() ?: if (row.dims.size == 1) listOf(4) else listOf(4) + row.dims.drop(1).map { minOf(it, 2) }
            row.name to Weight(dims, FloatArray(dims.fold(1, Int::times)) { (random.nextGaussian() * 0.2).toFloat() })
        }
    }

    /** 用导入时的那几步写出一档 8 位模型；激活的范围也由 [seed] 定，[dead] 那个从没动过。 */
    fun generator(out: File, base: String, tier: String, weights: Map<String, Weight>, seed: Long, dead: String? = null): File {
        fun kit(leaf: String) = scratch().apply { writeBytes(DecoderFixtures.kitBytes(leaf)) }
        val plan = PthImport.parsePlan(DecoderFixtures.kitBytes("${base}_$tier.plan").toString(Charsets.UTF_8))
        val quantized = scratch()
        val pending = PthImport.assemble(plan, { sink -> for ((name, w) in weights) sink.onWeight(name, w.data, w.dims) }, kit("${base}_${tier}_f32.onnx"), scratch(), quantized)
        val random = Random(seed + 7)
        val names = plan.rows.filter { it.kind == 'A' }.map { it.name }
        val low = names.associateWith { if (it == dead) 0f else -random.nextFloat() * 3 }
        val high = names.associateWith { if (it == dead) 0f else 0.1f + random.nextFloat() * 3 }
        PthImport.finish(plan, kit("${base}_${tier}_qdq.onnx"), PthImport.Ranges(low, high), pending, quantized, out)
        return out
    }

    fun decoder(dir: File, base: String, weights: Map<String, Weight>): File = File(dir, FastDecoder.FILE).also { file ->
        val pack = DecoderPack(DecoderFixtures.small(base), file)
        for ((name, w) in weights) pack.offer(name, w.data, w.dims)
        pack.finish(DecoderFixtures.resampler(base))
    }

    /** 32 位的索引，每组 [each] 条，第一个数写着 [mark] 和它是第几条，合成以后还认得出是谁的。 */
    fun index(out: File, dim: Int, lists: Int, each: Int, mark: Float, seed: Long = 3): File {
        val random = Random(seed)
        val rows = lists * each
        val file = ByteBuffer.allocate(FaissIvfIndex.HEADER_BYTES + 4 * (lists + 1 + lists * dim + rows + rows * dim)).order(ByteOrder.LITTLE_ENDIAN)
        file.put(FaissIvfIndex.MAGIC).putInt(lists).putInt(dim).putInt(rows)
        for (list in 0..lists) file.putInt(list * each)
        repeat(lists) { list -> repeat(dim) { j -> file.putFloat(if (j == 0) mark else list.toFloat()) } }
        repeat(rows) { file.putInt(it) }
        repeat(rows) { row -> repeat(dim) { j -> file.putFloat(if (j == 0) mark + row / 65536f else row / each + random.nextFloat() * 0.1f) } }
        return out.apply { writeBytes(file.array()) }
    }

    /** 装进 [filesDir] 的一个音色。[tiers] 写 L35、L55。 */
    fun install(
        filesDir: File, id: String, base: String = "v2_48k", seed: Long, tiers: List<String> = listOf("L35"), fast: Boolean = true, rows: Int = 0,
        weights: Map<String, Weight> = weights(base, seed), dead: String? = null,
    ): RoleInfo {
        val staged = File(RoleManager.rolesDir(filesDir), "${PthInstall.STAGE_PREFIX}$id-1").apply { mkdirs() }
        val made = tiers.associateWith { generator(File(staged, id + if (it == "L35") PthInstall.suffixes[0] else PthInstall.suffixes[1]), base, it, weights, seed, dead) }
        if (fast) decoder(staged, base, weights)
        val (version, rate) = base.split('_')
        val sampleRate = rate.removeSuffix("k").toInt() * 1000
        val index = if (rows == 0) null else index(File(staged, IndexConvert.FILE_NAME), if (version == "v1") 256 else 768, lists = 4, each = rows / 4, mark = seed.toFloat())
        RoleManager.registerImportedRoleDetailed(
            filesDir, id, made["L35"], made["L55"], index, sampleRate, version, allowSingleTier = true, outputSampleRates = made.values.associate { it.name to 48_000 },
            info = PthImport.Info(version, sampleRate, 1, emptyList(), trained = 1),
        )
        return voices(filesDir).first { it.modelId == id }
    }

    fun voices(filesDir: File): List<RoleInfo> = LinkedHashMap<String, RoleInfo>().also { RoleManager.scanPackagedRoles(RoleManager.rolesDir(filesDir), it) }.values.toList()
}

/** 读回一份 8 位模型里的数，口径和 ORT 一样。 */
internal class BlendReading(file: File) {
    val pieces = OnnxPieces(ByteBuffer.wrap(file.readBytes()))

    fun floats(name: String): FloatArray = pieces.values(name).asFloatBuffer().let { from -> FloatArray(from.remaining()).also(from::get) }
    fun raw(name: String): List<Byte> = pieces.read(pieces.constants.getValue(name).raw!!).toList()

    /** 还原成浮点的权重；[name] 是配方里的名字。 */
    fun weight(name: String): FloatArray {
        val scale = floats("${name}_scale")
        val codes = pieces.values("${name}_quantized")
        val inner = codes.remaining() / scale.size
        return FloatArray(codes.remaining()) { codes.get(it) * scale[it / inner] }
    }

    fun bias(name: String): FloatArray {
        val scale = floats("${name}_quantized_scale")
        val codes = pieces.values("${name}_quantized")
        return FloatArray(scale.size) { codes.getInt(4 * it) * scale[it] }
    }

    /** 一个激活装得下的最小值和最大值。 */
    fun range(name: String): Pair<Float, Float> {
        val scale = floats("${name}_scale")[0]
        val zero = pieces.values("${name}_zero_point").get().toInt() and 0xff
        return -zero * scale to (255 - zero) * scale
    }
}
