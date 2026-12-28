/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.media.AudioRecord
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一只录音句柄的「停」和「放」（纯 JVM）。
 *
 * 谁都可以叫停，好让正卡在读取里的线程马上返回；放只有一次，而且放了以后谁也不能再碰它。
 * 从主线程叫的停要排到后台去做，轮到它时录音可能早就被别人放掉了：
 * - 要放的人先拿走 [closing]，排在后面的旧「停」看到就跳过；
 * - 已经停到一半的，等它停完再放。
 * 每只句柄各等各的，不占全局的锁；[close] 只在后台线程上叫。
 */
internal class StreamGate(private val halt: () -> Unit, private val free: () -> Unit) {
    private val turn = Any()
    private val closing = AtomicBoolean()

    /** 已经有人来放它了，不要再碰。 */
    val gone: Boolean get() = closing.get()

    fun stop() {
        if (gone) return
        synchronized(turn) { if (!gone) runCatching(halt) }
    }

    /** 停掉并放掉。叫几次都只放一次。 */
    fun close() {
        if (!closing.compareAndSet(false, true)) return
        synchronized(turn) {
            runCatching(halt)
            runCatching(free)
        }
    }
}

/** 一只麦克风录音，停和放都走 [StreamGate]。[record] 拿去读取和查看，不要直接停、直接放。 */
internal class MicRecord(val record: AudioRecord) {
    private val gate = StreamGate(record::stop, record::release)

    /** 还没放掉时才给；拿去查采样率、走哪个麦克风这些。 */
    val live: AudioRecord? get() = record.takeUnless { gate.gone }

    fun stop() = gate.stop()

    fun close() = gate.close()
}
