/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 照 faiss 的写法拼一个 IVF-Flat 索引（L2 距离，IxF2 聚类中心，ilar/full 倒排表）。 */
internal object FaissFixture {
    /**
     * [at] 给出第几条特征的第几个数，[centre] 给出第几组聚类中心的第几个数。
     * [vectors] = 0 就是训练完、还没放进特征的 trained_ 文件。
     */
    fun iwFl(
        d: Int = 8, vectors: Int = 4, metric: Int = 1, nlist: Int = 1,
        centre: ((Int, Int) -> Float)? = null, at: ((Int, Int) -> Float)? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun i32(v: Int) { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun i64(v: Long) { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()) }
        fun f32(v: Float) { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(v).array()) }
        out.write("IwFl".toByteArray(Charsets.US_ASCII))
        i32(d); i64(vectors.toLong()); i64(0); i64(0); out.write(1); i32(metric)
        i64(nlist.toLong()); i64(0)
        out.write("IxF2".toByteArray(Charsets.US_ASCII))
        i32(d); i64((nlist * d).toLong()); i64(0); i64(0); out.write(1); i32(1)
        i64((nlist * d).toLong())
        repeat(nlist * d) { f32(centre?.invoke(it / d, it % d) ?: it.toFloat()) }
        out.write(1); i64(0)
        out.write("ilar".toByteArray(Charsets.US_ASCII)); i64(nlist.toLong()); i64((d * 4).toLong())
        out.write("full".toByteArray(Charsets.US_ASCII)); i64(nlist.toLong())
        val size = vectors / nlist
        repeat(nlist) { i64(size.toLong()) }
        for (li in 0 until nlist) {
            repeat(size) { n -> repeat(d) { j -> f32(at?.invoke(li * size + n, j) ?: (li + j).toFloat()) } }
            repeat(size) { i64(it.toLong()) }
        }
        return out.toByteArray()
    }
}
