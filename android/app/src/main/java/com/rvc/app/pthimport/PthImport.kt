package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/PthImport.kt，348 行），
 * 头注释（PthImport.kt:8-19）写明“手机上直接导入 RVC .pth（借鉴 mobile-rvc 的思路，代码自写）”。
 * M2 改动：删除全量 storage 缓存 cache，改为分块流式读（floatsStreamed / weightsToSink）；
 * 配方错误文案带张量名与期望形状；Plan 统一行表，Cal 保留上游三字段结构；其余逻辑未改。
 * T-130 改动：权重只读一遍、逐张写盘，不再整份缓存；补齐单说话人表；导入前认出声码器与特征（[PthTraits]）。
 * T-133 改动：采样率以结构为准（[TemplateFit]）；无音高模型缺的那几层补零，用同一套模板转换。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rvc.app.RvcDiagnostics
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object PthImport {
    const val FLOAT = 1
    const val UINT8 = 2
    const val INT8 = 3
    const val INT32 = 6

    const val STREAM_CHUNK_BYTES = 64 * 1024

    data class Storage(val type: String, val key: String)
    data class Tensor(val storage: Storage, val offset: Long, val shape: LongArray, val stride: LongArray) {
        val numel: Long get() = shape.fold(1L) { a, b -> a * b }
    }

    class Pth(val zip: MiniZip, val root: Map<String, Any?>, val prefix: String) : AutoCloseable {
        @Suppress("UNCHECKED_CAST")
        private val table: Map<String, Tensor>? by lazy {
            (root["weight"] as? Map<String, Any?>)?.mapNotNull { (k, v) -> (v as? Tensor)?.let { PthTraits.plainName(k) to it } }?.toMap()
        }
        val weight: Map<String, Tensor>
            get() = table ?: throw IllegalArgumentException("没有 weight（不是 RVC 推理模型，可能是训练存档 G_xxx.pth）")

        /** 各张权重的形状，只看目录、不读数据；没有权重表时为空。 */
        val shapes: Map<String, LongArray> by lazy { table.orEmpty().mapValues { it.value.shape } }
        override fun close() = runCatching { zip.close() }.let { }
    }

    fun openPth(f: File): Pth {
        require(f.length() >= 2) { "文件过小，不是 .pth" }
        val head = f.inputStream().use { i -> ByteArray(PthHead.BYTES).also { i.read(it) } }
        PthHead.refuse(head)?.let { throw IllegalArgumentException(it) }
        if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte())
            throw IllegalArgumentException("不是新版 PyTorch 格式（旧版 .pth 需要先在电脑上用新版 torch 重新保存）")
        val zip = MiniZip(f)
        return try {
            val pkl = zip.entries().firstOrNull { it.name.endsWith("data.pkl") }
                ?: throw IllegalArgumentException("压缩包里没有 data.pkl")
            val prefix = pkl.name.removeSuffix("data.pkl")
            require(pkl.size <= Pickle.MAX_PICKLE_BYTES) { "data.pkl 超过 64 MiB 上限，疑似畸形文件" }
            val pklBytes = zip.readBounded(pkl.name, Pickle.MAX_PICKLE_BYTES)
            val rootAny = Pickle.parse(pklBytes)
            @Suppress("UNCHECKED_CAST")
            val root = rootAny as? Map<String, Any?>
                ?: throw IllegalArgumentException("不是 RVC 模型（根对象不是字典）")
            Pth(zip, root, prefix)
        } catch (t: Throwable) {
            runCatching { zip.close() }
            throw t
        }
    }

    /** 半精度次正规数的一格：2 的 −24 次方。 */
    private const val HALF_STEP = 1f / 16_777_216f

    private fun halfToFloat(h: Short): Float {
        val x = h.toInt() and 0xffff
        val s = x ushr 15; val e = (x ushr 10) and 0x1f; val m = x and 0x3ff
        val v = when (e) {
            0 -> m * HALF_STEP
            31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> java.lang.Float.intBitsToFloat(((e - 15 + 127) shl 23) or (m shl 13))
        }
        return if (s == 1) -v else v
    }

    private fun elementSize(storageType: String): Int = when (storageType) {
        "HalfStorage", "BFloat16Storage" -> 2
        "FloatStorage" -> 4
        "DoubleStorage" -> 8
        else -> throw IllegalArgumentException("不支持的张量类型 $storageType")
    }

    object Pickle {
        const val MAX_PICKLE_BYTES = 64L * 1024 * 1024

        private class Global(val module: String, val name: String)
        private class Reduced(val g: Global, val args: Any?)
        private object Mark

        @Suppress("UNCHECKED_CAST")
        fun parse(bytes: ByteArray): Any? {
            require(bytes.size <= MAX_PICKLE_BYTES) { "data.pkl 超过 64 MiB 上限，疑似畸形文件" }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val st = ArrayList<Any?>(); val memo = HashMap<Int, Any?>()
            fun pop() = st.removeAt(st.size - 1)
            fun popMark(): List<Any?> {
                val i = st.lastIndexOf(Mark)
                val l = ArrayList(st.subList(i + 1, st.size))
                while (st.size > i) pop()
                return l
            }
            fun str(n: Int): String { val a = ByteArray(n); bb.get(a); return String(a, Charsets.UTF_8) }
            fun line(): String {
                val sb = StringBuilder()
                while (true) { val c = bb.get().toInt().toChar(); if (c == '\n') break; sb.append(c) }
                return sb.toString()
            }
            fun call(g: Global, args: List<Any?>): Any? = when {
                g.name == "OrderedDict" -> LinkedHashMap<String, Any?>()
                g.name == "_rebuild_tensor_v2" || g.name == "_rebuild_tensor" -> Tensor(
                    args[0] as Storage,
                    (args[1] as Number).toLong(),
                    (args[2] as List<Any?>).map { (it as Number).toLong() }.toLongArray(),
                    (args[3] as List<Any?>).map { (it as Number).toLong() }.toLongArray(),
                )
                g.name == "_rebuild_parameter" -> args[0]
                else -> Reduced(g, args)
            }
            while (true) {
                when (val op = bb.get().toInt() and 0xff) {
                    0x80 -> bb.get()
                    0x95 -> bb.getLong()
                    0x7d -> st.add(LinkedHashMap<Any?, Any?>())
                    0x5d -> st.add(ArrayList<Any?>())
                    0x29 -> st.add(emptyList<Any?>())
                    0x28 -> st.add(Mark)
                    0x58 -> st.add(str(bb.int))
                    0x8c -> st.add(str(bb.get().toInt() and 0xff))
                    0x8d -> st.add(str(bb.long.toInt()))
                    0x43 -> { val a = ByteArray(bb.get().toInt() and 0xff); bb.get(a); st.add(a) }
                    0x42 -> { val a = ByteArray(bb.int); bb.get(a); st.add(a) }
                    0x63 -> st.add(Global(line(), line()))
                    0x93 -> { val n = pop() as String; val m = pop() as String; st.add(Global(m, n)) }
                    0x71 -> memo[bb.get().toInt() and 0xff] = st.last()
                    0x72 -> memo[bb.int] = st.last()
                    0x94 -> memo[memo.size] = st.last()
                    0x68 -> st.add(memo[bb.get().toInt() and 0xff])
                    0x6a -> st.add(memo[bb.int])
                    0x4b -> st.add(bb.get().toInt() and 0xff)
                    0x4d -> st.add(bb.short.toInt() and 0xffff)
                    0x4a -> st.add(bb.int)
                    0x8a -> {
                        val n = bb.get().toInt() and 0xff; var v = 0L
                        for (i in 0 until n) v = v or ((bb.get().toLong() and 0xff) shl (8 * i))
                        if (n in 1..7 && (v shr (8 * n - 1)) and 1L == 1L) v = v or (-1L shl (8 * n))
                        st.add(v)
                    }
                    0x47 -> st.add(ByteBuffer.wrap(ByteArray(8).also { bb.get(it) }).double)
                    0x4e -> st.add(null)
                    0x88 -> st.add(true); 0x89 -> st.add(false)
                    0x74 -> st.add(popMark())
                    0x85 -> st.add(listOf(pop()))
                    0x86 -> { val b2 = pop(); val a = pop(); st.add(listOf(a, b2)) }
                    0x87 -> { val c = pop(); val b2 = pop(); val a = pop(); st.add(listOf(a, b2, c)) }
                    0x6c -> st.add(ArrayList(popMark()))
                    0x64 -> {
                        val l = popMark(); val m = LinkedHashMap<Any?, Any?>()
                        for (i in l.indices step 2) m[l[i]] = l[i + 1]; st.add(m)
                    }
                    0x61 -> { val v = pop(); (st.last() as MutableList<Any?>).add(v) }
                    0x65 -> { val l = popMark(); (st.last() as MutableList<Any?>).addAll(l) }
                    0x73 -> { val v = pop(); val k = pop(); (st.last() as MutableMap<Any?, Any?>)[k] = v }
                    0x75 -> {
                        val l = popMark(); val m = st.last() as MutableMap<Any?, Any?>
                        for (i in l.indices step 2) m[l[i]] = l[i + 1]
                    }
                    0x8f -> st.add(LinkedHashSet<Any?>())
                    0x90 -> { val l = popMark(); (st.last() as MutableSet<Any?>).addAll(l) }
                    0x52 -> {
                        val a = pop() as List<Any?>; val g = pop()
                        st.add(if (g is Global) call(g, a) else Reduced(Global("?", "?"), a))
                    }
                    0x81 -> { val a = pop() as List<Any?>; val g = pop() as Global; st.add(call(g, a)) }
                    0x62 -> {
                        val s = pop(); val o = st.last()
                        if (o is MutableMap<*, *> && s is Map<*, *>) (o as MutableMap<Any?, Any?>).putAll(s)
                    }
                    0x51 -> {
                        val pid = pop() as List<Any?>
                        val t = pid[1]
                        st.add(Storage(if (t is Global) t.name else t.toString(), pid[2].toString()))
                    }
                    0x2e -> return pop()
                    else -> throw IllegalArgumentException("pickle 指令 0x${op.toString(16)} 不支持")
                }
            }
        }
    }

    data class Info(
        val version: String,
        val sr: Int,
        val f0: Int,
        val upsample: List<Any?>,
        val vocoder: String = PthTraits.STANDARD_VOCODER,
        val embedder: String? = null,
        val speakers: Int = 0,
        /** T-133：训练了几个人；0 = 文件没写明（见 [PthTraits.trained]）。 */
        val trained: Int = 0,
    )
    fun info(p: Pth): Info {
        val root = p.root
        val shapes = p.shapes
        val cfg = (root["config"] as? List<*>) ?: emptyList<Any?>()
        val version = PthTraits.version(root["version"], shapes[PthTraits.PHONE_EMBEDDING])
        val upsample = (cfg.getOrNull(12) as? List<*>) ?: emptyList<Any?>()
        val speakers = shapes[PthTraits.SPEAKER_TABLE]?.firstOrNull()?.toInt() ?: 0
        return Info(
            version = version,
            sr = TemplateFit.sampleRate(version, shapes, upsample) ?: (cfg.lastOrNull() as? Number)?.toInt() ?: PthTraits.sampleRate(root["sr"]),
            f0 = PthTraits.f0(root["f0"], shapes.keys),
            upsample = upsample,
            vocoder = PthTraits.vocoder(root["vocoder"], shapes.keys),
            embedder = PthTraits.embedder(root["embedder_model"]),
            speakers = speakers,
            trained = PthTraits.trained(root["speakers_id"], speakers),
        )
    }

    data class Plan(val rows: List<PlanRow>)
    data class PlanRow(val kind: Char, val name: String, val src: String, val algo: String, val dims: List<Int>)
    data class WeightQuantizationPolicy(val writeFloat32: Boolean, val quantizeInt8: Boolean)

    /**
     * Initializer policy must strictly mirror the pthkit `.plan` + `*_qdq.onnx` template graph.
     * Unilaterally skipping `'W'` INT8 emission without regenerating the paired `*_qdq.onnx`
     * DequantizeLinear nodes breaks ONNX Runtime session creation with InvalidGraph.
     */
    fun weightQuantizationPolicy(plan: Plan, name: String): WeightQuantizationPolicy {
        val declaredFloat = plan.rows.any { it.kind == 'F' && it.name == name }
        val declaredQuantized = plan.rows.any { it.kind == 'W' && it.name == name }
        return WeightQuantizationPolicy(
            writeFloat32 = declaredFloat,
            quantizeInt8 = declaredQuantized,
        )
    }

    fun parsePlan(text: String): Plan {
        val rows = ArrayList<PlanRow>()
        for (ln in text.lineSequence()) {
            val p = ln.split('\t'); if (p.size < 2) continue
            when (p[0]) {
                "R" -> {
                    require(p.size >= 5) { "配方行格式错误：$ln" }
                    rows += PlanRow('R', p[1], p[2], p[3], p[4].split(',').filter { it.isNotEmpty() }.map { it.toInt() })
                }
                "W" -> {
                    require(p.size >= 3) { "配方行格式错误：$ln" }
                    val axis = p[2].toIntOrNull() ?: throw IllegalArgumentException("配方行格式错误：$ln")
                    rows += PlanRow('W', p[1], axis.toString(), "", emptyList())
                }
                "B" -> {
                    require(p.size >= 4) { "配方行格式错误：$ln" }
                    rows += PlanRow('B', p[1], p[2], p[3], emptyList())
                }
                "A" -> rows += PlanRow('A', p[1], "", "", emptyList())
                "F" -> rows += PlanRow('F', p[1], "", "", emptyList())
            }
        }
        return Plan(rows)
    }

    fun interface WeightSink {
        fun onWeight(name: String, data: FloatArray, dims: List<Int>)
    }

    /** Reusable chunk scan avoids one ART/JNI FloatBuffer access per activation. */
    fun minMax(buffer: java.nio.FloatBuffer, scratch: FloatArray = FloatArray(8192)): Pair<Float, Float> {
        require(scratch.isNotEmpty())
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        while (buffer.hasRemaining()) {
            val n = minOf(buffer.remaining(), scratch.size)
            buffer.get(scratch, 0, n)
            for (i in 0 until n) {
                val x = scratch[i]
                if (x < lo) lo = x
                if (x > hi) hi = x
            }
        }
        return if (lo.isFinite() && hi.isFinite()) lo to hi else 0f to 0f
    }

    fun weightsToSink(p: Pth, plan: Plan, sink: WeightSink) {
        val ws = p.weight
        fun tensorOf(k: String): Tensor = ws[k] ?: throw IllegalArgumentException("模型缺少 $k，结构和模板不一致")
        val pitchless = PthTraits.pitchless(ws.keys)
        for (row in plan.rows) {
            if (row.kind != 'R') continue
            val n = row.dims.fold(1L) { a, b -> a * b }
            // T-133：无音高模型就是同一张网去掉音高那几支。把它们全填零，输出和原模型逐点相同，不必另备模板。
            if (pitchless && PthTraits.isPitchPart(row.src)) {
                sink.onWeight(row.name, FloatArray(n.toInt()), row.dims)
                continue
            }
            val a: FloatArray = when (row.algo) {
                // 有的工具导出时已经把两半合成一张，直接用。
                "wn" -> if (row.src in ws && row.src + "_v" !in ws) floatsFull(p, tensorOf(row.src)) else {
                    val g = floatsFull(p, tensorOf(row.src + "_g"))
                    val vt = tensorOf(row.src + "_v")
                    // 就地乘：这张数组刚读出来，没有别人在用，不必再开一张同样大的。
                    floatsFull(p, vt).also { v ->
                        val per = v.size / vt.shape[0].toInt()
                        for (c in 0 until vt.shape[0].toInt()) {
                            var s = 0.0; for (i in 0 until per) { val x = v[c * per + i].toDouble(); s += x * x }
                            val k = g[c] / Math.sqrt(s)
                            for (i in 0 until per) v[c * per + i] = (v[c * per + i] * k).toFloat()
                        }
                    }
                }
                "T" -> {
                    val tt = tensorOf(row.src)
                    require(tt.shape.size == 2) { "转置张量 ${row.src} 不是 2 维，实际形状 ${tt.shape.toList()}，结构和模板不一致" }
                    val x = floatsFull(p, tt); val rows = tt.shape[0].toInt(); val cols = tt.shape[1].toInt()
                    FloatArray(x.size).also { o -> for (i in 0 until rows) for (j in 0 until cols) o[j * rows + i] = x[i * cols + j] }
                }
                "row0" -> {
                    val tt = tensorOf(row.src)
                    require(tt.shape.size >= 2) { "row0 张量 ${row.src} 维度不足 2，实际形状 ${tt.shape.toList()}，结构和模板不一致" }
                    floatsFull(p, tt).copyOf(tt.shape[1].toInt())
                }
                else -> {
                    val t = tensorOf(row.src)
                    val x = floatsFull(p, t)
                    val speakers = row.src == PthTraits.SPEAKER_TABLE && row.dims.size == 2 &&
                        t.shape.size == 2 && t.shape[0] > 0L && t.shape[1] == row.dims[1].toLong()
                    if (speakers) PthTraits.speakerRows(x, width = row.dims[1], rows = row.dims[0]) else x
                }
            }
            if (a.size.toLong() != n) {
                throw IllegalArgumentException("${row.src} 形状不符：期望 ${row.dims}（$n 个元素），实际 ${a.size} 个元素，结构和模板不一致")
            }
            sink.onWeight(row.name, a, row.dims)
        }
    }

    /** 类型只判断一次：一份模型有两千多万个元素，不能每个元素都比一遍字符串。 */
    private fun decode(from: ByteBuffer, type: String, out: FloatArray, n: Int) {
        when (type) {
            "HalfStorage" -> for (i in 0 until n) out[i] = halfToFloat(from.short)
            "BFloat16Storage" -> for (i in 0 until n) out[i] = java.lang.Float.intBitsToFloat((from.short.toInt() and 0xffff) shl 16)
            "FloatStorage" -> for (i in 0 until n) out[i] = from.float
            else -> for (i in 0 until n) out[i] = from.double.toFloat()
        }
    }

    /** 逐块解码。传给 [chunkSink] 的数组每块都是同一个，只有前面那几个元素有效，要留就自己拷走。 */
    fun floatsStreamed(p: Pth, t: Tensor, chunkSink: (FloatArray, Int) -> Unit) {
        val es = elementSize(t.storage.type)
        val entry = p.zip.entries().firstOrNull { it.name == p.prefix + "data/" + t.storage.key }
            ?: throw IllegalArgumentException("缺少张量数据 ${t.storage.key}")
        require(entry.size % es == 0L) { "张量数据 ${t.storage.key} 字节数 ${entry.size} 不是元素大小 $es 的整数倍" }
        val storageElems = entry.size / es
        require(storageElems <= Int.MAX_VALUE) { "张量数据 ${t.storage.key} 过大" }
        val maxOff: Long = try {
            var m = t.offset
            for (d in t.shape.indices) {
                require(t.shape[d] >= 0) { "张量 ${t.storage.key} 形状含负数" }
                require(t.stride[d] >= 0) { "张量 ${t.storage.key} 步长含负数" }
                if (t.shape[d] > 0) m = Math.addExact(m, Math.multiplyExact(t.shape[d] - 1, t.stride[d]))
            }
            m
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("张量 ${t.storage.key} 形状/步长溢出", e)
        }
        require(maxOff < storageElems) { "张量 ${t.storage.key} 越界：逻辑最大下标 $maxOff 超出 storage 元素数 $storageElems" }
        p.zip.openStream(entry.name).use { raw ->
            val work = ByteBuffer.allocate(STREAM_CHUNK_BYTES + 8).order(ByteOrder.LITTLE_ENDIAN)
            val tmp = ByteArray(STREAM_CHUNK_BYTES)
            val out = FloatArray(work.capacity() / es)
            var delivered = 0L
            while (true) {
                val r = raw.read(tmp)
                if (r < 0) break
                if (r == 0) continue
                work.put(tmp, 0, r)
                work.flip()
                val nElem = work.remaining() / es
                if (nElem > 0) {
                    decode(work, t.storage.type, out, nElem)
                    chunkSink(out, nElem)
                    delivered += nElem
                }
                work.compact()
            }
            if (work.position() != 0) throw IllegalArgumentException("张量数据 ${t.storage.key} 尾部 ${work.position()} 字节不足一个元素")
            require(delivered == storageElems) { "张量数据 ${t.storage.key} 长度不符：读到 $delivered 个元素，期望 $storageElems" }
        }
    }

    private fun floatsFull(p: Pth, t: Tensor): FloatArray {
        val entry = p.zip.entries().firstOrNull { it.name == p.prefix + "data/" + t.storage.key }
            ?: throw IllegalArgumentException("缺少张量数据 ${t.storage.key}")
        val es = elementSize(t.storage.type)
        val storageElems = entry.size / es
        require(storageElems <= Int.MAX_VALUE) { "张量数据 ${t.storage.key} 过大" }
        val storage = FloatArray(storageElems.toInt())
        var pos = 0
        floatsStreamed(p, t) { chunk, n ->
            chunk.copyInto(storage, pos, 0, n)
            pos += n
        }
        val n = t.numel
        require(n <= Int.MAX_VALUE) { "张量 ${t.storage.key} 元素数 $n 过大" }
        if (n == 0L) return FloatArray(0)
        if (isContiguous(t)) {
            val off = t.offset
            if (off == 0L && n == storageElems) return storage
            return storage.copyOfRange(off.toInt(), (off + n).toInt())
        }
        val out = FloatArray(n.toInt())
        val idx = LongArray(t.shape.size)
        for (i in 0 until n.toInt()) {
            var off = t.offset
            for (d in idx.indices) off += idx[d] * t.stride[d]
            out[i] = storage[off.toInt()]
            var d = idx.size - 1
            while (d >= 0) { idx[d]++; if (idx[d] < t.shape[d]) break; idx[d] = 0; d-- }
        }
        return out
    }

    private fun isContiguous(t: Tensor): Boolean {
        var expect = 1L
        for (d in t.shape.size - 1 downTo 0) {
            if (t.shape[d] == 0L) return true
            if (t.stride[d] != expect) return false
            expect *= t.shape[d]
        }
        return true
    }

    fun estimatePeak(pthFile: File, planText: String): Long? {
        return try {
            var maxStorage = 0L
            MiniZip(pthFile).use { z ->
                for (e in z.entries()) {
                    if (e.name.contains("/data/")) maxStorage = maxOf(maxStorage, e.size)
                }
            }
            var maxTensorBytes = 0L
            for (row in parsePlan(planText).rows) {
                if (row.kind == 'R') {
                    val numel = row.dims.fold(1L) { a, b -> a * b }
                    maxTensorBytes = maxOf(maxTensorBytes, numel * 4)
                }
            }
            maxStorage + maxTensorBytes + 64L * 1024 * 1024
        } catch (e: Exception) {
            null
        }
    }

    internal class Pb {
        val b = ByteArrayOutputStream()
        fun varint(v0: Long) {
            var v = v0
            while (true) {
                if (v and 0x7fL.inv() == 0L) { b.write(v.toInt()); return }
                b.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
        }
        fun tag(f: Int, w: Int) = varint(((f shl 3) or w).toLong())
        fun bytes(f: Int, x: ByteArray) { tag(f, 2); varint(x.size.toLong()); b.write(x) }
        fun int(f: Int, x: Long) { tag(f, 0); varint(x) }
        fun out() = b.toByteArray()
    }

    fun initMsg(name: String, dt: Int, dims: List<Int>, raw: ByteArray): ByteArray {
        val t = Pb(); dims.forEach { t.int(1, it.toLong()) }; t.int(2, dt.toLong()); t.bytes(8, name.toByteArray()); t.bytes(9, raw)
        val g = Pb(); g.bytes(5, t.out())
        val m = Pb(); m.bytes(7, g.out()); return m.out()
    }

    fun outputMsg(name: String): ByteArray {
        val v = Pb(); v.bytes(1, name.toByteArray()); val g = Pb(); g.bytes(12, v.out()); val m = Pb(); m.bytes(7, g.out()); return m.out()
    }

    private fun f32(a: FloatArray) = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(a) }.array()
    private fun i32(a: IntArray) = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asIntBuffer().put(a) }.array()

    /** 一张权重的逐通道 INT8 量化结果。 */
    internal class QuantizedWeight(val scale: FloatArray, val data: ByteArray)

    /** 沿 [axis] 逐通道对称量化到 ±127；[build] 与「是不是原 .pth」的核对（[SourceMatch]）共用，口径逐字节一致。 */
    internal fun quantizeWeight(data: FloatArray, dims: List<Int>, axis: Int): QuantizedWeight {
        val ch = dims[axis]; val inner = dims.drop(axis + 1).fold(1) { x, y -> x * y }; val outer = dims.take(axis).fold(1) { x, y -> x * y }
        val amax = FloatArray(ch)
        for (oi in 0 until outer) for (c in 0 until ch) for (ii in 0 until inner) {
            val x = Math.abs(data[(oi * ch + c) * inner + ii]); if (x > amax[c]) amax[c] = x
        }
        val sc = FloatArray(ch) { if (amax[it] > 0f) 2f * amax[it] / 254f else 1f }
        val q = ByteArray(data.size)
        for (oi in 0 until outer) for (c in 0 until ch) for (ii in 0 until inner) {
            val k = (oi * ch + c) * inner + ii
            q[k] = Math.rint((data[k] / sc[c]).toDouble()).coerceIn(-127.0, 127.0).toInt().toByte()
        }
        return QuantizedWeight(sc, q)
    }

    internal fun littleEndian(a: FloatArray): ByteArray = f32(a)
    internal fun littleEndian(a: IntArray): ByteArray = i32(a)

    /** 一个激活从 [low] 到 [high]，按无符号 8 位该用的缩放和零点。0 总在范围里。1 和 0 只留给从没动过的：真的正好 0 到 255 的，缩放错开一丁点。 */
    internal fun activationScale(low: Float, high: Float): Pair<Float, Int> {
        val lo = minOf(low, 0f)
        val hi = maxOf(high, 0f)
        val scale = if (hi > lo) ((hi - lo) / 255f).let { if (it == 1f) Math.nextUp(it) else it } else 1f
        return scale to Math.round(-lo / scale).coerceIn(0, 255)
    }

    /** 偏置的缩放只能是「激活的缩放 × 权重的缩放」，卷积是按这个算的。返回缩放和 32 位整数。 */
    internal fun quantizeBias(values: FloatArray, activation: Float, weight: FloatArray): Pair<FloatArray, IntArray> {
        val scale = FloatArray(values.size) { (activation * weight[it]).let { s -> if (s == 0f) 1e-8f else s } }
        return scale to IntArray(values.size) { Math.rint((values[it] / scale[it]).toDouble()).coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt() }
    }

    class Cal(val phone: List<FloatArray>, val pitch: List<LongArray>, val pitchf: List<FloatArray>)

    fun readCal(f: File, emb: Int): Cal {
        DataInputStream(f.inputStream().buffered()).use { s ->
            val bb = ByteBuffer.wrap(s.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val n = bb.int
            val p768 = List(n) { FloatArray(100 * 768) { halfToFloat(bb.short) } }
            val p256 = List(n) { FloatArray(100 * 256) { halfToFloat(bb.short) } }
            val pitch = List(n) { LongArray(100) { bb.short.toLong() } }
            val pitchf = List(n) { FloatArray(100) { bb.float } }
            return Cal(if (emb == 768) p768 else p256, pitch, pitchf)
        }
    }

    /** 配方里每个权重该写成什么，拆一次，后面按名字查。 */
    private class Recipe(plan: Plan) {
        /** 按浮点写进成品的。 */
        val float: Set<String> = (plan.rows.filter { it.kind == 'F' }.map { it.name } +
            plan.rows.filter { it.kind == 'W' && weightQuantizationPolicy(plan, it.name).writeFloat32 }.map { it.name }).toSet()
        /** 按 INT8 写进成品的 → 量化轴。 */
        val axis: Map<String, Int> = plan.rows.filter { it.kind == 'W' }
            .filter { weightQuantizationPolicy(plan, it.name).quantizeInt8 }
            .associate { it.name to it.src.toInt() }
        val biases: List<PlanRow> = plan.rows.filter { it.kind == 'B' }
        val biasNames: Set<String> = biases.map { it.name }.toSet()
        val activations: List<String> = plan.rows.filter { it.kind == 'A' }.map { it.name }
    }

    /** [assemble] 之后还要留在内存里的：INT8 权重的缩放，和要等校准完才能量化的偏置。加起来几百 KB。 */
    internal class Pending(val weightScale: Map<String, FloatArray>, val bias: Map<String, FloatArray>)

    /** 每个激活在校准语料上的最小值与最大值。 */
    internal class Ranges(val low: Map<String, Float>, val high: Map<String, Float>)

    fun build(
        env: OrtEnvironment,
        plan: Plan,
        weights: (WeightSink) -> Unit,
        tplF32: File,
        tplQdq: File,
        cal: Cal,
        emb: Int,
        tmp: File,
        out: File,
        threads: Int = 4,
        /** T-189：每个激活在校准语料上的最小值、最大值。 */
        measured: (low: Map<String, Float>, high: Map<String, Float>) -> Unit = { _, _ -> },
        progress: (String, Float) -> Unit = { _, _ -> },
    ) {
        val quantized = File(tmp.path + ".int8")
        try {
            progress("拼装 fp32", 0f)
            val pending = assemble(plan, weights, tplF32, tmp, quantized) { progress("拼装 fp32", 0.1f * it) }
            val ranges = calibrate(env, tmp, plan, cal, emb, threads, progress)
            measured(ranges.low, ranges.high)
            tmp.delete()
            progress("量化", 0.85f)
            finish(plan, tplQdq, ranges, pending, quantized, out)
        } finally {
            tmp.delete()
            quantized.delete()
        }
        progress("完成", 1f)
    }

    /**
     * T-130：权重只读一遍。每张到手就写进校准用的浮点图 [floatGraph]，它在成品里的样子同时写进 [quantized]
     * （最后原样接上去），随即放手——任何时刻只有一张权重在内存里。
     * 以前是先把整份模型缓存成浮点（约 105 MB），写每张时再拼出好几份完整副本。
     */
    internal fun assemble(
        plan: Plan,
        weights: (WeightSink) -> Unit,
        tplF32: File,
        floatGraph: File,
        quantized: File,
        onProgress: (Float) -> Unit = {},
    ): Pending {
        val recipe = Recipe(plan)
        val total = plan.rows.count { it.kind == 'R' }.coerceAtLeast(1)
        val scales = HashMap<String, FloatArray>()
        val biases = HashMap<String, FloatArray>()
        var done = 0
        floatGraph.outputStream().buffered(1 shl 18).use { a ->
            quantized.outputStream().buffered(1 shl 18).use { b ->
                tplF32.inputStream().use { it.copyTo(a, 1 shl 16) }
                weights { name, data, dims ->
                    InitializerWriter.writeFloat(a, name, dims, data)
                    if (name in recipe.float) InitializerWriter.writeFloat(b, name, dims, data)
                    recipe.axis[name]?.let { axis ->
                        val channels = dims[axis]
                        val q = quantizeWeight(data, dims, axis)
                        scales[name] = q.scale
                        InitializerWriter.write(b, name + "_quantized", INT8, dims, q.data.size.toLong()) { it.write(q.data) }
                        b.write(initMsg(name + "_scale", FLOAT, listOf(channels), f32(q.scale)))
                        b.write(initMsg(name + "_zero_point", INT8, listOf(channels), ByteArray(channels)))
                    }
                    if (name in recipe.biasNames) biases[name] = data
                    done++
                    onProgress(done.toFloat() / total)
                }
                for (name in recipe.activations) a.write(outputMsg(name))
            }
        }
        return Pending(scales, biases)
    }

    private fun calibrate(
        env: OrtEnvironment, graph: File, plan: Plan, cal: Cal, emb: Int, threads: Int, progress: (String, Float) -> Unit,
    ): Ranges {
        val seen = RangeCollector()
        val from = System.nanoTime()
        val before = processPeakMb()
        var off = ""
        OrtSession.SessionOptions().use { so ->
            so.setIntraOpNumThreads(threads)
            off = CalibrationMemory.applyTo(so)
            env.createSession(graph.absolutePath, so).use { s ->
                val want = Recipe(plan).activations.toSet()
                for (i in cal.phone.indices) {
                    progress("校准 ${i + 1}/${cal.phone.size}", 0.1f + 0.7f * i / cal.phone.size)
                    val ins = mapOf(
                        "phone" to OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(cal.phone[i]), longArrayOf(1, 100, emb.toLong())),
                        "pitch" to OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(cal.pitch[i]), longArrayOf(1, 100)),
                        "pitchf" to OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(cal.pitchf[i]), longArrayOf(1, 100)),
                    )
                    try {
                        s.run(ins, want).use { r ->
                            for ((name, v) in r) seen.take(name, (v as OnnxTensor).floatBuffer)
                        }
                    } finally { ins.values.forEach { it.close() } }
                }
            }
        }
        RvcDiagnostics.record("导入校准：${cal.phone.size} 段用了 ${(System.nanoTime() - from) / 1_000_000} ms，关掉了$off，应用内存峰值 ${before ?: "?"} → ${processPeakMb() ?: "?"} MB")
        return seen.ranges()
    }

    private fun processPeakMb(): Long? = runCatching { CalibrationMemory.peakMb(File("/proc/self/status").readText()) }.getOrNull()

    /** 成品 = 模板 + 激活的缩放 + [assemble] 已经写好的权重 + 偏置（要用到前两样，所以最后写）。 */
    internal fun finish(plan: Plan, tplQdq: File, ranges: Ranges, pending: Pending, quantized: File, out: File) {
        val recipe = Recipe(plan)
        val aScale = HashMap<String, Float>()
        out.outputStream().buffered(1 shl 18).use { o ->
            tplQdq.inputStream().use { it.copyTo(o, 1 shl 16) }
            for (a in recipe.activations) {
                val (sc, zp) = activationScale(ranges.low[a] ?: 0f, ranges.high[a] ?: 0f)
                aScale[a] = sc
                o.write(initMsg(a + "_scale", FLOAT, emptyList(), f32(floatArrayOf(sc))))
                o.write(initMsg(a + "_zero_point", UINT8, emptyList(), byteArrayOf(zp.toByte())))
            }
            quantized.inputStream().use { it.copyTo(o, 1 shl 16) }
            for (br in recipe.biases) {
                val b = pending.bias[br.name] ?: throw IllegalArgumentException("模型缺少偏置 ${br.name}，结构和模板不一致")
                val ws = pending.weightScale[br.algo] ?: throw IllegalArgumentException("偏置 ${br.name} 的配对权重 ${br.algo} 未参与量化，结构和模板不一致")
                val asc = aScale[br.src] ?: throw IllegalArgumentException("偏置 ${br.name} 的激活 ${br.src} 未校准，结构和模板不一致")
                val (bs, q) = quantizeBias(b, asc, ws)
                val dl = listOf(b.size)
                o.write(initMsg(br.name + "_quantized", INT32, dl, i32(q)))
                o.write(initMsg(br.name + "_quantized_scale", FLOAT, dl, f32(bs)))
                o.write(initMsg(br.name + "_quantized_zero_point", INT32, dl, i32(IntArray(b.size))))
            }
        }
    }

    /**
     * T-107 F2（规格 2A）：纯 H / F 混合精度配方的直接流式拼图——不做 QDQ 激活校准、不建中间 FP32 全图、
     * 不缓存整份权重：模板字节之后按配方去向逐张量写 FLOAT16 / FLOAT initializer，每次只持有当前一张。
     * 任一权重无法写成 FP16（越界 / 非有限）抛 [Half.Unrepresentable]，调用方放弃该配方、退回基础图。
     */
    fun buildMixed(
        plan: Plan,
        weights: (WeightSink) -> Unit,
        template: File,
        out: File,
        progress: (String, Float) -> Unit = { _, _ -> },
    ) {
        require(!PrecisionPlan.needsCalibration(plan)) { "混合精度配方不应含 W / B / A 行" }
        val half = plan.rows.filter { it.kind == 'H' }.map { it.name }.toSet()
        val float = plan.rows.filter { it.kind == 'F' }.map { it.name }.toSet()
        val expected = plan.rows.filter { it.kind == 'R' }.map { it.name }.toSet()
        require(expected == half + float) { "混合精度配方的每个权重都必须是 H 或 F" }
        val written = HashSet<String>()
        progress("拼装混合精度图", 0f)
        out.outputStream().buffered(1 shl 20).use { o ->
            template.inputStream().use { it.copyTo(o, 1 shl 16) }
            weights { name, data, dims ->
                when (name) {
                    in half -> InitializerWriter.writeHalf(o, name, dims, data)
                    in float -> InitializerWriter.writeFloat(o, name, dims, data)
                    else -> throw IllegalArgumentException("配方外的权重 $name，结构和模板不一致")
                }
                require(written.add(name)) { "权重 $name 重复写入" }
                progress("拼装混合精度图", written.size.toFloat() / expected.size)
            }
        }
        val missing = expected - written
        require(missing.isEmpty()) { "模型缺少 ${missing.size} 个权重（如 ${missing.first()}），结构和模板不一致" }
        progress("完成", 1f)
    }

    @Suppress("unused") private fun writeAll(o: OutputStream, vararg b: ByteArray) = b.forEach { o.write(it) }
}
