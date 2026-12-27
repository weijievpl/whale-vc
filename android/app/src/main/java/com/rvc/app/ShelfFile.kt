/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** 社区广场存在手机里的小文件（阻塞读写）。一份最多 [MAX_BYTES]，写之前就量好：写得出就一定读得回。 */
internal object ShelfFile {
    const val MAX_BYTES = 2L * 1024 * 1024

    /** 没有、太大或者读不懂，返回 null。 */
    fun read(file: File): JSONObject? = runCatching {
        if (file.isFile && file.length() <= MAX_BYTES) JSONObject(file.readText()) else null
    }.getOrNull()

    /** 读不回来的不写。没写成返回 false，原来那份还在。 */
    fun write(file: File, bytes: ByteArray): Boolean = bytes.size <= MAX_BYTES && place(file) { it.writeBytes(bytes) }

    /** 先写到旁边再换过去：写到一半被杀掉，原来那份还是好的。 */
    fun place(file: File, fill: (File) -> Unit): Boolean = runCatching {
        val folder = checkNotNull(file.parentFile)
        folder.mkdirs()
        val part = File(folder, file.name + ".part")
        try {
            fill(part)
            part.renameTo(file)
        } finally {
            part.delete()
        }
    }.getOrDefault(false)

    /** 搜索词、仓库名不能直接当文件名，换成一串固定的字母数字。 */
    fun nameOf(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) } + ".json"

    /** 只留最近存的 [keep] 份。 */
    fun trim(folder: File, keep: Int) {
        folder.listFiles { file -> file.isFile }.orEmpty().sortedByDescending { it.lastModified() }.drop(keep).forEach { it.delete() }
    }
}
