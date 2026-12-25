package com.rvc.app

import java.util.Locale

/**
 * T-141 #15：Oboe 输出实况。播放线程每半秒让原生层抄进同一个数组（不分配），生成诊断报告时才拼成一行。
 * 各格的顺序与 oboe_audio_engine.cpp 的 StatField 一致。
 */
internal class OboeOutputStats(private val sampleRate: Int, private val read: (IntArray) -> Int) {
    private val slots = IntArray(FIELDS)

    /** 先写完 [slots] 再写它：读的一方先读它，就看得到完整的一份。 */
    @Volatile private var filled = 0

    fun refresh() {
        filled = read(slots)
    }

    fun describe(): String {
        if (filled < FIELDS) return "还没有读数"
        return (if (slots[MODE] == EXCLUSIVE) "独占声卡" else if (slots[MODE] == SHARED) "与其他应用共享" else "正在换流") +
            (if (slots[MMAP] == 1) "（MMAP 直通）" else "") +
            " | 声卡每次取 ${ms(slots[BURST])}、缓冲 ${ms(slots[DEVICE])}、断流 ${slots[XRUNS]} 次" +
            " | 抖动缓冲剩 ${ms(slots[WATER])}、写入早晚差 ${ms(slots[JITTER])}" +
            " | 断声 ${slots[DRY_RUNS]} 次（淡出淡入）" +
            " | 停顿里删 ${ms(slots[CUT])} 补 ${ms(slots[ADDED])}" +
            " | 独占被收走后改共享 ${slots[REOPENS]} 次"
    }

    private fun ms(frames: Int): String = String.format(Locale.ROOT, "%.1fms", frames * 1000.0 / sampleRate)

    companion object {
        const val FIELDS = 11
        const val SHARED = 1
        const val EXCLUSIVE = 2
        private const val MODE = 0
        private const val MMAP = 1
        private const val BURST = 2
        private const val DEVICE = 3
        private const val XRUNS = 4
        private const val WATER = 5
        private const val JITTER = 6
        private const val DRY_RUNS = 7
        private const val CUT = 8
        private const val ADDED = 9
        private const val REOPENS = 10
    }
}
