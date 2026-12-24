package com.rvc.app.pthimport

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MiniZipTest {
    private fun zip(method: Int, name: String = "sample", data: ByteArray = "whale-data".toByteArray()): File {
        val f = File.createTempFile("minizip", ".zip")
        ZipOutputStream(f.outputStream()).use { z ->
            val e = ZipEntry(name); e.method = method
            if (method == ZipEntry.STORED) { e.size = data.size.toLong(); e.compressedSize = data.size.toLong(); e.crc = CRC32().also { it.update(data) }.value }
            z.putNextEntry(e); z.write(data); z.closeEntry()
        }
        return f
    }
    private fun find(bytes: ByteArray, sig: Int): Int = (0 until bytes.size - 3).first { i ->
        ByteBuffer.wrap(bytes, i, 4).order(ByteOrder.LITTLE_ENDIAN).int == sig
    }

    @Test fun readsStoredEntry() { val f = zip(ZipEntry.STORED); try { MiniZip(f).use { assertEquals("whale-data", String(it.read("sample"))) } } finally { f.delete() } }
    @Test fun readsDeflateEntry() { val f = zip(ZipEntry.DEFLATED); try { MiniZip(f).use { assertEquals("whale-data", String(it.read("sample"))) } } finally { f.delete() } }
    @Test fun sixtyFourKChunkedStreamMatchesWholeEntry() {
        val data = ByteArray(173_111) { (it * 17).toByte() }; val f = zip(ZipEntry.DEFLATED, data = data)
        try { MiniZip(f).use { z -> assertArrayEquals(data, z.openStream("sample").use { it.readBytes() }); assertArrayEquals(data, z.read("sample")) } } finally { f.delete() }
    }
    @Test fun forgedDeflateExpansionIsStoppedAtActualOutputLimit() {
        val expanded = ByteArray(256 * 1024)
        val f = zip(ZipEntry.DEFLATED, name = "archive/data.pkl", data = expanded)
        try {
            val b = f.readBytes(); val cd = find(b, 0x02014b50)
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(cd + 24, 16); f.writeBytes(b)
            MiniZip(f).use { z ->
                val bounded = assertThrows(IllegalArgumentException::class.java) { z.readBounded("archive/data.pkl", 64) }
                assertTrue(bounded.message!!.contains("超过"))
                val streamed = assertThrows(IllegalArgumentException::class.java) { z.openStream("archive/data.pkl").use { it.readBytes() } }
                assertTrue(streamed.message!!.contains("超过"))
            }
        } finally { f.delete() }
    }

    @Test fun declaredDeflateSizeLargerThanActualIsRejectedAtEof() {
        val f = zip(ZipEntry.DEFLATED, data = ByteArray(10) { it.toByte() })
        try {
            val b = f.readBytes(); val cd = find(b, 0x02014b50)
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(cd + 24, 1000); f.writeBytes(b)
            MiniZip(f).use { z ->
                val error = assertThrows(IllegalArgumentException::class.java) { z.readBounded("sample", 2048) }
                assertTrue(error.message!!.contains("实际解压大小与声明不符"))
            }
        } finally { f.delete() }
    }

    @Test fun unsupportedMethodNineFailsBeforeReadingPayload() {
        val f = zip(ZipEntry.DEFLATED); try {
            val b = f.readBytes(); val local = find(b, 0x04034b50); val cd = find(b, 0x02014b50)
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putShort(local + 8, 9); ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putShort(cd + 10, 9); f.writeBytes(b)
            MiniZip(f).use { z ->
                assertTrue(assertThrows(IllegalArgumentException::class.java) { z.openStream("sample") }.message!!.contains("不支持的压缩方式"))
                assertTrue(assertThrows(IllegalArgumentException::class.java) { z.read("sample") }.message!!.contains("不支持的压缩方式"))
            }
        } finally { f.delete() }
    }
    // ---- T-133：别人打包的压缩包 ----

    @Test fun chineseNamesFromOldToolsAreReadable() {
        val f = File.createTempFile("minizip", ".zip")
        try {
            for (charset in listOf("GBK", "UTF-8")) {
                ZipOutputStream(f.outputStream(), Charset.forName(charset)).use { z -> z.putNextEntry(ZipEntry("模型/胡桃 v2.pth")); z.write(1); z.closeEntry() }
                MiniZip(f).use { assertEquals(charset, listOf("模型/胡桃 v2.pth"), it.names()) }
            }
            // WinRAR：原名是一串代号，UTF-8 名字放在附加字段里；校验值对不上的不信。
            val raw = "____.pth".toByteArray()
            val real = "胡桃.pth".toByteArray()
            for ((crcOf, expected) in listOf(raw to "胡桃.pth", real to "____.pth")) {
                val crc = CRC32().apply { update(crcOf) }.value.toInt()
                val field = ByteBuffer.allocate(9 + real.size).order(ByteOrder.LITTLE_ENDIAN).putShort(0x7075).putShort((5 + real.size).toShort()).put(1).putInt(crc).put(real).array()
                ZipOutputStream(f.outputStream()).use { z -> z.putNextEntry(ZipEntry("____.pth").apply { extra = field }); z.write(1); z.closeEntry() }
                MiniZip(f).use { assertEquals(listOf(expected), it.names()) }
            }
        } finally { f.delete() }
    }

    @Test fun lockedEntriesShowTheirNameButRefuseToOpen() {
        val f = zip(ZipEntry.DEFLATED, name = "胡桃.pth")
        try {
            val b = f.readBytes()
            val le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            for (at in listOf(find(b, 0x04034b50) + 6, find(b, 0x02014b50) + 8)) le.putShort(at, (le.getShort(at).toInt() or 1).toShort())
            f.writeBytes(b)
            MiniZip(f).use { z ->
                assertEquals(listOf("胡桃.pth" to true), z.entries().map { it.name to it.encrypted })
                assertEquals("压缩包有密码，请先解开再导入", assertThrows(IllegalArgumentException::class.java) { z.openStream("胡桃.pth") }.message)
            }
        } finally { f.delete() }
    }

    @Test fun forgedTwoGiBPlusOneEntryIsRejectedAtOpenStreamBoundary() {
        val f = zip(ZipEntry.DEFLATED); try {
            val b = f.readBytes(); val cd = find(b, 0x02014b50)
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(cd + 24, Int.MIN_VALUE + 1); f.writeBytes(b)
            MiniZip(f).use { z -> assertTrue(assertThrows(IllegalArgumentException::class.java) { z.openStream("sample") }.message!!.contains("2 GiB")) }
        } finally { f.delete() }
    }
}
