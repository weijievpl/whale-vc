/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.BlendRecipe
import com.rvc.app.pthimport.ModelPassport
import com.rvc.app.pthimport.VoiceBlender
import com.rvc.app.ui.design.WhaleHaptic
import kotlin.math.hypot

/** 调色盘上选好的音色、各占多少、焦点停在哪（纯 JVM）。每动一下都是新的一份。 */
internal data class BlendPicks(val ids: List<String> = emptyList(), val shares: List<Double> = emptyList(), val at: BlendWheel.Spot = BlendWheel.CENTRE) {
    val ready: Boolean get() = ids.size >= BlendRecipe.LEAST
    val full: Boolean get() = ids.size >= BlendRecipe.MOST

    /** 点一下：没选就选上，给它平均的那一份，别的按原来的比例让；选着就去掉。满了不再加。 */
    fun toggle(id: String): BlendPicks = when {
        id in ids -> keep(ids.toSet() - id)
        full -> this
        else -> (ids.size + 1).let { count -> placed(ids + id, shares.map { it * (count - 1) / count } + 1.0 / count) }
    }

    /** 只留 [there] 里有的：删掉的音色不能还占着份额。 */
    fun keep(there: Set<String>): BlendPicks {
        if (there.containsAll(ids)) return this
        val left = ids.indices.filter { ids[it] in there }
        val sum = left.sumOf { shares[it] }
        return placed(left.map { ids[it] }, left.map { shares[it] / sum })
    }

    /** 焦点拖到 (x, y)。快到圆心就停在圆心，大家一样多。 */
    fun drag(x: Float, y: Float): BlendPicks {
        if (ids.isEmpty()) return this
        val spot = if (hypot(x, y) < SNAP) BlendWheel.CENTRE else BlendWheel.inside(x, y)
        return copy(shares = BlendWheel.shares(spot, ids.size), at = spot)
    }

    /** 用滑杆把第 [index] 个定成 [share]，焦点跟过去。 */
    fun set(index: Int, share: Double): BlendPicks {
        if (index !in ids.indices || ids.size < 2) return this
        return placed(ids, BlendWheel.set(shares, index, share))
    }

    private fun placed(ids: List<String>, shares: List<Double>) =
        BlendPicks(ids, shares, if (shares.isEmpty() || shares.max() - shares.min() < 1e-9) BlendWheel.CENTRE else BlendWheel.follow(shares, at))

    companion object {
        private const val SNAP = 0.06f
        private const val CELL = 5

        /** 从 [old] 拖到 [new] 手上该有什么感觉：停进圆心重一点，谁的份额跨过 5% 轻一点。 */
        fun felt(old: BlendPicks, new: BlendPicks): WhaleHaptic? = when {
            new.at == BlendWheel.CENTRE && old.at != BlendWheel.CENTRE -> WhaleHaptic.PICK
            old.shares.size != new.shares.size -> null
            BlendRecipe.percents(old.shares).zip(BlendRecipe.percents(new.shares)).any { (a, b) -> a / CELL != b / CELL } -> WhaleHaptic.TICK
            else -> null
        }

        /** 没起名字时用的：「小鲸 × 御姐」，太长就只写头一个。 */
        fun suggest(from: List<String>): String {
            val names = from.map(UnseenText::cleaned)
            if (names.isEmpty()) return ""
            val all = names.joinToString(" × ")
            return if (long(all) <= VoiceBlender.MOST_NAME) all else " 等 ${names.size} 个".let { tail -> cut(names.first(), VoiceBlender.MOST_NAME - long(tail)).trim() + tail }
        }

        /** 只留前 [most] 个字，不会把一个字切成两半。 */
        fun cut(text: String, most: Int = VoiceBlender.MOST_NAME): String = if (long(text) <= most) text else text.substring(0, text.offsetByCodePoints(0, most))
        private fun long(text: String) = text.codePointCount(0, text.length)
    }
}

/** 调色做到哪一步了，只管用户自己在调色盘上点的那一次。 */
internal data class BlendRun(val running: Boolean = false, /** 没调成的原因。 */ val why: String? = null, val made: Boolean = false)

/** 选音色那一页：调得到一起的放一组，调不到的写清楚为什么（纯 JVM）。 */
internal object BlendShelf {
    /** [reason] 不为空就选不了。 */
    data class Item(val role: RoleInfo, val picked: Boolean, val reason: String?)
    data class Group(val title: String, val items: List<Item>)

    const val OLD = "旧格式，调不了"

    /** 多的那一组在前，看不出格式的放最后。次序不跟着选中变，免得刚点的那一行从手指底下跑掉。 */
    fun groups(roles: List<RoleInfo>, broken: Set<String>, picks: BlendPicks): List<Group> {
        val first = roles.firstOrNull { it.modelId == picks.ids.firstOrNull() }?.passport
        fun item(role: RoleInfo): Item {
            val picked = role.modelId in picks.ids
            val reason = if (picked) null
            else if (role.modelId in broken) "文件不全，用不了"
            else BlendRecipe.mismatch(first, role.passport) ?: "最多选 ${BlendRecipe.MOST} 个".takeIf { picks.full }
            return Item(role, picked, reason)
        }
        return roles.groupBy { title(it.passport) }.map { (title, same) -> Group(title, same.map(::item)) }
            .sortedWith(compareBy({ it.title == OLD }, { -it.items.size }, { it.title }))
    }

    private fun title(passport: ModelPassport?): String =
        if (passport == null) OLD else passport.copy(embedder = null).brief().removePrefix("RVC ")
}
