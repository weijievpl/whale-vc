package com.rvc.app

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.overlay.OverlayDialog

/**
 * 角色管理弹窗(首页/模型包共用):重命名 + 删除。
 *
 * 【A3】两处收口：
 * - `disk:` 外部磁盘模型**不再展示名称输入框与「保存名称」**（后端已硬拒改名，
 *   旧界面却还允许输入，等于给用户一个必然失败的入口），统一提示去文件管理器操作；
 * - 保存改为**异步**（ViewModel 在 `Dispatchers.IO` 执行 + 原子写回），
 *   加 `saving` 防抖，结果回来才关窗。
 */
@Composable
fun RoleManageDialog(
    role: RoleInfo,
    onDismiss: () -> Unit,
    vm: RvcViewModel = viewModel(),
) {
    var newName by remember { mutableStateOf(role.name) }
    var saving by remember { mutableStateOf(false) }
    val isDiskRole = role.modelId.startsWith("disk:")

    OverlayDialog(
        show = true,
        title = "管理角色",
        summary = "${role.name} (${role.modelId})",
        onDismissRequest = onDismiss,
    ) {
        if (isDiskRole) {
            Text(
                text = "外部磁盘目录模型，请在文件管理器中重命名或删除",
                modifier = Modifier.fillMaxWidth(),
                fontSize = 12.sp,
            )
        } else {
            TextField(
                value = newName,
                onValueChange = { newName = it },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            TextButton(
                text = if (saving) "保存中…" else "保存名称",
                onClick = {
                    if (!saving) {
                        saving = true
                        vm.renameRole(role.modelId, newName) { ok ->
                            saving = false
                            if (ok) onDismiss()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            TextButton(
                text = "删除角色",
                onClick = {
                    vm.deleteRole(role.modelId)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
