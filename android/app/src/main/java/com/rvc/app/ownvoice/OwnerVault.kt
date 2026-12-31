/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 本机的锁：钥匙拿不出这台手机，[label] 对不上就打不开。 */
internal interface Seal {
    class Box(val iv: ByteArray, val sealed: ByteArray)

    /** 每锁一次换一个新的随机 IV。 */
    fun close(plain: ByteArray, label: ByteArray): Box

    /** 打不开（钥匙没了、内容或 [label] 被改过）就抛错。 */
    fun open(box: Box, label: ByteArray): ByteArray

    /** 连钥匙一起扔掉。 */
    fun forget()
}

/**
 * T-220：本人声纹的唯一存放处。只有 192 个数（768 字节），锁上以后放在不参与备份的目录里；从不明文写盘，也不写进日志、反馈和配方。
 * 换模型或换前端就换 [REVISION]，旧的打不开，要重新录。
 */
internal class OwnerVault(private val dir: () -> File, private val seal: Seal) {
    sealed interface Found
    object None : Found
    /** 用完由拿走的人擦掉。 */
    class Ready(val centre: FloatArray) : Found
    /** 有一份，但打不开了：钥匙没了、文件坏了，或者是旧版本的。 */
    object Broken : Found

    private val file get() = File(dir(), "owner_voice.bin")
    private val part get() = File(dir(), "owner_voice.part")

    fun exists(): Boolean = file.isFile

    @Synchronized
    fun load(): Found = if (!file.isFile) None else runCatching { read(file) }.getOrNull()?.let(::Ready) ?: Broken

    /** 先写在旁边，读回来一模一样才顶替旧的；哪一步不成，旧的都原样留着。 */
    @Synchronized
    fun save(centre: FloatArray) {
        require(centre.size == VoicePrint.SIZE && usable(centre)) { "这份声纹不能用" }
        val plain = ByteArray(PLAIN)
        var back: FloatArray? = null
        try {
            ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(centre)
            val box = seal.close(plain, LABEL)
            check(box.iv.size in 12..255) { "加密没有做成" }
            dir().mkdirs()
            FileOutputStream(part).use { out ->
                out.write(MAGIC)
                out.write(REVISION)
                out.write(box.iv.size)
                out.write(box.iv)
                out.write(box.sealed)
                out.fd.sync()
            }
            back = read(part)
            check(back.contentEquals(centre)) { "声纹没有写好" }
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            plain.fill(0)
            back?.fill(0f)
            part.delete()
        }
    }

    /** 文件和钥匙一起删，返回删干净没有。 */
    @Synchronized
    fun delete(): Boolean {
        part.delete()
        file.delete()
        val keyGone = runCatching { seal.forget() }.isSuccess
        return keyGone && !file.exists() && !part.exists()
    }

    private fun read(from: File): FloatArray {
        val bytes = from.readBytes()
        val head = MAGIC.size + 2
        require(bytes.size > head && MAGIC.indices.all { bytes[it] == MAGIC[it] } && bytes[MAGIC.size].toInt() == REVISION) { "不是这一版的声纹" }
        val ivEnd = head + (bytes[MAGIC.size + 1].toInt() and 0xFF)
        require(bytes.size > ivEnd) { "声纹文件不完整" }
        val plain = seal.open(Seal.Box(bytes.copyOfRange(head, ivEnd), bytes.copyOfRange(ivEnd, bytes.size)), LABEL)
        try {
            require(plain.size == PLAIN) { "声纹文件不完整" }
            val centre = FloatArray(VoicePrint.SIZE)
            ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(centre)
            require(usable(centre)) { "声纹文件不对" }
            return centre
        } finally {
            plain.fill(0)
        }
    }

    private fun usable(centre: FloatArray): Boolean = kotlin.math.abs(VoicePrint.likeness(centre, centre) - 1f) < 1e-3f

    private companion object {
        const val PLAIN = VoicePrint.SIZE * Float.SIZE_BYTES
        const val REVISION = 1
        val MAGIC = "WHOV".toByteArray(Charsets.US_ASCII)
        /** 和密文一起认证：模型、前端、长度，差一样都打不开。 */
        val LABEL = "whale-owner-voice|$REVISION|campplus-int8-e2a2ec3670972e25|kaldi80-v1|${VoicePrint.SIZE}".toByteArray(Charsets.US_ASCII)
    }
}
