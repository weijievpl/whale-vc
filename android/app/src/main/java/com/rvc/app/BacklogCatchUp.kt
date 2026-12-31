/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-215：播放环里长期多排着的那一截，趁停顿一点点裁掉（纯 JVM）。只归播放线程用，不分配、不取锁。
 *
 * 断过一次声，后面的声音就整段晚了那么久，以前再也追不回来。这里做的事：
 *  - 量余量：每一段说话的声音写进来之前，环里还排着多少。停顿块没有推理，送得比说话的早一大截，
 *    拿它们算余量会算多，裁过头下一句开头就断，所以只看说话的块。
 *  - 定目标：最近 [LATE_WINDOW] 段里写得最晚的那一次，再加一拍，不低于 [FLOOR_MS]。
 *  - 什么时候裁：连着 [LEVELS] 段都比目标多两拍以上，并且前后几拍都确认没有声音、也没在放伴奏和音效。
 *  - 裁多少：一次 5 毫秒，隔 [SPACING] 拍以上，合起来每秒不到 20 毫秒，接口处 10 毫秒交叉淡化。
 *  - 补回来：裁过以后手机发烫、算得越来越慢，余量会不够一拍。这时在停顿里多放几拍静音，补到 [FLOOR_MS] 为止，不等它断。
 *  - 裁出了问题：缺一拍就停下、目标加一拍；连着缺两拍，目标回到这一轮裁之前；再来一次，这次变声不再裁。
 *    离上一次裁超过一分钟才缺的，不是裁出来的，只重新量。
 */
internal class BacklogCatchUp(private val rate: Int, private val beat: Int) {
    private val step = rate / 200
    private val floor = beats(rate / 1000 * FLOOR_MS)

    /** 裁之前要确认往后这么多样本都没有声音：裁掉的、这一拍、再下一拍。 */
    val lookahead = step + 2 * beat

    // 以下几个给诊断报告看，别的线程只读。
    /** 说话时写之前至少要留多少样本。 */
    @Volatile var target = floor
        private set
    /** 最近一段时间里最晚的一次晚了多少样本。 */
    @Volatile var latest = 0
        private set
    @Volatile var cuts = 0
        private set
    @Volatile var cutSamples = 0L
        private set
    /** 停顿里多放过几拍静音。 */
    @Volatile var holds = 0
        private set
    /** 出过问题以后目标额外加了多少样本。 */
    @Volatile var raised = 0
        private set
    @Volatile var strikes = 0
        private set
    /** 这次变声不再裁了。 */
    @Volatile var stopped = false
        private set

    private var turn = -1
    private val drifts = LongArray(DRIFTS)
    private var driftCount = 0
    private val lates = IntArray(LATE_WINDOW)
    private var lateCount = 0
    private val levels = IntArray(LEVELS)
    private var levelCount = 0
    private var debt = 0
    private var chasing = false
    /** 还要在停顿里补几拍。 */
    private var owed = 0
    /** 这一轮已经裁了多少。 */
    private var thisRound = 0
    private var quietBeats = 0
    private var sinceCut = BLAME_BEATS
    private var dryBeats = 0
    /** 上一段到来之后缺过拍：下一段的余量少是缺拍的结果，不再罚一次。 */
    private var ranDry = false

    /** 每一拍都说一声现在是第几回。换了引擎，旧的快慢、旧的余量、还没裁完补完的都不作数。 */
    fun onAir(turn: Int) {
        if (turn == this.turn) return
        this.turn = turn
        driftCount = 0
        owed = 0
        settle()
    }

    /**
     * 又有一段说话的写进来了（停顿块不报）。[before] 写之前排着多少，
     * [total] 连这一段一共送来过多少样本，停顿块也算在里面，[atNs] 什么时候写的。
     */
    fun arrived(before: Int, total: Long, atNs: Long) {
        // 送来多少声音就该过了多久；两边的差越来越大，就是写得越来越晚。
        noteLate(atNs - (total / rate * SECOND + total % rate * SECOND / rate))
        val low = before < beat && cuts > 0
        if (low) {
            if (owed == 0 && !ranDry && sinceCut < BLAME_BEATS) raise(beat)
            settle()
        }
        owed = if (low) (floor - before) / beat else 0
        ranDry = false
        levels[levelCount++ % LEVELS] = before
        plan()
    }

    /** 有没有要裁、要补的；没有就不用去看环里有没有声音。 */
    val wants: Boolean get() = owed > 0 || (chasing && !stopped)

    /**
     * [quiet] 往后 [lookahead] 个样本都没有声音，[alone] 没在放伴奏和音效。
     * 返回这一拍裁掉多少，多数时候是 0；[HOLD] = 这一拍放静音，环里的先不动。
     */
    fun consider(quiet: Boolean, alone: Boolean): Int {
        quietBeats = if (quiet && alone) quietBeats + 1 else 0
        return when {
            !wants || quietBeats < QUIET_BEATS -> 0
            owed > 0 -> HOLD
            sinceCut >= SPACING -> step
            else -> 0
        }
    }

    /** 这一拍没动环，放的是静音。 */
    fun held() {
        owed--
        holds++
        quietBeats = 0
    }

    /** 这一拍放完了：真裁掉了 [cut]；[dry] 环里没给够。 */
    fun played(cut: Int, dry: Boolean) {
        if (sinceCut < BLAME_BEATS) sinceCut++
        if (cut > 0) {
            sinceCut = 0
            cuts++
            cutSamples += cut
            thisRound += cut
            debt -= cut
            for (i in levels.indices) levels[i] -= cut
            if (debt < step) rest()
        }
        if (dry) ranOut() else dryBeats = 0
    }

    /** 环里的旧声音被别处整段丢过：之前量的余量不作数了。 */
    fun forget() = settle()

    fun describe(): String = when {
        stopped -> "这次变声不再裁：裁过之后连着缺拍 $strikes 次"
        cuts == 0 -> "没有裁过"
        else -> "停顿里裁了 $cuts 次"
    } + " | 共裁掉 ${ms(cutSamples)}ms、补回 $holds 拍，说话时要留 ${ms(target.toLong())}ms（最近最晚一次晚 ${ms(latest.toLong())}ms，缺拍后加了 ${ms(raised.toLong())}ms）"

    private fun noteLate(drift: Long) {
        val held = minOf(driftCount, DRIFTS)
        if (held > 0) {
            // 和前面八段里来得最早的比：每次只晚一点、连着晚下去的也量得出来。
            var early = drift
            for (i in 0 until held) early = minOf(early, drifts[i])
            lates[lateCount++ % LATE_WINDOW] = ((drift - early) / 1_000 * rate / 1_000_000).coerceAtMost(Int.MAX_VALUE / 4L).toInt()
        }
        drifts[driftCount++ % DRIFTS] = drift
    }

    private fun plan() {
        val held = minOf(lateCount, LATE_WINDOW)
        var worst = 0
        for (i in 0 until held) worst = maxOf(worst, lates[i])
        latest = worst
        target = maxOf(floor, beats(worst + beat)) + raised
        if (held < WARM_UP || levelCount < LEVELS) return
        var least = levels[0]
        for (level in levels) least = minOf(least, level)
        val over = least - target
        if (over < step || (!chasing && over < 2 * beat)) return rest()
        if (!chasing) thisRound = 0
        chasing = true
        debt = over
    }

    private fun ranOut() {
        ranDry = true
        dryBeats++
        val mine = sinceCut < BLAME_BEATS
        if (mine && dryBeats == 1) raise(beat)
        if (mine && dryBeats == 2) {
            raise(beats(thisRound))
            strikes++
            if (strikes >= MOST_STRIKES) stopped = true
        }
        settle()
    }

    private fun raise(samples: Int) {
        raised = (raised + samples).coerceAtMost(MOST_RAISED_BEATS * beat)
        target = maxOf(floor, beats(latest + beat)) + raised
    }

    /** 不裁了，再看够 [LEVELS] 段才算数。 */
    private fun settle() {
        levelCount = 0
        rest()
    }

    private fun rest() {
        chasing = false
        debt = 0
        quietBeats = 0
    }

    private fun beats(samples: Int) = (samples + beat - 1) / beat * beat

    private fun ms(samples: Long) = samples * 1000 / rate

    companion object {
        const val FLOOR_MS = 80
        private const val SECOND = 1_000_000_000L
        /** 样本小于它（-60 dBFS）才算没有声音。 */
        const val QUIET_PEAK = 0.001f
        /** 标准档一段 300 毫秒，合一分钟。 */
        const val LATE_WINDOW = 200
        const val WARM_UP = 16
        private const val DRIFTS = 8
        private const val LEVELS = 3
        private const val QUIET_BEATS = 3
        /** [consider] 的回答：这一拍放静音。 */
        const val HOLD = -1
        /** 裁过以后至少再放这么多拍才裁下一次。一拍 20 毫秒，每秒最多裁掉 18 毫秒。 */
        const val SPACING = 13
        const val BLAME_BEATS = 3_000
        const val MOST_STRIKES = 2
        private const val MOST_RAISED_BEATS = 15
    }
}
