package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/ModelCheck.kt，57 行）。
 * 改动：新增 dryRunQdq（最终 QDQ 产物 ORT Java 干跑校验）；已按 onnxruntime-qnn-1.22.0.jar
 * 实测字节码（OrtSession$Result.get(String) -> java.util.Optional<OnnxValue>）使用
 * out.get("audio").orElse(null) 解包。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

object ModelCheck {

    fun onnxProblem(f: File): String? = runCatching {
        val len = f.length()
        if (len < 1024) return "文件太小（$len 字节）"
        if (len > Int.MAX_VALUE) return null
        val b = if (len <= 32L * 1024 * 1024) {
            // Use a heap buffer for small/imported artifacts: Windows cannot unlink a mapped
            // staging file while the cleaner is deferred, and DPDF assets are small enough to
            // validate without a lingering file mapping.
            val bytes = f.inputStream().use { it.readBytes() }
            java.nio.ByteBuffer.wrap(bytes)
        } else {
            RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, len) }
        }
        val n = len.toInt()
        var graph: IntArray? = null
        walk(b, 0, n) { num, wire, vs, ve -> if (num == 7 && wire == 2) graph = intArrayOf(vs, ve) }?.let { return it }
        val g = graph ?: return "没有计算图（不是 ONNX 模型）"
        walk(b, g[0], g[1]) { _, _, _, _ -> }?.let { return "计算图$it" }
        null
    }.getOrElse { "读取失败：${it.message}" }

    private fun walk(b: java.nio.ByteBuffer, from: Int, to: Int, cb: (Int, Int, Int, Int) -> Unit): String? {
        var p = from
        fun varint(): Long? {
            var r = 0L; var sh = 0
            while (true) {
                if (p >= to || sh > 63) return null
                val x = b.get(p++).toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl sh)
                if (x < 0x80) return r
                sh += 7
            }
        }
        while (p < to) {
            val at = p
            val tag = varint() ?: return "在 $at 处截断"
            val num = (tag ushr 3).toInt(); val w = (tag and 7).toInt()
            if (num <= 0) return "在 $at 处字段号无效"
            when (w) {
                0 -> { varint() ?: return "在 $at 处截断"; cb(num, w, p, p) }
                1 -> { if (p + 8 > to) return "在 $at 处截断"; cb(num, w, p, p + 8); p += 8 }
                5 -> { if (p + 4 > to) return "在 $at 处截断"; cb(num, w, p, p + 4); p += 4 }
                2 -> {
                    val l = varint() ?: return "在 $at 处截断"
                    if (l < 0 || p + l > to) return "在 $at 处截断（字段 $num 长 $l，超出文件尾 ${to - p}）"
                    cb(num, w, p, (p + l).toInt()); p += l.toInt()
                }
                else -> return "在 $at 处线类型 $w 无效（不是 ONNX / 已损坏）"
            }
        }
        return null
    }

    /** 干跑结果：[problem] 为 null 表示通过；[audioLength] 为 audio 输出末维（失败时为 0）。 */
    data class DryRun(val problem: String?, val audioLength: Long)

    fun dryRunQdq(env: OrtEnvironment, onnxFile: File, emb: Int): String? = dryRunQdqDetailed(env, onnxFile, emb).problem

    /**
     * 最终 QDQ 产物干跑：T=100 帧零输入跑一次，要求 audio 为 [1,1,N]、N>0 且**全部**有限
     * （P0：旧版只抽查前 1,024 点）。返回末维 N，供调用方按图帧数 L 推定输出采样率。
     */
    fun dryRunQdqDetailed(env: OrtEnvironment, onnxFile: File, emb: Int): DryRun {
        if (emb <= 0) return DryRun("干跑失败：emb 非法（$emb）", 0)
        if (!onnxFile.isFile) return DryRun("干跑失败：模型文件不存在：${onnxFile.name}", 0)
        onnxProblem(onnxFile)?.let { return DryRun(it, 0) }
        return try {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))
                env.createSession(onnxFile.absolutePath, opts).use { session -> runAudio(env, session, emb) }
            }
        } catch (e: Exception) {
            DryRun("ORT 干跑失败：${e.message}", 0)
        }
    }

    /**
     * 对已建好的生成器会话干跑一次（零输入，T=100 帧；会话声明了 ph0 相位输入时一并给 0）。
     * 只在加载线程调用（冷开时静态输出维未知的老包才需要），不进实时线程。
     */
    fun runAudio(env: OrtEnvironment, session: OrtSession, emb: Int): DryRun {
        val frames = 100L
        val extra = HashMap<String, OnnxTensor>()
        try {
            return OnnxTensor.createTensor(env, FloatBuffer.allocate((frames * emb).toInt()), longArrayOf(1L, frames, emb.toLong())).use { phone ->
                OnnxTensor.createTensor(env, LongBuffer.allocate(frames.toInt()), longArrayOf(1L, frames)).use { pitch ->
                    OnnxTensor.createTensor(env, FloatBuffer.allocate(frames.toInt()), longArrayOf(1L, frames)).use { pitchf ->
                        val inputs = HashMap<String, OnnxTensor>()
                        inputs["phone"] = phone; inputs["pitch"] = pitch; inputs["pitchf"] = pitchf
                        if ("ph0" in session.inputNames) {
                            OnnxTensor.createTensor(env, FloatBuffer.allocate(1), longArrayOf(1L, 1L, 1L)).also { extra["ph0"] = it; inputs["ph0"] = it }
                        }
                        session.run(inputs).use { out ->
                            // onnxruntime-qnn-1.22.0.jar 实测：OrtSession.Result.get(String) 返回 Optional<OnnxValue>
                            val audioValue = out.get("audio").orElse(null) ?: return DryRun("干跑无 audio 输出", 0)
                            val audio = audioValue as? OnnxTensor ?: return DryRun("干跑 audio 输出不是张量", 0)
                            val shape = audio.info.shape
                            if (shape.size != 3) return DryRun("干跑 audio 输出 rank 异常（rank=${shape.size}，应为 3）", 0)
                            if (shape[0] != 1L || shape[1] != 1L) return DryRun("干跑 audio 输出形状异常（${shape.joinToString("×")}，应为 1×1×N）", 0)
                            if (shape[2] <= 0L) return DryRun("干跑 audio 输出长度异常（dim[2]=${shape[2]}，应大于 0）", 0)
                            val buf = audio.floatBuffer
                            if (buf.capacity() == 0) return DryRun("干跑 audio 输出为空", 0)
                            for (i in 0 until buf.capacity()) {
                                if (!buf.get(i).isFinite()) return DryRun("干跑 audio 输出含 NaN/Inf（第 $i 个值）", 0)
                            }
                            return DryRun(null, shape[2])
                        }
                    }
                }
            }
        } finally {
            extra.values.forEach { runCatching { it.close() } }
        }
    }
}
