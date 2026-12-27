/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 一条真的接通了的通道盖得住谁（纯 JVM）。由 [VirtualMicEngine] 在这一代登记成功的那一刻写下，之后不改。
 *
 * [uids] 不为空：按应用接管，这些应用换什么录音源都盖得住。为 null：按录音源接管，看 [presets]。
 */
internal data class InjectRoute(val gen: Int, val uids: Set<Int>?, val presets: Set<Int>) {
    /** 认不出的录音源算没盖住：宁可少报一次喜。 */
    fun covers(rec: InjectArbiter.Rec): Boolean = if (uids != null) rec.uid in uids else InjectArbiter.presetOf(rec.src) in presets
}

/** 声音有没有真的写进通道。[PENDING] = 刚接通，第一段还没到。 */
internal enum class Delivery {
    PENDING, FRESH, STALE;

    companion object {
        /** 播放线程每段不到半秒，静音时也照写；两秒没有一次写成功就不算在送声。 */
        const val FRESH_NS = 2_000_000_000L
        /** 从来没写成功过。 */
        const val NEVER = Long.MIN_VALUE

        fun of(openedNs: Long, lastNs: Long, nowNs: Long): Delivery = when {
            lastNs != NEVER && nowNs - lastNs <= FRESH_NS -> FRESH
            nowNs - openedNs <= FRESH_NS -> PENDING
            else -> STALE
        }
    }
}
