/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

/** 看开头几个字节就知道用不了的模型（纯 JVM）：下载时刚收到就能停，本地选的也能说清楚是什么。 */
internal object PthHead {
    const val BYTES = 4

    /** 用不了时返回原因。返回 null 只说明从开头看不出问题。 */
    fun refuse(head: ByteArray): String? = when {
        head.size < BYTES -> null
        // GPT-SoVITS 新版把压缩包开头的 PK 换成了两位版本号（06、08……），后面两个字节照旧。
        isDigit(head[0]) && isDigit(head[1]) && head[2].toInt() == 3 && head[3].toInt() == 4 -> PthImportErrors.ERR_GPT_SOVITS
        // 有的变声软件把模型加了密，扩展名还是 .pth。
        String(head, 0, BYTES, Charsets.ISO_8859_1).startsWith("SKM") -> PthImportErrors.ERR_ENCRYPTED
        else -> null
    }

    private fun isDigit(b: Byte): Boolean = b in '0'.code.toByte()..'9'.code.toByte()
}
