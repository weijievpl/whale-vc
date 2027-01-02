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

    /** T-239：调出来的模型用浊音探针跑一次：输出要有形状、全部有限，还不能是一片静音。返回末维，供调用方推定输出采样率。 */
    fun dryRunVoiced(env: OrtEnvironment, onnxFile: File, emb: Int): DryRun {
        onnxProblem(onnxFile)?.let { return DryRun(it, 0) }
        return try {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))
                env.createSession(onnxFile.absolutePath, opts).use { session -> probeVoiced(env, session, emb, expected = null) }
            }
        } catch (e: Exception) {
            DryRun("ORT 干跑失败：${e.message}", 0)
        }
    }

    // ---- T-107 F2：通用干跑（附图专用）——输入类型、非零浊音样本、外部重采样前的精确长度 ----

    /** 生成器图在外部重采样前的精确输出点数：L 帧 × 输出率 / 100（48k 时 L35 = 16,800、L55 = 26,400）。 */
    fun expectedAudioLength(frames: Int, outputHz: Int): Long {
        require(frames > 0 && outputHz in setOf(32_000, 40_000, 48_000)) { "帧数或输出率非法：L$frames / $outputHz Hz" }
        return frames.toLong() * outputHz / 100
    }

    /** 固定的非零浊音探针（确定性、可复现）：特征非零、220 Hz 恒定有声音高。 */
    fun voicedProbe(emb: Int, frames: Int = 100): Triple<FloatArray, LongArray, FloatArray> {
        require(emb == 256 || emb == 768) { "特征维只能是 256 / 768：$emb" }
        val phone = FloatArray(frames * emb) { i -> (((i * 2654435761L) ushr 7) % 2001L - 1000L) / 4000f }
        val pitch = LongArray(frames) { PROBE_PITCH_COARSE }
        val pitchf = FloatArray(frames) { PROBE_PITCH_HZ }
        return Triple(phone, pitch, pitchf)
    }

    const val PROBE_PITCH_HZ = 220f
    /** RVC 粗音高（1–255 的 mel 桶）里 220 Hz 附近的值。 */
    const val PROBE_PITCH_COARSE = 105L

    /**
     * 输出张量的纯判定（可单测）：形状 [1,1,N]、N>0、全部有限、全零视为无效；给了 [expectedLength] 时必须逐点相等，
     * 失败在任何截长补短之前报出。
     */
    fun checkAudio(shape: LongArray, values: FloatArray, expectedLength: Long?, voiced: Boolean = expectedLength != null): DryRun {
        if (shape.size != 3) return DryRun("干跑 audio 输出 rank 异常（rank=${shape.size}，应为 3）", 0)
        if (shape[0] != 1L || shape[1] != 1L) return DryRun("干跑 audio 输出形状异常（${shape.joinToString("×")}，应为 1×1×N）", 0)
        if (shape[2] <= 0L) return DryRun("干跑 audio 输出长度异常（dim[2]=${shape[2]}，应大于 0）", 0)
        if (values.isEmpty()) return DryRun("干跑 audio 输出为空", 0)
        for (i in values.indices) {
            if (!values[i].isFinite()) return DryRun("干跑 audio 输出含 NaN/Inf（第 $i 个值）", 0)
        }
        if (expectedLength != null) {
            if (shape[2] != expectedLength || values.size.toLong() != expectedLength) {
                return DryRun("干跑 audio 输出长度 ${shape[2]} ≠ 期望 $expectedLength（外部重采样前）", shape[2])
            }
        }
        if (voiced && values.all { it == 0f }) return DryRun("干跑浊音探针输出全零", shape[2])
        return DryRun(null, shape[2])
    }

    /** 声明输入类型的纯判定：phone / pitchf / ph0 为 FLOAT，pitch 为 INT64；hasPh0 时必须有 ph0，反之不得有。 */
    fun checkInputTypes(types: Map<String, String>, hasPh0: Boolean): String? {
        val want = linkedMapOf("phone" to "FLOAT", "pitch" to "INT64", "pitchf" to "FLOAT")
        if (hasPh0) want["ph0"] = "FLOAT"
        for ((name, type) in want) {
            val got = types[name] ?: return "缺少输入 $name"
            if (got != type) return "输入 $name 类型为 $got，应为 $type"
        }
        val extra = types.keys - want.keys
        if (extra.isNotEmpty()) return "多出未声明的输入：${extra.sorted().joinToString()}"
        return null
    }

    /**
     * 附图（混合 FP16 / 末级 FP32）验收干跑：输入类型、非零浊音探针、精确长度。只在加载 / 导入线程调用。
     */
    fun dryRunVariant(env: OrtEnvironment, onnxFile: File, emb: Int, frames: Int, outputHz: Int, hasPh0: Boolean): DryRun {
        if (!onnxFile.isFile) return DryRun("干跑失败：模型文件不存在：${onnxFile.name}", 0)
        onnxProblem(onnxFile)?.let { return DryRun(it, 0) }
        val expected = runCatching { expectedAudioLength(frames, outputHz) }.getOrElse { return DryRun(it.message, 0) }
        return try {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))
                env.createSession(onnxFile.absolutePath, opts).use { session ->
                    val types = session.inputInfo.mapValues { (_, info) ->
                        ((info.info as? ai.onnxruntime.TensorInfo)?.type?.name) ?: "UNKNOWN"
                    }
                    checkInputTypes(types, hasPh0)?.let { return DryRun("附图输入不符：$it", 0) }
                    probeVoiced(env, session, emb, expected)
                }
            }
        } catch (e: Exception) {
            DryRun("ORT 干跑失败：${e.message}", 0)
        }
    }

    /** 用固定的浊音探针跑一次已建好的会话（声明了 ph0 时给 0）；[expected] 是外部重采样前的精确长度，null 就不核对。只在加载线程调用。 */
    fun probeVoiced(env: OrtEnvironment, session: OrtSession, emb: Int, expected: Long?): DryRun {
        val (phoneData, pitchData, pitchfData) = voicedProbe(emb)
        val t = 100L
        val extra = HashMap<String, OnnxTensor>()
        try {
            return OnnxTensor.createTensor(env, FloatBuffer.wrap(phoneData), longArrayOf(1L, t, emb.toLong())).use { phone ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(pitchData), longArrayOf(1L, t)).use { pitch ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(pitchfData), longArrayOf(1L, t)).use { pitchf ->
                        val inputs = hashMapOf("phone" to phone, "pitch" to pitch, "pitchf" to pitchf)
                        if ("ph0" in session.inputNames) {
                            OnnxTensor.createTensor(env, FloatBuffer.allocate(1), longArrayOf(1L, 1L, 1L)).also { extra["ph0"] = it; inputs["ph0"] = it }
                        }
                        session.run(inputs).use { out -> audioOf(out, expected, voiced = true) }
                    }
                }
            }
        } finally {
            extra.values.forEach { runCatching { it.close() } }
        }
    }

    private fun audioOf(out: OrtSession.Result, expectedLength: Long?, voiced: Boolean): DryRun {
        // onnxruntime-qnn-1.22.0.jar 实测：OrtSession.Result.get(String) 返回 Optional<OnnxValue>
        val audioValue = out.get("audio").orElse(null) ?: return DryRun("干跑无 audio 输出", 0)
        val audio = audioValue as? OnnxTensor ?: return DryRun("干跑 audio 输出不是张量", 0)
        val buf = audio.floatBuffer
        val values = FloatArray(buf.remaining()).also { buf.get(it) }
        return checkAudio(audio.info.shape, values, expectedLength, voiced)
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
                        session.run(inputs).use { out -> return audioOf(out, expectedLength = null, voiced = false) }
                    }
                }
            }
        } finally {
            extra.values.forEach { runCatching { it.close() } }
        }
    }
}
