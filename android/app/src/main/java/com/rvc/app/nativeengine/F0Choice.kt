/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import android.content.SharedPreferences
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 识别音高的三种模型。编号（[id]）进了引擎配置、试跑记录和诊断，只能往后加，不能改。 */
enum class F0Core(val key: String, val label: String, val kind: NativeBaseModels.Kind) {
    RMVPE("rmvpe", "RMVPE", NativeBaseModels.Kind.RMVPE),
    FCPE("fcpe", "FCPE", NativeBaseModels.Kind.FCPE),
    ASTRA("astraf0", "AstraF0", NativeBaseModels.Kind.ASTRAF0);

    val id: Int get() = ordinal

    companion object {
        fun of(id: Int): F0Core = entries[id]
        fun named(key: String?): F0Core? = entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
    }
}

/**
 * 这一次用哪个音高模型，算一次，界面、缺文件的提示、预热、试衣间、转换文件、校准和引擎都用这一份。
 * [requested] 是用户点名要的，null = 自动；[order] 是按什么顺序找，[candidates] 是其中手机里真有、这次也没坏的。
 */
data class F0Plan(val requested: F0Core?, val order: List<F0Core>, val candidates: List<F0Core>, val reason: String) {
    /** 真正会用的那个；一个能用的都没有就是 null。 */
    val effective: F0Core? get() = candidates.firstOrNull()

    /** 该摆在「必备」里的那个：有能用的就是它，一个都没有就是最该补的那个。 */
    val needed: F0Core get() = effective ?: order.first()

    /** 变声中途换引擎时交给下一台：接着用 [now]，已经坏了的不带过去。 */
    fun carriedOn(now: F0Core, failed: Set<F0Core>): F0Plan {
        val left = (listOf(now) + order).distinct().filter { it !in failed }.ifEmpty { listOf(now) }
        return copy(order = left, candidates = left)
    }

    /** 用户点名要的没用上，得说一声；自动换来换去的不打扰。 */
    val notice: String? get() = reason.takeIf { requested != null && effective != null && effective != requested }

    /** 声音通了以后说的那句，按真正在用的 [inUse] 说：启动时可能又往下换过，不能还说计划里的那个。 */
    fun noticeFor(inUse: F0Core?): String? {
        val asked = requested ?: return null
        if (inUse == null || inUse == asked) return null
        if (inUse == effective) return reason
        return F0Choice.switched(inUse, if (effective == asked) "${asked.label} 用不了" else reason.substringAfter(" · "))
    }
}

/**
 * 音高算法的唯一路由。用户点了名就先用点名的，没有它再用手机里有的；没选过的按手机给默认：只有一两个大核的手机先用 FCPE，其余先用 RMVPE。
 *
 * T-187：HuBERT 和生成器已经要各占一个大核，两个大核的手机再每段多算一份 RMVPE，排不开；
 * 而且 FCPE 只有 15 MB，RMVPE 要 95 MB。
 * T-218：手机里只要有一个能用的就能开始，不再为了首选的那个拦着不让用。AstraF0 还没在真机上过线，
 * 「自动」默认不碰它，由 [KEY_ASTRA_FIRST] 这个开发者开关放行；点名要用则随时可以。
 */
internal object F0Choice {
    const val KEY = "f0_backend"
    /** 设置里「自动」那一项。不落盘：选了它就是把 [KEY] 删掉。 */
    const val AUTO = "auto"
    /** 「自动」要不要先用 AstraF0；默认关。 */
    const val KEY_ASTRA_FIRST = "f0_auto_astra"
    private const val FEW_BIG_CORES = 2

    /** 按大核数定的老规矩。[bigCores] 是 0（没读出来）时不猜，先用 RMVPE。 */
    fun default(bigCores: Int): F0Core = if (bigCores in 1..FEW_BIG_CORES) F0Core.FCPE else F0Core.RMVPE

    fun order(requested: F0Core?, bigCores: Int = 0, astraFirst: Boolean = false): List<F0Core> = when (requested) {
        F0Core.ASTRA -> listOf(F0Core.ASTRA, F0Core.FCPE, F0Core.RMVPE)
        F0Core.FCPE -> listOf(F0Core.FCPE, F0Core.RMVPE, F0Core.ASTRA)
        F0Core.RMVPE -> listOf(F0Core.RMVPE, F0Core.FCPE, F0Core.ASTRA)
        null -> {
            val old = listOf(F0Core.RMVPE, F0Core.FCPE).sortedBy { it != default(bigCores) }
            if (astraFirst) listOf(F0Core.ASTRA) + old else old
        }
    }

    /** [ready] 是手机里核对过、能用的；[failed] 是这次已经打不开或算不出来的，不再试。 */
    fun plan(
        requested: F0Core?, bigCores: Int, ready: Set<F0Core>, astraFirst: Boolean = false, failed: Set<F0Core> = emptySet(),
    ): F0Plan {
        val order = order(requested, bigCores, astraFirst)
        val candidates = order.filter { it in ready && it !in failed }
        val first = order.first()
        val used = candidates.firstOrNull()
        val why = if (first in failed) "${first.label} 打不开" else "${first.label} 未安装"
        val reason = when (used) {
            first -> ""
            null -> why
            else -> switched(used, why)
        }
        return F0Plan(requested, order, candidates, reason)
    }

    fun switched(used: F0Core, why: String): String = "本次使用 ${used.label} · $why"

    /** 引擎手上的顺序：先是 [first]，它不行再照 [plan] 往下找；没有 plan（测试、旧调用）就当是点名要它。 */
    fun chain(first: F0Core, plan: F0Plan?): List<F0Core> = (listOf(first) + (plan?.order ?: order(first))).distinct()

    /** 这部手机有几个大核；开机以后不会变，只读一次。 */
    val bigCores: Int by lazy { CpuTopology.bigCoreIds(CpuTopology.readOnlineCores()).size }

    fun requested(prefs: SharedPreferences): F0Core? = F0Core.named(prefs.getString(KEY, null))

    fun onHand(filesDir: File, store: NativeModelStore = NativeModelStore()): Set<F0Core> =
        F0Core.entries.filterTo(LinkedHashSet()) { store.resolve(it, filesDir) != null }

    fun plan(prefs: SharedPreferences, ready: Set<F0Core>): F0Plan =
        plan(requested(prefs), bigCores, ready, prefs.getBoolean(KEY_ASTRA_FIRST, false))

    /** 要翻文件，别在主线程上调。 */
    fun plan(prefs: SharedPreferences, filesDir: File, store: NativeModelStore = NativeModelStore()): F0Plan =
        plan(prefs, onHand(filesDir, store))
}

/**
 * 一次变声里几个音高模型谁还能用，按 [order] 往下找。打不开、算不出来的记下来，这次不再碰；重新开始变声会重新试。
 * 不管在哪条线程上记都行。
 */
internal class PitchLadder(val order: List<F0Core>) {
    private val failed = ConcurrentHashMap.newKeySet<F0Core>()
    @Volatile private var lastWhy: Throwable? = null
    val broken: Set<F0Core> get() = failed

    fun broke(core: F0Core, why: Throwable? = null) {
        if (why != null) lastWhy = why
        failed += core
    }

    /** [skipped]：排在它前面、这一回没打开的第一个。 */
    class Opened<S>(val value: S, val skipped: F0Core?)

    /** [among] 里第一个手机里有（[find]）、又开得起来（[load]）的。一个都没有就抛 [none]，带上最后一次坏掉的原因；从来没坏过、只是没装，原因是 null。 */
    fun <S : Any> open(among: List<F0Core> = order, find: (F0Core) -> File?, none: (Throwable?) -> Throwable, load: (F0Core, File) -> S): Opened<S> {
        var skipped: F0Core? = null
        for (core in among) {
            if (core in failed) continue
            val file = find(core) ?: continue
            try {
                return Opened(load(core, file), skipped)
            } catch (t: Throwable) {
                broke(core, t)
                skipped = skipped ?: core
            }
        }
        throw none(lastWhy)
    }

    /** 跟不上时值得试的：比 [than] 小的才可能更省力。[sizeOf] 是 null 说明手机里没有。 */
    fun lighter(than: F0Core, sizeOf: (F0Core) -> Long?): List<F0Core> {
        val now = sizeOf(than) ?: return emptyList()
        return order.filter { it != than && it !in failed && (sizeOf(it) ?: Long.MAX_VALUE) < now }
    }

    companion object {
        /** 编号、文件大小都说明不了快慢：在这部手机上量过，至少快出两成才换。没量过（0）就不换。 */
        fun worthIt(costUs: Float, nowUs: Float): Boolean = nowUs > 0f && costUs <= nowUs * 0.8f
    }
}
