/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 「听自己的变声」走到哪一步了。 */
internal enum class ListenStep {
    /** 正在实时变声，麦克风被它占着。 */
    BUSY,
    RECORD,

    /** 录好了，但还差必备文件或者音色。 */
    PREPARE,
    COMPARE,
}

/** 「听自己的变声」的次序（纯 JVM）：先录，再补齐缺的，最后对比。录好的那段一直留着，不用重说。 */
internal object ListenFlow {
    /** [voices] 是能用的音色有几个；还没数完时为 null，先按有处理。 */
    fun step(live: Boolean, sampled: Boolean, lacking: Int, voices: Int?): ListenStep = when {
        live -> ListenStep.BUSY
        !sampled -> ListenStep.RECORD
        lacking > 0 || voices == 0 -> ListenStep.PREPARE
        else -> ListenStep.COMPARE
    }

    /** 录完马上用哪个音色变。缺文件时引擎开不起来，先只把录音留下。 */
    fun voiceAfterRecording(lacking: Int, worn: String?, opening: String?): String? = if (lacking > 0) null else worn ?: opening

    /**
     * 刚挑的音色要不要直接带去听。只有头一次用它时才去：[used] 是它有没有留下过参数。
     * 正在变声时换音色，一开口就听到了，不打断。
     */
    fun opensAfterPicking(live: Boolean, used: Boolean): Boolean = !live && !used
}

/** 录音按钮的两种按法（纯 JVM）：按住说、松手就停；轻点一下开始，再点一下停。 */
internal class HoldToTalk(private val tapMs: Long = TAP_MS) {
    enum class Act { NONE, START, FINISH }

    private var pressedAt = NOT_PRESSED

    fun down(nowMs: Long, recording: Boolean): Act {
        if (recording) {
            pressedAt = NOT_PRESSED
            return Act.FINISH
        }
        pressedAt = nowMs
        return Act.START
    }

    /** 按得很短就是轻点：接着录，等下一次点按。 */
    fun up(nowMs: Long): Act {
        val since = pressedAt
        pressedAt = NOT_PRESSED
        return if (since == NOT_PRESSED || nowMs - since < tapMs) Act.NONE else Act.FINISH
    }

    companion object {
        const val TAP_MS = 350L
        private const val NOT_PRESSED = Long.MIN_VALUE
    }
}

/** 几个文件连着下，合成一个进度（纯 JVM）。数字都是真实字节数，不按「第几个文件」凑百分比。 */
internal class DownloadTally(private val sizes: List<Long>) {
    private val total = sizes.sum()

    private fun done(index: Int, got: Long): Long = sizes.take(index).sum() + got.coerceIn(0L, sizes.getOrElse(index) { 0L })

    fun percent(index: Int, got: Long): Int = if (total <= 0L) 100 else (done(index, got) * 100L / total).toInt()

    /** 没下完之前往小里取整，不会还差一点就写成下完了。 */
    fun text(index: Int, got: Long): String {
        val done = done(index, got)
        val all = (total + MB - 1) / MB
        return "已下载 ${if (done >= total) all else done / MB} MB，共 $all MB"
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}
