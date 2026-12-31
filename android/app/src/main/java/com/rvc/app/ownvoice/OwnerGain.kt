/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import kotlin.math.PI
import kotlin.math.cos

/**
 * T-220：播放线程上唯一一处动人声音量的地方，在环境音加进来之后、伴奏和音效混进来之前（见 AudioMixBus.mixInPlace）。
 * 压下去用 60 毫秒，放回来用 20 毫秒，走半个余弦；半路改主意就从当时的音量接着走。
 * 没开、或者一直不用压的时候，一个样本都不碰。零分配、不取锁、不等旁路。
 */
internal class OwnerGain(private val seat: GateSeat) {
    /** 现在的音量，1 = 原样。 */
    var gain = 1f
        private set
    private var from = 1f
    private var to = 1f
    private var step = 0
    private var steps = 0
    private var turn = Int.MIN_VALUE
    private var blind = 0

    /** [heard] 是这一块第一个样本对应的录音位置，[turn] 是第几回换引擎。 */
    fun process(buffer: FloatArray, length: Int, turn: Int, heard: Long) {
        val target = target(length, heard)
        if (turn != this.turn) {
            // 刚从静音里重新开始，前后没有声音可接，直接到位。
            this.turn = turn
            land(target)
        } else if (target != to) {
            from = gain
            to = target
            step = 0
            steps = if (target < gain) DOWN.size else UP.size
        }
        if (step >= steps) {
            if (gain != 1f) for (i in 0 until length) buffer[i] *= gain
            return
        }
        val curve = if (steps == DOWN.size) DOWN else UP
        var g = gain
        for (i in 0 until length) {
            if (step < steps) {
                g = from + (to - from) * curve[step]
                if (++step == steps) g = to
            }
            buffer[i] *= g
        }
        gain = g
    }

    /** 这一块没有人声（暂停、正在换引擎）：下一次开口不接着上一次的音量走。 */
    fun hush() {
        turn = Int.MIN_VALUE
        blind = 0
        land(1f)
    }

    private fun land(target: Float) {
        gain = target
        from = target
        to = target
        step = 0
        steps = 0
    }

    private fun target(length: Int, heard: Long): Float {
        val line = seat.line
        if (line == null) {
            blind = 0
            return 1f
        }
        if (heard == HeardAt.NONE) {
            // 一时对不上是哪一刻录的：先保持原样，太久了就放开。
            blind += length
            return if (blind > OwnerJudge.KEEP_SAMPLES) 1f else to
        }
        blind = 0
        return when (line.board.look(heard)) {
            VerdictBoard.PRESS -> PRESSED
            VerdictBoard.EXPIRED -> {
                line.late = true
                1f
            }
            else -> 1f
        }
    }

    companion object {
        /** −24 dB。 */
        const val PRESSED = 0.0631f
        private val DOWN = curve(2_880)
        private val UP = curve(960)

        private fun curve(n: Int) = FloatArray(n) { ((1.0 - cos(PI * (it + 1) / n)) / 2).toFloat() }
    }
}
