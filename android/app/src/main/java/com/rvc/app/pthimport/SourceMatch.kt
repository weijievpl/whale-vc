/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * 流式读 ONNX 文件里的 initializer，只留下指定名字的原始字节摘要（纯 JVM）。
 * 端上导入的图由模板和一串 graph 片段首尾相接，电脑导出的是单个 graph，两种都能读；逐张量处理，不整份进堆。
 */
internal object InitializerDigests {
    private const val MAX_TENSOR_BYTES = 256L * 1024 * 1024

    private class Source(private val input: InputStream) {
        var pos = 0L
            private set

        fun byteOrEof(): Int = input.read().also { if (it >= 0) pos++ }

        fun varint(first: Int = byteOrEof()): Long {
            var c = first
            var r = 0L
            var shift = 0
            while (true) {
                if (c < 0) throw EOFException("ONNX 文件截断")
                r = r or ((c and 0x7f).toLong() shl shift)
                if (c < 0x80) return r
                shift += 7
                require(shift < 64) { "protobuf varint 过长" }
                c = byteOrEof()
            }
        }

        fun bytes(n: Long): ByteArray {
            require(n in 0..MAX_TENSOR_BYTES) { "张量过大：$n 字节" }
            val out = ByteArray(n.toInt())
            var at = 0
            while (at < out.size) {
                val k = input.read(out, at, out.size - at)
                if (k < 0) throw EOFException("ONNX 文件截断")
                at += k
            }
            pos += n
            return out
        }

        fun skip(n: Long) {
            var left = n
            val buf = ByteArray(minOf(64 * 1024L, maxOf(n, 1L)).toInt())
            while (left > 0) {
                val k = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (k < 0) throw EOFException("ONNX 文件截断")
                left -= k
            }
            pos += n
        }

        fun skipField(wire: Int) = when (wire) {
            0 -> { varint(); Unit }
            1 -> skip(8)
            2 -> skip(varint())
            5 -> skip(4)
            else -> throw IllegalArgumentException("不支持的 protobuf wire 类型 $wire")
        }
    }

    fun read(file: File, wanted: Set<String>): Map<String, String> = file.inputStream().buffered(1 shl 20).use { read(it, wanted) }

    fun read(input: InputStream, wanted: Set<String>): Map<String, String> {
        val out = HashMap<String, String>()
        find(input, wanted) { name, tensor, fields ->
            fields.firstOrNull { it.field == 9 && it.wire == 2 }?.let { out[name] = digest(tensor, it.payloadStart, it.end - it.payloadStart) }
        }
        return out
    }

    /** 名叫 [name] 的张量是什么形状；文件里没有就返回 null。 */
    fun shape(file: File, name: String): List<Int>? {
        var shape: List<Int>? = null
        file.inputStream().buffered(1 shl 20).use { input ->
            find(input, setOf(name)) { _, tensor, fields -> shape = OnnxGraph.dims(tensor, fields) }
        }
        return shape
    }

    private fun find(input: InputStream, wanted: Set<String>, found: (String, ByteArray, List<OnnxGraph.Span>) -> Unit) {
        val src = Source(input)
        while (true) {
            val first = src.byteOrEof()
            if (first < 0) return
            val key = src.varint(first)
            if (key == GRAPH) graph(src, src.varint(), wanted, found) else src.skipField((key and 7).toInt())
        }
    }

    private fun graph(src: Source, length: Long, wanted: Set<String>, found: (String, ByteArray, List<OnnxGraph.Span>) -> Unit) {
        val end = src.pos + length
        while (src.pos < end) {
            val key = src.varint()
            if (key != INITIALIZER) {
                src.skipField((key and 7).toInt())
                continue
            }
            val tensor = src.bytes(src.varint())
            val fields = OnnxGraph.scan(tensor)
            val nameSpan = fields.firstOrNull { it.field == 8 && it.wire == 2 } ?: continue
            val name = String(tensor, nameSpan.payloadStart, nameSpan.end - nameSpan.payloadStart, Charsets.UTF_8)
            if (name in wanted) found(name, tensor, fields)
        }
    }

    fun digest(bytes: ByteArray, from: Int = 0, length: Int = bytes.size): String =
        MessageDigest.getInstance("SHA-256").apply { update(bytes, from, length) }.digest().joinToString("") { "%02x".format(it) }

    /** ModelProto.graph（7，长度分隔）与 GraphProto.initializer（5，长度分隔）的字段键。 */
    private const val GRAPH = 7L shl 3 or 2L
    private const val INITIALIZER = 5L shl 3 or 2L
}

/**
 * T-116：核对用户选的 .pth 是不是已安装角色当初用的那一份（纯 JVM）。
 *
 * 角色包里没有记录 .pth 摘要，但基础 QDQ 图里的 INT8 权重与缩放只由权重决定，和校准无关：按同一套量化重算后
 * 逐张量比摘要，全部一致才允许生成附图。否则附图会挂在别的声音名下。
 */
internal object SourceMatch {
    /** 返回第一个对不上的权重名；全部一致返回 null。 */
    fun firstMismatch(baseGraph: File, plan: PthImport.Plan, weights: (PthImport.WeightSink) -> Unit): String? {
        val axis = plan.rows.filter { it.kind == 'W' }.associate { it.name to it.src.toInt() }
        val float = plan.rows.filter { it.kind == 'F' }.map { it.name }.toSet()
        val installed = InitializerDigests.read(baseGraph, axis.keys.flatMap { listOf("${it}_quantized", "${it}_scale") }.toSet() + float)
        val pending = (axis.keys + float).toMutableSet()
        var bad: String? = null
        weights { name, data, dims ->
            if (bad == null && name in pending) {
                val a = axis[name]
                val same = if (a != null) {
                    val q = PthImport.quantizeWeight(data, dims, a)
                    installed["${name}_quantized"] == InitializerDigests.digest(q.data) &&
                        installed["${name}_scale"] == InitializerDigests.digest(PthImport.littleEndian(q.scale))
                } else {
                    installed[name] == InitializerDigests.digest(PthImport.littleEndian(data))
                }
                if (same) pending -= name else bad = name
            }
        }
        return bad ?: pending.firstOrNull()
    }
}
