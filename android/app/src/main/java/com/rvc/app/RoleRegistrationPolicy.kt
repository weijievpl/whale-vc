/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.FastPatch
import com.rvc.app.pthimport.PthImportErrors

/**
 * 复审 #9：导入 / 下载注册遇到同名角色时怎么办（纯 JVM）。
 *
 * - 没有同名的有效角色 → [Outcome.CREATED]；
 * - 已有同名有效角色，且本次每个生成器的 SHA-256 都与已装角色的清单和实际文件一致 → [Outcome.REUSED_SAME]
 *   （同一份权重重复安装，直接复用，不重复占空间）；
 * - 已有同名角色，但权重不同、是旧格式、或者缺文件（官方与个人同名、两个来源同名）→ [Outcome.RENAMED_CONFLICT]：
 *   另起 `名字_2`、`名字_3`… 新目录注册，**绝不复用、绝不改写已有角色**。
 * - T-196：那个名字的文件夹在，里面的记录却丢了、坏了、写着别的 ID → 同样 [Outcome.RENAMED_CONFLICT]，
 *   [Registration.damaged] 为真。模型和封面可能还救得回来，一个字节都不动。
 *
 * 目录归属 / 参考音高 / 标签等元数据只在新建，或「同一份权重 + 已有归属正是这个目录条目」时写（[mayWriteCatalogMetadata]）。
 */
object RoleRegistrationPolicy {
    enum class Outcome { CREATED, REUSED_SAME, RENAMED_CONFLICT }

    /** [patch]：复用已有音色时，顺手给它补快速声码器的结果；没有这回事就是 null。 */
    data class Registration(val id: String, val outcome: Outcome, val damaged: Boolean = false, val patch: FastPatch? = null)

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

    /** 装完给用户看的话。[wanted] 是本来要用的 ID：被占了就说清新的叫什么、原来的还在。 */
    fun installedNotice(name: String, wanted: String, done: Registration, usedExisting: Boolean): String {
        // 重装同一个目录里的音色，也是在原来那个上面补：补没补上照样要说，不能只说一句装好了。
        val patched = when (done.patch?.outcome) {
            FastPatch.Outcome.ADDED -> "；这次给它补上了快速声码器，别的都没动"
            FastPatch.Outcome.FAILED -> "；快速声码器没补上：${PlainWords.reason(done.patch?.reason)}"
            else -> ""
        }
        return when {
            usedExisting || patched.isNotEmpty() -> "手机里已经有这个音色了：${done.id}$patched"
            done.damaged -> "已安装「$name」，另存为「${done.id}」；${damagedKept(wanted)}"
            done.outcome == Outcome.RENAMED_CONFLICT -> "已安装「$name」，另存为「${done.id}」；你原来的「$wanted」没动"
            else -> "已安装「$name」，可以开始变声了"
        }
    }

    /** 同名的文件夹坏了、这次另存了一份时说的话。 */
    fun damagedKept(wanted: String): String = "原来那个「$wanted」的文件坏了，先原样留着"

    /** T-196：同名的音色好好的，只给它补快速声码器，结果怎么说。没补上的抛出去，按没导入成功报。 */
    fun patchNotice(name: String, patch: FastPatch?): String = when (patch?.outcome) {
        FastPatch.Outcome.ADDED -> "你已经有「$name」了，这次只给它补上了快速声码器；封面、名字和索引都没动"
        FastPatch.Outcome.ALREADY -> "你已经有「$name」了，快速声码器也已经有了，什么都没动"
        FastPatch.Outcome.OTHER_VOICE -> error(PthImportErrors.ERR_VOICE_EXISTS)
        else -> error(PthImportErrors.patchFailed(patch?.reason))
    }

    /** 是否可以写目录归属 / 参考音高 / 标签 / 预设这些元数据。 */
    fun mayWriteCatalogMetadata(outcome: Outcome, existingLinkMatchesEntry: Boolean): Boolean =
        outcome != Outcome.REUSED_SAME || existingLinkMatchesEntry
}
