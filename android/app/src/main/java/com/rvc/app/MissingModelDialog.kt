/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.ui.design.WhaleStatusTag
import com.rvc.app.ui.design.WhaleTone
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

/** 开始变声前必须有的基础模型：缺哪几个、在弹窗里怎么说（纯 JVM，可单测）。 */
internal object MissingModels {
    /** 识别内容的 HuBERT 人人要有；识别音高的几个里只要有一个能用的，一个都没有时才要首选的那个。 */
    fun required(status: RvcViewModel.BaseModelStatus): List<NativeBaseModels.Kind> = listOf(NativeBaseModels.Kind.HUBERT, status.pitch.needed.kind)

    /** 不必有的：其余的音高模型，和分辨有没有人说话的。 */
    fun optional(status: RvcViewModel.BaseModelStatus): List<NativeBaseModels.Kind> = NativeBaseModels.Kind.entries - required(status).toSet()

    fun ready(status: RvcViewModel.BaseModelStatus, kind: NativeBaseModels.Kind): Boolean = when (kind) {
        NativeBaseModels.Kind.HUBERT -> status.hubertReady
        NativeBaseModels.Kind.RMVPE -> F0Core.RMVPE in status.pitchReady
        NativeBaseModels.Kind.FCPE -> F0Core.FCPE in status.pitchReady
        NativeBaseModels.Kind.ASTRAF0 -> F0Core.ASTRA in status.pitchReady
        NativeBaseModels.Kind.SILERO_VAD -> status.vadReady
        NativeBaseModels.Kind.OWNER_VOICE -> status.ownerReady
        NativeBaseModels.Kind.STREAM_EAR -> status.earReady
    }

    /** 手机里这份是自己导入的，不是官方的。只有流式耳朵能这样。 */
    private fun own(status: RvcViewModel.BaseModelStatus, kind: NativeBaseModels.Kind): Boolean = kind == NativeBaseModels.Kind.STREAM_EAR && status.earReady && status.earOwn

    /** 设置里那一行的小牌子。 */
    fun tag(status: RvcViewModel.BaseModelStatus, kind: NativeBaseModels.Kind): String = when {
        !ready(status, kind) -> "待获取"
        own(status, kind) -> "自己导入"
        else -> "已就绪"
    }

    /** 下载按钮上写什么；null = 已经是官方那份，不用再下。 */
    fun offer(status: RvcViewModel.BaseModelStatus, kind: NativeBaseModels.Kind): String? = when {
        !ready(status, kind) -> "下载"
        own(status, kind) -> "换成官方"
        else -> null
    }

    fun missing(status: RvcViewModel.BaseModelStatus): List<NativeBaseModels.Kind> =
        required(status).filterNot { ready(status, it) }

    fun title(missing: Int): String = if (missing == 0) "必备文件齐了" else "还缺 $missing 个必备文件"

    fun message(missing: List<NativeBaseModels.Kind>): String =
        if (missing.isEmpty()) "现在可以开始变声了。"
        else "变声要先有下面标红的文件，共约 ${megabytes(missing)} MB。补一次就好，以后一直能用。"

    /** 不只靠颜色：缺的那个在说明里也写着「缺少」。 */
    fun note(kind: NativeBaseModels.Kind, ready: Boolean): String =
        if (ready) use(kind) else "缺少 · ${use(kind)} · ${megabytes(listOf(kind))} MB"

    /** 它是干什么的；设置页的资源行也用这一句。 */
    fun use(kind: NativeBaseModels.Kind): String = when (kind) {
        NativeBaseModels.Kind.HUBERT -> "识别说话内容"
        NativeBaseModels.Kind.RMVPE -> "识别音高"
        NativeBaseModels.Kind.FCPE -> "识别音高的另一种算法"
        NativeBaseModels.Kind.ASTRAF0 -> "识别音高的新算法，还在试用"
        NativeBaseModels.Kind.SILERO_VAD -> "分辨有没有人在说话"
        NativeBaseModels.Kind.OWNER_VOICE -> "分辨是不是你在说话，防串麦用"
        NativeBaseModels.Kind.STREAM_EAR -> "识别说话内容的新模型，还在试验"
    }

    fun megabytes(kinds: List<NativeBaseModels.Kind>): Long = kinds.sumOf { it.size }.let { (it + MB - 1) / MB }

    private const val MB = 1024L * 1024L
}

/**
 * T-130：点了开始却缺基础模型时的全局弹窗。首页、音色库、磁贴、灵动岛都可能触发，所以挂在外壳上，不属于某一页。
 * 缺哪个文件就把哪个文件名标红加粗；可以一键下载，也可以逐个从手机里选。补齐后就地就能开始。
 */
@Composable
internal fun MissingModelDialog(vm: RvcViewModel) {
    val asked by vm.missingModelPrompt.collectAsStateWithLifecycle()
    var importing by rememberSaveable { mutableStateOf(NativeBaseModels.Kind.HUBERT) }
    // 登记放在弹窗外面：选文件时本页会被重建，回来时仍要接得住结果。
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importBaseModel(uri, importing)
    }
    if (!asked) return
    val status by vm.baseModelStatus.collectAsStateWithLifecycle()
    val busy by vm.downloading.collectAsStateWithLifecycle()
    val missing = MissingModels.missing(status)
    WhaleDialog(
        title = MissingModels.title(missing.size),
        onDismissRequest = vm::dismissMissingModelPrompt,
        message = MissingModels.message(missing),
        primary = if (missing.isEmpty()) {
            WhaleDialogAction("开始变声") {
                vm.dismissMissingModelPrompt()
                vm.setHalActive(true)
            }
        } else {
            WhaleDialogAction(if (busy) "处理中" else "一键下载", enabled = !busy) { vm.downloadAllRequiredBaseModels() }
        },
        // 下载在后台继续，关掉弹窗不会中断。
        secondary = WhaleDialogAction(if (busy) "后台继续" else "关闭") { vm.dismissMissingModelPrompt() },
    ) {
        for (kind in MissingModels.required(status)) {
            MissingModelRow(kind, ready = kind !in missing, busy = busy) {
                importing = kind
                picker.launch(arrayOf("*/*"))
            }
        }
        MissingModelProgress(vm, busy = busy, done = missing.isEmpty())
    }
}

@Composable
private fun MissingModelRow(kind: NativeBaseModels.Kind, ready: Boolean, busy: Boolean, onImport: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                kind.targetName,
                fontSize = WhaleType.Body,
                color = if (ready) GlassPalette.Ink else GlassPalette.DangerInk,
                fontWeight = FontWeight(if (ready) WhaleGroupPolicy.WEIGHT_REGULAR else 700),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(MissingModels.note(kind, ready), fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (ready) {
            WhaleStatusTag("已就绪", WhaleTone.OK)
        } else {
            WhaleButton(
                "导入",
                onClick = onImport,
                tier = WhaleButtonTier.SMALL,
                style = WhaleButtonStyle.TONAL,
                enabled = !busy,
                onClickLabel = "从手机里选 ${kind.targetName}",
            )
        }
    }
}

/** 进度单独一块：百分比在走时只重组这里。空闲时换成上一次的结果，失败写成红字。 */
@Composable
private fun MissingModelProgress(vm: RvcViewModel, busy: Boolean, done: Boolean) {
    val percent by vm.downloadProgress.collectAsStateWithLifecycle()
    val step by vm.downloadState.collectAsStateWithLifecycle()
    val result by vm.importResult.collectAsStateWithLifecycle()
    if (busy) {
        LinearProgressIndicator(progress = percent / 100f, modifier = Modifier.fillMaxWidth())
        Text(step ?: "正在处理…", fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    val words = result?.takeIf { it.isNotBlank() && !done } ?: return
    val failed = NoticePolicy.classify(words) == NoticeTone.ERROR
    Text(words, fontSize = WhaleType.Caption, color = if (failed) GlassPalette.DangerInk else GlassPalette.Ink2)
}
