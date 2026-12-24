/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 照 torch.save 的写法拼一个 .pth：协议 2 的 data.pkl，加上每张张量一份原样存放的 data/<序号>。 */
internal object PthFixture {

    /** 一张权重：形状，以及第 i 个元素的值。要写到它时才算，真实尺寸的模型也不占多少内存。 */
    class Weight(vararg val dims: Int, val at: (Int) -> Float) {
        val size: Int get() = dims.fold(1) { a, b -> a * b }
    }

    /** 看着像随机、每次都一样的权重。 */
    fun noise(vararg dims: Int, seed: Int = 0): Weight =
        Weight(*dims) { i -> (((i + 1L + seed * 7919L) * 2_654_435_761L ushr 7) % 2001L - 1000L) / 8000f }

    /** [root] 的键值就是 .pth 的根字典；half = false 时按单精度存。 */
    fun write(file: File, root: Map<String, Any?>, half: Boolean = true): File {
        val pickler = Pickler(half).apply { value(root) }
        ZipOutputStream(file.outputStream().buffered(1 shl 16)).use { zip ->
            fun entry(name: String, bytes: ByteArray) {
                zip.putNextEntry(
                    ZipEntry("model/$name").apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    },
                )
                zip.write(bytes)
                zip.closeEntry()
            }
            entry("data.pkl", pickler.finish())
            pickler.weights.forEachIndexed { i, w -> entry("data/$i", bytesOf(w, half)) }
            entry("version", "3\n".toByteArray())
        }
        return file
    }

    private fun bytesOf(w: Weight, half: Boolean): ByteArray {
        val out = ByteBuffer.allocate(w.size * (if (half) 2 else 4)).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until w.size) if (half) out.putShort(Half.fromFloat(w.at(i))) else out.putFloat(w.at(i))
        return out.array()
    }

    private class Pickler(private val half: Boolean) {
        val weights = ArrayList<Weight>()
        private val out = ByteArrayOutputStream().apply { write(0x80); write(2) }

        fun finish(): ByteArray {
            out.write(0x2e)
            return out.toByteArray()
        }

        private fun ops(vararg codes: Int) = codes.forEach { out.write(it) }
        private fun int32(v: Int) = repeat(4) { out.write(v ushr (8 * it)) }
        private fun global(module: String, name: String) {
            ops(0x63)
            out.write("$module\n$name\n".toByteArray())
        }

        fun value(v: Any?) {
            when (v) {
                null -> ops(0x4e)
                is Boolean -> ops(if (v) 0x88 else 0x89)
                is Int -> { ops(0x4a); int32(v) }
                is String -> {
                    val text = v.toByteArray()
                    ops(0x58)
                    int32(text.size)
                    out.write(text)
                }
                is List<*> -> { ops(0x5d, 0x28); for (x in v) value(x); ops(0x65) }
                is Map<*, *> -> { ops(0x7d, 0x28); for ((k, x) in v) { value(k); value(x) }; ops(0x75) }
                is Weight -> tensor(v)
                else -> error("测试夹具不会写这种值：$v")
            }
        }

        private fun ints(v: List<Int>) { ops(0x28); for (x in v) value(x); ops(0x74) }

        private fun tensor(w: Weight) {
            global("torch._utils", "_rebuild_tensor_v2")
            ops(0x28, 0x28)
            value("storage")
            global("torch", if (half) "HalfStorage" else "FloatStorage")
            value(weights.size.toString())
            value("cpu")
            value(w.size)
            ops(0x74, 0x51)
            value(0)
            ints(w.dims.toList())
            ints(w.dims.indices.map { d -> w.dims.drop(d + 1).fold(1) { a, b -> a * b } })
            value(false)
            global("collections", "OrderedDict")
            ops(0x29, 0x52)
            ops(0x74, 0x52)
            weights += w
        }
    }
}
