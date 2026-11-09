package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.icon.extended.Info
import top.yukonga.miuix.kmp.icon.extended.Reset

/**
 * 总线首页 —— 把「启动 / 采集源 / 注入源 / 状态」放在同一屏。
 *
 * 设计取向（对照 MicBoost）：
 *  - MicBoost 把「主页（纯状态）」和「增幅（启动按钮）」分成两页，
 *    用户要先看状态再翻页点启动。我们合并成一个「总线」页：
 *    顶部一眼看到链路状态，中部是采集→处理→注入三段式，底部一个总开关。
 *  - 链路面板用三段式箭头可视化，让「声音从哪进、经过什么、到哪去」一眼可读，
 *    这是新手最容易懵的地方。
 */
@Composable
fun BusScreen(
    contentPadding: PaddingValues,
    onGoRack: () -> Unit,
    onGoInject: () -> Unit,
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsState()
    val notice by vm.notice.collectAsState()
    val roles by vm.roles.collectAsState()
    val currentRoleId by vm.currentRoleId.collectAsState()
    val rackEnabled by vm.rackEnabled.collectAsState()
    val latencyMs by vm.latencyMs.collectAsState()
    val engineOnnx by vm.engineOnnx.collectAsState()
    val captureName by vm.captureSourceName.collectAsState()
    val injectName by vm.injectSourceName.collectAsState()
    val injectRunning by vm.injectRunning.collectAsState()
    val injectStats by vm.injectStats.collectAsState()
    val engineStats by vm.engineStats.collectAsState()
    val engineDetail by vm.engineDetail.collectAsState()

    val guard by vm.guard.collectAsState()

    var snapshot by remember { mutableStateOf<VirtualMic.Snapshot?>(null) }

    LaunchedEffect(Unit) {
        vm.refreshGuard()
        snapshot = vm.probeVirtualMic()
        vm.startInjectStats()
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { vm.stopInjectStats() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(contentPadding),
    ) {
        // ================= root 前置状态（红/绿，一眼可见） =================
        // 用户要求：「他在未授权的时候是红色，然后授权的时候是绿色 root 之后」
        // 注入通道完全依赖 root，所以这条必须常驻最顶部，不能藏在设置页里。
        item(key = "root-banner") {
            val rt = guard?.rootType
            val authorized = rt != null && rt != "none" && rt.isNotBlank()
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(top = 8.dp, bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(color = UiPalette.rootColor(rt))
                    Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(
                            text = if (authorized) "Root 已授权" else "Root 未授权",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = UiPalette.rootColor(rt),
                        )
                        Text(
                            text = UiPalette.rootHint(rt),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        text = UiPalette.rootLabel(rt),
                        fontSize = 12.sp,
                        color = UiPalette.rootColor(rt),
                    )
                }
            }
        }

        // ================= 链路总览 =================
        item(key = "chain-title") { SmallTitle(text = "音频总线") }

        item(key = "chain") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    ChainRow(
                        step = "①",
                        title = "采集",
                        value = captureName,
                        active = halActive,
                    )
                    ChainArrow()
                    ChainRow(
                        step = "②",
                        title = "处理",
                        value = buildString {
                            if (rackEnabled) append("机架 · ")
                            append(if (engineOnnx) "RVC · HTP 变声" else "RVC · QNN 变声")
                        },
                        active = halActive,
                    )
                    ChainArrow()
                    ChainRow(
                        step = "③",
                        title = "注入",
                        value = if (injectRunning) injectName else "$injectName（未启用）",
                        active = injectRunning,
                    )
                }
            }
        }

        // ================= 主开关 =================
        item(key = "master") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = { vm.setHalActive(!halActive) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (halActive) "运行中" else "已停止",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (halActive)
                                "麦克风 → 变声 → 耳机/注入，实时进行中"
                            else "点此启动实时变声",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    StatusDot(running = halActive)
                }
            }
        }

        // ================= 状态 =================
        if (notice != null) {
            item(key = "notice") {
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                    Text(text = notice ?: "", modifier = Modifier.padding(16.dp), fontSize = 12.sp)
                }
            }
        }

        item(key = "stat-title") { SmallTitle(text = "运行状态") }

        item(key = "stat-row") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // 【v0.3.2 精简】删掉三处冗余/占位行：
                    //   · root —— 已在顶部常驻横条用红/绿显示，这里再列一次是重复
                    //   · 路由策略 —— 与"注入通道"是同一件事的两种说法
                    //   · 实测延迟未测时显示"未测"，没有信息量 → 只在有数值时出现
                    StatLine("音频引擎", if (halActive) "运行中" else "未运行",
                             if (halActive) UiPalette.Ok else UiPalette.Idle)
                    StatLine("注入通道",
                             if (injectRunning) "已注册" else "未启用",
                             if (injectRunning) UiPalette.Ok else UiPalette.Idle)
                    StatLine("引擎输出", engineStats,
                             if (engineStats.contains("样本/秒") && !engineStats.startsWith("0"))
                                 UiPalette.Ok else UiPalette.Idle)
                    StatLine("注入送达", injectStats,
                             if (injectStats.contains("样本/秒") && !injectStats.startsWith("0"))
                                 UiPalette.Ok else UiPalette.Idle)
                    if (engineDetail != "—") {
                        StatLine("每块耗时", engineDetail, UiPalette.Accent)
                    }
                    latencyMs?.let { StatLine("实测延迟", "$it ms", UiPalette.Accent) }
                }
            }
        }

        // ================= 快捷入口 =================
        item(key = "entry-title") { SmallTitle(text = "快捷设置") }

        item(key = "entry-role") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = { /* 由上层切换 tab 处理 */ },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("当前角色")
                        Text(
                            text = roles.firstOrNull { it.modelId == currentRoleId }?.name
                                ?: if (engineOnnx) "ONNX 角色（内置胡桃）" else "未选择",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text("${roles.size} 个", fontSize = 12.sp)
                }
            }
        }

        item(key = "entry-rack") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = onGoRack,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("效果机架")
                        Text(
                            text = if (rackEnabled)
                                "已开启 · 噪声门 / EQ / 压缩"
                            else "未开启 · 点此调整人声质感",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text(
                        if (rackEnabled) "开" else "关",
                        fontSize = 12.sp,
                        color = UiPalette.onOff(rackEnabled),
                    )
                }
            }
        }

        item(key = "entry-inject") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = onGoInject,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("虚拟声卡")
                        Text(
                            text = "采集源：$captureName · 注入源：$injectName",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text("›", fontSize = 18.sp)
                }
            }
        }

        item(key = "foot") {
            Text(
                text = "变声全程在本机完成，音频不上传云端",
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun ChainRow(step: String, title: String, value: String, active: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = step,
            fontSize = 15.sp,
            modifier = Modifier.width(28.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 14.sp)
            Text(
                text = value,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        StatusDot(running = active, small = true)
    }
}

@Composable
private fun ChainArrow() {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "↓",
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun StatusDot(running: Boolean, small: Boolean = false) {
    StatusDot(color = if (running) UiPalette.Ok else UiPalette.Idle, small = small)
}

@Composable
private fun StatusDot(color: Color, small: Boolean = false) {
    Text(
        text = "●",
        fontSize = if (small) 12.sp else 16.sp,
        color = color,
    )
}

/**
 * 一行「标签 —— 值」。值按状态着色（绿=就绪 / 灰=未启用 / 蓝=信息）。
 * 颜色从上一层的布尔 ok 演进成直接传色，这样"降级/警告"也能表达。
 */
@Composable
private fun StatLine(label: String, value: String, color: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(text = value, fontSize = 13.sp, color = color)
    }
}
