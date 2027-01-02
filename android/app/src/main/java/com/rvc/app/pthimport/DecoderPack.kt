/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * T-189：声码器的结构——每级放大几倍、卷积核多大、几个通道。两档上下文长度共用同一份权重，因为卷积不认长度。
 */
internal class DecoderShape(val sampleRate: Int, val features: Int, val first: Int, val stages: List<Stage>) {
    data class Stage(val up: Int, val taps: Int, val channels: Int) {
        internal fun residuals() = 6L * channels * channels * TAPS.sum() + LAYERS * channels.toLong()
    }

    val floats: Int get() = 2 + resampler
    /** 重采样滤波器的长度；48k 不用重采样。 */
    val resampler: Int get() = when (sampleRate) { 40_000 -> 144; 32_000 -> 72; else -> 0 }

    /** 第 [stage] 级音源卷积的步长：后面几级倍数连乘。 */
    fun stride(stage: Int): Int = stages.drop(stage + 1).fold(1) { product, next -> product * next.up }

    /** 交给 C++ 的结构描述，见 whale_decoder_jni.cpp 的 readShape。 */
    fun describe(frames: Int): IntArray =
        intArrayOf(sampleRate, features, first, frames, stages.size) + stages.flatMap { listOf(it.up, it.taps, it.channels) }

    companion object {
        internal val TAPS = listOf(3, 7, 11)
        internal const val LAYERS = 18
        private const val FEATURES = 192
        private const val FIRST = 512

        /** [base] 形如 v2_40k；不认识的结构返回 null，调用方走原来的路。 */
        fun of(base: String): DecoderShape? {
            val template = TemplateFit.templates[base] ?: return null
            return DecoderShape(template.sampleRate, FEATURES, FIRST, template.rates.zip(template.kernels).mapIndexed { i, (up, taps) -> Stage(up, taps, FIRST shr (i + 1)) })
        }
    }
}

/**
 * T-189：把声码器的权重收成一个文件，半精度存放（约 29 MB），C++ 直接映射着读。纯 JVM。
 *
 * 导入时每张权重只经过内存一次：来一张、转成半精度、写到它该在的位置，和它们来的先后无关。
 * 第一层的偏置里已经加上说话人那一项（音色固定用 0 号说话人，那一项是个常数），推理时就不必再算。
 *
 * 文件：256 字节的头（格式、采样率、通道、各级结构、认音色的摘要、整个文件的摘要），单精度那几个数，再是半精度权重。小端。
 * 认音色用的是第一层上采样权重的摘要：它在 8 位模型里也是原样的浮点，两档的图里都有，换一个音色就不同。
 */
internal class DecoderPack(private val shape: DecoderShape, private val file: File) {
    /** 这个音色装不进快速声码器；不影响原来的模型。 */
    class Unfit(message: String) : IllegalArgumentException(message)

    private class Slot(val dims: List<Int>, val at: Long)

    private val slots = HashMap<String, Slot>()
    private val floats = FloatArray(shape.floats)
    /** 第一层的偏置要等说话人那几张都到齐才能算。 */
    private val held = HashMap<String, FloatArray>()
    private val heldDims = HashMap<String, List<Int>>()
    private val seen = HashSet<String>()
    private val preBiasAt: Long
    private val size: Long
    private var voice: ByteArray? = null
    /** 认音色的那张权重收到了没有，收到了是哪个音色的；口径同 [Opened.voice]。 */
    internal val voiceSoFar: String? get() = voice?.joinToString("") { "%02x".format(it) }

    init {
        var at = halvesAt(shape)
        fun put(name: String, vararg dims: Int): Long {
            val here = at
            slots[name] = Slot(dims.toList(), here)
            at += 2L * dims.fold(1L, Long::times)
            return here
        }
        put("dec.conv_pre.weight", shape.first, shape.features, END_TAPS)
        preBiasAt = at
        at += 2L * shape.first
        var from = shape.first
        shape.stages.forEachIndexed { i, stage ->
            put("dec.ups.$i.weight", from, stage.channels, stage.taps)
            put("dec.ups.$i.bias", stage.channels)
            val stride = shape.stride(i)
            put("dec.noise_convs.$i.weight", stage.channels, 1, if (stride > 1) 2 * stride else 1)
            put("dec.noise_convs.$i.bias", stage.channels)
            for (n in 0 until DecoderShape.LAYERS) {
                val layer = "dec.resblocks.${3 * i + n / 6}.convs${1 + n % 2}.${n / 2 % 3}"
                put("$layer.weight", stage.channels, stage.channels, DecoderShape.TAPS[n / 6])
                put("$layer.bias", stage.channels)
            }
            from = stage.channels
        }
        put("dec.conv_post.weight", 1, from, END_TAPS)
        size = at
        heldDims[SPEAKER] = emptyList()
        heldDims[COND_WEIGHT] = emptyList()
        heldDims[COND_BIAS] = listOf(shape.first)
        heldDims[PRE_BIAS] = listOf(shape.first)
        heldDims[MIX_WEIGHT] = listOf(1, 1)
        heldDims[MIX_BIAS] = listOf(1)
        editing { it.setLength(size) }
    }

    /** 收下一张权重。不是声码器的直接略过，所以可以把整个模型的权重都送过来。 */
    fun offer(name: String, data: FloatArray, dims: List<Int>) {
        val key = name.removePrefix("n.")
        val slot = slots[key]
        val expected = slot?.dims ?: heldDims[key]
        if (expected == null) {
            if (key.startsWith("dec.")) throw Unfit("多出一层 $key")
            return
        }
        if (expected.isNotEmpty() && expected != dims) throw Unfit("$key 的形状是 $dims，应当是 $expected")
        if (!seen.add(key)) throw Unfit("$key 出现了两次")
        if (key == VOICE_WEIGHT) voice = MessageDigest.getInstance("SHA-256").digest(PthImport.littleEndian(data))
        if (slot != null) write(slot.at, key, data) else held[key] = if (key == SPEAKER) data.copyOf(dims.last()) else data.copyOf()
    }

    /** 都到齐了：补上第一层的偏置和文件头，落盘。[resampler] 是模板里的重采样滤波器，48k 传空数组。 */
    fun finish(resampler: FloatArray) {
        val missing = (slots.keys + heldDims.keys - seen).minOrNull()
        if (missing != null) throw Unfit("缺少 $missing")
        if (resampler.size != shape.resampler) throw Unfit("重采样滤波器有 ${resampler.size} 个数，应当是 ${shape.resampler}")
        val speaker = held.getValue(SPEAKER)
        val weight = held.getValue(COND_WEIGHT)
        if (weight.size != shape.first * speaker.size) throw Unfit("$COND_WEIGHT 和 $SPEAKER 对不上")
        val bias = held.getValue(PRE_BIAS)
        val shift = held.getValue(COND_BIAS)
        write(preBiasAt, PRE_BIAS, FloatArray(shape.first) { c ->
            var sum = bias[c].toDouble() + shift[c]
            for (i in speaker.indices) sum += weight[c * speaker.size + i].toDouble() * speaker[i]
            sum.toFloat()
        })
        floats[0] = held.getValue(MIX_WEIGHT).single()
        floats[1] = held.getValue(MIX_BIAS).single()
        resampler.copyInto(floats, 2)
        if (floats.any { !it.isFinite() }) throw Unfit("音源那一层或滤波器里有非数")

        val head = ByteBuffer.allocate(halvesAt(shape).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        head.putInt(MAGIC).putInt(VERSION).putInt(shape.sampleRate).putInt(shape.features).putInt(shape.first).putInt(shape.stages.size)
        for (stage in shape.stages) head.putInt(stage.up).putInt(stage.taps).putInt(stage.channels)
        head.position(VOICE_AT)
        head.put(checkNotNull(voice))
        head.position(HEAD_BYTES)
        for (v in floats) head.putFloat(v)
        editing { out ->
            out.write(head.array())
            out.seek(DIGEST_AT.toLong())
            out.write(digest(file))
            out.fd.sync()
        }
    }

    private inline fun editing(change: (RandomAccessFile) -> Unit) = RandomAccessFile(file, "rw").use(change)

    private fun write(at: Long, name: String, data: FloatArray) {
        val halves = ByteBuffer.allocate(2 * data.size).order(ByteOrder.LITTLE_ENDIAN)
        for (v in data) halves.putShort(try { Half.fromFloat(v) } catch (_: Half.Unrepresentable) { throw Unfit("$name 里的 $v 超出半精度范围") })
        editing { it.seek(at); it.write(halves.array()) }
    }

    /** 装好的声码器文件：结构和两段数据的位置，数据映射着读，不占内存。 */
    class Opened internal constructor(val shape: DecoderShape, val data: ByteBuffer) {
        /** 这份权重是哪个音色的，见类说明；和生成器图里那张权重的摘要相同才能用。 */
        val voice: String get() = hex(VOICE_AT)
        internal val digest: String get() = hex(DIGEST_AT)
        private fun hex(at: Int) = (at until at + DIGEST_BYTES).joinToString("") { "%02x".format(data.get(it)) }
        val floatsAt: Int get() = HEAD_BYTES
        val halvesAt: Int get() = halvesAt(shape).toInt()
    }

    companion object {
        const val VERSION = 1
        private const val MAGIC = 0x43454457  // WDEC
        private const val VOICE_AT = 128
        private const val DIGEST_AT = 160
        private const val DIGEST_BYTES = 32
        private const val HEAD_BYTES = 256
        /** 生成器图里拿来认音色的那张权重。 */
        const val VOICE_WEIGHT = "dec.ups.0.weight"
        private const val END_TAPS = 7
        /** 调色时一次算这么多个半精度数。 */
        private const val BLEND_HALVES = 1 shl 15
        private const val MAX_STAGES = 5
        private const val SPEAKER = PthTraits.SPEAKER_TABLE
        private const val COND_WEIGHT = "dec.cond.weight"
        private const val COND_BIAS = "dec.cond.bias"
        private const val PRE_BIAS = "dec.conv_pre.bias"
        private const val MIX_WEIGHT = "dec.m_source.l_linear.weight"
        private const val MIX_BIAS = "dec.m_source.l_linear.bias"

        /** 半精度那一段从 64 的倍数开始。 */
        private fun halvesAt(shape: DecoderShape): Long = (HEAD_BYTES + 4L * shape.floats + 63) / 64 * 64

        private fun bytes(shape: DecoderShape): Long {
            var halves = (END_TAPS * shape.features + 1L) * shape.first
            var from = shape.first
            shape.stages.forEachIndexed { i, stage ->
                val stride = shape.stride(i)
                halves += (from.toLong() * stage.taps + 1) * stage.channels + stage.channels * ((if (stride > 1) 2L * stride else 1L) + 1) + stage.residuals()
                from = stage.channels
            }
            return halvesAt(shape) + 2 * (halves + END_TAPS.toLong() * from)
        }

        /** 除了存摘要的那 32 字节，整个文件的 SHA-256。 */
        private fun digest(file: File): ByteArray {
            val sum = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                var at = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (at == 0L) {
                        require(n > DIGEST_AT + DIGEST_BYTES) { "文件太短" }
                        buffer.fill(0, DIGEST_AT, DIGEST_AT + DIGEST_BYTES)
                    }
                    sum.update(buffer, 0, n)
                    at += n
                }
            }
            return sum.digest()
        }

        /**
         * T-239：几份同样结构的权重按 [shares] 加起来，写成 [file]。[voice] 是调好的模型里认音色那张权重的摘要。
         * [shift] 加在第一层的偏置上：那里面折着「说话人 × 投影」，先乘后加和先加后乘不一样，差多少由调用方算好，
         * 这样快速声码器和 8 位模型出来的是同一个声音。
         */
        fun blend(packs: List<Opened>, shares: DoubleArray, voice: ByteArray, shift: FloatArray, file: File, step: () -> Unit = {}) {
            val shape = packs.first().shape
            if (packs.any { !it.shape.describe(0).contentEquals(shape.describe(0)) }) throw Unfit("几份快速声码器的结构不一样")
            if (voice.size != DIGEST_BYTES || shift.size != shape.first || shares.size != packs.size) throw Unfit("快速声码器的权重对不上")
            val from = halvesAt(shape).toInt()
            val total = packs.first().data.remaining()
            val preBias = from + 2 * shape.first * shape.features * END_TAPS
            val head = ByteBuffer.allocate(from).order(ByteOrder.LITTLE_ENDIAN)
            packs.first().data.duplicate().let { it.limit(from); head.put(it) }
            for (i in 0 until DIGEST_BYTES) head.put(VOICE_AT + i, voice[i]).put(DIGEST_AT + i, 0)
            for (i in 0 until shape.floats) {
                val at = HEAD_BYTES + 4 * i
                if (i < 2) head.putFloat(at, packs.indices.sumOf { shares[it] * packs[it].data.getFloat(at) }.toFloat())
                else if (packs.any { it.data.getInt(at) != head.getInt(at) }) throw Unfit("几份快速声码器的重采样滤波器不一样")
            }
            val real = FloatArray(1 shl 16) { Half.toFloat(it.toShort()) }
            val sums = DoubleArray(BLEND_HALVES)
            val halves = ByteBuffer.allocate(2 * BLEND_HALVES).order(ByteOrder.LITTLE_ENDIAN)
            java.io.FileOutputStream(file).use { out ->
                out.write(head.array())
                var at = from
                while (at < total) {
                    step()
                    val n = minOf(BLEND_HALVES, (total - at) / 2)
                    sums.fill(0.0)
                    for (p in packs.indices) for (i in 0 until n) sums[i] += shares[p] * real[packs[p].data.getShort(at + 2 * i).toInt() and 0xffff]
                    halves.clear()
                    for (i in 0 until n) {
                        val channel = (at + 2 * i - preBias) / 2
                        val value = (if (at + 2 * i >= preBias && channel < shape.first) sums[i] + shift[channel] else sums[i]).toFloat()
                        halves.putShort(try { Half.fromFloat(value) } catch (_: Half.Unrepresentable) { throw Unfit("调出来的 $value 超出半精度范围") })
                    }
                    out.write(halves.array(), 0, 2 * n)
                    at += 2 * n
                }
            }
            val sum = digest(file)
            RandomAccessFile(file, "rw").use { it.seek(DIGEST_AT.toLong()); it.write(sum); it.fd.sync() }
        }

        /** 内容和写的时候一样。要读完整个文件，只在后台线程调用。 */
        fun intact(file: File, opened: Opened): Boolean = runCatching { digest(file).joinToString("") { "%02x".format(it) } == opened.digest }.getOrDefault(false)

        /** 头和长度都对得上才算数，否则返回 null。 */
        fun open(file: File): Opened? = runCatching {
            val data = FileChannel.open(file.toPath()).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }.order(ByteOrder.LITTLE_ENDIAN)
            if (data.remaining() < HEAD_BYTES || data.getInt(0) != MAGIC || data.getInt(4) != VERSION) return null
            val stages = data.getInt(20)
            if (stages !in 1..MAX_STAGES) return null
            val shape = DecoderShape(data.getInt(8), data.getInt(12), data.getInt(16), List(stages) { i ->
                DecoderShape.Stage(data.getInt(24 + 12 * i), data.getInt(28 + 12 * i), data.getInt(32 + 12 * i))
            })
            if (bytes(shape) != data.remaining().toLong()) null else Opened(shape, data)
        }.getOrNull()
    }
}
