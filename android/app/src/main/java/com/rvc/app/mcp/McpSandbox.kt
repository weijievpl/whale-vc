/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64

/** 收着的一段声音。[id] 是随机的，看不出存在哪。 */
internal data class McpClip(
    val id: String, val name: String, val seconds: Double, val rate: Int, val channels: Int, val bytes: Long, val at: Long,
    /** 存的时候就量好的声学指标。 */
    val metrics: Map<String, Any?>,
) {
    fun face(): Map<String, Any?> = linkedMapOf(
        "clipId" to id, "name" to name, "seconds" to Math.round(seconds * 100) / 100.0, "sampleRate" to rate, "channels" to channels, "bytes" to bytes, "savedAt" to at,
        "metrics" to metrics,
    )
}

/**
 * 试音的声音都关在这一个目录里（纯 JVM）：传进来的在 clips，变声以后的在 outputs。对外只有编号，没有路径；
 * 编号先认样子，再认是不是真在这个目录里。传进来的由人删，变声结果只留最近几份、最多一天。
 */
internal class McpSandbox(private val root: () -> File, private val clock: () -> Long = System::currentTimeMillis, private val random: SecureRandom = SecureRandom()) {
    private val clips get() = File(root(), "clips")
    private val outputs get() = File(root(), "outputs")

    /** 收一段。[fill] 往里写；写多了、不是像样的 WAV、没地方放，都不留下半个文件。 */
    fun take(name: String?, fill: (OutputStream) -> Unit): McpClip {
        val called = name?.let { title(it) } ?: "没起名字的一段"
        tidy()
        val dir = ready(clips)
        full(dir)
        val id = fresh("c_")
        val part = File(dir, "$id.part")
        try {
            FileOutputStream(part).use { out ->
                fill(Capped(out))
                out.fd.sync()
            }
            val facts = WavFacts.of(part)
            val clip = McpClip(id, called, facts.seconds, facts.rate, facts.channels, part.length(), clock(), VoiceMetrics.of(facts.mono(part), facts.rate))
            synchronized(this) {
                // 两边同时传的时候，后到的再数一遍。
                full(dir)
                note(id).writeText(McpJson.write(clip.face()), Charsets.UTF_8)
                move(part, File(dir, "$id.wav"))
            }
            return clip
        } catch (no: HttpTrouble) {
            throw no
        } catch (_: IOException) {
            note(id).delete()
            throw McpNo(McpNo.BROKE, "没能存下来，看看手机还有没有空间")
        } finally {
            part.delete()
        }
    }

    /** 新的在前。 */
    @Synchronized
    fun clips(): List<McpClip> = clips.listFiles().orEmpty().filter { it.extension == "wav" }
        .mapNotNull { runCatching { clip(it.nameWithoutExtension) }.getOrNull() }.sortedByDescending { it.at }

    fun clip(id: String): McpClip = read(id, clipFile(id))
    fun clipFile(id: String): File = find(clips, id) ?: throw McpNo(McpNo.MISSING, "没有这段录音，先用 wv_clip 看看有哪些")
    fun outputFile(id: String): File = find(outputs, id)?.takeIf { clock() - it.lastModified() <= KEEP_MS } ?: throw McpNo(McpNo.MISSING, "没有这份变声结果，可能已经清理掉了，再转一次")

    @Synchronized
    fun drop(id: String): McpClip {
        val clip = clip(id)
        if (!clipFile(id).delete()) throw McpNo(McpNo.BROKE, "没能删掉，再试一次")
        note(id).delete()
        return clip
    }

    /** 变声结果搬进来，返回编号。 */
    @Synchronized
    fun keep(made: File): String {
        val id = fresh("o_")
        val to = File(ready(outputs), "$id.wav")
        move(made, to)
        to.setLastModified(clock())
        tidy(just = to)
        return id
    }

    /** 变了几段，中途没做成：已经放进来的也不留。 */
    @Synchronized
    fun toss(id: String) {
        find(outputs, id)?.delete()
    }

    /** 清掉过期的结果和没传完的，每次存东西时都来一遍。[just] 是刚放进来的：手机时间往回拨过也不会把它当旧的清掉。 */
    @Synchronized
    fun tidy(just: File? = null) {
        val now = clock()
        clips.listFiles().orEmpty().filter { it.extension == "part" && now - it.lastModified() > STALE_MS }.forEach { it.delete() }
        outputs.listFiles().orEmpty().filter { it != just }.sortedByDescending { it.lastModified() }
            .filterIndexed { i, it -> i >= MOST_OUTPUTS - (if (just == null) 0 else 1) || now - it.lastModified() > KEEP_MS }.forEach { it.delete() }
    }

    /** 转换时写临时文件的地方。 */
    fun workDir(): File = ready(File(root(), "work"))

    private fun full(dir: File) {
        if (dir.listFiles().orEmpty().count { it.extension == "wav" } >= MOST_CLIPS) throw McpNo(McpNo.CANNOT, "最多存 $MOST_CLIPS 段，先删掉不用的")
        if (dir.usableSpace < NEED_FREE) throw McpNo(McpNo.CANNOT, "手机空间不够了，没有存")
    }

    private fun read(id: String, file: File): McpClip {
        val said = runCatching { McpJson.read(note(id).readText(Charsets.UTF_8)) as Map<*, *> }.getOrNull()
        val facts = WavFacts.of(file)
        return McpClip(
            id, (said?.get("name") as? String)?.let(::title) ?: "没起名字的一段", facts.seconds, facts.rate, facts.channels, file.length(),
            (said?.get("savedAt") as? Number)?.toLong() ?: file.lastModified(), names(said?.get("metrics") as? Map<*, *>),
        )
    }

    private fun note(id: String) = File(clips, "$id.json")

    private fun find(dir: File, id: String): File? {
        if (!ID.matches(id)) return null
        val file = File(dir, "$id.wav")
        return file.takeIf { it.isFile && it.canonicalFile.parentFile == dir.canonicalFile }
    }

    private fun ready(dir: File): File = dir.also { if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw McpNo(McpNo.BROKE, "没能建好存放的地方") }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fresh(kind: String) = kind + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also(random::nextBytes))

    private fun names(from: Map<*, *>?): Map<String, Any?> = LinkedHashMap<String, Any?>().apply { from?.forEach { (name, value) -> put(name.toString(), value) } }
    private fun title(said: String): String? = McpLog.tidy(said, MOST_NAME)

    /** 写过头就停。 */
    private class Capped(private val out: OutputStream) : OutputStream() {
        private var left = MOST_BYTES
        private fun spend(n: Int) {
            if (n > left) throw McpNo(McpNo.ARGUMENT, "文件太大，最多 ${MOST_BYTES / 1_048_576} MB")
            left -= n
        }

        override fun write(b: Int) {
            spend(1)
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            spend(len)
            out.write(b, off, len)
        }
    }

    companion object {
        val ID = Regex("[a-zA-Z0-9_-]{4,64}")
        const val MOST_BYTES = 10 * 1024 * 1024
        const val MOST_NAME = 40
        const val MOST_CLIPS = 12
        const val MOST_OUTPUTS = 8
        const val KEEP_MS = 24 * 3_600_000L
        private const val STALE_MS = 3_600_000L
        private const val NEED_FREE = 64L * 1024 * 1024
    }
}
