/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import kotlin.math.abs
import kotlin.math.round

/**
 * 对方给的参数（纯 JVM）。类型不对、名字不认识的整个不收，什么都不改；只是超出范围的收进来，并在回答里说收到了多少。
 * 写着 null 的当没写。
 */
internal class McpArgs private constructor(private val given: Map<*, *>, private val at: String, private val moved: MutableList<Map<String, Any?>>) {
    constructor(given: Map<*, *>) : this(given, "", ArrayList())

    /** 收进范围、对齐到一格的那几个：给的是多少，用的是多少。 */
    val adjusted: List<Map<String, Any?>> get() = moved

    val empty: Boolean get() = given.values.all { it == null }

    fun only(vararg names: String): McpArgs = apply {
        val odd = given.keys.firstOrNull { it !in names } ?: return@apply
        throw bad("没有「$at$odd」这个参数" + if (names.isEmpty()) "，什么都不用写" else "，能用的是：${names.joinToString("、")}")
    }

    fun flag(name: String): Boolean? = given[name]?.let { it as? Boolean ?: throw bad("「$at$name」要写 true 或 false") }

    fun text(name: String, most: Int): String? = given[name]?.let {
        val said = it as? String ?: throw bad("「$at$name」要写成文字")
        if (said.length > most) throw bad("「$at$name」太长，最多 $most 个字")
        said
    }

    fun word(name: String, allowed: Collection<String>): String? = given[name]?.let { said ->
        (said as? String)?.takeIf { it in allowed } ?: throw bad("「$at$name」只能是：${allowed.joinToString("、")}")
    }

    fun words(name: String, allowed: Collection<String>): List<String>? = given[name]?.let { said ->
        (said as? List<*>)?.takeIf { it.isNotEmpty() && it.size <= allowed.size && it.all { one -> one in allowed } }?.map { it as String }
            ?: throw bad("「$at$name」要写成一列，只能是：${allowed.joinToString("、")}")
    }

    /** 一列文字，不能是空的。 */
    fun texts(name: String, most: Int, many: Int): List<String>? = given[name]?.let {
        val list = (it as? List<*>)?.takeIf { said -> said.isNotEmpty() && said.all { one -> one is String } } ?: throw bad("「$at$name」要写成一列文字")
        if (list.size > many) throw bad("「$at$name」最多 $many 项")
        list.map { one -> (one as String).also { said -> if (said.length > most) throw bad("「$at$name」里有一项太长，最多 $most 个字") } }
    }

    /** 收进 [range]、对齐到 [step]。 */
    fun number(name: String, range: ClosedFloatingPointRange<Float>, step: Float): Float? = figure(name)?.let { asked ->
        val low = range.start.plain()
        val high = range.endInclusive.plain()
        val grid = step.plain()
        val used = (round(asked.coerceIn(low, high) / grid) * grid).coerceIn(low, high).toFloat()
        if (abs(used.plain() - asked) > grid * 1e-3) note(name, asked, used)
        used
    }

    /** 只收进 [range]，不取整：从状态里看到的是多少，交回来还是多少。 */
    fun exact(name: String, range: ClosedFloatingPointRange<Float>): Float? = figure(name)?.let { asked ->
        val kept = asked.coerceIn(range.start.plain(), range.endInclusive.plain())
        kept.toFloat().also { if (kept != asked) note(name, asked, it) }
    }

    private fun figure(name: String): Double? =
        given[name]?.let { (it as? Number)?.toDouble()?.takeIf(Double::isFinite) ?: throw bad("「$at$name」要写一个数") }

    /** 大于 0 的数，多大都行，原样拿。 */
    fun amount(name: String): Double? = figure(name)?.also { if (!(it > 0.0)) throw bad("「$at$name」要大于 0") }

    /** 写的正好是 0。 */
    fun zero(name: String): Boolean = (given[name] as? Number)?.toDouble() == 0.0

    fun whole(name: String, range: IntRange): Int? = number(name, range.first.toFloat()..range.last.toFloat(), 1f)?.toInt()

    /** 整数，原样拿，不收范围：时间、版本号这种。 */
    fun long(name: String): Long? = given[name]?.let { it as? Long ?: throw bad("「$at$name」要写一个整数") }

    fun table(name: String): McpArgs? = given[name]?.let { McpArgs(it as? Map<*, *> ?: throw bad("「$at$name」要写成一组参数"), "$at$name.", moved) }

    fun tables(name: String, most: Int): List<McpArgs>? = given[name]?.let {
        val list = it as? List<*> ?: throw bad("「$at$name」要写成一列")
        if (list.size > most) throw bad("「$at$name」最多 $most 项")
        list.mapIndexed { i, each -> McpArgs(each as? Map<*, *> ?: throw bad("「$at$name」的第 ${i + 1} 项要写成一组参数"), "$at$name[$i].", moved) }
    }

    private fun note(name: String, asked: Number, used: Number) {
        moved += linkedMapOf("field" to "$at$name", "asked" to asked, "used" to used)
    }

    fun bad(why: String) = McpNo(McpNo.ARGUMENT, why)

    private companion object {
        /** 0.01f 直接转成 Double 会带一长串尾巴。 */
        fun Float.plain(): Double = toString().toDouble()
    }
}
