package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.icon.extended.Info
import top.yukonga.miuix.kmp.icon.extended.Reset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.rememberCoroutineScope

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
    onGoVoice: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val latencyMs by vm.latencyMs.collectAsStateWithLifecycle()
    val engineOnnx by vm.engineOnnx.collectAsStateWithLifecycle()
    val captureName by vm.captureSourceName.collectAsStateWithLifecycle()
    val injectName by vm.injectSourceName.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectStats by vm.injectStats.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val engineDetail by vm.engineDetail.collectAsStateWithLifecycle()

    val guard by vm.guard.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf<VirtualMic.Snapshot?>(null) }

    // 【v0.3.8】setInjectRunning 改为 suspend（内部可能要先起变声）
    val scopeBus = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        vm.refreshGuard()
        // probeVirtualMic 现在是 suspend（内部 su + dumpsys，几百毫秒），
        // 放在 LaunchedEffect 里天然在 IO 上跑，不会卡首帧。
        snapshot = vm.probeVirtualMic()
        vm.startInjectStats()
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { vm.stopInjectStats() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(contentPadding),
    ) {
        // ================= 【v0.3.6】静音风险预警（最高优先级） =================
        // 用户报："这个软件直接抢了我的麦克风，导致我其他软件根本发不出语音"
        //
        // 危险组合：注入通道开着，但变声已停 —— 此时目标 App 的录音源被替换成
        // 我们的 AudioTrack，而我们不写数据 = 对方听到纯静音。
        // 这个状态必须置顶、必须红色、必须带行动指引，绝不能藏在某一页里。
        if (injectRunning && !halActive) {
            item(key = "silence-warn") {
                Box(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 8.dp, bottom = 8.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(UiPalette.DangerBg)
                        .clickable { scopeBus.launch { vm.setInjectRunning(false) } }
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("●", fontSize = 16.sp, color = UiPalette.Danger)
                        Column(
                            modifier = Modifier.weight(1f).padding(start = 10.dp),
                        ) {
                            Text(
                                "对方正在听到静音",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = UiPalette.Danger,
                            )
                            Text(
                                "注入通道开着但变声已停。点这里立即恢复原始麦克风。",
                                fontSize = 12.sp,
                                color = UiPalette.Danger.copy(alpha = 0.8f),
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text("›", fontSize = 18.sp, color = UiPalette.Danger)
                    }
                }
            }
        }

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
        // 【v0.3.6 体验重做】原来是一张和别的卡一模一样的卡片，只是文字变成
        // "运行中/已停止"，点下去没有任何反馈 —— 用户根本不知道这是全 App 的主按钮。
        // 现在：
        //   · 整块用状态色铺底（停止=中性、运行=绿），一眼看出当前状态
        //   · 圆点加呼吸动画（只在运行时），暗示"正在工作"
        //   · 按压有缩放反馈（0.97），让"这一下点到了"有体感
        //   · 标题用按钮语义的文字（"启动变声" / "停止变声"），不再只是状态描述
        item(key = "master") {
            val running = halActive
            val bg by animateColorAsState(
                targetValue = if (running) UiPalette.OkBg else UiPalette.IdleBg,
                animationSpec = tween(220),
                label = "masterBg",
            )
            val press = remember { Animatable(1f) }
            val scope2 = rememberCoroutineScope()

            // Miuix Card 不支持自定义底色，所以自己画一张卡：
            // 圆角 + 状态色铺底 + 可按压缩放。这样主按钮在视觉上完全区别于
            // 普通信息卡（那些是白底），一眼就知道"这是要点的东西"。
            Box(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = press.value
                        scaleY = press.value
                    }
                    .clip(RoundedCornerShape(18.dp))
                    .background(bg)
                    .clickable {
                        // 按下反馈：先缩再回弹，比 ripple 更"轻"
                        scope2.launch {
                            press.animateTo(0.97f, tween(70))
                            press.animateTo(1f, tween(120))
                        }
                        vm.setHalActive(!running)
                    }
                    .padding(18.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (running) "停止变声" else "启动变声",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (running) UiPalette.Ok else UiPalette.OnSurface,
                        )
                        Text(
                            text = if (running)
                                "正在实时处理：麦克风 → 变声 → 输出"
                            else "点一下开始（需要麦克风权限）",
                            fontSize = 12.sp,
                            color = UiPalette.Idle,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    BreathingDot(running = running)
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
                    // 【v0.3.4】耗时明细现在带 sgen/htp 拆分，字符串很长。
                    // 单行右对齐会折行把卡片挤高，改成"标题一行 + 明细一行"，
                    // 明细用小字左对齐，读起来也更清楚。
                    if (engineDetail != "—") {
                        Text(
                            text = "每块耗时",
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        Text(
                            text = engineDetail,
                            fontSize = 11.sp,
                            color = UiPalette.Accent,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    latencyMs?.let { StatLine("端到端延迟", "$it ms", UiPalette.Accent) }
                    if (latencyMs == null) {
                        // 【v224 / C3】没有端到端实测值时明确写"—"并标来源，
                        // 不拿"每块处理耗时"冒充（上一轮就是这么误导的）。
                        StatLine("端到端延迟", "—（未做脉冲回环）", UiPalette.Idle)
                    }
                }
            }
        }

        // ================= 快捷入口（压缩版） =================
        // 【v0.3.4 精简】原来这里是三张独立大卡片（当前角色 / 效果机架 / 虚拟声卡），
        // 每张 72dp 高、共占约 240dp，和底部四个 tab 功能完全重复 ——
        // 用户要切模型点 tab 就行，这三张卡是纯冗余。
        // 现在压成一张「一跳即达」卡：三行紧凑信息，各带右侧箭头与状态点。
        // 同时修掉一个真 bug：原「当前角色」那张的 onClick 是空实现
        // （注释写着"由上层切换 tab 处理"但并没有人处理），点了完全无反应。
        item(key = "entry-title") { SmallTitle(text = "快捷设置") }

        item(key = "entry") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column {
                    JumpRow(
                        title = "当前角色",
                        value = roles.firstOrNull { it.modelId == currentRoleId }?.name
                            ?: if (engineOnnx) "ONNX 角色（内置胡桃）" else "未选择",
                        active = roles.isNotEmpty(),
                        onClick = onGoVoice,
                    )
                    JumpRow(
                        title = "效果机架",
                        value = if (rackEnabled) "已开启 · 噪声门 / EQ / 压缩"
                                else "未开启 · 点此调整人声质感",
                        active = rackEnabled,
                        onClick = onGoRack,
                    )
                    JumpRow(
                        title = "虚拟声卡",
                        value = "采集：$captureName · 注入：$injectName",
                        active = injectRunning,
                        onClick = onGoInject,
                        last = true,
                    )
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
 * 呼吸圆点（v0.3.6）：运行时缓慢明暗呼吸，停止时静止。
 *
 * 为什么加这个：静态圆点"●"在任何页面看起来都像装饰，用户看不出引擎是真在跑
 * 还是卡住了。呼吸动画是最省的"活着"信号 —— 不占空间、不打断阅读、
 * 但余光扫到就知道状态。周期 1.6s，够慢，不会让人觉得焦躁。
 */
@Composable
private fun BreathingDot(running: Boolean) {
    if (!running) {
        Text(text = "●", fontSize = 16.sp, color = UiPalette.Idle)
        return
    }
    val alpha = rememberInfiniteTransition(label = "breathe")
    val a by alpha.animateFloat(
        initialValue = 1f,
        targetValue = 0.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(820, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breatheAlpha",
    )
    Text(
        text = "●",
        fontSize = 16.sp,
        color = UiPalette.Ok.copy(alpha = a),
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

/**
 * 快捷跳转行（v0.3.4）。
 *
 * 把原来三张独立大卡片压成紧凑三行：左侧标题 + 右侧箭头，副标题说明当前值。
 * 状态用左侧小圆点表达（绿=启用 / 灰=未启用），比"开/关"两个字更省空间也更好扫。
 */
@Composable
private fun JumpRow(
    title: String,
    value: String,
    active: Boolean,
    onClick: () -> Unit,
    last: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = if (active) UiPalette.Ok else UiPalette.Idle, small = true)
            Text(
                text = title,
                fontSize = 14.sp,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
            Text("›", fontSize = 18.sp, color = UiPalette.Idle)
        }
        Text(
            text = value,
            fontSize = 11.sp,
            color = UiPalette.Idle,
            modifier = Modifier.padding(start = 20.dp, top = 2.dp),
        )
        if (!last) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .height(0.5.dp)
                    .background(UiPalette.Divider),
            )
        }
    }
}
