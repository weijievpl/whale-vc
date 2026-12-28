/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.DecoderPack
import com.rvc.app.pthimport.InitializerDigests
import com.rvc.app.pthimport.PthImport
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * T-189：把装好的 8 位模型从声码器入口切开，前半张（文本编码 + 流）单独存一份，交给 ORT；后半张由 C++ 声码器算。
 *
 * 节点和权重都从正在用的那张图里原样抄出来，所以声音的内容和原来一样。它是可以随时重做的副产品，
 * 和相位锁定的改写版放在一起，源图换了就重切。纯 JVM。
 */
internal object FrontGraph {
    /** 声码器吃的特征：[1, 通道, 帧]。 */
    const val OUTPUT = "/Mul_3_output_0"
    private const val VERSION = 1
    private const val VOICE = "n.${DecoderPack.VOICE_WEIGHT}"
    private val INPUTS = setOf("phone", "pitch")
    private val writers = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** [voice] 是这张图里认音色用的那张权重的摘要，和 [DecoderPack.Opened.voice] 相同才是一对。 */
    class Ready(val file: File, val voice: String, val identity: String)

    /** 切好并返回；切过的直接用。结构和认识的不一样时抛 [OnnxPieces.Unfit]。要读写几十 MB，只在后台线程调用。 */
    fun prepare(generator: File, sha256: String, features: Int, frames: Int): Ready =
        synchronized(writers.getOrPut(generator.absolutePath) { Any() }) {
            val front = File(generator.parentFile, generator.name.removeSuffix(".onnx") + ".front.onnx")
            val meta = File(generator.parentFile, front.name + ".meta")
            val stamp = "v$VERSION|$sha256|"
            val identity = "front$VERSION-$sha256"
            val known = runCatching { meta.readText() }.getOrNull()
            if (front.isFile && known != null && known.startsWith(stamp) && known.endsWith("|${front.length()}")) {
                return@synchronized Ready(front, known.removePrefix(stamp).substringBefore('|'), identity)
            }
            val voice = InitializerDigests.read(generator, setOf(VOICE)).getOrElse(VOICE) { throw OnnxPieces.Unfit("这张图里没有 $VOICE") }
            val temporary = File(generator.parentFile, ".${front.name}.tmp")
            try {
                val bytes = FileChannel.open(generator.toPath()).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
                FileOutputStream(temporary).use { out ->
                    out.buffered(1 shl 18).let { cut(OnnxPieces(bytes), features, frames, it); it.flush() }
                    out.fd.sync()
                }
                meta.delete()
                Files.move(temporary.toPath(), front.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                meta.writeText("$stamp$voice|${front.length()}")
            } finally {
                temporary.delete()
            }
            Ready(front, voice, identity)
        }

    /** 写出前半张图。权重一张一段接在后面，和导入写出来的文件是同一种拼法，不用整份攒在内存里。 */
    internal fun cut(pieces: OnnxPieces, features: Int, frames: Int, out: java.io.OutputStream) {
        val nodes = pieces.behind(OUTPUT, INPUTS)
        val used = nodes.flatMapTo(LinkedHashSet()) { it.inputs }
        for (name in INPUTS) if (name !in used || name !in pieces.inputs) throw OnnxPieces.Unfit("前半张图没有用到 $name")
        if (nodes.any { it.name.startsWith("/dec/") }) throw OnnxPieces.Unfit("声码器没有切干净")
        val graph = PthImport.Pb()
        for (node in nodes) graph.bytes(1, pieces.read(node.body))
        graph.bytes(2, "front".toByteArray())
        for (name in INPUTS) graph.bytes(11, pieces.read(pieces.inputs.getValue(name)))
        graph.bytes(12, G0Stage.tensorInfo(OUTPUT, listOf(1, features, frames)))
        val head = PthImport.Pb()
        head.b.write(pieces.header.toByteArray())
        head.bytes(7, graph.out())
        out.write(head.out())
        for (name in used) {
            val constant = pieces.constants[name] ?: continue
            val part = PthImport.Pb().apply { bytes(5, pieces.read(constant.body)) }
            out.write(PthImport.Pb().apply { bytes(7, part.out()) }.out())
        }
    }
}
