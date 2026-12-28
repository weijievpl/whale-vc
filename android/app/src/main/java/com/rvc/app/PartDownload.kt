/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthHead
import com.rvc.app.pthimport.PthImportErrors
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 对方的一次回答：[range] 是 Content-Range，[length] 是正文多长，没说为负。 */
internal class PartReply(
    val code: Int,
    val range: String?,
    val length: Long,
    val body: () -> InputStream,
    private val hangUp: () -> Unit = {},
) : Closeable {
    override fun close() = hangUp()
}

/**
 * 断了能接着下的一个文件（阻塞读写，不碰 android.*）。
 *
 * 没下完的放在 [folder]，用内容的 SHA-256 起名：同一个文件换了地址、换了镜像都接得上，内容不同的绝不会接到一起。
 * 对方不肯从中间给，就从头来；大小和 SHA-256 全对上了才交出去，对不上的当场删掉。
 */
internal class PartDownload(
    private val folder: File,
    private val size: Long,
    sha256: String,
    private val checkActive: () -> Unit,
    /** 收到开头 [PthHead.BYTES] 个字节时看一眼，抛出就不再往下收。 */
    private val inspect: (ByteArray) -> Unit = {},
    private val onProgress: (Long, Long?) -> Unit,
) {
    /** 文件本身不对，换个地址再问也一样。 */
    var settled = false
        private set

    private val name = sha256.lowercase(Locale.ROOT)
    private val part = File(folder, "$name.part")
    private val digest = MessageDigest.getInstance("SHA-256")
    private val head = ByteArrayOutputStream(PthHead.BYTES)
    private var done = 0L

    /** [open] 去要这个文件从第几个字节起的内容；从 0 起就是整个要。 */
    fun fetch(dest: File, open: (from: Long) -> PartReply) {
        // 刚取消的那次可能还卡在最后一口上，等它放手，别两边写同一个文件。
        while (!busy.add(name)) {
            checkActive()
            Thread.sleep(WAIT_MS)
        }
        try {
            check(folder.isDirectory || folder.mkdirs()) { "没能创建临时文件夹" }
            makeRoom()
            recall()
            receiveAll(open)
            if (digest.digest().joinToString("") { "%02x".format(it) } != name) throw Spoiled(IllegalStateException("模型下载 SHA-256 校验失败"))
            checkActive()
            dest.parentFile?.mkdirs()
            if (dest.exists() && !dest.delete()) error("无法替换模型目标文件")
            check(part.renameTo(dest)) { "无法提交下载文件" }
        } catch (spoiled: Spoiled) {
            settled = true
            part.delete()
            throw spoiled.reason
        } finally {
            busy.remove(name)
        }
    }

    /** 半路断了，只要这一趟有进展就接着要，不用人再点。 */
    private fun receiveAll(open: (Long) -> PartReply) {
        var again = RETRIES
        while (done < size) {
            val before = done
            try {
                receive(open)
            } catch (e: IOException) {
                if (done - before >= WORTH && again-- > 0) continue
                // 手机存满了是另一回事，照实说。
                throw if (done > 0L && "ENOSPC" !in e.message.orEmpty()) IOException(DROPPED, e) else e
            }
        }
    }

    private fun receive(open: (Long) -> PartReply) {
        checkActive()
        val from = done
        val first = open(from)
        // 416 是说没有这一段；206 给的不是要的那一段，也不能接。都整个重新要。
        val refused = from > 0L && (first.code == 416 || first.code == 206 && !carriesOn(first, from))
        if (refused) first.close()
        (if (refused) open(0L) else first).use { reply ->
            val whole = refused || from == 0L || reply.code != 206
            if (whole) {
                check(reply.code == 200 || reply.code == 206 && carriesOn(reply, 0L)) { "模型下载失败（HTTP ${reply.code}）" }
                // 上网要先登录的地方，会拿一张网页冒充文件。大小不对就不动已经下好的。
                check(reply.length < 0L || reply.length == size) { WRONG_SIZE }
                forget()
            }
            pour(reply)
            if (done == size) return
            if (reply.code == 206) throw IOException("Connection ended at $done")
            throw Spoiled(IllegalStateException(WRONG_SIZE))
        }
    }

    private fun carriesOn(reply: PartReply, from: Long): Boolean =
        SharedDownloader.parseContentRange(reply.range)?.let { it.start == from && it.total == size } == true

    private fun pour(reply: PartReply) = RandomAccessFile(part, "rw").use { out ->
        out.setLength(done)
        out.seek(done)
        reply.body().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (done + count > size) throw Spoiled(IllegalStateException(WRONG_SIZE))
                out.write(buffer, 0, count)
                note(buffer, count)
                onProgress(done, size)
            }
        }
        if (done == size) out.fd.sync()
    }

    /** 上次留下的那一半重新读一遍：最后要对的是整个文件的 SHA-256。 */
    private fun recall() {
        forget()
        if (part.length() > size) part.delete()
        if (!part.isFile) return
        part.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                note(buffer, count)
            }
        }
        if (done > 0L) onProgress(done, size)
    }

    private fun forget() {
        digest.reset()
        head.reset()
        done = 0L
    }

    private fun note(buffer: ByteArray, count: Int) {
        if (head.size() < PthHead.BYTES) {
            head.write(buffer, 0, minOf(count, PthHead.BYTES - head.size()))
            if (head.size() == PthHead.BYTES) {
                try {
                    inspect(head.toByteArray())
                } catch (e: Exception) {
                    throw Spoiled(e)
                }
            }
        }
        digest.update(buffer, 0, count)
        done += count
    }

    /** 别的没下完的只留最近几个；空间不够时先让给这一个。 */
    private fun makeRoom() {
        val others = folder.listFiles { file -> file.isFile && file.name.removeSuffix(".part") !in busy }.orEmpty().sortedByDescending { it.lastModified() }
        val old = System.currentTimeMillis() - KEEP_MS
        others.filterIndexed { i, file -> i >= KEEP || file.lastModified() < old }.forEach { it.delete() }
        if (short()) others.forEach { it.delete() }
        check(!short()) { PthImportErrors.ERR_NO_DISK }
    }

    /** 0 是系统没说还剩多少。 */
    private fun short(): Boolean = folder.usableSpace in 1L..(size - part.length()).coerceAtLeast(0L)

    /** 文件内容不对，留着也没用。[reason] 是给外面的原因。 */
    private class Spoiled(val reason: Exception) : Exception(reason)

    companion object {
        /** 除了正在下的，还留几个没下完的，留几天。 */
        const val KEEP = 2
        const val KEEP_MS = 3L * 24 * 60 * 60 * 1000

        /** 一趟至少多收到这么多，才算有进展。 */
        const val WORTH = 256L * 1024
        const val RETRIES = 3

        const val DROPPED = "下载断了，已经下好的还留着，再点一次接着下"
        const val WRONG_SIZE = "收到的文件大小不对，没有用它，请稍后再试"
        private const val BUFFER = 64 * 1024
        private const val WAIT_MS = 50L

        /** 正在下的，按内容记。 */
        private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
