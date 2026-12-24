package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/OrtLoad.kt，112 行，
 *  与 app/src/main/kotlin/com/taocrypt/micmask/RvcSynthInputs.kt，26 行，
 *  与 core/src/main/kotlin/micmask/core/LiveFeatureBuffers.kt 的 RvcFeatureInput / takeCopiedFloats），
 * 改动清单：L.* 日志改为 android.util.Log；OrtLoad 的 corruptMsg 文案按 WhaleVC 的模型页口径改写；
 * 其余逻辑（.ortcache 命名、mmap 加载、失败删缓存回退 onnx、closeOwned 同时关 SessionOptions）照搬。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * 模型加载：首次把 .onnx 优化后另存为 .ort（ORT 格式），之后 mmap 直接加载。
 * mmap 的好处：权重直接用文件映射页，不再整份读进内存再解析，切音色/重开实时更快、占用更少。
 * 缓存放在模型同目录的 .ortcache/，文件名带原模型大小+修改时间+ORT 版本，任何一项变了都会重新生成；
 * mmap 加载失败自动删缓存回退原 .onnx。
 */
object NativeOrtLoad {
    private const val TAG = "WhaleNativeOrt"
    private const val DIR = ".ortcache"
    // ORT requires both the options and any directly mapped model bytes to outlive their session.
    private class Inputs(val options: OrtSession.SessionOptions, val modelBytes: ByteBuffer?)
    private val keep = java.util.WeakHashMap<OrtSession, Inputs>()

    private fun open(options: OrtSession.SessionOptions, modelBytes: ByteBuffer? = null, create: (OrtSession.SessionOptions) -> OrtSession): OrtSession =
        try {
            create(options).also { session -> synchronized(keep) { keep[session] = Inputs(options, modelBytes) } }
        } catch (t: Throwable) {
            options.close()
            throw t
        }

    internal fun closeOwned(session: OrtSession) {
        try {
            session.close()
        } finally {
            synchronized(keep) { keep.remove(session) }?.options?.close()
        }
    }

    fun create(env: OrtEnvironment, path: String, mk: () -> OrtSession.SessionOptions) =
        open(mk()) { env.createSession(path, it) }

    private fun ver() = runCatching { OrtEnvironment.getEnvironment().version }.getOrDefault("x").replace(Regex("[^0-9A-Za-z.]"), "")
    internal fun cacheOf(f: File, identity: String? = null) =
        File(File(f.parentFile, DIR), "${f.name}.${identity?.let { "id-$it" } ?: "${f.length()}.${f.lastModified()}"}.v${ver()}.ort")

    /** 有没有现成的 .ort 缓存：有就是内存映射加载，没有就要从 .onnx 重新优化一遍，慢得多也吃内存得多。 */
    internal fun isCached(f: File, identity: String? = null): Boolean = cacheOf(f, identity).let { it.isFile && it.length() > 0 }

    /** T-130：同一份缓存同时只许一条线程生成。后台预热和开始变声撞上时，后到的等前一个写完直接用，不会两边写同一个临时文件。 */
    private val builders = ConcurrentHashMap<String, Any>()

    /** 删掉某个模型的全部 .ort 缓存（删模型时调用，不然缓存会孤零零留着占空间）。 */
    fun dropCache(f: File) {
        File(f.parentFile, DIR).listFiles()?.filter { it.name.startsWith(f.name + ".") }?.forEach { it.delete() }
    }

    /**
     * mk 每次都要返回一个新的 SessionOptions（这里会往里加配置项）。
     * T-108 N1：给了 [identity]（模型内容的完整身份，如源摘要 + 改写版本）时，CPU .ort 缓存按它隔离，
     * 同名同大小同时间但内容不同的模型不会误用旧缓存；不给时保留旧的长度 + 时间口径。
     */
    fun create(env: OrtEnvironment, f: File, identity: String? = null, mk: () -> OrtSession.SessionOptions): OrtSession {
        val c = cacheOf(f, identity)
        mapped(env, f, c, mk)?.let { return it }
        // 等锁的这段时间里别的线程可能已经生成好了，进去先再看一眼。
        return synchronized(builders.getOrPut(c.absolutePath) { Any() }) { mapped(env, f, c, mk) ?: firstLoad(env, f, c, mk) }
    }

    /** 从 .ort 缓存映射加载；没有缓存或缓存坏了（顺手删掉）返回 null。 */
    private fun mapped(env: OrtEnvironment, f: File, c: File, mk: () -> OrtSession.SessionOptions): OrtSession? {
        if (!c.isFile || c.length() <= 0) return null
        val t = System.nanoTime()
        return runCatching {
            val buf = RandomAccessFile(c, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
            open(mk(), buf) { options ->
                options.addConfigEntry("session.use_ort_model_bytes_directly", "1")
                options.addConfigEntry("session.use_ort_model_bytes_for_initializers", "1")
                env.createSession(buf, options)
            }
        }.onSuccess { Log.i(TAG, "ort mmap 加载 ${f.name} 用时 ${(System.nanoTime() - t) / 1_000_000}ms") }
            .onFailure { Log.e(TAG, "ort 缓存加载失败，删除并回退 onnx：${c.name}", it); c.delete() }
            .getOrNull()
    }

    /** 首次：正常加载，顺便另存 .ort */
    private fun firstLoad(env: OrtEnvironment, f: File, c: File, mk: () -> OrtSession.SessionOptions): OrtSession {
        val t = System.nanoTime()
        val dir = c.parentFile
        val tmp = File(dir, c.name + ".tmp")
        // 缓存目录不可用（parentFile 为 null / 不可写）时只是不另存 .ort，正常加载 onnx。
        val canSave = dir != null && runCatching { dir.mkdirs(); dir.isDirectory && dir.canWrite() }.getOrDefault(false)
        if (canSave && dir != null) cleanup(f, dir, c.name)
        val s = runCatching {
            open(mk()) { options ->
                if (canSave) {
                    options.setOptimizedModelFilePath(tmp.absolutePath)
                    options.addConfigEntry("session.save_model_format", "ORT")
                }
                env.createSession(f.absolutePath, options)
            }
        }.getOrElse {
            tmp.delete()
            // 文件本身坏了（截断 / 不是 ONNX）：不再打误导的「另存失败」再重试一遍，直接报可读的「模型文件损坏」
            if (corrupt(it)) { Log.e(TAG, "ort 模型文件损坏：${f.name}（${f.length() shr 20}MB）", it); throw IllegalStateException(corruptMsg(f.name), it) }
            // 另存失败不应影响使用：不带另存再加载一次
            Log.e(TAG, "ort 另存失败，直接加载 ${f.name}", it)
            return try {
                create(env, f.absolutePath, mk)
            } catch (e: Throwable) {
                if (corrupt(e)) throw IllegalStateException(corruptMsg(f.name), e)
                throw e
            }
        }
        if (canSave) { if (tmp.isFile && tmp.length() > 0 && tmp.renameTo(c)) Log.i(TAG, "ort 已生成缓存 ${c.name}（${c.length() shr 20}MB）") else tmp.delete() }
        Log.i(TAG, "ort 首次加载 ${f.name} 用时 ${(System.nanoTime() - t) / 1_000_000}ms")
        return s
    }

    /** Only a parse failure identifies a corrupt model. An INVALID_GRAPH can be a missing operator. */
    fun corrupt(t: Throwable): Boolean = generateSequence(t) { it.cause }.any { e ->
        val m = e.message.orEmpty(); m.contains("INVALID_PROTOBUF") || m.contains("Protobuf parsing failed") }
    /** 统一的损坏提示（App 侧按「模型文件损坏：」前缀识别文件名）。 */
    fun corruptMsg(name: String) = "模型文件损坏：$name，请删除后从模型仓库重新下载"

    /** 删掉本模型的旧缓存，以及原模型已不存在的缓存。 */
    private fun cleanup(f: File, dir: File, c0Name: String? = null) = runCatching {
        val keepName = c0Name ?: cacheOf(f).name
        dir.listFiles()?.forEach { x ->
            val base = x.name.substringBefore(".onnx.", "")
            val stale = base.isEmpty() || !File(f.parentFile, "$base.onnx").exists() || (x.name.startsWith(f.name + ".") && x.name != keepName)
            if (stale) x.delete()
        }
    }

    /** 所有缓存占用（字节），给设置页显示/清理用。 */
    fun size(modelDir: File) = File(modelDir, DIR).listFiles()?.sumOf { it.length() } ?: 0L
    fun clear(modelDir: File) = File(modelDir, DIR).deleteRecursively()
}

/** 引擎各会话共用的 CPU 选项；后台预热生成 .ort 缓存时也用它，生成出来的图才和引擎自己生成的一样。 */
internal fun cpuSessionOptions(threads: Int) = OrtSession.SessionOptions().apply {
    // T-110 P1-5：配置到一半抛错时选项自己先关掉，不泄漏原生对象。
    closeOnFailure {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        // Let intra-op workers sleep between Run calls to avoid idle CPU use.
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }
}

/** Close a session together with its retained options and mapped model bytes. */
internal fun OrtSession.closeOwned() = NativeOrtLoad.closeOwned(this)

/**
 * T-110 P1-5：会话选项从创建起就有人管——配置到一半抛错时先把它关掉再原样抛出；配置成功后交给
 * [NativeOrtLoad] 的建会话流程（建失败由它关，建成功随会话一起关），任何路径都只关一次。
 */
internal inline fun <T : AutoCloseable> T.closeOnFailure(configure: T.() -> Unit) {
    try {
        configure()
    } catch (t: Throwable) {
        runCatching { close() }
        throw t
    }
}

/** Feature graphs run synchronously, one at a time on each calling thread, including during model probes. */
internal object NativeFeatureInput {
    private val local = ThreadLocal<FloatBuffer>()

    fun fill(samples: FloatArray): FloatBuffer {
        val buffer = local.get()?.takeIf { it.capacity() >= samples.size }
            ?: ByteBuffer.allocateDirect(Math.multiplyExact(samples.size, Float.SIZE_BYTES))
                .order(ByteOrder.nativeOrder()).asFloatBuffer().also { local.set(it) }
        buffer.clear()
        buffer.put(samples)
        buffer.flip()
        return buffer
    }
}

/** ORT getFloatBuffer() returns a detached copy. Reuse its array only when it spans the entire result. */
internal fun FloatBuffer.takeCopiedFloats(): FloatArray {
    if (hasArray() && arrayOffset() == 0 && position() == 0 && remaining() == array().size) return array()
    return FloatArray(remaining()).also { get(it) }
}
