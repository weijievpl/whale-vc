/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 复审 #9：导入 / 下载注册遇到同名角色时怎么办（纯 JVM）。
 *
 * - 目标目录不存在 → [Outcome.CREATED]；
 * - 已有同名有效角色，且本次每个生成器的 SHA-256 都与已装角色 manifest 记录一致 → [Outcome.REUSED_SAME]
 *   （同一份权重重复安装，直接复用，不重复占空间）；
 * - 已有同名角色但权重不同（官方与个人同名、两个来源同名）→ [Outcome.RENAMED_CONFLICT]：
 *   另起 `名字_2`、`名字_3`… 新目录注册，**绝不复用、绝不改写已有角色**。
 *
 * 目录归属 / 参考音高 / 标签等元数据只在新建，或「同一份权重 + 已有归属正是这个目录条目」时写（[mayWriteCatalogMetadata]）。
 */
object RoleRegistrationPolicy {
    enum class Outcome { CREATED, REUSED_SAME, RENAMED_CONFLICT }

    data class Registration(val id: String, val outcome: Outcome)

    const val MAX_SUFFIX = 99

    /** 本次生成器（文件名 → SHA-256）与已装角色 manifest 记录全部一致才算同一份权重。 */
    fun sameWeights(installed: Map<String, String>, staged: Map<String, String>): Boolean =
        staged.isNotEmpty() && staged.all { (name, sha) -> installed[name]?.equals(sha, ignoreCase = true) == true }

    /** 冲突时的新 ID：`base_2` 起依次试，跳过 [taken] 的；都被占用则报错。 */
    fun uniqueId(base: String, taken: (String) -> Boolean): String {
        for (n in 2..MAX_SUFFIX) {
            val candidate = "${base}_$n"
            if (!taken(candidate)) return candidate
        }
        throw IllegalStateException("同名模型「$base」已有太多副本，请先清理后再导入")
    }

    /** 是否可以写目录归属 / 参考音高 / 标签 / 预设 / 封面这些元数据。 */
    fun mayWriteCatalogMetadata(outcome: Outcome, existingLinkMatchesEntry: Boolean): Boolean =
        outcome != Outcome.REUSED_SAME || existingLinkMatchesEntry
}
