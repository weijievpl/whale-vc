/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.OutputStream

/**
 * T-107 F2（Astra v0.9.6 规格 2A）：精度配方的严格解析与 binary16 写入，纯 JVM。
 *
 * 旧的 [PthImport.parsePlan] 会静默跳过不认识的行；新配方（含 `H` 行）必须走 [parseStrict]：
 * 未识别类型、格式错误、重复、缺去向、H/F 同时出现一律拒绝，旧读者不会误吃新配方。
 *
 * 配方行（制表符分隔）：
 * - `R  名  源  算法  维度`：要从 .pth 还原的浮点权重；
 * - `W  名  轴`：INT8 逐通道量化权重；`B  名  激活  配对权重`：INT32 量化偏置；`A  名`：激活校准；
 * - `F  名`：按 FLOAT 写入；`H  名`：按 FLOAT16 写入（混合精度新增）。
 * 每个 R 恰有一个去向（W / B / F / H 之一），每个 W / B / F / H 都必须有对应的 R。
 */
object PrecisionPlan {
    class InvalidPlan(message: String) : IllegalArgumentException(message)

    private val KINDS = setOf("R", "W", "B", "A", "F", "H")

    fun parseStrict(text: String): PthImport.Plan {
        val rows = ArrayList<PthImport.PlanRow>()
        val seen = HashSet<String>()
        for ((index, raw) in text.lineSequence().withIndex()) {
            val ln = raw.trimEnd('\r')
            if (ln.isBlank()) continue
            val p = ln.split('\t')
            val kind = p[0]
            fun bad(why: String): Nothing = throw InvalidPlan("配方第 ${index + 1} 行$why：$ln")
            if (kind !in KINDS) bad("类型未识别")
            if (p.size < 2 || p[1].isEmpty()) bad("缺名称")
            if (!seen.add("$kind\u0000${p[1]}")) bad("重复")
            rows += when (kind) {
                "R" -> {
                    if (p.size < 5) bad("字段不足")
                    val dims = p[4].split(',').filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: bad("维度非法") }
                    if (dims.isEmpty() || dims.any { it <= 0 }) bad("维度非法")
                    PthImport.PlanRow('R', p[1], p[2], p[3], dims)
                }
                "W" -> {
                    if (p.size < 3) bad("字段不足")
                    val axis = p[2].toIntOrNull()?.takeIf { it >= 0 } ?: bad("量化轴非法")
                    PthImport.PlanRow('W', p[1], axis.toString(), "", emptyList())
                }
                "B" -> {
                    if (p.size < 4 || p[2].isEmpty() || p[3].isEmpty()) bad("字段不足")
                    PthImport.PlanRow('B', p[1], p[2], p[3], emptyList())
                }
                else -> PthImport.PlanRow(kind[0], p[1], "", "", emptyList())
            }
        }
        validate(rows)
        return PthImport.Plan(rows)
    }

    private fun validate(rows: List<PthImport.PlanRow>) {
        val byKind = rows.groupBy { it.kind }.mapValues { (_, v) -> v.map { it.name }.toSet() }
        val r = byKind['R'].orEmpty()
        val sinks = listOf('W', 'B', 'F', 'H')
        for (name in r) {
            val dest = sinks.filter { name in byKind[it].orEmpty() }
            if (dest.size != 1) throw InvalidPlan("权重 $name 的去向必须恰好一个（W / B / F / H），实际 ${dest.joinToString("/").ifEmpty { "无" }}")
        }
        for (k in sinks) for (name in byKind[k].orEmpty()) {
            if (name !in r) throw InvalidPlan("$k 行 $name 没有对应的 R 行")
        }
        val w = byKind['W'].orEmpty()
        val a = byKind['A'].orEmpty()
        for (row in rows.filter { it.kind == 'B' }) {
            if (row.algo !in w) throw InvalidPlan("偏置 ${row.name} 的配对权重 ${row.algo} 不是量化权重")
            if (row.src !in a) throw InvalidPlan("偏置 ${row.name} 的激活 ${row.src} 未声明校准")
        }
        for (row in rows.filter { it.kind == 'W' }) {
            val dims = rows.first { it.kind == 'R' && it.name == row.name }.dims
            if (row.src.toInt() >= dims.size) throw InvalidPlan("量化轴 ${row.src} 超出 ${row.name} 的维度 $dims")
        }
    }

    /** 配方各类行数（与 Astra 规格表口径一致：R/W/B/A/F，外加 H）。 */
    fun counts(plan: PthImport.Plan): Map<Char, Int> = plan.rows.groupingBy { it.kind }.eachCount()

    /** 是否需要激活校准（纯 H/F 混合配方跳过 QDQ 校准与中间 FP32 全图）。 */
    fun needsCalibration(plan: PthImport.Plan): Boolean = plan.rows.any { it.kind == 'A' || it.kind == 'W' || it.kind == 'B' }
}

/**
 * IEEE 754 binary16（小端），最近偶数舍入。超出 65504 或非有限值不可表示：抛 [Unrepresentable]，
 * 调用方放弃该配方（退回基础图），绝不静默饱和成 ±65504 或 Inf。
 */
object Half {
    class Unrepresentable(message: String) : IllegalArgumentException(message)

    const val MAX = 65504f

    fun fromFloat(f: Float): Short {
        if (!f.isFinite()) throw Unrepresentable("非有限值无法写成 FP16：$f")
        val bits = java.lang.Float.floatToRawIntBits(f)
        val sign = (bits ushr 16) and 0x8000
        val absBits = bits and 0x7fffffff
        if (absBits == 0) return sign.toShort()
        val exp = (absBits ushr 23) - 127
        var mant = absBits and 0x7fffff
        if (exp > 15) throw Unrepresentable("超出 FP16 范围（±$MAX）：$f")
        if (exp >= -14) {
            // 正规数：保留 10 位尾数，按最近偶数舍入。
            var h = ((exp + 15) shl 10) or (mant ushr 13)
            val rest = mant and 0x1fff
            if (rest > 0x1000 || (rest == 0x1000 && (h and 1) == 1)) h++
            if (h >= 0x7c00) throw Unrepresentable("超出 FP16 范围（±$MAX）：$f")
            return (sign or h).toShort()
        }
        // 次正规数（含舍入到 0 或最小正规数）。
        if (exp < -25) return sign.toShort()
        // 值 = M × 2^(exp−23)，M 含隐含位；次正规 m = 值 × 2^24 = M >> (−exp − 1)。进位到 0x400 即最小正规数，编码天然正确。
        mant = mant or 0x800000
        val s = -exp - 1
        var h = mant ushr s
        val rem = mant and ((1 shl s) - 1)
        val half = 1 shl (s - 1)
        if (rem > half || (rem == half && (h and 1) == 1)) h++
        return (sign or h).toShort()
    }

    fun toFloat(h: Short): Float {
        val x = h.toInt() and 0xffff
        val sign = if (x and 0x8000 != 0) -1f else 1f
        val exp = (x ushr 10) and 0x1f
        val mant = x and 0x3ff
        return when (exp) {
            0 -> sign * mant * Math.scalb(1f, -24)
            0x1f -> if (mant == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
            else -> sign * (1f + mant / 1024f) * Math.scalb(1f, exp - 15)
        }
    }

    /** 分块写小端 binary16：每块最多 [chunk] 个元素，只占一块临时字节。 */
    fun writeLE(data: FloatArray, out: OutputStream, chunk: Int = 8192) {
        require(chunk > 0)
        val buf = ByteArray(minOf(chunk, maxOf(data.size, 1)) * 2)
        var i = 0
        while (i < data.size) {
            val n = minOf(chunk, data.size - i)
            for (k in 0 until n) {
                val h = fromFloat(data[i + k]).toInt()
                buf[2 * k] = (h and 0xff).toByte()
                buf[2 * k + 1] = ((h ushr 8) and 0xff).toByte()
            }
            out.write(buf, 0, 2 * n)
            i += n
        }
    }
}

/**
 * 流式写 ONNX initializer（ModelProto.graph.initializer 的拼接片段），与 [PthImport.initMsg] 字节等价，
 * 但原始数据按块直接写出：不再同时常驻「整份原始字节 + 序列化副本」。
 */
object InitializerWriter {
    const val FLOAT = 1
    const val FLOAT16 = 10

    private fun varintSize(v0: Long): Int {
        var v = v0
        var n = 1
        while (v and 0x7fL.inv() != 0L) { v = v ushr 7; n++ }
        return n
    }

    private fun writeVarint(o: OutputStream, v0: Long) {
        var v = v0
        while (true) {
            if (v and 0x7fL.inv() == 0L) { o.write(v.toInt()); return }
            o.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun tagged(o: OutputStream, field: Int, wire: Int) = writeVarint(o, ((field shl 3) or wire).toLong())

    /** 写一个张量 initializer；[rawBytes] 必须等于 [writeRaw] 实际写出的字节数（写完逐字核对）。 */
    fun write(o: OutputStream, name: String, dataType: Int, dims: List<Int>, rawBytes: Long, writeRaw: (OutputStream) -> Unit) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        var tensorLen = 0L
        for (d in dims) tensorLen += 1 + varintSize(d.toLong())
        tensorLen += 1 + varintSize(dataType.toLong())
        tensorLen += 1 + varintSize(nameBytes.size.toLong()) + nameBytes.size
        tensorLen += 1 + varintSize(rawBytes) + rawBytes
        val graphLen = 1 + varintSize(tensorLen) + tensorLen
        // ModelProto.graph (7) → GraphProto.initializer (5) → TensorProto
        tagged(o, 7, 2); writeVarint(o, graphLen)
        tagged(o, 5, 2); writeVarint(o, tensorLen)
        for (d in dims) { tagged(o, 1, 0); writeVarint(o, d.toLong()) }
        tagged(o, 2, 0); writeVarint(o, dataType.toLong())
        tagged(o, 8, 2); writeVarint(o, nameBytes.size.toLong()); o.write(nameBytes)
        tagged(o, 9, 2); writeVarint(o, rawBytes)
        val counting = object : OutputStream() {
            var n = 0L
            override fun write(b: Int) { o.write(b); n++ }
            override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); n += len }
        }
        writeRaw(counting)
        check(counting.n == rawBytes) { "initializer $name 原始字节数不符：声明 $rawBytes，实际 ${counting.n}" }
    }

    fun writeHalf(o: OutputStream, name: String, dims: List<Int>, data: FloatArray) =
        write(o, name, FLOAT16, dims, data.size * 2L) { Half.writeLE(data, it) }

    fun writeFloat(o: OutputStream, name: String, dims: List<Int>, data: FloatArray) =
        write(o, name, FLOAT, dims, data.size * 4L) { sink ->
            val buf = java.nio.ByteBuffer.allocate(minOf(data.size, 8192).coerceAtLeast(1) * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < data.size) {
                val n = minOf(8192, data.size - i)
                buf.clear()
                for (k in 0 until n) buf.putFloat(data[i + k])
                sink.write(buf.array(), 0, n * 4)
                i += n
            }
        }
}
