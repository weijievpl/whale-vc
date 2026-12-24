/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

/**
 * 记住「这份文件算过的 SHA-256」。角色包每次开始变声前后要逐个文件验两遍签，几百 MB 全部重读；
 * 文件没动过时第二遍起直接沿用结果。只记在进程内存里：重开应用后的第一次照样完整验一遍。
 *
 * 「没动过」= 大小、修改时间、inode 变更时间、文件标识全都没变。改内容、换文件、把修改时间改回去都会对不上。
 */
internal class DigestMemo(
    private val stampOf: (File) -> Stamp? = { readStamp(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val hash: (File) -> String,
) {
    data class Stamp(val size: Long, val modified: FileTime, val changed: FileTime?, val key: Any?) {
        fun latestMs(): Long = maxOf(modified.toMillis(), changed?.toMillis() ?: Long.MIN_VALUE)
    }

    private class Slot {
        var stamp: Stamp? = null
        var digest = ""
    }

    private val slots = ConcurrentHashMap<String, Slot>()

    /** 后台预热和开始变声撞在同一份文件上时，后到的等前一个算完直接用。 */
    fun digest(file: File): String {
        val slot = slots.getOrPut(file.absolutePath) { Slot() }
        synchronized(slot) {
            val before = stampOf(file)
            if (before != null && before == slot.stamp) return slot.digest
            val digest = hash(file)
            // 边算边被改写的不记；刚写完的也不记，同一个时间刻度里可能还有下一次写入。
            val settled = before != null && before == stampOf(file) && nowMs() - before.latestMs() >= SETTLED_MS
            slot.stamp = if (settled) before else null
            slot.digest = digest
            return digest
        }
    }

    companion object {
        const val SETTLED_MS = 2_000L

        /** 读不到属性时返回 null，调用方每次都重算。 */
        fun readStamp(file: File): Stamp? = runCatching {
            val path = file.toPath()
            val basic = Files.readAttributes(path, BasicFileAttributes::class.java)
            // 应用改不回 inode 变更时间；非 Unix 系统没有这一项，靠其余三项。
            val changed = runCatching { Files.getAttribute(path, "unix:ctime") as? FileTime }.getOrNull()
            Stamp(basic.size(), basic.lastModifiedTime(), changed, basic.fileKey())
        }.getOrNull()
    }
}
