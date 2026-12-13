/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity
import com.rvc.app.ui.design.WhaleGlassCard
import com.rvc.app.ui.design.WhaleSectionHeader
import com.rvc.app.ui.design.WhaleTokens
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

/**
 * Pure Apache-2.0 All-Chip Voice Plaza section embedded in the unified Model/Voice screen.
 * Displays license, total size, sample rate, refF0Hz, and 1-tap download & direct import.
 * Strictly never preloads large FLAC drySample URLs.
 */
@Composable
internal fun GlassVoicePlazaSection(
    roles: List<RoleInfo>,
    currentRoleId: String?,
    onUseRole: (String) -> Unit,
    onRoleInstalled: (String) -> Unit,
    onStatus: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val plaza by VoicePlazaController.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        VoicePlazaController.loadCatalog(ctx, forceRemote = false)
    }

    val installedByName = roles.associateBy { it.name.trim().lowercase() }
    val installedById = roles.associateBy { it.modelId.lowercase() }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WhaleSectionHeader(
            title = "免费开源音色广场（全芯片通用）",
            subtitle = "纯 Apache-2.0 合法授权 · 骁龙 / 天玑 / 麒麟一键下载即用",
            action = {
                Text(
                    text = if (plaza.loading) "同步中…" else "刷新",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = GlassPalette.Primary,
                    modifier = Modifier
                        .clip(GlassPalette.PillShape)
                        .background(GlassPalette.primarySoft())
                        .clickable(enabled = !plaza.loading, role = Role.Button) {
                            scope.launch { VoicePlazaController.loadCatalog(ctx, forceRemote = true) }
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            },
        )

        plaza.activeImport?.let { active ->
            WhaleGlassCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(14.dp),
                accentBorder = GlassPalette.Primary.copy(alpha = 0.55f),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = active.stage,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = GlassPalette.Ink,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${active.percent}%",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = GlassPalette.Primary,
                    )
                }
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = active.percent / 100f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        plaza.error?.let { err ->
            Text(
                text = err,
                fontSize = 12.sp,
                color = GlassPalette.Warn,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        val rows = plaza.voices.chunked(2)
        rows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                pair.forEach { entry ->
                    val matchedRole = installedById[entry.id.lowercase()]
                        ?: installedByName[entry.name.trim().lowercase()]
                    val isCurrent = matchedRole != null && matchedRole.modelId == currentRoleId
                    val isBusyThis = plaza.activeImport?.voiceId == entry.id
                    val anyBusy = plaza.activeImport != null
                    val totalSize = VoicePlazaController.formatMb(entry.pth.size + (entry.index?.size ?: 0L))

                    WhaleGlassCard(
                        modifier = Modifier.weight(1f),
                        cornerRadius = WhaleTokens.CornerRadius.md.dp,
                        contentPadding = PaddingValues(12.dp),
                        accentBorder = if (isCurrent) GlassPalette.Primary.copy(alpha = 0.65f) else null,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = entry.name,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = GlassPalette.Ink,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = entry.license,
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = GlassPalette.Ok,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(GlassPalette.okSoft())
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = "${entry.sampleRate / 1000} kHz · $totalSize" +
                                    (entry.refF0Hz?.let { " · ${it.toInt()} Hz" } ?: ""),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = GlassPalette.Ink2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val btnShape = ContinuousRoundedRectangle(12.dp, continuity = G2Continuity())
                            val btnLabel = when {
                                isCurrent -> "使用中"
                                matchedRole != null -> "已安装 · 使用"
                                isBusyThis -> "下载中 ${plaza.activeImport?.percent ?: 0}%"
                                else -> "一键下载"
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(btnShape)
                                    .background(
                                        when {
                                            isCurrent -> GlassPalette.okSoft()
                                            matchedRole != null -> GlassPalette.primarySoft()
                                            anyBusy -> GlassPalette.wellBackground()
                                            else -> GlassPalette.Primary
                                        },
                                    )
                                    .border(
                                        0.8.dp,
                                        when {
                                            isCurrent -> GlassPalette.okRim()
                                            matchedRole != null -> GlassPalette.primaryRim()
                                            else -> GlassPalette.Line
                                        },
                                        btnShape,
                                    )
                                    .clickable(
                                        enabled = !anyBusy || matchedRole != null,
                                        role = Role.Button,
                                    ) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        if (matchedRole != null) {
                                            onUseRole(matchedRole.modelId)
                                        } else if (!anyBusy) {
                                            scope.launch {
                                                val id = VoicePlazaController.installVoice(ctx, entry, onStatus)
                                                if (id != null) onRoleInstalled(id)
                                            }
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = btnLabel,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        isCurrent -> GlassPalette.Ok
                                        matchedRole != null -> GlassPalette.Primary
                                        anyBusy -> GlassPalette.Ink3
                                        else -> androidx.compose.ui.graphics.Color.White
                                    },
                                )
                            }
                        }
                    }
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}
