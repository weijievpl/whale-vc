/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 名字里看不见的字（纯 JVM）：换行、控制字符、零宽空格、把字倒过来排的记号、落单的半个字。起名字的地方都认这一份。 */
internal object UnseenText {
    /** 表情里把几个连成一个的连接符，放过。 */
    private const val JOINER = 0x200D

    fun inside(text: String): Boolean = text.codePoints().anyMatch(::unseen)

    /** 一个看得见的字都没有。 */
    fun blank(text: String): Boolean = text.codePoints().allMatch { it == JOINER || unseen(it) || Character.isWhitespace(it) }

    /** 去掉看不见的，留下看得见的。 */
    fun cleaned(text: String): String = buildString { text.codePoints().forEach { if (!unseen(it)) appendCodePoint(it) } }

    private fun unseen(point: Int): Boolean = when (Character.getType(point).toByte()) {
        Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE, Character.PRIVATE_USE -> true
        Character.FORMAT -> point != JOINER
        else -> false
    }
}
