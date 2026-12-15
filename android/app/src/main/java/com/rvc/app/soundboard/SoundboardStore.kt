/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.soundboard

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * 音效槽落盘（PR-D2a，纯 JVM 文件存储）。
 *
 * 解码后的 48 kHz 单声道 float32（小端）存为 `slot_N.pcm`，清单 `slots.json` 记录名称/时长/字节数。
 * 两者都先写临时文件再原子改名：断电或进程被杀时，要么是旧槽、要么是新槽，不会出现半截文件。
 * 读取时逐项校验字节数与上限；任何不一致的槽视为空槽并清理。
 */
class SoundboardStore(private val dir: File, private val maxSlots: Int = SoundboardDecoder.MAX_SLOTS) {
    data class SlotInfo(val slot: Int, val name: String, val durationSeconds: Float, val bytes: Long)

    private val manifest get() = File(dir, MANIFEST)
    private fun pcmFile(slot: Int) = File(dir, "slot_$slot.pcm")

    @Synchronized
    fun list(): List<SlotInfo?> {
        val infos = arrayOfNulls<SlotInfo>(maxSlots)
        readManifest().forEach { info ->
            val f = pcmFile(info.slot)
            if (info.slot in 0 until maxSlots && f.isFile && f.length() == info.bytes && info.bytes in 4..MAX_TOTAL_BYTES && info.bytes % 4 == 0L) {
                infos[info.slot] = info
            }
        }
        return infos.toList()
    }

    @Synchronized
    fun totalBytesExcept(slot: Int): Long = list().filterNotNull().filter { it.slot != slot }.sumOf { it.bytes }

    @Synchronized
    fun save(slot: Int, name: String, pcm: FloatArray, durationSeconds: Float): SlotInfo {
        require(slot in 0 until maxSlots) { "槽位越界：$slot" }
        require(pcm.isNotEmpty()) { "音效为空" }
        val bytes = pcm.size.toLong() * 4
        require(bytes + totalBytesExcept(slot) <= MAX_TOTAL_BYTES) { "音效库总量超过32MiB" }
        check(dir.isDirectory || dir.mkdirs()) { "无法创建音效目录" }
        val target = pcmFile(slot)
        val tmp = File(dir, "slot_$slot.pcm.tmp")
        FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { ch ->
            val buf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < pcm.size) {
                buf.clear()
                while (i < pcm.size && buf.remaining() >= 4) buf.putFloat(pcm[i++])
                buf.flip()
                while (buf.hasRemaining()) ch.write(buf)
            }
            ch.force(true)
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        val info = SlotInfo(slot, name.trim().ifBlank { "音效 ${slot + 1}" }.take(MAX_NAME_CHARS), durationSeconds.coerceAtLeast(0f), bytes)
        val others = list().filterNotNull().filter { it.slot != slot }
        writeManifest(others + info)
        return info
    }

    @Synchronized
    fun load(slot: Int): FloatArray? {
        val info = list().getOrNull(slot) ?: return null
        val n = (info.bytes / 4).toInt()
        val out = FloatArray(n)
        FileChannel.open(pcmFile(slot).toPath(), StandardOpenOption.READ).use { ch ->
            val buf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < n) {
                val read = ch.read(buf)
                if (read < 0) break
                buf.flip()
                while (buf.remaining() >= 4 && i < n) out[i++] = buf.float
                buf.compact() // 部分读取留下的不足 4 字节尾巴并入下一轮
            }
            if (i < n) return null // 文件在读取过程中被截断
        }
        return out
    }

    @Synchronized
    fun remove(slot: Int) {
        val others = list().filterNotNull().filter { it.slot != slot }
        writeManifest(others)
        pcmFile(slot).delete()
    }

    private fun readManifest(): List<SlotInfo> = runCatching {
        if (!manifest.isFile || manifest.length() > MAX_MANIFEST_BYTES) return emptyList()
        val arr = JSONObject(manifest.readText()).optJSONArray("slots") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            SlotInfo(
                slot = o.optInt("slot", -1),
                name = o.optString("name", "").take(MAX_NAME_CHARS),
                durationSeconds = o.optDouble("duration", 0.0).toFloat(),
                bytes = o.optLong("bytes", -1L),
            )
        }.distinctBy { it.slot }
    }.getOrDefault(emptyList())

    private fun writeManifest(infos: List<SlotInfo>) {
        check(dir.isDirectory || dir.mkdirs()) { "无法创建音效目录" }
        val arr = JSONArray()
        infos.sortedBy { it.slot }.forEach { info ->
            arr.put(JSONObject().put("slot", info.slot).put("name", info.name)
                .put("duration", info.durationSeconds.toDouble()).put("bytes", info.bytes))
        }
        val tmp = File(dir, "$MANIFEST.tmp")
        tmp.writeText(JSONObject().put("version", 1).put("slots", arr).toString())
        Files.move(tmp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val MANIFEST = "slots.json"
        const val MAX_TOTAL_BYTES: Long = SoundboardDecoder.MAX_TOTAL_BYTES.toLong()
        const val MAX_NAME_CHARS = 24
        private const val MAX_MANIFEST_BYTES = 64L * 1024
    }
}
