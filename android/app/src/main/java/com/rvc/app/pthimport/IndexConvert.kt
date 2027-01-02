package com.rvc.app.pthimport


import com.rvc.app.AppPrefs
import com.rvc.app.PlainWords
import com.rvc.app.PrefStore
/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/PthConvert.kt:74-105 的 object IndexConvert），
 * 改动：增加 targetDir 参数，支持与 PthConvert 同批写入暂存目录后再由 RoleManager 原子提交；
 * T-133：产物固定叫 [FILE_NAME]，转换前先看配不配得上模型，转换后当场试用一次。
 * T-141：试用过关之后压成 8 位，压得不准的留着 32 位。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.Context
import android.net.Uri
import com.rvc.app.nativeengine.FaissIvfIndex
import com.rvc.app.nativeengine.IndexPacker
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/** .index 关联导入：配对 → 转换 → 落盘。 */
object IndexConvert {
    const val CAP_KEY = "ai_index_cap"
    const val CAP_DEFAULT = 10000
    val CAPS = intArrayOf(10000, 30000, Int.MAX_VALUE)

    /** 转换后的索引在角色目录里的名字。固定用英文：模型名常带中文和各种符号，不拿它当文件名。 */
    const val FILE_NAME = "voice_index.bin"

    data class Result(val info: FaissImport.Info, val outputFile: File)

    /** 索引本身读得懂，但对这个模型没有用：里面是空的，或者是另一代模型的。 */
    class Unusable(message: String) : IllegalArgumentException(message)

    /** 内存预算（上游 PthConvert.kt:82-84）：maxMemory×40%，下限 10000×768×4。 */
    fun memBudget(): Long = maxOf(Runtime.getRuntime().maxMemory() * 40 / 100, 10000L * 768 * 4)

    /**
     * 配对规则 pickVoice（上游 :101-105）：同批只有一个 .pth 音色就用它；否则在文件名（小写）中找包含的音色名，
     * 取最长匹配（要求音色名长度 ≥ 2）；无匹配则返回 null。
     */
    fun pickVoice(fileName: String, voices: List<String>): String? {
        if (voices.size == 1) return voices[0]
        val lower = fileName.lowercase()
        return voices.filter { it.length >= 2 && lower.contains(it.lowercase()) }.maxByOrNull { it.length }
    }

    /**
     * 转换并落盘成 <targetDir>/[FILE_NAME]。[dim] 是模型的特征维度（v1 256、v2 768），对不上的抛 [Unusable]。
     * 与 PthConvert 同批导入时传 result.generatorStd.parentFile（暂存目录）；
     * 若用于已有角色补绑索引，传 roles/<vid>/ 目录。
     */
    fun run(ctx: Context, uri: Uri, targetDir: File, dim: Int): Result {
        val work = File(ctx.cacheDir, "indeximport-${System.currentTimeMillis()}")
        try {
            work.mkdirs()
            val inIndex = File(work, "in.index")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                inIndex.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            } ?: throw IllegalArgumentException("无法读取所选 .index 文件")
            return runFile(ctx, inIndex, targetDir, dim)
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    /** 本地 File 入口（广场下载落盘 .index 直通，关闭 U-04）：不经 content Uri，产物同上，不使用外部文件名拼路径。 */
    fun runFile(ctx: Context, indexFile: File, targetDir: File, dim: Int): Result =
        indexFile.inputStream().use { runStream(ctx, it, indexFile.length(), targetDir, dim) }

    /** 边读边转，压缩包里的索引不用先解到硬盘上。[length] 是解开后的大小。 */
    fun runStream(ctx: Context, input: InputStream, length: Long, targetDir: File, dim: Int): Result =
        convert(input, length, targetDir, dim, AppPrefs.of(ctx, PrefStore.CATALOG).getInt(CAP_KEY, CAP_DEFAULT), memBudget())

    /** 没用的、转坏了的都不留下文件。 */
    internal fun convert(input: InputStream, length: Long, targetDir: File, dim: Int, cap: Int = CAP_DEFAULT, maxBytes: Long = Long.MAX_VALUE): Result {
        targetDir.mkdirs()
        val out = File(targetDir, FILE_NAME)
        try {
            val stream = BufferedInputStream(input, 1 shl 20)
            stream.mark(FaissImport.HEADER_BYTES)
            val header = FaissImport.peek(stream)
            stream.reset()
            if (header != null && header.known) mismatch(header.d, header.vectors, dim)?.let { throw Unusable(it) }
            val info = FaissImport.convert(stream, out, cap = cap, maxBytes = maxBytes, inputLength = length)
            mismatch(info.d, info.ntotal, dim)?.let { throw Unusable(it) }
            settle(out, dim)
            return Result(info, out)
        } catch (t: Throwable) {
            out.delete()
            throw t
        }
    }

    /** 这个索引对特征是 [dim] 维的模型有没有用；没用时说明原因。 */
    internal fun mismatch(d: Int, vectors: Long, dim: Int): String? = when {
        vectors <= 0L -> "索引是空的。trained_ 开头的只是训练中间文件，要用 added_ 开头的那个"
        d != dim -> "索引是${generation(d)}，模型是${generation(dim)}，配不上"
        else -> null
    }

    private fun generation(d: Int): String = when (d) {
        256 -> " v1 的（256 维）"
        768 -> " v2 的（768 维）"
        else -> " $d 维的"
    }

    /** 原样抄来的 [file] 也要当场用一次，用不了的抛 [Unusable]。 */
    internal fun proven(file: File, dim: Int) {
        trial(file, dim)?.let { throw Unusable(it) }
    }

    /** 刚写好的 [out] 当场用一次，用不了的抛 [Unusable]；能用就压小。 */
    internal fun settle(out: File, dim: Int) {
        trial(out, dim)?.let { throw Unusable(it) }
        shrink(out)
    }

    /** 能读回来、能搜到相近的特征，才算数。 */
    private fun trial(out: File, dim: Int): String? = try {
        val hit = FaissIvfIndex.load(out, dim).search(FloatArray(dim))
        if (hit.indices[0] >= 0 && hit.distances[0].isFinite()) null else broken("转换后搜不到特征")
    } catch (e: Exception) {
        broken("转换后读不回来：${e.message ?: e.javaClass.simpleName}")
    }

    /** 只有四分之一大的那种（[IndexPacker]）。压不准、压不成都不要紧：[out] 还是原来那份 32 位的，照样能用。 */
    private fun shrink(out: File) {
        if (out.length() < IndexPacker.WORTH_BYTES) return
        val small = File(out.parentFile, "$FILE_NAME.small")
        try {
            val report = IndexPacker.pack(out, small)
            if (report.good) Files.move(small.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            else PlainWords.keepOriginal("索引压成 8 位后召回率只有 ${"%.1f".format(Locale.ROOT, report.recall * 100)} %，留着 32 位的")
        } catch (e: Exception) {
            PlainWords.keepOriginal("索引没压成 8 位，留着 32 位的：${e.message ?: e.javaClass.simpleName}")
        } finally {
            small.delete()
        }
    }

    private fun broken(found: String): String {
        PlainWords.keepOriginal("索引$found")
        return "这个索引用不了，请换一个"
    }
}
