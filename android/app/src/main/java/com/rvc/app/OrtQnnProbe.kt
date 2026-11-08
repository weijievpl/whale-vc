package com.rvc.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * QNN/HTP 探针 + 基准（App 进程内）。
 *
 * 已确认（2026-11-07 实测）：
 *  - App 进程里 libQnnHtpV79Stub.so / libcdsprpc.so 都能正常 dlopen
 *    （Termux 里会因 libunwindstack 缺 Xzs_Construct 失败）
 *  - QNN EP session 能创建，推理 467ms vs CPU 900ms → HTP 真实生效
 *
 * 本文件负责把 QNN 的各种加速开关逐个测出来，给 Python 侧定参数。
 */
object OrtQnnProbe {

    private const val TAG = "OrtQnnProbe"

    data class Result(
        val ok: Boolean,
        val providers: List<String>,
        val createMs: Long,
        val runsMs: List<Long>,
        val htpLoaded: List<String>,
        val message: String,
    ) {
        val avgMs: Long get() = if (runsMs.isEmpty()) 0 else runsMs.average().toLong()
    }

    /** 本机 HTP 架构后缀（sm8750 → V79）。 */
    fun socSuffix(): String = when (RoleManager.effectiveSoc().lowercase()) {
        "sm8475", "sm8450" -> "V69"
        "sm8550" -> "V73"
        "sm8650" -> "V75"
        "sm8750" -> "V79"
        "sm8850" -> "V81"
        else -> "V79"
    }

    fun loadedQnnLibsPublic(): List<String> = loadedQnnLibs()

    private fun loadedQnnLibs(): List<String> = try {
        File("/proc/self/maps").readLines()
            .mapNotNull { it.split(Regex("\\s+")).lastOrNull() }
            .filter {
                it.contains("Qnn", true) || it.contains("cdsprpc", true) ||
                    it.contains("vmmem", true) || it.contains("adsprpc", true)
            }
            .distinct()
            .sorted()
    } catch (e: Throwable) {
        emptyList()
    }

    /** 模型目录候选（外部存储 → app 私有）。 */
    fun findModelDir(filesDir: File? = null): File? {
        val cands = buildList {
            add(File(android.os.Environment.getExternalStorageDirectory(), "models/胡桃"))
            add(File(android.os.Environment.getExternalStorageDirectory(), "源码/模型/胡桃"))
            if (filesDir != null) add(File(filesDir, "onnx"))
        }
        return cands.firstOrNull { File(it, "hutao.onnx").isFile }
    }

    // ---------------------------------------------------------------- 推理

    /** 用固定形状跑 hutao.onnx：先 warmup 次不计，再计 timed 次。 */
    private fun runHutao(
        env: OrtEnvironment, session: OrtSession,
        out: MutableList<Long>, warmup: Int, timed: Int,
    ) {
        val n = 64
        repeat(warmup + timed) { idx ->
            val feeds = HashMap<String, OnnxTensor>()
            try {
                feeds["phone"] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(FloatArray(n * 768) { 0.01f }),
                    longArrayOf(1, n.toLong(), 768))
                feeds["phone_lengths"] = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(longArrayOf(n.toLong())), longArrayOf(1))
                feeds["pitch"] = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(LongArray(n) { 60L }), longArrayOf(1, n.toLong()))
                feeds["nsff0"] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(FloatArray(n) { 200f }), longArrayOf(1, n.toLong()))
                feeds["sid"] = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(longArrayOf(0L)), longArrayOf(1))
                val t0 = System.currentTimeMillis()
                session.run(feeds).use { r -> r.size() }
                val dt = System.currentTimeMillis() - t0
                if (idx >= warmup) out.add(dt)
            } finally {
                feeds.values.forEach { runCatching { it.close() } }
            }
        }
    }

    /** CPU 基线（8 线程）。 */
    fun probeCpu(modelDir: File, threads: Int = 8): Result {
        val model = File(modelDir, "hutao.onnx")
        if (!model.isFile) {
            return Result(false, emptyList(), 0, emptyList(), loadedQnnLibs(),
                "缺模型: ${model.absolutePath}")
        }
        val env = OrtEnvironment.getEnvironment()
        val so = OrtSession.SessionOptions()
        val session: OrtSession
        val createMs: Long
        try {
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            so.setIntraOpNumThreads(threads)
            val t0 = System.currentTimeMillis()
            session = env.createSession(model.absolutePath, so)
            createMs = System.currentTimeMillis() - t0
        } catch (t: Throwable) {
            runCatching { so.close() }
            return Result(false, emptyList(), 0, emptyList(), loadedQnnLibs(),
                "CPU session 失败: ${t.message}")
        } finally {
            runCatching { so.close() }
        }
        val runs = ArrayList<Long>()
        try {
            runHutao(env, session, runs, warmup = 1, timed = 3)
        } catch (t: Throwable) {
            return Result(false, emptyList(), createMs, runs, loadedQnnLibs(),
                "CPU 推理失败: ${t.message}")
        } finally {
            runCatching { session.close() }
        }
        return Result(true, emptyList(), createMs, runs, emptyQnnLibs, "CPU threads=$threads")
    }

    private val emptyQnnLibs: List<String> = emptyList()

    /** QNN 一次（默认参数）。 */
    fun probe(modelDir: File, nativeLibDir: String): Result =
        probeWith(modelDir, nativeLibDir, qnnOpts(nativeLibDir), "QNN 默认")

    /** 构造 QNN provider 选项。 */
    fun qnnOpts(
        nativeLibDir: String,
        fp16: Boolean = true,
        perfMode: String = "burst",
        cacheDir: File? = null,
        graphOpt: Boolean = true,
    ): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        m["backend_path"] = File(nativeLibDir, "libQnnHtp.so").absolutePath
        m["htp_performance_mode"] = perfMode
        m["rpc_control_latency"] = "100"
        if (fp16) m["enable_htp_fp16_precision"] = "1"
        if (graphOpt) m["htp_graph_finalization_optimization_mode"] = "3"
        if (cacheDir != null) {
            m["qnn_context_cache_enable"] = "1"
            m["qnn_context_cache_path"] = File(cacheDir, "ctxcache").absolutePath
        }
        return m
    }

    /** QNN 带自定义选项。 */
    fun probeWith(
        modelDir: File, nativeLibDir: String,
        opts: Map<String, String>, label: String,
        warmup: Int = 2, timed: Int = 4,
    ): Result {
        val model = File(modelDir, "hutao.onnx")
        if (!model.isFile) {
            return Result(false, emptyList(), 0, emptyList(), loadedQnnLibs(),
                "缺模型: ${model.absolutePath}")
        }
        val env = try {
            OrtEnvironment.getEnvironment()
        } catch (t: Throwable) {
            return Result(false, emptyList(), 0, emptyList(), loadedQnnLibs(),
                "ORT 初始化失败: ${t.message}")
        }
        val providers = try {
            OrtEnvironment.getAvailableProviders().map { it.name }
        } catch (t: Throwable) {
            emptyList()
        }
        if (!providers.contains("QNN")) {
            return Result(false, providers, 0, emptyList(), loadedQnnLibs(),
                "libonnxruntime.so 不含 QNN EP（providers=$providers）")
        }

        val so = OrtSession.SessionOptions()
        var session: OrtSession? = null
        val createMs: Long
        try {
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            so.setIntraOpNumThreads(4)
            so.addQnn(opts)
            val t0 = System.currentTimeMillis()
            session = env.createSession(model.absolutePath, so)
            createMs = System.currentTimeMillis() - t0
        } catch (t: Throwable) {
            runCatching { so.close() }
            return Result(false, providers, 0, emptyList(), loadedQnnLibs(),
                "$label session 失败(${socSuffix()}): ${t.message}")
        } finally {
            runCatching { so.close() }
        }

        val runs = ArrayList<Long>()
        try {
            runHutao(env, session, runs, warmup, timed)
        } catch (t: Throwable) {
            runCatching { session!!.close() }
            return Result(false, providers, createMs, runs, loadedQnnLibs(),
                "$label 推理失败: ${t.message}")
        }
        runCatching { session!!.close() }

        val libs = loadedQnnLibs()
        val stub = libs.any { it.contains(socSuffix(), true) }
        val msg = "$label providers=$providers create=${createMs}ms runs=$runs " +
            "HTP=${if (stub) "已加载" else "未确认"}"
        Log.i(TAG, msg)
        return Result(true, providers, createMs, runs, libs, msg)
    }

    /** 多种 QNN 配置横扫，返回可读报告。 */
    fun sweep(modelDir: File, nativeLibDir: String, cacheDir: File): String {
        val sb = StringBuilder()
        sb.append("=== QNN 参数扫描 ===\n")

        val cpu = runCatching { probeCpu(modelDir, 8) }
            .getOrElse { Result(false, emptyList(), 0, emptyList(), emptyList(),
                "异常:" + it.message) }
        sb.append("CPU(8线程) : create=${cpu.createMs}ms runs=${cpu.runsMs} avg=${cpu.avgMs}ms\n")

        data class Case(val name: String, val opts: Map<String, String>)
        val cases = listOf(
            Case("QNN fp16+burst", qnnOpts(nativeLibDir, fp16 = true, perfMode = "burst")),
            Case("QNN fp32+burst", qnnOpts(nativeLibDir, fp16 = false, perfMode = "burst")),
            Case("QNN fp16+sustained", qnnOpts(nativeLibDir, fp16 = true, perfMode = "sustained_high_performance")),
            Case("QNN fp16+burst+cache", qnnOpts(nativeLibDir, fp16 = true, perfMode = "burst", cacheDir = cacheDir)),
        )
        for (c in cases) {
            val r = runCatching { probeWith(modelDir, nativeLibDir, c.opts, c.name) }
                .getOrElse { Result(false, emptyList(), 0, emptyList(), emptyList(),
                    "异常:" + it.message) }
            sb.append("${c.name} : ok=${r.ok} create=${r.createMs}ms runs=${r.runsMs} avg=${r.avgMs}ms\n")
            if (!r.ok) sb.append("    └ ${r.message}\n")
        }
        sb.append("已加载: ").append(loadedQnnLibs().joinToString(" | "))
        return sb.toString()
    }
}
