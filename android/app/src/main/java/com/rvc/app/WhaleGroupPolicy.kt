/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleTokens

/**
 * iOS 风格分组列表的尺寸与层级规则（纯 JVM，可单测；去 AI 味 G1）。
 *
 * - 一组只有一层底面；行与行之间只用缩进的发丝线，不再卡片套卡片、灰框套灰框。
 * - 浅色主题不描边，只靠底色与页面底色分层；深色主题留极弱描边。
 * - 字重只分两档：组标题 / 页面焦点 700，行标题与值 400；值文字用正文黑（Ink），不再一律灰。
 * - 说明文字只放在组底 footer，行内副标题只写会变化的状态或后果。
 */
object WhaleGroupPolicy {
    /** 一行最矮多高：单行字 44dp，带一行说明约 56dp。整行都能点，横向是满的；和 [WhaleDialogPolicy.TIGHT_GAP_DP] 那几处同一条底线。 */
    const val ROW_MIN_HEIGHT_DP = 44f
    const val ROW_PADDING_H_DP = WhaleTokens.Spacing.lg
    const val ROW_PADDING_V_DP = WhaleTokens.Spacing.md
    /** 发丝线左缩进与行内边距对齐。 */
    const val DIVIDER_INSET_DP = ROW_PADDING_H_DP
    const val DIVIDER_THICKNESS_DP = 0.6f
    const val GROUP_SPACING_DP = 8f

    const val WEIGHT_STRONG = 700
    const val WEIGHT_REGULAR = 400

    /** 容器嵌套上限：分组底面之内不得再出现卡片 / 灰框 / 分组。 */
    const val MAX_CONTAINER_DEPTH = 1

    /** 浅色只靠底色分层；深色留极弱描边。 */
    fun drawsRim(lightTheme: Boolean): Boolean = !lightTheme
}
