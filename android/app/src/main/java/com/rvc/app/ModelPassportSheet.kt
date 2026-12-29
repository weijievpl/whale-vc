/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.pthimport.ModelPassport
import top.yukonga.miuix.kmp.basic.Text

/** 正在用的音色；换音色、改名、重新导入后跟着变。 */
@Composable
internal fun RvcViewModel.currentVoice(): RoleInfo? {
    val all by roles.collectAsStateWithLifecycle()
    val id by currentRoleId.collectAsStateWithLifecycle()
    return all.firstOrNull { it.modelId == id }
}

/** T-133：模型的体检结果：能不能用、有什么要留意的。从文件里读到的结构参数只在开发者选项展开时列出来，读不到的说没写明。 */
@Composable
internal fun ModelPassportSheet(name: String, passport: ModelPassport, onDismiss: () -> Unit) {
    WhaleSheet(title = "体检结果", subtitle = voiceDisplayName(name), onDismiss = onDismiss, scrollable = true) { PassportDetails(passport) }
}

/** 体检结果的正文；导入成功卡上的「查看详情」展开的也是它。 */
@Composable
internal fun PassportDetails(passport: ModelPassport) {
    val rows = remember(passport) { passport.rows() }
    val caveats = remember(passport) { passport.caveats() }
    val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()
    Text(passport.verdict(), fontSize = WhaleType.Callout, color = GlassPalette.Ink)
    caveats.forEach { Text(it, fontSize = WhaleType.Callout, color = GlassPalette.Ink2) }
    if (developer) WhaleGroup(footer = if (passport.recorded) null else "这个音色没有记下说话人和特征模型，所以不列出来。") {
        rows.forEachIndexed { i, row ->
            WhaleRow(title = row.label, value = row.value, note = row.note, last = i == rows.lastIndex)
        }
    }
}
