/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale
import kotlin.math.min

/** 手机跟不上实时变声时依次让出来的东西，先让听不太出来的。[label] 写进诊断报告。 */
enum class Relief(val label: String) {
    LIGHT_DENOISE("AI 降噪换轻度"),
    /** 名字是老的，不止换 FCPE：手机里比现在这个小的，先试算，真的更快才换。 */
    FCPE("换省力的音高算法"),
    POWER_SAVE("换 0.5 秒省电档"),
    PAUSE("暂停变声"),
}

/** T-196：要让的那一步接没接。[LATER] = 现在不行（正在换引擎），过会儿再来问；[NEVER] = 这次变声里都不行，别再问。 */
enum class ReliefReply { TAKEN, LATER, NEVER }

/** 引擎告诉外面：这部手机跟不跟得上、让出了什么。都不许阻塞。 */
interface StrainListener {
    /** 开始变声前拿真模型试跑出来的：[workMs] 是算一段要多久，[blockMs] 是一段有多长。 */
    fun measured(workMs: Long, blockMs: Int)

    /** 已经让出了一步。 */
    fun eased(step: Relief) = Unit

    /** 合成线程上问：这一步让不让得了。[Relief.POWER_SAVE] 和 [Relief.PAUSE] 引擎自己做不了，由会话接着做。 */
    fun take(step: Relief): ReliefReply {
        eased(step)
        return ReliefReply.TAKEN
    }

    /** 会话换完引擎了；[lighter] 是 false 说明没换成省电档，还是原来那一档。 */
    fun switched(lighter: Boolean) = Unit

    /** 换省电档时旧引擎一直退不干净，变声停在那里、送静音，要停下来重开。 */
    fun stuck() = Unit
}

/** 给诊断报告看的那点数：一次变声一份，中途换了引擎接着往下记。单独放着，报告一直拿着它也不会把引擎留在内存里。 */
class ReliefLog {
    internal class Taken(val step: Relief, val block: Long, val share: Int, val lost: Long, val undone: Boolean = false)

    /** 真模型试跑的结果，一句话；空 = 这次没试。 */
    @Volatile internal var fit = ""
    @Volatile internal var lastShare = -1
    @Volatile internal var taken: List<Taken> = emptyList()
        private set

    /** 答应了却没做成的那些步。换档在另一条线程上，「没做成」可能比记上这一步还早到。 */
    private val failed = HashSet<Relief>()

    @Synchronized internal fun add(one: Taken) {
        taken = taken + if (one.step in failed) one.asUndone() else one
    }

    /** [step] 答应了却没做成（比如省电档没开起来），报告里照实写。 */
    @Synchronized internal fun undone(step: Relief) {
        failed += step
        taken = taken.map { if (it.step == step) it.asUndone() else it }
    }

    private fun Taken.asUndone() = Taken(step, block, share, lost, undone = true)

    fun describe(): String = buildString {
        append(fit.ifEmpty { "没有试跑" })
        append(" · 最近一次看：用时中位占一段的 ").append(if (lastShare < 0) "—" else "$lastShare%")
        val steps = taken
        if (steps.isEmpty()) append(" · 没有退让")
        else append(" · 已退让：").append(
            steps.joinToString("；") {
                String.format(Locale.US, "第 %d 段「%s」（%d%%，刚丢 %d 段%s）", it.block, it.step.label, it.share, it.lost, if (it.undone) "，没做成" else "")
            },
        )
    }
}

/**
 * T-187：一段声音老是算不完时，一步一步让出算力，不再只是丢块。
 *
 * 和 [ThermalGovernor] 分工：那边管「热了先省一点，凉了还回去」；这边管「就是算不完」，让出去的这次变声里不收回，
 * 免得来回切。每 [WINDOW] 段看一次用时的中位数，超过一段的时长就算跟不上；连着两次才让一步，慢得离谱时一次就让。
 * 让完等 [SETTLE] 段再看，刚换的东西要一会儿才见效。最后一步「暂停」最谨慎：别的都让过了、还明显慢才走。
 *
 * T-196：[ask] 是真的去让。对方说现在不行，这一步不算用掉，下一轮还慢就再问；说这次都不行，跳过它看下一步。
 *
 * [onBlock] 只由合成线程调用，跟得上时零分配；经过写在 [log] 里。
 */
internal class OverloadRelief(
    private val budgetMs: Int,
    private val log: ReliefLog = ReliefLog(),
    private val ask: (Relief) -> ReliefReply = { ReliefReply.TAKEN },
    private val applies: (Relief) -> Boolean,
) {
    private val work = IntArray(WINDOW)
    private val sorted = IntArray(WINDOW)
    private val used = BooleanArray(Relief.entries.size)
    private var seen = 0
    private var settling = 0
    private var behind = 0
    private var lostBefore = 0L
    private var blocks = 0L

    /** 试跑时就已经算不完：第一次看到真的跟不上就让，不等第二次。 */
    fun expectTrouble() {
        behind = 1
    }

    /**
     * 算完一段：[workMs] 是用时，静音没算的给 0；[lost] 是到现在一共丢了几段。让出了一步就返回那一步，平时返回 null。
     * T-189：[waiting] = 刚换音色，快速声码器还在后台准备，先用着更慢的旧模型。这几段慢不算数，也不往后带。
     */
    fun onBlock(workMs: Long, lost: Long, waiting: Boolean = false): Relief? {
        if (workMs <= 0L || used[Relief.PAUSE.ordinal]) return null
        blocks++
        if (waiting) {
            seen = 0
            lostBefore = lost
            return null
        }
        if (settling > 0) {
            settling--
            lostBefore = lost
            return null
        }
        work[seen++] = min(workMs, MAX_WORK_MS).toInt()
        if (seen < WINDOW) return null
        seen = 0
        System.arraycopy(work, 0, sorted, 0, WINDOW)
        java.util.Arrays.sort(sorted)
        val share = sorted[WINDOW / 2] * 100 / budgetMs
        val lostNow = lost - lostBefore
        lostBefore = lost
        log.lastShare = share
        if (share <= 100 && !(lostNow >= FEW_LOST && share >= NEARLY)) {
            behind = 0
            return null
        }
        behind++
        if (share < FAR_BEHIND && behind < 2) return null
        val next = next() ?: return null
        if (next == Relief.PAUSE && (share < PAUSE_SHARE || behind < PAUSE_WINDOWS)) return null
        val reply = ask(next)
        if (reply == ReliefReply.LATER) return null
        used[next.ordinal] = true
        if (reply == ReliefReply.NEVER) return null
        settling = SETTLE
        behind = 0
        log.add(ReliefLog.Taken(next, blocks, share, lostNow))
        return next
    }

    private fun next(): Relief? {
        for (step in Relief.entries) if (!used[step.ordinal] && applies(step)) return step
        return null
    }

    companion object {
        const val WINDOW = 8
        const val SETTLE = 6
        private const val MAX_WORK_MS = 60_000L
        /** 都是占一段时长的百分比。 */
        const val FAR_BEHIND = 150
        private const val NEARLY = 90
        private const val FEW_LOST = 2
        /** 只慢一点点时偶尔断一下，也比整个停掉强。 */
        const val PAUSE_SHARE = 115
        const val PAUSE_WINDOWS = 3
    }
}
