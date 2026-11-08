package com.rvc.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference

/**
 * App 内试听版本的设置页。
 *
 * 不提供 Magisk、HAL、root、重启或任何系统分区写入入口。共享件和角色均只导入
 * 应用私有目录；变声链路只处理本 App 的麦克风与 AudioTrack 播放。
 */
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
    onOpenDebug: () -> Unit,
) {
    val soc by vm.soc.collectAsState()
    var versionTaps by remember { mutableIntStateOf(0) }
    var showSocDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.refreshHalState() }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(contentPadding),
    ) {
        item(key = "preview-title") { SmallTitle(text = "App 内实时试听") }
        item(key = "preview-info") {
            ArrowPreference(
                title = "工作方式",
                summary = "麦克风 → RVC/QNN → 耳机或扬声器；仅在本 App 内生效",
                onClick = {},
            )
        }
        item(key = "preview-limit") {
            ArrowPreference(
                title = "边界说明",
                summary = "不注入微信、QQ、游戏或系统麦克风；不需要 root、Magisk 或重启",
                onClick = {},
            )
        }

        item(key = "device-title") { SmallTitle(text = "设备与模型") }
        item(key = "soc") {
            ArrowPreference(
                title = "本机 SoC",
                summary = soc ?: "未知（可手动选择）",
                onClick = { showSocDialog = true },
            )
        }
        item(key = "model-help") {
            ArrowPreference(
                title = "共享件与角色包",
                summary = "请在「模型包」导入与本机 SoC 匹配的共享件，并选择角色",
                onClick = {},
            )
        }

        item(key = "about-title") { SmallTitle(text = "关于") }
        item(key = "about") {
            ArrowPreference(
                title = "RVC Mobile",
                summary = "版本 0.1.1a · App 内试听版",
                onClick = {
                    versionTaps++
                    if (versionTaps >= 5) {
                        versionTaps = 0
                        onOpenDebug()
                    }
                },
            )
        }
    }

    if (showSocDialog) {
        val socOptions = listOf("sm8475", "sm8450", "sm8550", "sm8650", "sm8750", "sm8850")
        OverlayDialog(
            show = showSocDialog,
            title = "选择本机 SoC",
            summary = "手动选择后优先于自动探测；QNN 产物与架构绑定，选错会导致模型无法加载。",
            onDismissRequest = { showSocDialog = false },
        ) {
            TextButton(
                text = "自动检测（推荐）",
                onClick = {
                    vm.setSocOverride(null)
                    showSocDialog = false
                },
                modifier = Modifier,
            )
            socOptions.forEach { option ->
                TextButton(
                    text = option + if (option == soc) "（当前）" else "",
                    onClick = {
                        vm.setSocOverride(option)
                        showSocDialog = false
                    },
                    modifier = Modifier,
                )
            }
        }
    }
}
