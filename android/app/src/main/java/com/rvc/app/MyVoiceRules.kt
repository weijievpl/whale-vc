/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 机架页「我的声音」这一段什么时候露什么、话怎么说（T-224，纯 JVM，可单测）。 */
internal object MyVoiceRules {
    /**
     * 参考音高那一行放在哪：还缺着（或者这个音色根本用不上）就摆在「我的音高」里，一眼看得见「测一下」；
     * 已经有了就收进「更多」。两处永远只有一处有。
     */
    fun referenceUpFront(pitched: Boolean, referenceHz: Float?): Boolean = !pitched || referenceHz == null

    /** 「采用建议」「重新标定」现在点不了的原因；都能点、或者旁边已经写明白了，就是 null。 */
    fun blocked(live: Boolean, chosen: Boolean, recorded: Boolean, pitched: Boolean, referenceHz: Float?): String? = when {
        live -> "正在变声，停止后才能录"
        !recorded -> null
        !chosen -> "先选一个音色，才能算建议"
        pitched && referenceHz == null -> "有了参考音高才能算建议：先测一下，或在下面「更多」里选目标音高、导入参考音"
        else -> null
    }

    /**
     * 选完文件回来，这段参考音写给哪个音色。[asked] 是点「导入」时的那个，[now] 是现在选着的（刚回到应用、列表还没读出来时是 null）。
     * 中途换过音色就谁都不写，返回 null：不能把 A 的参考音记到 B 头上。
     */
    fun importsTo(asked: String?, now: String?): String? = asked?.takeIf { now == null || now == it }
}
