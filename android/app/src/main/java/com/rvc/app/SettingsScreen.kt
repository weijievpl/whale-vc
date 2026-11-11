package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference

/**
 * 设置页（v0.3.4 重写）。
 *
 * 历史包袱：这里的文案长期停留在"App 内试听、不注入、不需要 root"那个阶段，
 * 而功能早就不一样了 —— 注入通道已跑通 6 类录音源，并且强制依赖 root。
 * 过时文案比没有文案更糟，用户会按错误的预期去排查。
 *
 * 现在分两块：
 *   · 当前能力 / 系统要求 —— 纯信息展示。用 InfoRow（无箭头、无点击态），
 *     避免"看着能点、点了没反应"的假交互 —— 这是上一版最让人困惑的地方。
 *   · 可操作项 —— SoC 选择、版本号（5 连击进调试）保留为可点。
 *
 * 不提供 Magisk / HAL / root / 重启 / 任何系统分区写入入口。
 */
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
    onOpenDebug: () -> Unit,
) {
    val soc by vm.soc.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var versionTaps by remember { mutableIntStateOf(0) }
    var showSocDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.refreshHalState() }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(contentPadding),
    ) {
        // 【v0.3.2 重写】原来的两行全部过时：
        //   "不注入微信、QQ、游戏" —— 注入通道已经跑通（L2 闭环验证过）
        //   "不需要 root"          —— 注入必须 root，且现在已经强制要求
        // 换成当前真实能力说明，用户看到才不会误解。
        // 【v0.3.4 修：假交互】这四行以前用 ArrowPreference 包着，右侧有 "›" 箭头、
        // 有按压态，但 onClick 是空的 —— 用户点了没反应，只会觉得这个页面"坏"或"多余"。
        // 它们是纯信息（能力说明/系统要求），改成不可点的展示行，视觉上就不暗示交互了。
        item(key = "cap-title") { SmallTitle(text = "当前能力") }
        item(key = "cap-card") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    InfoRow(
                        "声音链路",
                        "麦克风 → 机架 → RVC(HTP) → 扬声器 + 虚拟声卡注入",
                    )
                    InfoRow(
                        "注入范围",
                        "语音通话 / 语音识别 / 普通麦克风 / 摄像 / 未处理 等 6 类录音源",
                    )
                    InfoRow(
                        "Root 要求",
                        "注入依赖 root（KernelSU / Magisk 均可）；不修改 /system 与 /vendor",
                    )
                    InfoRow(
                        "延迟构成",
                        "块长 0.64s + 步进 0.54s + 推理约 0.22s ≈ 1.3s 端到端",
                        last = true,
                    )
                }
            }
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
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    InfoRow(
                        "模型目录",
                        "把模型放进 /sdcard/models/<名字>/（需含 hutao.onnx）；" +
                            "放一张 avatar.png 会自动成为角色头像",
                        last = true,
                    )
                }
            }
        }

        item(key = "about-title") { SmallTitle(text = "关于") }
        item(key = "glass-ui") {
            // 【v0.4.19a / UI 移植】液态玻璃新 UI 入口（WebView 宿主）。
            // 两套 UI 并存：默认仍是本页（Miuix），新 UI 先给用户预览，稳定后替换。
            ArrowPreference(
                title = "液态玻璃界面（新）",
                summary = "预览版：波形动画 · 液态玻璃质感 · 与引擎实时联动",
                onClick = {
                    ctx.startActivity(
                        android.content.Intent(ctx, RvcGlassActivity::class.java)
                    )
                },
            )
        }
        item(key = "about") {
            ArrowPreference(
                title = "RVC Mobile",
                summary = "版本 ${appVersion(ctx)} · 实时变声 + 虚拟声卡注入",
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

/** 从 PackageManager 读版本号，避免依赖 BuildConfig（本工程未开启 buildConfig）。 */
private fun appVersion(ctx: android.content.Context): String = runCatching {
    val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    pi.versionName ?: "未知"
}.getOrDefault("未知")

/**
 * 纯信息行（v0.3.4）：左标题 + 右说明，**不可点击、无箭头、无按压态**。
 *
 * 存在的理由：设置页原有四行能力说明用 ArrowPreference 包着（带 "›" 箭头），
 * 但 onClick 是空的。用户看到箭头就会去点，点了没反应 —— 这不是"简洁"，
 * 是"假交互"。展示性内容就该长得像展示，不该长得像按钮。
 */
@Composable
private fun InfoRow(title: String, value: String, last: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(text = title, fontSize = 13.sp)
        Text(
            text = value,
            fontSize = 11.sp,
            color = UiPalette.Idle,
            modifier = Modifier.padding(top = 2.dp),
        )
        if (!last) {
            // 0.5dp 细线做行分隔：比留白更清晰地表达"这是一组条目"
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .height(0.5.dp)
                    .background(UiPalette.Divider),
            )
        }
    }
}
