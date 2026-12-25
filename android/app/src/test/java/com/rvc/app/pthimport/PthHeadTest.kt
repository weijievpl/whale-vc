/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/** 开头几个字节就露馅的模型。样本是 2026-12-25 从魔搭上真实文件抄下来的头。 */
class PthHeadTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val speech = bytes("30380304000008080000000000000000")
    private val locked = bytes("534b4d3101000000310100007b226368")
    private val ordinary = bytes("504b0304000008080000000000000000")

    @Test fun speechAndLockedModelsAreNamed() {
        assertEquals(PthImportErrors.ERR_GPT_SOVITS, PthHead.refuse(speech.copyOf(PthHead.BYTES)))
        assertEquals(PthImportErrors.ERR_ENCRYPTED, PthHead.refuse(locked.copyOf(PthHead.BYTES)))
    }

    @Test fun anythingElseIsLeftToTheRealCheck() {
        for (head in listOf(ordinary, bytes("80027d71"), bytes("30300000"), ByteArray(4), bytes("3038"), ByteArray(0))) assertNull(PthHead.refuse(head))
    }

    /** 以前这两种都说成「旧版格式，请重新保存」，照做也没用。 */
    @Test fun openingOneSaysWhatItIs() {
        fun refusal(content: ByteArray): String {
            val file = File.createTempFile("head", ".pth").apply { writeBytes(content) }
            try {
                return PthImportErrors.userMessage(assertThrows(IllegalArgumentException::class.java) { PthImport.openPth(file).close() })
            } finally {
                file.delete()
            }
        }
        assertEquals(PthImportErrors.ERR_GPT_SOVITS, refusal(speech + ByteArray(200)))
        assertEquals(PthImportErrors.ERR_ENCRYPTED, refusal(locked + ByteArray(200)))
        assertEquals("真正的旧版格式照旧", PthImportErrors.ERR_NOT_PTH, refusal(bytes("80027d71") + ByteArray(200)))
    }
}
