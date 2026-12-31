/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.InputSpscRing
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt

/** 单测共用的假声音、假模型和一把真的 AES-GCM 锁。 */
internal object GateKit {
    const val FRAME = SpeechMeter.FRAME

    /** 说话：每说 200 毫秒空 40 毫秒，像音节；[level] 是均方根。 */
    fun talk(frames: Int, level: Float = 0.05f, seed: Long = 1L): FloatArray = noise(frames, seed) { if (it % 12 < 10) level else 0.0003f }

    /** 安静的房间，约 −70 dBFS。 */
    fun room(frames: Int, level: Float = 0.0003f, seed: Long = 2L): FloatArray = noise(frames, seed) { level }

    fun noise(frames: Int, seed: Long, level: (Int) -> Float): FloatArray {
        val random = Random(seed)
        return FloatArray(frames * FRAME) { (random.nextGaussian() * level(it / FRAME)).toFloat().coerceIn(-0.9f, 0.9f) }
    }

    /** 本人：第一个方向。 */
    fun owner() = FloatArray(VoicePrint.SIZE).also { it[0] = 1f }

    /** 和 [owner] 相似度正好是 [likeness] 的方向。 */
    fun like(likeness: Float, into: FloatArray, side: Int = 1) {
        into.fill(0f)
        into[0] = likeness
        into[side] = sqrt(1f - likeness * likeness)
    }

    /** 说多像就多像的假模型；记着跑过几次、现在开着几个。 */
    class Net(private val alive: AtomicInteger = AtomicInteger(), private val say: (Int, FloatArray) -> Unit) : OpenNet {
        val calls = AtomicInteger()
        val closed = AtomicInteger()
        @Volatile var features: FloatArray? = null

        init { alive.incrementAndGet() }

        override fun run(features: FloatArray, embedding: FloatArray) {
            check(closed.get() == 0) { "关掉以后还在用" }
            this.features = features
            say(calls.getAndIncrement(), embedding)
        }

        override fun close() {
            if (closed.getAndIncrement() == 0) alive.decrementAndGet()
        }
    }

    /** 真的 AES-GCM，只是钥匙放在内存里。 */
    class RealSeal : Seal {
        var key: SecretKey? = null
        var failClose = false

        override fun close(plain: ByteArray, label: ByteArray): Seal.Box {
            check(!failClose) { "锁不上" }
            val k = key ?: KeyGenerator.getInstance("AES").run { init(256); generateKey() }.also { key = it }
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, k)
                updateAAD(label)
                Seal.Box(iv, doFinal(plain))
            }
        }

        override fun open(box: Seal.Box, label: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key ?: throw AEADBadTagException("钥匙没了"), GCMParameterSpec(128, box.iv))
            updateAAD(label)
            doFinal(box.sealed)
        }

        override fun forget() { key = null }
    }

    /** 采集线程那一头：一拍一拍编好号送进旁路。 */
    class Mic(private val tap: InputSpscRing) {
        val clock = CaptureClock()
        /** 刚送进去的最后一个样本之后的位置。 */
        var end = HeardAt.NONE
            private set

        fun say(pcm: FloatArray, each: () -> Unit = {}) {
            for (f in 0 until pcm.size / FRAME) {
                end = clock.took(FRAME)
                tap.offer(pcm, f * FRAME, FRAME, end)
                each()
            }
        }
    }
}
