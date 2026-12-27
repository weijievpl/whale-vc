/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 一条真的接通了的通道盖得住谁（纯 JVM）。由 [VirtualMicEngine] 在这一代登记成功的那一刻写下，之后不改。
 *
 * [uids] 不为空：按应用接管，这些应用换什么录音源都盖得住。为 null：按录音源接管，看 [presets]。
 * [doubtful]：申请了，但系统可能没给登记上的录音源，不算盖住，也不能说一定没盖住。
 */
internal data class InjectRoute(val gen: Int, val uids: Set<Int>?, val presets: Set<Int>, val doubtful: Set<Int> = emptySet()) {
    /** 认不出的录音源算没盖住：宁可少报一次喜。 */
    fun covers(rec: InjectArbiter.Rec): Boolean = if (uids != null) rec.uid in uids else InjectArbiter.presetOf(rec.src) in presets

    fun unsure(rec: InjectArbiter.Rec): Boolean = uids == null && InjectArbiter.presetOf(rec.src) in doubtful

    companion object {
        /** `VOICE_PERFORMANCE`：注入服务用备用规则登记时会去掉它，而且不会告诉这边。 */
        private const val MAY_BE_DROPPED = 10

        /** Shizuku 那条路：[asked] 是这边申请的录音源，按录音源接管时不等于真的登记上的。 */
        fun shizuku(gen: Int, uids: Set<Int>, asked: Set<Int>): InjectRoute =
            if (uids.isNotEmpty()) InjectRoute(gen, uids, asked)
            else InjectRoute(gen, null, asked - MAY_BE_DROPPED, asked.filter { it == MAY_BE_DROPPED }.toSet())
    }
}

/** 声音有没有真的写进通道。[PENDING] = 刚接通，第一段还没到。 */
internal enum class Delivery {
    PENDING, FRESH, STALE;

    companion object {
        /** 播放线程每段不到半秒，静音时也照写；两秒没有一次写成功就不算在送声。 */
        const val FRESH_NS = 2_000_000_000L
        /** 从来没写成功过，或者刚被拒收。 */
        const val NEVER = Long.MIN_VALUE

        fun of(openedNs: Long, lastNs: Long, nowNs: Long): Delivery = when {
            lastNs != NEVER && nowNs - lastNs <= FRESH_NS -> FRESH
            nowNs - openedNs <= FRESH_NS -> PENDING
            else -> STALE
        }
    }
}
