/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.pthimport.PthHead
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64

/** 电脑传过来、等着装的一个包。[name] 只用来给音色起名，手机上的文件名是 [id]。 */
internal class McpUpload(val id: String, val name: String, val file: File, val at: Long) {
    val bytes: Long get() = file.length()
    fun face(): Map<String, Any?> = linkedMapOf("uploadId" to id, "name" to name, "bytes" to bytes)
}

/**
 * 收模型包的地方（纯 JVM）：只认 .pth 和 .zip，开头几个字节不对的马上就断。对外只有编号，名字从不当成手机上的路径。
 * 装好就删；没装的最多留两个、一小时，鲸变重开以后一个不留。
 */
internal class McpInbox(
    private val root: () -> File, private val clock: () -> Long = System::currentTimeMillis, private val random: SecureRandom = SecureRandom(),
    private val space: (File) -> Long = { it.usableSpace },
) {
    private val kept = LinkedHashMap<String, McpUpload>()

    /** 正在装的那一个，不能清。 */
    private var held: String? = null

    /** 装着的时候断开了：装完不管成没成都删。 */
    private var leaving = false

    /** 断开过几次。传着的时候断开过的，传完了也不留。 */
    private var turn = 0

    /** 收一个。[declared] 是对方说的大小，没说按最大的算。[fill] 往里写；半路断了、写多了、不是模型，都不留下半个文件。 */
    fun take(name: String, declared: Long?, fill: (OutputStream) -> Unit): McpUpload {
        val called = checked(name)
        val began = synchronized(this) { turn }
        val dir = root()
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw McpNo(McpNo.BROKE, "没能建好存放的地方")
        tidy()
        if (space(dir) < minOf(declared ?: MOST_BYTES.toLong(), MOST_BYTES.toLong()) * ROOM + SPARE) throw McpNo(McpNo.CANNOT, "手机空间不够，装这个包要留出它的三倍大小")
        val id = "u_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also(random::nextBytes))
        val part = File(dir, "$id.part")
        try {
            FileOutputStream(part).use { out -> Doorman(out, zipped(called)).also(fill).finish() }
            val file = File(dir, id + if (zipped(called)) ".zip" else ".pth")
            return synchronized(this) {
                if (turn != began) throw McpNo(McpNo.CLOSED, "连接已经断开了，这个包没有留下")
                if (!part.renameTo(file)) throw IOException("rename")
                McpUpload(id, called, file, clock()).also {
                    kept[id] = it
                    kept.values.filter { old -> old.id != id && old.id != held }.dropLast(MOST_KEPT - 1).forEach(::forget)
                }
            }
        } catch (no: HttpTrouble) {
            throw no
        } catch (_: IOException) {
            throw McpNo(McpNo.BROKE, "没能存下来，看看手机还有没有空间")
        } finally {
            part.delete()
        }
    }

    @Synchronized
    fun find(id: String): McpUpload = kept[id]?.takeIf { it.file.isFile && (it.id == held || clock() - it.at <= KEEP_MS) }
        ?: throw McpNo(McpNo.MISSING, "没有这个包，可能已经装过或者清理掉了，再传一次")

    /** 拿去装：装完之前不清它。 */
    @Synchronized
    fun hold(id: String): McpUpload = find(id).also { held = id }

    /** 装完了。[used] = 真的装上了，原来的包不用留；没装上的还留着，可以再试，除非中间断开过。 */
    @Synchronized
    fun release(id: String, used: Boolean) {
        val gone = held == id && leaving
        if (held == id) {
            held = null
            leaving = false
        }
        if (used || gone) kept[id]?.let(::forget)
    }

    /** 清掉过期的，和不知道是谁留下的。 */
    @Synchronized
    fun tidy() {
        kept.values.filter { it.id != held && clock() - it.at > KEEP_MS }.forEach(::forget)
        val known = kept.values.mapTo(HashSet()) { it.file.name }
        root().listFiles().orEmpty().filter { it.name !in known }.forEach { it.delete() }
    }

    /** 连接断开了：都不留。正在装的等它停下来再删，还在传的传完也不收。 */
    @Synchronized
    fun clear() {
        turn++
        leaving = held != null
        kept.values.filter { it.id != held }.forEach(::forget)
    }

    private fun forget(old: McpUpload) {
        kept.remove(old.id)
        old.file.delete()
    }

    /** 边收边看开头：不是模型的，收到第四个字节就停，不用等几百兆传完。 */
    private class Doorman(private val out: OutputStream, private val zipped: Boolean) : OutputStream() {
        private val head = ByteArray(PthHead.BYTES)
        private var seen = 0L

        private fun look(b: ByteArray, off: Int, len: Int) {
            if (len > MOST_BYTES - seen) throw McpNo(McpNo.ARGUMENT, TOO_BIG)
            var i = 0
            while (seen + i < head.size && i < len) {
                head[(seen + i).toInt()] = b[off + i]
                i++
            }
            val before = seen
            seen += len
            if (before < head.size && seen >= head.size) judge()
        }

        private fun judge() {
            PthHead.refuse(head)?.let { throw McpNo(McpNo.ARGUMENT, it) }
            val zip = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2].toInt() == 3 && head[3].toInt() == 4
            // 老写法的 .pth 不是压缩包，开头是 pickle 的版本号。
            val pickle = head[0] == 0x80.toByte() && head[1].toInt() in 2..5
            if (!zip && (zipped || !pickle)) throw McpNo(McpNo.ARGUMENT, if (zipped) "这不是 .zip 压缩包" else "这不是 .pth 模型文件")
        }

        fun finish() {
            if (seen < head.size) throw McpNo(McpNo.ARGUMENT, "收到的是空文件")
        }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            look(b, off, len)
            out.write(b, off, len)
        }
    }

    companion object {
        const val MOST_BYTES = 350 * 1024 * 1024
        const val MOST_NAME = 100
        const val MOST_KEPT = 2
        const val KEEP_MS = 3_600_000L
        private const val ROOM = 3
        private const val SPARE = 64L * 1024 * 1024
        private const val TOO_BIG = "文件太大，最多 ${MOST_BYTES / 1_048_576} MB"
        private fun zipped(name: String) = name.endsWith(".zip", ignoreCase = true)

        /** 收拾好的文件名。想往别处写的、认不出是什么的都不收。 */
        fun checked(name: String): String {
            val said = name.trim()
            val why = when {
                said.length > MOST_NAME -> "文件名太长，最多 $MOST_NAME 个字"
                said.any { it == '/' || it == '\\' || it == ':' } || ".." in said -> "文件名里不能有路径"
                said.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } -> "文件名里有看不见的字"
                !said.endsWith(".pth", ignoreCase = true) && !zipped(said) -> "只收 .pth 和 .zip"
                said.dropLast(4).isBlank() || said.startsWith(".") -> "文件名要写是什么音色，比如 御姐.pth"
                else -> return said
            }
            throw McpNo(McpNo.ARGUMENT, why)
        }
    }
}
