/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.rvc.app.RvcDiagnostics
import com.rvc.app.audio.ProbeVoice
import com.rvc.app.audio.ReferenceBlocked
import com.rvc.app.audio.ReferenceJob
import com.rvc.app.audio.ReferenceProbe
import com.rvc.app.audio.ReferenceSweep
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest

/**
 * T-219：在手机上真的去问一个音色（见 [ReferenceProbe]）。声音只在内存里：不开麦克风，不碰喇叭，不存录音，不联网。
 * 检索、机架、音域映射、活力、共振峰一概不经过，量的就是模型自己。须在后台线程上调用。
 */
internal class ReferenceProbeDevice(private val context: Context) {
    /** 两组元音的特征，按特征模型和维度留着：每个音色都用同一份。 */
    private class Asked(val phones: List<FloatArray>, val digest: String)

    private val asked = HashMap<String, Asked>()

    /** 发烫了就先不测。 */
    fun cool(): Boolean = (context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0) < PowerManager.THERMAL_STATUS_MODERATE

    fun measure(job: ReferenceJob, sweep: ReferenceSweep, wanted: () -> Boolean): ReferenceSweep.End {
        if (!wanted()) return ReferenceSweep.End.Yielded
        if (freeMemoryBytes(context) < NEED_FREE_BYTES) throw ReferenceBlocked("内存不够，关掉别的应用再测")
        val from = SystemClock.elapsedRealtime()
        val before = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        try {
            val role = StreamQdqRole.open(job.dir)
            val generator = role.generatorFor(NativeEngineConfig.Tier.STANDARD)
            if (role.generatorSha256(generator) != job.digest) throw ReferenceBlocked("这个音色缺一档模型，重新导入后再测")
            val env = OrtEnvironment.getEnvironment()
            val phones = phones(env, role.embHint)
            if (!wanted()) return ReferenceSweep.End.Yielded
            val used = PhaseLock.prepare(generator, job.digest) ?: generator
            // 和引擎同一本额度账：占不到说明正有别的会话在用，让开。
            val owner = OwnedGenerator.reserve(GeneratorBudget.process, "probe", 0L, closer = { s: OrtSession -> s.closeOwned() }) {
                NativeOrtLoad.create(env, used, PhaseLock.cacheIdentity(generator, used, job.digest)) { cpuSessionOptions(THREADS) }
            } ?: return ReferenceSweep.End.Yielded
            try {
                val voice = Voice(env, owner.session, role, generator, phones.phones)
                return sweep.go(voice, wanted) { SystemClock.elapsedRealtime() - from >= BUDGET_MS }.also {
                    RvcDiagnostics.record("参考音高 ${role.vid}：${describe(it, sweep.done)}，用时 ${SystemClock.elapsedRealtime() - from} ms，元音特征 ${phones.digest}")
                }
            } finally {
                owner.close()
            }
        } finally {
            if (before != null) runCatching { Process.setThreadPriority(before) }
        }
    }

    private fun describe(end: ReferenceSweep.End, done: Int): String = when (end) {
        is ReferenceSweep.End.Told -> end.verdict.run { "${confidence.name} ${hz} Hz，两组差 ${"%.2f".format(java.util.Locale.ROOT, spreadSt)} 半音，${doubt?.say ?: "没有疑点"}" }
        ReferenceSweep.End.Late -> "时间用完，量了 $done 格"
        ReferenceSweep.End.Yielded -> "让开了，量了 $done 格"
    }

    /** 元音过一遍特征模型。模型文件换过就重算。 */
    private fun phones(env: OrtEnvironment, width: Int): Asked {
        val store = NativeModelStore()
        val hubert = store.resolveHubert(context.filesDir) ?: throw ReferenceBlocked("还没装特征模型，装好以后再测")
        val head = if (width == 256) store.resolveHubertV1Head(context.filesDir) else null
        val file = head ?: hubert
        val key = "$width:${file.name}:${file.length()}:${file.lastModified()}"
        asked[key]?.let { return it }
        val session = NativeOrtLoad.create(env, file) { cpuSessionOptions(THREADS) }
        try {
            val sizes = session.outputInfo.mapNotNull { (name, node) -> (node.info as? TensorInfo)?.shape?.getOrNull(2)?.toInt()?.takeIf { it > 0 }?.let { name to it } }.toMap()
            if (resolveHubertDim(width, sizes, head != null) != width) throw ReferenceBlocked("特征模型和这个音色对不上")
            val feature = HubertFeature(env, session, THREADS)
            val phones = ReferenceProbe.GROUPS.map { feature.runHubert(ReferenceProbe.vowels(it), dimension = width).phone }
            return Asked(phones, digest(phones)).also { asked[key] = it }
        } finally {
            session.closeOwned()
        }
    }

    private fun digest(phones: List<FloatArray>): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for (phone in phones) for (v in phone) {
            val bits = v.toRawBits()
            for (shift in 0..24 step 8) sha.update((bits shr shift).toByte())
        }
        return sha.digest().take(6).joinToString("") { "%02x".format(it) }
    }

    private class Voice(private val env: OrtEnvironment, private val session: OrtSession, role: StreamQdqRole, generator: File, private val phones: List<FloatArray>) : ProbeVoice {
        private val width = HubertFeature.embOf(session).also { if (it * ReferenceProbe.FRAMES != phones[0].size) throw ReferenceBlocked("特征模型和这个音色对不上") }
        private val frames = role.generatorFrames(generator)
        override val rate: Int = GeneratorOutputRate.resolve(
            ((session.outputInfo["audio"] ?: session.outputInfo.values.firstOrNull())?.info as? TensorInfo)?.shape?.takeIf { it.size == 3 }?.get(2),
            role.recordedOutputRate(generator), frames,
        ) { null } ?: throw ReferenceBlocked("认不出这个音色的输出采样率")

        override fun speak(group: Int, hz: Float): FloatArray {
            val (pitch, pitchf) = Rmvpe.f0ToPitch(FloatArray(ReferenceProbe.FRAMES) { hz })
            val t = ReferenceProbe.FRAMES.toLong()
            val inputs = LinkedHashMap<String, OnnxTensor>()
            try {
                inputs["phone"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(phones[group]), longArrayOf(1, t, width.toLong()))
                inputs["pitch"] = OnnxTensor.createTensor(env, LongBuffer.wrap(pitch), longArrayOf(1, t))
                inputs["pitchf"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(pitchf), longArrayOf(1, t))
                if (PhaseLock.INPUT in session.inputNames) inputs[PhaseLock.INPUT] = OnnxTensor.createTensor(env, FloatBuffer.allocate(1), longArrayOf(1, 1, 1))
                val audio = session.run(inputs).use { out ->
                    val tensor = (out.get("audio").orElse(null) ?: out.get(0)) as? OnnxTensor ?: throw ReferenceBlocked("这个音色没有合成出声音")
                    tensor.floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                }
                if (audio.size != frames * GeneratorOutputRate.samplesPerFrame(rate)) throw ReferenceBlocked("这个音色合成出来的长度不对")
                return audio
            } finally {
                inputs.values.forEach { it.close() }
            }
        }
    }

    private companion object {
        /** 一次最多用这么久，打开模型的时间也算在里头；没测完就停，下次接着来。每次至少量几格见 [ReferenceSweep.go]。 */
        const val BUDGET_MS = 15_000L
        const val THREADS = 2

        /** 特征模型和生成器先后各开一个，不同时开着。 */
        const val NEED_FREE_BYTES = 700L shl 20
    }
}
