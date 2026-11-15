package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog

/**
 * 虚拟声卡页 —— 采集源 / 注入源 / 生效范围。
 *
 * 对照 MicBoost：它的「设置」页把采集源、注入源做成两个下拉，
 * 但缺「这一步到底做了什么」的解释，新手看不懂为什么要选。
 * 这里每一段都带一句人话说明 + 当前可用性，选错时给出原因。
 *
 * 注入机制（已真机验证）：
 *   CAPTURE_PRESET 规则 = 「哪一类 AudioRecord 能收到注入」，
 *   必须和目标 App 实际使用的录音源严格一致，所以要按「目标 App 类型」来选，
 *   而不是按硬件设备选。
 */
@Composable
fun VirtualMicScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val captureName by vm.captureSourceName.collectAsStateWithLifecycle()
    val injectName by vm.injectSourceName.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    // 【P1-E】按需注入：当前是否启用 + 此刻正在为谁注入
    val injectAuto by vm.injectAuto.collectAsStateWithLifecycle()
    val liveTargets by vm.injectTargetsLive.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    // 变声总开关状态（注入是否"有音源"取决于它）
    val voiceOn by vm.halActive.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf<VirtualMic.Snapshot?>(null) }
    var showCapture by remember { mutableStateOf(false) }
    var showTargets by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 【v0.3.4】probeVirtualMic 改成了 suspend（内部 su + dumpsys，几百毫秒），
    // 回调里的调用必须以协程触发，否则会阻塞主线程。
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        vm.refreshGuard()
        snapshot = vm.probeVirtualMic()
    }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        // ---------- 采集源 ----------
        item(key = "cap-title") { SmallTitle(text = "采集源") }
        // 【v0.3.4 精简】原来"声音从哪里进来"独立占一张卡（标题+两行说明），
        // 下面紧接一张"当前采集源"选择卡。两张卡讲的是同一件事，
        // 而说明文字只是给新手的解释 —— 没必要占掉半屏。
        // 现在合并：说明作为选择卡的第二行小字，信息一点没少，纵向省约 90dp。
        item(key = "cap-pick") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = { showCapture = true },
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("当前采集源", modifier = Modifier.weight(1f))
                        Text(captureName, fontSize = 12.sp, color = UiPalette.Accent)
                        Text(" ›", fontSize = 16.sp, color = UiPalette.Idle)
                    }
                    Text(
                        "默认用系统麦克风。插了 USB 声卡/蓝牙耳麦时可以固定用哪一个，" +
                            "避免系统在设备间来回切换导致断音。",
                        fontSize = 11.sp,
                        color = UiPalette.Idle,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }

        // ---------- 注入源 ----------
        item(key = "inj-title") { SmallTitle(text = "注入目标") }
        item(key = "inj-pick") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                onClick = { showTargets = true },
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("注入到")
                            Text(
                                injectName,
                                fontSize = 12.sp,
                                color = UiPalette.Accent,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(" ›", fontSize = 16.sp, color = UiPalette.Idle)
                    }
                    // 【v0.3.4 精简】原说明占一张独立卡（两段共 120 字）。
                    // 合并到这里，只保留解释"为什么有多个选项"的那句关键信息，
                    // 把"默认全开、别关"压成一行 —— 结论比原理更重要。
                    Text(
                        "不同应用调用麦克风的方式不同，必须对应上才能被识别，" +
                            "所以有多个选项。已默认全开 6 类，不确定就别关。",
                        fontSize = 11.sp,
                        color = UiPalette.Idle,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }

        // ---------- 注入开关 ----------
        item(key = "inj-switch") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启用注入通道")
                        // 【v0.3.6 修：谎报状态】上一版这里无论变声开没开都写
                        // "已注册 AudioPolicy，目标应用可读到变声后的声音"。
                        // 注入是替换语义 —— 变声没开时目标应用只会收到静音，
                        // 用户按这行字去微信说话，结果对方什么都听不到。
                        Text(
                            text = when {
                                injectOpening -> "正在建立注入通道…（后台进行，界面可继续操作）"
                                injectRunning && voiceOn ->
                                    "已注册，目标应用会收到变声后的声音"
                                injectRunning && !voiceOn ->
                                    "⚠ 变声已停但注入还开着 —— 对方会听到静音，请立即关闭"
                                rootType == "none" -> "需要 root 才能注册注入通道"
                                !voiceOn -> "先开启变声再打开这里（注入是替换式接入，无音源=静音）"
                                else -> "开启后，微信/QQ 等应用会收到变声后的声音"
                            },
                            fontSize = 12.sp,
                            color = when {
                                injectRunning && !voiceOn -> UiPalette.Danger
                                injectRunning && voiceOn -> UiPalette.Ok
                                else -> UiPalette.Idle
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Switch(
                        checked = injectRunning,
                        enabled = !injectOpening,
                        onCheckedChange = { on ->
                            // setInjectRunning 现在是 suspend：它可能先帮你把变声开起来
                            // （注入没音源等于让对方听静音）。所以必须走协程。
                            scope.launch {
                                val r = vm.setInjectRunning(on)
                                if (r != null) notice = r
                                snapshot = vm.probeVirtualMic()
                            }
                        },
                    )
                }
            }
        }

        // ---------- 按需注入 ----------
        // 【v0.4.12a / P1-E】只在目标 App 真正录音时才接管。
        // 依据是 root 侧 dumpsys audio 的 RecordActivityMonitor（实测能读到
        // uid/包名/音频源/是否被静音）。不放这个开关的话，"常驻"与"不打扰别人"
        // 这两个诉求只能二选一；有了它就能同时满足。
        item(key = "inj-auto") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("按需注入")
                        Text(
                            text = when {
                                !injectAuto -> "关闭：注入通道常驻，系统里会一直挂着路由策略"
                                liveTargets.isNotEmpty() ->
                                    "正在注入：" + liveTargets.joinToString("、")
                                !voiceOn -> "开启变声后生效（没有音源时注入也只是静音）"
                                else -> "开启：只在微信/通话等真正录音时接管，" +
                                    "其余时间把麦克风完全还给系统"
                            },
                            fontSize = 12.sp,
                            color = when {
                                !injectAuto -> UiPalette.Idle
                                liveTargets.isNotEmpty() -> UiPalette.Ok
                                else -> UiPalette.Idle
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Switch(
                        checked = injectAuto,
                        onCheckedChange = { vm.setInjectAuto(it) },
                    )
                }
            }
        }

        // ---------- 状态 ----------
        item(key = "st-title") { SmallTitle(text = "通道状态") }
        item(key = "st") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val s = snapshot
                    Line("root 权限", rootType)
                    Line("AudioPolicy", if (s?.policy?.registered == true) "已注册" else "未注册")
                    Line("路由记录", s?.policy?.detail ?: "检测中…")
                    Line("可用采集源", "${s?.captureSources?.size ?: 0} 路")
                    Line("可用注入目标", "${s?.injectTargets?.size ?: 0} 路")
                    if (VirtualMicEngine.lastError != null) {
                        Text(
                            "错误：" + VirtualMicEngine.lastError,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        // ---------- 自检 ----------
        item(key = "test") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("连通性自检", fontWeight = FontWeight.Medium)
                    Text(
                        "往注入通道写入 1 秒测试音，同时用麦克风通路录回来，" +
                            "能听到「嘀」说明整条链路是通的。",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    TextButton(
                        text = "开始自检",
                        modifier = Modifier.padding(top = 8.dp),
                        onClick = {
                            // 【v0.4.1 修 ANR】selfTestInject 现在是 suspend，
                            // 内部走 Dispatchers.IO + 单进程探针（~2.5s）。
                            // 旧代码直接同步调用，6 次 su 串行把主线程堵死 → 闪退。
                            scope.launch {
                                notice = "正在自检…"
                                notice = vm.selfTestInject()
                                snapshot = vm.probeVirtualMic()
                            }
                        },
                    )
                }
            }
        }

        if (notice != null) {
            item(key = "notice") {
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                    Text(notice ?: "", fontSize = 12.sp, modifier = Modifier.padding(16.dp))
                }
            }
        }

        item(key = "hint") {
            Text(
                "注入不修改系统分区，不写入 /system 或 /vendor；" +
                    "注销策略后立即恢复原始麦克风。",
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
        }
    }

    // ---------- 采集源选择 ----------
    if (showCapture) {
        val caps = snapshot?.captureSources ?: emptyList()
        OverlayDialog(
            show = showCapture,
            title = "选择采集源",
            onDismissRequest = { showCapture = false },
        ) {
            caps.forEach { ep ->
                TextButton(
                    text = buildString {
                        append(ep.name)
                        if (ep.name == captureName) append("（当前）")
                        append("\n")
                        append(ep.detail)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        vm.setCaptureSource(ep)
                        showCapture = false
                    },
                )
            }
            if (caps.isEmpty()) {
                Text("未枚举到设备", fontSize = 12.sp, modifier = Modifier.padding(16.dp))
            }
        }
    }

    // ---------- 注入目标选择 ----------
    if (showTargets) {
        OverlayDialog(
            show = showTargets,
            title = "选择注入目标",
            onDismissRequest = { showTargets = false },
        ) {
            VirtualMicEngine.Target.entries.forEach { t ->
                val on = injectTargets.contains(t)
                TextButton(
                    // 【v0.4.14a / P1-F】把冲突面写进标签，让用户点之前就知道代价。
                    // MIC 那一类默认不勾，是因为它同时被微信语音/系统录音机使用，
                    // 覆盖它等于接管这些 App 的麦克风数据源。
                    text = (if (on) "✓ " else "   ") + t.label,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val next = if (on) injectTargets - t else injectTargets + t
                        vm.setInjectTargets(next)
                    },
                )
            }
            TextButton(
                text = "默认组合（不含普通麦克风）",
                modifier = Modifier.fillMaxWidth(),
                onClick = { vm.setInjectTargets(VirtualMicEngine.DEFAULT_TARGETS.toSet()) },
            )
            TextButton(
                text = "全部启用（含普通麦克风，冲突面最大）",
                modifier = Modifier.fillMaxWidth(),
                onClick = { vm.setInjectTargets(VirtualMicEngine.Target.entries.toSet()) },
            )
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp)
    }
}
