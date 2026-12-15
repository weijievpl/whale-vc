/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.pthimport

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PthConvertCancelTest {
    @Test fun uncancelledCopyIsByteExact() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(data.size.toLong(), PthConvert.copyCancellable(ByteArrayInputStream(data), out) { false })
        assertArrayEquals(data, out.toByteArray())
    }

    @Test fun cancellationStopsCopyAtNextChunk() {
        val data = ByteArray(1_000_000)
        val out = ByteArrayOutputStream()
        var checks = 0
        try {
            PthConvert.copyCancellable(ByteArrayInputStream(data), out) { ++checks > 2 }
            fail("应当在第三个分块前取消")
        } catch (_: PthImportCancelled) {
        }
        assertEquals(2 * 64 * 1024, out.size())
    }

    @Test fun cancelledIsACancellationExceptionNotAFailure() {
        val e: Throwable = PthImportCancelled()
        assertTrue(e is CancellationException)
        assertEquals("导入已取消", e.message)
    }

    @Test fun cancelledConversionIsNotCachedByConvertOnce() {
        val key = "test://cancel-${System.nanoTime()}"
        try {
            PthInstall.convertOnce(key, "voice") { throw PthImportCancelled() }
            fail("取消必须穿出 convertOnce")
        } catch (_: PthImportCancelled) {
        }
        var ran = false
        val second = PthInstall.convertOnce(key, "voice") { ran = true; null }
        assertTrue("取消后再次导入必须真正重跑", ran)
        assertNull(second)
    }

    private fun source(): String = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
        .first { it.isDirectory }.resolve("com/rvc/app/pthimport/PthConvert.kt").readText()

    @Test fun runOnceRethrowsCancellationBeforeGenericFailureHandler() {
        val body = source().substringAfter("private fun runOnce(").substringBefore("private fun convert(")
        val cancel = body.indexOf("catch (cancelled: java.util.concurrent.CancellationException)")
        val generic = body.indexOf("catch (e: Exception)")
        assertTrue(cancel in 0 until generic)
        assertTrue(body.substring(cancel, generic).contains("throw cancelled"))
        assertTrue(!body.substring(cancel, generic).contains("onFail("))
    }

    @Test fun everyProgressReportIsACancellationPoint() {
        val body = source().substringAfter("private fun convert(")
        assertTrue(body.contains("fun checkpoint()"))
        assertTrue(body.contains("fun progress(stage: String, pct: Int) {\n            checkpoint()") ||
            body.contains("fun progress(stage: String, pct: Int) {\r\n            checkpoint()"))
    }
}
