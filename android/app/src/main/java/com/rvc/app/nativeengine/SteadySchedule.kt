/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.security.MessageDigest

/** 同样的计算，线程怎么摆。怎么摆都不改变算出来的数。 */
internal data class StageLayout(
    /** 音高另开一条线程，和特征同时算；false = 特征算完再算音高。 */
    val parallelF0: Boolean,
    /** ORT 工作线程收进本阶段那一档频率的核；false = 只保证不掉到小核。 */
    val tightWorkers: Boolean,
) {
    override fun toString(): String =
        (if (parallelF0) "音高同时算" else "音高排在特征后") + "、" + (if (tightWorkers) "工作线程收进同簇" else "工作线程不收紧")
}

/**
 * T-216：热起来以后哪种摆法快，开着变声的时候才量得准。冷启动那次试跑只决定跟不跟得上，不决定怎么摆。
 *
 * 能换的只有两样：音高同不同时算、工作线程收不收紧；用户在开发者选项里改过的那一样不碰，芯片上换了也没区别的不试。
 * 核都是按这部手机的频率和簇排出来的，这里不认任何核的编号。
 *
 * 一次试一样，每 [WINDOW] 块说话的声音算一轮，原来的和新的按 [TURNS] 交替，慢慢变热就不会算到谁头上。
 * 看「录满一段到交出去」的 p95：新的平均快一成以上，而且最慢的一轮也比原来最快的一轮快，才换过去。
 * 只在手机不算太热、算得完、播放环里还有富余时试；试的时候断过音、算超时或者富余见底，当场换回来，以后也不再试。
 * 换过去以后还接着看，连着两轮不如原来就退回原来的摆法。
 *
 * [onBlock] 只由合成线程调用，不换的时候零分配；[now] 特征线程每块读一次；[describe] 任意线程读。
 */
internal class SteadySchedule(
    private val base: StageLayout,
    private val choices: Set<Choice>,
    private val blockMs: Int,
    private val memory: Memory,
) {
    enum class Choice {
        WORKERS, PITCH;

        fun flip(layout: StageLayout): StageLayout =
            if (this == WORKERS) layout.copy(tightWorkers = !layout.tightWorkers) else layout.copy(parallelF0 = !layout.parallelF0)
    }

    /** 冷热分开记：一种摆法凉的时候快，热了不一定。[HOT] 是明显降频，那时候一律用原来的摆法。 */
    enum class Heat {
        COOL, WARM, HOT;

        companion object {
            /** [status] 是系统报的热状态：0 不热，1 轻微，2 中等，3 起明显降频。 */
            fun of(status: Int): Heat = if (status <= 1) COOL else if (status == 2) WARM else HOT
        }
    }

    /** 试出来的结果。[limitMs] 是原来那种摆法的 p95，新的比它还慢就该退；[settled] 是已经有定论的几样。 */
    data class Verdict(val layout: StageLayout, val limitMs: Int, val settled: Set<Choice>)

    /** 记得住就不用每次开启都重试。两个方法都在合成线程上调用，不许碰文件。 */
    interface Memory {
        fun recall(conditions: Long, heat: Heat): Verdict?
        fun keep(conditions: Long, heat: Heat, verdict: Verdict)
    }

    /** 下一块该怎么摆。 */
    @Volatile var now: StageLayout = base
        private set

    private var best = base
    private var limitMs = NO_LIMIT
    private val settled = HashSet<Choice>()
    /** 这次先不试了，下次开启再说。 */
    private val putOff = HashSet<Choice>()

    private var started = false
    private var heat = Heat.COOL
    private var conditions = 0L
    private var trying: Choice? = null
    private var candidate = base
    private var turn = 0
    private val turns = IntArray(TURNS.length)
    private var skip = 0
    private var strikes = 0
    private var troubleSeen = 0L

    /** 正在攒的这一轮。 */
    private var filled = 0
    private var slowest = 0
    private var second = 0
    private var mostWork = 0
    private var mostPitch = 0
    private var leastSlack = Int.MAX_VALUE
    private var rough = false

    @Volatile private var note = ""
    @Volatile private var switches = 0

    /**
     * 一块说话的声音交出去了。
     * [used] 是这一块开算时的摆法；[lagMs] 录满到交出去，[workMs] 算它花的，[pitchMs] 其中音高花的；
     * [slackMs] 交出去之前播放环里还剩多少，量不到为负；[trouble] 是断音和丢块的累计次数；
     * [conditions] 变了（换音色、换音高模型、快速声码器开始用、发热降载）就从头来。
     * 返回 true = [now] 换了。
     */
    fun onBlock(used: StageLayout, lagMs: Int, workMs: Int, pitchMs: Int, slackMs: Int, trouble: Long, status: Int, conditions: Long): Boolean {
        val before = now
        val heat = Heat.of(status)
        if (!started || heat != this.heat || conditions != this.conditions) {
            started = true
            this.heat = heat
            this.conditions = conditions
            troubleSeen = trouble
            enter()
            return now != before
        }
        val hurt = trouble > troubleSeen || workMs > blockMs || slackMs in 0 until LOWEST_SLACK_MS
        troubleSeen = trouble
        if (heat == Heat.HOT) return false
        val choice = trying
        if (choice != null && hurt) {
            // 断音会晚一块才看得到，所以刚换回来的那几块出的事也算在新摆法头上。
            abandon(choice, guilty = used == candidate || skip > 0)
            return now != before
        }
        // 换之前就排上队的块不算数。
        if (used != now) return false
        if (skip > 0) {
            skip--
            return false
        }
        if (lagMs > slowest) {
            second = slowest
            slowest = lagMs
        } else if (lagMs > second) second = lagMs
        mostWork = maxOf(mostWork, workMs)
        mostPitch = maxOf(mostPitch, pitchMs)
        leastSlack = minOf(leastSlack, maxOf(slackMs, 0))
        if (hurt) rough = true
        if (++filled < WINDOW) return false
        // 8 块里的 p95 按本引擎的老算法就是第二慢的那块；最慢的一块多半是系统临时打岔。
        if (choice == null) watch(second) else judge(choice, second)
        clearWindow()
        return now != before
    }

    private fun enter() {
        trying = null
        strikes = 0
        skip = WARM_UP
        settled.clear()
        putOff.clear()
        best = base
        limitMs = NO_LIMIT
        clearWindow()
        val known = if (heat == Heat.HOT) null else memory.recall(conditions, heat)
        // 存下的摆法得是现在也允许的：用户可能刚改过开关。
        if (known != null && reachable(known.layout)) {
            best = known.layout
            limitMs = known.limitMs
            settled += known.settled
        }
        now = best
        note = when {
            heat == Heat.HOT -> "太热，用原来的摆法"
            known != null -> "沿用上次试出来的"
            else -> "还没试完"
        }
    }

    private fun reachable(layout: StageLayout): Boolean =
        (layout.parallelF0 == base.parallelF0 || Choice.PITCH in choices) && (layout.tightWorkers == base.tightWorkers || Choice.WORKERS in choices)

    private fun clearWindow() {
        filled = 0
        slowest = 0
        second = 0
        mostWork = 0
        mostPitch = 0
        leastSlack = Int.MAX_VALUE
        rough = false
    }

    private fun watch(p95: Int) {
        if (best != base) {
            if (rough || p95 > limitMs) {
                if (++strikes == STRIKES) return giveUp()
            } else strikes = 0
        }
        if (rough || strikes > 0 || mostWork * 100 > blockMs * BUSY_SHARE) return
        for (choice in ORDER) {
            if (choice !in choices || choice in settled || choice in putOff) continue
            val next = choice.flip(best)
            // 改成排队算，最多晚一整个音高的时间；播放环里得垫得住。
            val later = if (best.parallelF0 && !next.parallelF0) mostPitch else 0
            if (leastSlack < later + SPARE_MS) continue
            trying = choice
            candidate = next
            turn = 0
            // 刚看完的这一轮就是第一轮「原来的」。
            return judge(choice, p95)
        }
    }

    private fun judge(choice: Choice, p95: Int) {
        turns[turn++] = p95
        if (turn == TURNS.length / 2 || turn == TURNS.length) {
            val was = mean('A')
            val is95 = mean('B')
            val faster = is95 * 100 <= was * (100 - WORTH_SHARE) && worst('B') < bestOf('A')
            if (!faster) return settle(choice, "$candidate 没有更快（p95 $is95 ms，原来 $was ms）")
            if (turn == TURNS.length) {
                if (best == base) limitMs = was
                best = candidate
                return settle(choice, "换成$candidate（p95 $is95 ms，原来 $was ms）")
            }
        }
        moveTo(if (TURNS[turn] == 'B') candidate else best)
    }

    private fun mean(which: Char): Int {
        var sum = 0
        var count = 0
        for (i in 0 until turn) if (TURNS[i] == which) {
            sum += turns[i]
            count++
        }
        return Math.round(sum.toFloat() / count)
    }

    private fun worst(which: Char): Int {
        var most = 0
        for (i in 0 until turn) if (TURNS[i] == which) most = maxOf(most, turns[i])
        return most
    }

    private fun bestOf(which: Char): Int {
        var least = Int.MAX_VALUE
        for (i in 0 until turn) if (TURNS[i] == which) least = minOf(least, turns[i])
        return least
    }

    private fun moveTo(layout: StageLayout) {
        if (layout == now) return
        now = layout
        skip = SETTLE
        switches++
    }

    /** 这一样有定论了。 */
    private fun settle(choice: Choice, why: String) {
        trying = null
        settled += choice
        note = why
        moveTo(best)
        remember()
    }

    /** 试到一半出了事：是新摆法惹的就记下来不再试，原来的摆法自己断的只是这次不试了。 */
    private fun abandon(choice: Choice, guilty: Boolean) {
        clearWindow()
        if (guilty) return settle(choice, "试$candidate 时跟不上，当场换回")
        trying = null
        putOff += choice
        note = "试到一半原来的摆法也跟不上，这次不试了"
        moveTo(best)
    }

    private fun giveUp() {
        val was = best
        best = base
        limitMs = NO_LIMIT
        strikes = 0
        settled += choices
        note = "$was 后来变慢，退回原来的"
        moveTo(base)
        remember()
    }

    private fun remember() = memory.keep(conditions, heat, Verdict(best, limitMs, settled.toSet()))

    fun describe(): String = "$now（$note；换过 $switches 次）"

    companion object {
        const val WINDOW = 8
        /** A = 原来的，B = 新的。正着一遍倒着一遍，匀速变热对两边一样。 */
        const val TURNS = "ABBABAAB"
        /** 刚开始和刚换完的头几块不算。 */
        const val WARM_UP = 8
        const val SETTLE = 2
        const val NO_LIMIT = Int.MAX_VALUE
        /** T-212 §7.1：同样热的时候 p95 至少快一成。 */
        private const val WORTH_SHARE = 10
        /** 算一块用掉块长的这么多，就没有余地拿来试。 */
        private const val BUSY_SHARE = 85
        private const val SPARE_MS = 15
        private const val LOWEST_SLACK_MS = 5
        private const val STRIKES = 2
        /** 收紧工作线程不会让哪一步变成排队，先试它。 */
        private val ORDER = arrayOf(Choice.WORKERS, Choice.PITCH)
    }
}

/** 试出来的结果怎么存成一行字：最近的在前，最多 [MOST] 条。 */
internal object SteadyNotes {
    const val KEY = "perf_steady_notes"
    const val MOST = 24

    /** 换了手机、系统、音色、底模、音高算法、档位、线程数、精度，哪一样变了都不是一回事。 */
    fun setupOf(vararg parts: Any?): String =
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("|").toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    fun recall(saved: String?, setup: String, heat: SteadySchedule.Heat): SteadySchedule.Verdict? {
        val fields = saved?.split(';')?.firstOrNull { it.startsWith("$setup,${heat.name},") }?.split(',') ?: return null
        if (fields.size != 6) return null
        val limit = fields[4].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val settled = SteadySchedule.Choice.entries.filter { it.name in fields[5].split('+') }.toSet()
        return SteadySchedule.Verdict(StageLayout(fields[2] == "1", fields[3] == "1"), limit, settled)
    }

    fun remember(saved: String?, setup: String, heat: SteadySchedule.Heat, verdict: SteadySchedule.Verdict): String {
        fun bit(on: Boolean) = if (on) "1" else "0"
        val line = listOf(
            setup, heat.name, bit(verdict.layout.parallelF0), bit(verdict.layout.tightWorkers), verdict.limitMs.toString(),
            verdict.settled.joinToString("+") { it.name },
        ).joinToString(",")
        val others = saved.orEmpty().split(';').filter { it.isNotEmpty() && !it.startsWith("$setup,${heat.name},") }
        return (listOf(line) + others).take(MOST).joinToString(";")
    }
}
