package com.rvc.app.pthimport


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/PthConvert.kt:74-105 的 object IndexConvert），
 * 改动：增加 targetDir 参数，支持与 PthConvert 同批写入暂存目录后再由 RoleManager 原子提交；
 * 其余逻辑未改。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.Context
import android.net.Uri
import java.io.File

/** .index 关联导入：配对 → 转换 → 落盘。 */
object IndexConvert {
    const val CAP_KEY = "ai_index_cap"
    const val CAP_DEFAULT = 10000
    val CAPS = intArrayOf(10000, 30000, Int.MAX_VALUE)

    data class Result(val info: FaissImport.Info, val outputFile: File)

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
     * 转换并落盘：目标 <targetDir>/<vid>_stream_index.bin。
     * 与 PthConvert 同批导入时传 result.generatorStd.parentFile（暂存目录）；
     * 若用于已有角色补绑索引，传 roles/<vid>/ 目录。
     */
    fun run(ctx: Context, uri: Uri, vid: String, targetDir: File): Result {
        val work = File(ctx.cacheDir, "indeximport-${System.currentTimeMillis()}")
        try {
            work.mkdirs()
            val inIndex = File(work, "in.index")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                inIndex.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            } ?: throw IllegalArgumentException("无法读取所选 .index 文件")
            return convertFile(ctx, inIndex, vid, targetDir)
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    /**
     * 本地 File 入口（广场下载落盘 .index 直通，关闭 U-04）：不经 content Uri，
     * 与 Uri 版共用 convertFile 私有实现，cap 读取与 memBudget 不变。
     * 产物同为 <targetDir>/<vid>_stream_index.bin，不使用外部文件名拼路径。
     */
    fun runFile(ctx: Context, indexFile: File, vid: String, targetDir: File): Result =
        convertFile(ctx, indexFile, vid, targetDir)

    private fun convertFile(ctx: Context, inIndex: File, vid: String, targetDir: File): Result {
        targetDir.mkdirs()
        val out = File(targetDir, "${vid}_stream_index.bin")
        val cap = AppPrefs.of(ctx, PrefStore.CATALOG).getInt(CAP_KEY, CAP_DEFAULT)
        val info = FaissImport.convert(inIndex, out, cap = cap, maxBytes = memBudget())
        return Result(info = info, outputFile = out)
    }
}
