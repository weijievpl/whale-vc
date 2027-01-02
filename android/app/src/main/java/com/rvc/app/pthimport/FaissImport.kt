package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/FaissImport.kt，209 行）。
 * 改动：包名改为 com.rvc.app.pthimport；新增 File 重载转发给 InputStream 主签名；T-133 加 [peek]；其余未改。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object FaissImport {
    const val MAX_DIM = 4096
    const val MAX_NLIST = 262_144
    const val MAX_CENTROID_BYTES = 128L * 1024 * 1024
    const val HEADER_BYTES = 16
    private val KINDS = setOf("IwFl", "IvFl", "IwSq")

    /** 文件开头写着的种类、维度和条数。 */
    class Header(val kind: String, val d: Int, val vectors: Long) {
        /** 这一种读得懂。读不懂的，后面两个数也不可信。 */
        val known: Boolean get() = kind in KINDS
    }

    /** 只读开头 16 字节。索引有没有内容、配不配得上模型，看这里就知道，不用先读完几百 MB。文件太短时为 null。 */
    fun peek(input: InputStream): Header? {
        val head = ByteArray(HEADER_BYTES)
        var n = 0
        while (n < head.size) {
            val r = input.read(head, n, head.size - n)
            if (r < 0) return null
            n += r
        }
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        return Header(String(head, 0, 4, Charsets.US_ASCII), b.getInt(4), b.getLong(8))
    }

    class Info(
        val d: Int, val nlist: Int, val ntotal: Long, val kept: Int, val lists: Int = nlist,
        val want: Int = kept, val limit: Int = want, val memCapped: Boolean = false,
    )

    fun maxKeep(d: Int, maxBytes: Long): Int {
        require(d > 0)
        val byArr = (Int.MAX_VALUE - 64L) / d
        val byMem = if (maxBytes == Long.MAX_VALUE) Long.MAX_VALUE else maxBytes / (d * 4L)
        return minOf(byArr, byMem).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private class Rd(i: InputStream, val inputLength: Long? = null) {
        val s = BufferedInputStream(i, 1 shl 20)
        var bytesRead: Long = 0
            private set
        private fun checkRemaining(n: Long) {
            require(n >= 0) { "index 读取长度不能为负数" }
            if (inputLength != null) {
                require(bytesRead <= inputLength && n <= inputLength - bytesRead) { "索引文件截断或头部声明越界" }
            }
        }
        fun bytes(n: Int): ByteArray {
            require(n >= 0) { "index 读取长度不能为负数" }
            checkRemaining(n.toLong())
            val a = ByteArray(n); var o = 0
            while (o < n) { val r = s.read(a, o, n - o); if (r < 0) throw IllegalArgumentException("index 文件不完整"); o += r; bytesRead += r }
            return a
        }
        fun skip(n0: Long) {
            require(n0 >= 0) { "index 跳过长度不能为负数" }
            checkRemaining(n0)
            var n = n0
            while (n > 0) {
                val r = s.skip(n)
                if (r <= 0) { bytes(1); n-- } else { bytesRead += r; n -= r }
            }
        }
        fun u8() = bytes(1)[0].toInt() and 0xff
        fun i32() = ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).int
        fun i64() = ByteBuffer.wrap(bytes(8)).order(ByteOrder.LITTLE_ENDIAN).long
        fun f32() = ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).float
        fun fourcc() = String(bytes(4), Charsets.US_ASCII)
    }

    internal fun half(h: Int): Float {
        val sgn = (h ushr 15) and 1; val e = (h ushr 10) and 0x1f; val m = h and 0x3ff
        val v = when (e) {
            0 -> m / 1024f * Math.pow(2.0, -14.0).toFloat()
            31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> (1 + m / 1024f) * Math.pow(2.0, (e - 15).toDouble()).toFloat()
        }
        return if (sgn == 1) -v else v
    }

    private class Hdr(val d: Int, val ntotal: Long, val metric: Int)
    private fun header(r: Rd): Hdr {
        val d = r.i32(); val nt = r.i64(); r.i64(); r.i64(); r.u8()
        val metric = r.i32(); if (metric > 1) r.f32()
        return Hdr(d, nt, metric)
    }

    fun convert(input: InputStream, out: File, cap: Int = 10000, maxLists: Int = 128, maxBytes: Long = Long.MAX_VALUE, inputLength: Long? = null): Info {
        require(maxBytes >= 0) { "索引内存预算不能为负数" }
        require(inputLength == null || inputLength >= 0) { "索引文件长度不能为负数" }
        val r = Rd(input, inputLength)
        val h = r.fourcc()
        if (h == "IvSQ") throw IllegalArgumentException("这个索引是旧版 IVF-SQ 格式（IvSQ），暂不支持，可以不导入索引")
        if (h != "IwFl" && h != "IvFl" && h != "IwSq") throw IllegalArgumentException("不支持的 index 类型 $h（只支持 RVC 的 IVF-Flat / IVF-SQ），可以不导入索引")
        val hd = header(r)
        if (hd.metric != 1) throw IllegalArgumentException("只支持 L2 距离的 index")
        val d = hd.d
        require(d in 1..MAX_DIM) { "索引维度超出安全范围（d=$d，最大 $MAX_DIM）" }
        val nlistLong = r.i64(); r.i64()
        require(nlistLong in 1L..MAX_NLIST.toLong()) { "索引聚类数超出安全范围（nlist=$nlistLong）" }
        val nlist = nlistLong.toInt()
        val qh = r.fourcc()
        if (qh != "IxF2" && qh != "IxFl") throw IllegalArgumentException("不支持的量化器 $qh")
        val qhd = header(r)
        val qn = r.i64()
        val expectedQn = try { Math.multiplyExact(nlistLong, d.toLong()) } catch (e: ArithmeticException) { throw IllegalArgumentException("聚类中心元素数溢出", e) }
        if (qn != expectedQn || qhd.d != d) throw IllegalArgumentException("聚类中心大小不符")
        val centBytes = try { Math.multiplyExact(qn, 4L) } catch (e: ArithmeticException) { throw IllegalArgumentException("聚类中心字节数溢出", e) }
        val headerMem = try { Math.addExact(Math.multiplyExact(centBytes, 2L), Math.multiplyExact(nlistLong, 8L)) }
            catch (e: ArithmeticException) { throw IllegalArgumentException("索引头部内存预算溢出", e) }
        require(centBytes <= MAX_CENTROID_BYTES) { "聚类中心超过安全内存上限（${centBytes} bytes）" }
        require(headerMem <= maxBytes) { "索引头部超过内存预算（需要 $headerMem bytes，预算 $maxBytes）" }
        if (inputLength != null) {
            require(r.bytesRead <= inputLength && centBytes <= inputLength - r.bytesRead) { "索引文件截断或头部声明越界" }
        }
        require(centBytes <= Int.MAX_VALUE.toLong() - 8) { "聚类中心太大（nlist=$nlist, d=$d），可以不导入索引" }
        val cent = r.bytes(centBytes.toInt())

        fun checkedSkipBytes(count: Long, width: Long): Long = try {
            Math.multiplyExact(count, width)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("索引声明的跳过长度溢出", e)
        }
        if (h == "IwFl" || h == "IwSq") { val dm = r.u8(); r.skip(checkedSkipBytes(r.i64(), 8L)); if (dm == 2) r.skip(checkedSkipBytes(r.i64(), 16L)) }
        else { r.u8(); r.skip(checkedSkipBytes(r.i64(), 8L)) }
        val sq = if (h == "IwSq") Sq.read(r, d) else null
        if (sq != null && r.i64().toInt() != sq.codeSize) throw IllegalArgumentException("IVF-SQ 编码长度不符，可以不导入索引")
        val byResidual = sq != null && r.u8() != 0
        val il = r.fourcc()
        if (il != "ilar") throw IllegalArgumentException("不支持的倒排表 $il")
        val listCount = r.i64()
        if (listCount != nlistLong) throw IllegalArgumentException("倒排表数量不符")
        val codeSizeLong = r.i64()
        require(codeSizeLong in 1L..Int.MAX_VALUE.toLong()) { "倒排表编码长度异常" }
        val codeSize = codeSizeLong.toInt()
        if (sq == null && codeSize != d * 4) throw IllegalArgumentException("不是 Flat 编码（code_size=$codeSize）")
        if (sq != null && codeSize != sq.codeSize) throw IllegalArgumentException("IVF-SQ 编码长度不符（code_size=$codeSize，应为 ${sq.codeSize}），可以不导入索引")
        val sizes = LongArray(nlist)
        when (val kind = r.fourcc()) {
            "full" -> {
                val nLong = r.i64()
                if (nLong != nlistLong) throw IllegalArgumentException("倒排表 full 条目数不符")
                for (i in 0 until nlist) sizes[i] = r.i64()
            }
            "sprs" -> {
                val nLong = r.i64()
                require(nLong in 0L..(nlistLong * 2L) && nLong % 2L == 0L) { "倒排表 sprs 长度异常" }
                repeat((nLong / 2).toInt()) {
                    val index = r.i64()
                    require(index in 0 until nlistLong) { "倒排表 sprs 下标越界" }
                    val size = r.i64()
                    require(size >= 0) { "倒排表大小异常" }
                    sizes[index.toInt()] = size
                }
            }
            else -> throw IllegalArgumentException("不支持的倒排表格式 $kind")
        }
        if (sizes.any { it < 0 || it > Int.MAX_VALUE }) throw IllegalArgumentException("倒排表大小异常，可以不导入索引")
        val ntotal = sizes.sum()
        val remainingBudget = (maxBytes - headerMem).coerceAtLeast(0L)
        require(remainingBudget >= d.toLong() * 4L) { "索引倒排表内存预算不足以保留一个向量" }
        val room = maxKeep(d, remainingBudget)

        val limit = minOf(maxOf(cap, 1), room)
        val memCapped = room < cap && ntotal > room
        var ratio = if (ntotal > limit) limit.toDouble() / ntotal else 1.0
        fun keepOf(rt: Double) = IntArray(nlist) { if (sizes[it] == 0L) 0 else maxOf(1L, Math.round(sizes[it] * rt)).coerceAtMost(sizes[it]).toInt() }
        var keep = keepOf(ratio)
        repeat(8) { val tot = keep.sumOf { it.toLong() }; if (tot <= room) return@repeat; ratio *= room.toDouble() / tot * 0.999; keep = keepOf(ratio) }
        if (keep.sumOf { it.toLong() } > room) throw IllegalArgumentException("索引倒排表太多，按本机内存放不下，可以不导入索引")
        val lists = Array(nlist) { li ->
            val n = sizes[li].toInt(); val k = keep[li]
            val v = FloatArray(k * d); var next = 0
            for (i in 0 until n) {
                val want = next < k && i == (next.toLong() * n / k).toInt()
                if (want) {
                    if (sq == null) ByteBuffer.wrap(r.bytes(codeSize)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v, next * d, d)
                    else {
                        sq.decode(r.bytes(codeSize), v, next * d)
                        if (byResidual) { val cb = ByteBuffer.wrap(cent).order(ByteOrder.LITTLE_ENDIAN); for (j in 0 until d) v[next * d + j] += cb.getFloat((li * d + j) * 4) }
                    }
                    next++
                } else r.skip(codeSize.toLong())
            }
            r.skip(n * 8L)
            v
        }
        val c0 = FloatArray(nlist * d).also { ByteBuffer.wrap(cent).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        val (groups, ng) = if (nlist > maxLists) regroup(c0, keep, nlist, d, maxLists) else IntArray(nlist) { it } to nlist
        val members = Array(ng) { g -> (0 until nlist).filter { groups[it] == g && keep[it] > 0 } }.filter { it.isNotEmpty() }
        val nl = members.size
        val kept = keep.sum()
        val starts = IntArray(nl + 1).also { for (g in 0 until nl) it[g + 1] = it[g] + members[g].sumOf { li -> keep[li] } }
        val newCent = FloatArray(nl * d)
        for (g in 0 until nl) {
            if (ng == nlist) { System.arraycopy(c0, members[g][0] * d, newCent, g * d, d); continue }
            val cnt = starts[g + 1] - starts[g]
            for (li in members[g]) { val v = lists[li]; for (i in v.indices) newCent[g * d + i % d] += v[i] }
            for (j in 0 until d) newCent[g * d + j] /= cnt
        }
        DataOutputStream(out.outputStream().buffered(1 shl 20)).use { o ->
            val bb = ByteBuffer.allocate(8 + 12 + (nl + 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("ATRIIDX1".toByteArray(Charsets.US_ASCII)); bb.putInt(nl); bb.putInt(d); bb.putInt(kept)
            starts.forEach { bb.putInt(it) }
            o.write(bb.array())
            val x = ByteBuffer.allocate(1 shl 20).order(ByteOrder.LITTLE_ENDIAN)
            fun wf(a: FloatArray) {
                var p = 0
                while (p < a.size) {
                    val n = minOf(a.size - p, x.capacity() / 4); x.clear(); x.asFloatBuffer().put(a, p, n); o.write(x.array(), 0, n * 4); p += n
                }
            }
            var i0 = 0
            wf(newCent)
            while (i0 < kept) {
                val n = minOf(kept - i0, x.capacity() / 4); x.clear(); for (i in 0 until n) x.putInt(i0 + i); o.write(x.array(), 0, n * 4); i0 += n
            }
            for (g in 0 until nl) for (li in members[g]) wf(lists[li])
        }
        return Info(d, nlist, ntotal, kept, nl, want = cap, limit = limit, memCapped = memCapped)
    }

    fun convert(input: File, out: File, cap: Int = 10000, maxLists: Int = 128, maxBytes: Long = Long.MAX_VALUE): Info =
        input.inputStream().buffered(1 shl 20).use { convert(it, out, cap, maxLists, maxBytes, input.length()) }

    private class Sq(val qtype: Int, val d: Int, val codeSize: Int, val trained: FloatArray) {
        fun decode(c: ByteArray, v: FloatArray, off: Int) {
            for (i in 0 until d) {
                v[off + i] = when (qtype) {
                    0, 2 -> { val x = (c[i].toInt() and 0xff); lin(i, (x + 0.5f) / 255f) }
                    1, 3 -> { val x = (c[i / 2].toInt() and 0xff) shr ((i and 1) * 4) and 0xf; lin(i, (x + 0.5f) / 15f) }
                    4 -> FaissImport.half(((c[2 * i].toInt() and 0xff) or ((c[2 * i + 1].toInt() and 0xff) shl 8)))
                    5 -> (c[i].toInt() and 0xff).toFloat()
                    7 -> java.lang.Float.intBitsToFloat(((c[2 * i].toInt() and 0xff) or ((c[2 * i + 1].toInt() and 0xff) shl 8)) shl 16)
                    else -> 0f
                }
            }
        }
        private fun lin(i: Int, t: Float): Float =
            if (qtype == 0 || qtype == 1) trained[i] + t * trained[d + i] else trained[0] + t * trained[1]
        companion object {
            private val NAMES = mapOf(6 to "6bit", 8 to "8bit_direct_signed")
            fun read(r: Rd, d: Int): Sq {
                val qtype = r.i32(); r.i32(); r.f32()
                val sd = r.i64().toInt(); val cs = r.i64().toInt()
                val n = r.i64()
                if (n < 0 || n > 1_000_000) throw IllegalArgumentException("IVF-SQ 码本大小异常（$n），可以不导入索引")
                val tr = FloatArray(n.toInt()) { r.f32() }
                if (sd != d) throw IllegalArgumentException("IVF-SQ 维度不符（$sd ≠ $d）")
                val need = when (qtype) { 0, 1 -> 2 * d; 2, 3 -> 2; 4, 5, 7 -> 0; else -> -1 }
                if (need < 0) throw IllegalArgumentException("这个索引是 IVF-SQ（${NAMES[qtype] ?: "qtype=$qtype"}）格式，暂不支持，可以不导入索引")
                if (tr.size < need) throw IllegalArgumentException("IVF-SQ 码本不完整（${tr.size} < $need）")
                val expect = when (qtype) { 1, 3 -> (d + 1) / 2; 4, 7 -> 2 * d; else -> d }
                if (cs != expect) throw IllegalArgumentException("IVF-SQ 编码长度不符（$cs ≠ $expect）")
                return Sq(qtype, d, cs, tr)
            }
        }
    }

    /** 把 [n] 个聚类中心归成 [k] 组，[w] 是每个中心底下有几条特征。返回各归哪一组。[step] 每过一遍叫一次，里面抛异常就停下。 */
    internal fun regroup(c: FloatArray, w: IntArray, n: Int, d: Int, k: Int, iters: Int = 10, step: () -> Unit = {}): Pair<IntArray, Int> {
        val cen = FloatArray(k * d)
        for (g in 0 until k) System.arraycopy(c, (g.toLong() * n / k).toInt() * d, cen, g * d, d)
        val asg = IntArray(n)
        repeat(iters) {
            step()
            for (i in 0 until n) {
                var best = 0; var bd = Float.MAX_VALUE
                for (g in 0 until k) {
                    var s = 0f; for (j in 0 until d) { val t = c[i * d + j] - cen[g * d + j]; s += t * t }
                    if (s < bd) { bd = s; best = g }
                }
                asg[i] = best
            }
            val sum = DoubleArray(k * d); val cnt = DoubleArray(k)
            for (i in 0 until n) { val ww = maxOf(w[i], 1).toDouble(); val g = asg[i]; cnt[g] += ww; for (j in 0 until d) sum[g * d + j] += c[i * d + j] * ww }
            for (g in 0 until k) if (cnt[g] > 0) for (j in 0 until d) cen[g * d + j] = (sum[g * d + j] / cnt[g]).toFloat()
        }
        return asg to k
    }
}
