/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.ownvoice.Seal
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 配对码存在哪：用系统钥匙库锁上，放在不参与备份的目录里，从不明文写盘。 */
internal class McpVault(private val dir: () -> File, private val seal: Seal) {
    private val file get() = File(dir(), "mcp_key.bin")
    private val part get() = File(dir(), "mcp_key.part")

    /** 没有、坏了、钥匙没了，都是 null：换一个新的就好。 */
    @Synchronized
    fun load(): McpKey? = runCatching { if (file.isFile) read(file) else null }.getOrNull()

    /** 读回来一模一样才顶替旧的。存不下返回 false，这次照样能用，只是下次打开要换新的。 */
    @Synchronized
    fun save(key: McpKey): Boolean = try {
        val box = seal.close(key.secret.toByteArray(Charsets.US_ASCII), LABEL)
        dir().mkdirs()
        FileOutputStream(part).use { out ->
            out.write(MAGIC)
            out.write(box.iv.size)
            out.write(box.iv)
            out.write(box.sealed)
            out.fd.sync()
        }
        check(read(part)?.secret == key.secret)
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (_: Exception) {
        // 旧的那把已经作废了，不能留着下次又用上。
        file.delete()
        false
    } finally {
        part.delete()
    }

    private fun read(from: File): McpKey? {
        val bytes = from.readBytes()
        val head = MAGIC.size + 1
        if (bytes.size <= head || !bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) return null
        val ivEnd = head + (bytes[MAGIC.size].toInt() and 0xFF)
        if (bytes.size <= ivEnd) return null
        return McpKey.restore(String(seal.open(Seal.Box(bytes.copyOfRange(head, ivEnd), bytes.copyOfRange(ivEnd, bytes.size)), LABEL), Charsets.US_ASCII))
    }

    private companion object {
        val MAGIC = "WHMK1".toByteArray(Charsets.US_ASCII)
        val LABEL = "whale-mcp-key|1".toByteArray(Charsets.US_ASCII)
    }
}
