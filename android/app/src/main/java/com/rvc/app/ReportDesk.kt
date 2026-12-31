/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Text

/** 设置页「诊断」里几颗按钮的现状。 */
internal data class ReportDeskState(
    /** 正在生成，一会儿就好，先不接下一次点按。 */
    val making: Boolean = false,
    /** 正在传。这时照样能保存和复制，网慢不用干等。 */
    val uploading: Boolean = false,
    /** 存到哪里去了，完整写出来。 */
    val savedTo: String? = null,
    val result: ReportResult? = null,
)

internal object ReportFiles {
    private const val FOLDER = "WhaleVC"

    /**
     * 存进手机的下载目录，不用任何权限（Android 10 起的公共下载区）。返回给人看的完整路径，没存成返回 null。
     * 先占好位置、写完再亮出来，写到一半失败不会留下半个文件；同名时系统会自动改名，所以路径以系统最后记下的为准。
     */
    fun save(context: Context, name: String, text: String): String? {
        val resolver = context.contentResolver
        val spot = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: return null
        return try {
            val out = resolver.openOutputStream(spot, "w") ?: throw java.io.IOException("no stream")
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            resolver.update(spot, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val kept = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
            resolver.query(spot, kept, null, null, null)?.use { row ->
                if (row.moveToFirst()) path(row.getString(0), row.getString(1)) else null
            } ?: path("${Environment.DIRECTORY_DOWNLOADS}/$FOLDER", name)
        } catch (e: Exception) {
            RvcDiagnostics.record("save report failed: ${e.javaClass.simpleName}")
            runCatching { resolver.delete(spot, null, null) }
            null
        }
    }

    internal fun path(folder: String?, name: String?): String = "手机存储/${folder.orEmpty().trim('/')}/${name.orEmpty()}"

    fun copy(context: Context, label: String, text: String): Boolean = runCatching {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)

    /** 剪贴板里的字。只在用户点了「粘贴」时叫；不是字的（图片、文件）返回 null。 */
    fun pasted(context: Context): String? = runCatching {
        context.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    }.getOrNull()
}

/** 「保存到下载目录」和「一键复制全文」。 */
@Composable
internal fun ReportKeepRow(vm: RvcViewModel) {
    val desk by vm.reportDesk.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassSmallActionButton(ReportCopy.SAVE, onClick = vm::saveReport, modifier = Modifier.weight(1f))
            GlassSmallActionButton(ReportCopy.COPY, onClick = vm::copyReport, modifier = Modifier.weight(1f))
        }
        desk.savedTo?.let { ReportLine(ReportCopy.saved(it)) }
    }
}

/** 「上传报告给开发者」：先确认，再传；成了给编号，没成说怎么办。 */
@Composable
internal fun ReportUploadBlock(vm: RvcViewModel) {
    val desk by vm.reportDesk.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GlassSmallActionButton(
            if (desk.uploading) ReportCopy.SENDING else ReportCopy.UPLOAD,
            onClick = { if (!desk.making && !desk.uploading) asking = true },
            modifier = Modifier.fillMaxWidth(),
        )
        when (val result = desk.result) {
            is ReportResult.Sent -> Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ReportLine(ReportCopy.sent(result.code), Modifier.weight(1f))
                GlassSmallActionButton(ReportCopy.COPY_CODE, onClick = { vm.copyReportCode(result.code) })
            }
            is ReportResult.Failed -> ReportLine(result.message)
            null -> Unit
        }
    }
    if (asking) {
        WhaleDialog(
            title = ReportCopy.ASK_TITLE,
            onDismissRequest = { asking = false },
            message = ReportCopy.ASK,
            primary = WhaleDialogAction(ReportCopy.CONFIRM, onClick = {
                asking = false
                vm.uploadReport()
            }),
            secondary = WhaleDialogAction("取消", onClick = { asking = false }),
        )
    }
}

@Composable
private fun ReportLine(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
}
