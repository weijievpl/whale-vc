package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel

import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar

/**
 * P2.7:调试页(全屏独立页,叠在三 tab 之上)。
 *
 * 只放测试相关:动作按钮 + 延迟显示 + 日志流。
 * 参数面板已移回首页「变声」(测试动作仍读取首页设置的参数,状态共用)。
 * 入口:设置页版本号 5 连击;返回(back/左上箭头)即退出并重置计数。
 */
@Composable
fun DebugScreen(
    onClose: () -> Unit,
    onRunUiAudit: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    var showGallery by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val settingsContext = androidx.compose.ui.platform.LocalContext.current
    val dpdfBusy by vm.dpdfBusy.collectAsStateWithLifecycle()
    val dpdfEnabled by vm.dpdfEnabled.collectAsStateWithLifecycle()
    val dpdfStatus by vm.dpdfStatus.collectAsStateWithLifecycle()
    var oboeOutputEnabled by androidx.compose.runtime.remember(settingsContext) {
        androidx.compose.runtime.mutableStateOf(
            AppPrefs.of(settingsContext, PrefStore.MAIN).getBoolean(
                OboeOutputPolicy.PREFERENCE_KEY,
                OboeOutputPolicy.DEFAULT_ENABLED,
            ),
        )
    }
    var oboeExclusiveEnabled by androidx.compose.runtime.remember(settingsContext) {
        androidx.compose.runtime.mutableStateOf(
            AppPrefs.of(settingsContext, PrefStore.MAIN).getBoolean(
                OboeOutputPolicy.EXCLUSIVE_KEY,
                OboeOutputPolicy.EXCLUSIVE_DEFAULT,
            ),
        )
    }
    if (showGallery) {
        GlassUiGallery(onClose = { showGallery = false }, onSelectTheme = { skin, mode -> vm.setGlassSkin(skin); vm.setGlassThemeMode(mode) })
        return
    }
    val latencyMs by vm.latencyMs.collectAsStateWithLifecycle()
    val logLines by vm.logLines.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        vm.refreshLatency()
        vm.debugLog("调试页已打开")
        vm.refreshDpdfStatus()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = "调试",
                navigationIcon = {
                    TextButton(
                        text = "‹ 返回",
                        onClick = onClose,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                },
            )
        },
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            // ---- 【v224.2】一键自检：一个按钮跑完全部并打包 ----
            // 存在的理由：此前要拿全数据得分别点「检查 / 部署 / 离线跑 60 块 /
            // 音频路径 / 设备检测 / 导出诊断」六个入口，少点一个就少一块证据。
            item(key = "onepass-title") { SmallTitle(text = "一键自检（推荐）") }

            item(key = "onepass-desc") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = "跑完 7 步（共享件→离线 60 块→设备→引擎→音频路径→" +
                            "诊断→环境），打完 zip 后自动拉起分享。\n" +
                            "不需要说话、不需要前台、不需要注入。约 30~120 s。",
                        modifier = Modifier.padding(16.dp),
                        fontSize = 12.sp,
                    )
                }
            }

            // ---- 【C4 / 实验开关】注入底噪（默认关）----
            item(key = "inject-comfort") {
                val comfort by vm.injectComfort.collectAsStateWithLifecycle()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "注入底噪（实验：防目标 App 判静音，-60 dBFS 粉噪）",
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = if (comfort) "开（点击关闭）" else "关（点击开启）",
                        onClick = { vm.setInjectComfort(!comfort) },
                    )
                }
            }
            if (BuildConfig.DEBUG) {
            item(key = "oboe-output-experiment") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "Oboe 低延迟输出（实验；下一次试听生效；AEC 不可用或异常时回退）",
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = if (oboeOutputEnabled) "开（点击关闭）" else "关（点击开启）",
                        onClick = {
                            oboeOutputEnabled = !oboeOutputEnabled
                            AppPrefs.of(settingsContext, PrefStore.MAIN).edit()
                                .putBoolean(OboeOutputPolicy.PREFERENCE_KEY, oboeOutputEnabled)
                                .apply()
                        },
                    )
                }
            }
            // 独占只对 Oboe 输出有意义：上面没开就不摆出来。
            if (oboeOutputEnabled) {
                item(key = "oboe-exclusive-experiment") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "Oboe 先试独占声卡（延迟更低；系统不给或中途收走时自动改回共享；下一次试听生效）",
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = if (oboeExclusiveEnabled) "开（点击关闭）" else "关（点击开启）",
                            onClick = {
                                oboeExclusiveEnabled = !oboeExclusiveEnabled
                                AppPrefs.of(settingsContext, PrefStore.MAIN).edit()
                                    .putBoolean(OboeOutputPolicy.EXCLUSIVE_KEY, oboeExclusiveEnabled)
                                    .apply()
                            },
                        )
                    }
                }
            }

            item(key = "dpdf-experiment") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text("DPDFNet 48 kHz（实验；模型不随 APK 分发）", fontSize = 12.sp)
                    Text(dpdfStatus, fontSize = 12.sp)
                    TextButton(
                        text = when {
                            dpdfBusy -> "处理中…"
                            dpdfEnabled -> "关闭 DPDFNet"
                            else -> "下载 / 验签并启用 DPDFNet"
                        },
                        onClick = {
                            if (!dpdfBusy) {
                                if (dpdfEnabled) vm.disableDpdfExperiment()
                                else vm.prepareAndEnableDpdf()
                            }
                        },
                    )
                }
            }
            }

            item(key = "onepass-run") {
                val busy by vm.onePassBusy.collectAsStateWithLifecycle()
                val st by vm.onePassStatus.collectAsStateWithLifecycle()
                Column {
                    ActionButton(
                        if (busy) "运行中…" else "一键自检 + 打包 zip",
                        { if (!busy) vm.runOnePass() },
                        Modifier.fillMaxWidth(),
                    )
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = st,
                            modifier = Modifier.padding(16.dp),
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            // Public benchmark is Debug-only. It deliberately uses a fixed
            // lifecycle → one sample → three samples → development gate. Holdout
            // deliberately has no App action and remains independent.
            if (BuildConfig.DEBUG) {
                item(key = "benchmark-title") { SmallTitle(text = "公开基准真机入口（Debug）") }
                item(key = "benchmark-desc") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = "不启动麦克风、播放、注入或新页面。\n" +
                                "单段 / 三段 / 116 段真实基准依赖的旧 Python 运行器已在 M3 退役，入口已移除；" +
                                "目前只保留最小生命周期验证，原生基准迁移后再恢复。\n" +
                                "结果写入 App 私有目录和 /sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/inapp_debug/。",
                            modifier = Modifier.padding(16.dp),
                            fontSize = 12.sp,
                        )
                    }
                }
                item(key = "benchmark-buttons") {
                    val busy by vm.benchmarkBusy.collectAsStateWithLifecycle()
                    Column {
                        ActionButton(
                            if (busy) "基准运行中…" else "开始基准最小生命周期验证",
                            { if (!busy) vm.runBenchmarkMinimal() },
                            Modifier.fillMaxWidth(),
                        )
                    }
                }
                item(key = "benchmark-status") {
                    val st by vm.benchmarkStatus.collectAsStateWithLifecycle()
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = st,
                            modifier = Modifier.padding(16.dp),
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            // ---- 【v233】采集源 × 编码格式 矩阵探测 ----
            // 背景：v232 用 PCM16 测 6 个 source 都正常，但引擎用 PCM_FLOAT
            // 采同一 source 得到的是响亮稳态噪声。真正要分离的是 encoding。
            item(key = "fmtprobe-title") { SmallTitle(text = "编码格式探测（关键）") }

            item(key = "fmtprobe-desc") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = "先停止变声，点开始后持续说话（1→20 循环）。\n" +
                            "3 个 source × 2 种编码（PCM16 / FLOAT）× 3 s。\n" +
                            "目的：验证「响亮噪声」是来自 AudioSource 还是 ENCODING_PCM_FLOAT。\n" +
                            "结果：/sdcard/RVC_UI_Audit/audio_format_probe.txt",
                        modifier = Modifier.padding(16.dp),
                        fontSize = 12.sp,
                    )
                }
            }

            item(key = "fmtprobe-run") {
                val busy by vm.probeBusy.collectAsStateWithLifecycle()
                val st by vm.probeStatus.collectAsStateWithLifecycle()
                Column {
                    ActionButton(
                        if (busy) "录制中…（请持续说话）" else "编码格式 A/B 探测",
                        { if (!busy) vm.runCaptureFormatProbe() },
                        Modifier.fillMaxWidth(),
                    )
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = st,
                            modifier = Modifier.padding(16.dp),
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            // ---- 【v232】采集源 A/B 探测 ----
            // 存在的理由：真机已确认"系统录音机(MIC)能录到人声、本 App
            // (VOICE_RECOGNITION)只能录到稳态噪声"。这个按钮在同一进程里
            // 只切换 AudioSource，逐个实测并给出人声判据，把结论钉死。
            item(key = "srcprobe-title") { SmallTitle(text = "采集源探测（说话时点）") }

            item(key = "srcprobe-desc") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = "先停止变声，然后点开始，持续说话（1→20 循环）。\n" +
                            "6 个 AudioSource 各录 3 s，当场算平坦度/峰度/基音/静音率，" +
                            "判定哪个源能拿到你的真实人声。\n" +
                            "结果：/sdcard/RVC_UI_Audit/audio_source_probe.txt（也会进一键自检的 zip）",
                        modifier = Modifier.padding(16.dp),
                        fontSize = 12.sp,
                    )
                }
            }

            item(key = "srcprobe-run") {
                val busy by vm.probeBusy.collectAsStateWithLifecycle()
                val st by vm.probeStatus.collectAsStateWithLifecycle()
                Column {
                    ActionButton(
                        if (busy) "录制中…（请持续说话）" else "采集源 A/B 探测",
                        { if (!busy) vm.runCaptureSourceProbe() },
                        Modifier.fillMaxWidth(),
                    )
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = st,
                            modifier = Modifier.padding(16.dp),
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            // ---- 参数提示 ----
            item(key = "param-hint") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = "参数在首页「变声」调整(测试动作读取当前参数)",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            // ---- 动作按钮 ----
            item(key = "action-title") { SmallTitle(text = "测试") }
            item(key = "ui-gallery") {
                TextButton(text = "UI Gallery（六种材质/主题）", onClick = { showGallery = true })
            }
            item(key = "ui-audit") {
                TextButton(text = "UI 巡检（截图 3×2×5）", onClick = onRunUiAudit)
            }

            item(key = "action-row1") {
                Row(modifier = Modifier.fillMaxWidth()) {
                    ActionButton("设备检测", { vm.runDeviceCheckDebug() }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    ActionButton("QNN探针", { vm.runQnnProbe() }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    ActionButton("测延迟", { vm.runLatencyTest() }, Modifier.weight(1f))
                }
            }
            // 审查 C06：旧 Python/Chaquopy 调试项（3 模型全检、拆分测速、iSTFT、内存链路、模拟、实时、全链路、
            // 离线跑块、逐阶段取证、gamma 对照、generator 契约、真实基准）点了只会返回 UNSUPPORTED，已从调试页移除。
            item(key = "retired-debug-note") {
                Text(
                    text = "旧 Python 调试项（离线跑块、逐阶段取证、拆分测速、全链路、真实基准等）已随 M3 退役，入口已移除。",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    fontSize = 12.sp,
                )
            }

            // ---- 【v224 / A1】HTP 共享件部署 ----
            // 5 个 ctx 合计 617 MiB，不能进 APK，必须从 /sdcard/models/ 复制到
            // filesDir/models/（QNN 只能 mmap 私有目录，FUSE 上慢到不可用）。
            item(key = "htp-title") { SmallTitle(text = "HTP 共享件") }
            item(key = "htp-status") {
                val ctxStatus by vm.htpStatus.collectAsStateWithLifecycle()
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = ctxStatus,
                        modifier = Modifier.padding(16.dp),
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
            }
            item(key = "htp-buttons") {
                Row(modifier = Modifier.fillMaxWidth()) {
                    ActionButton("检查", { vm.htpQuickCheck() }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    ActionButton("部署", { vm.htpDeploy() }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    ActionButton("校验", { vm.htpVerify() }, Modifier.weight(1f))
                }
            }

            // ---- 【v224 / C2】音频路径分段测量 ----
            item(key = "apath-title") { SmallTitle(text = "音频路径（只读系统回报）") }
            item(key = "apath-btn") {
                Row(modifier = Modifier.fillMaxWidth()) {
                    ActionButton("音频路径", { vm.runAudioPathProbe() }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Spacer(Modifier.weight(2f))
                }
            }
            item(key = "apath-out") {
                val ap by vm.audioPath.collectAsStateWithLifecycle()
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = ap,
                        modifier = Modifier.padding(16.dp),
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
            }

            // 【v229 / E4-3】输出静音自检：引擎照常推理与注入，但不外放。
            // 若静音后采到的输入从高音变回正常男声 → 声学回灌成立。
            item(key = "mute-title") { SmallTitle(text = "E4-3 输出静音自检（验证回灌）") }
            item(key = "mute-btn") {
                val muted by vm.mutePlayback.collectAsStateWithLifecycle()
                ActionButton(
                    if (muted) "外放：已静音（点此恢复）" else "外放：正常（点此静音）",
                    { vm.setMutePlayback(!muted) },
                )
            }

            // ---- 延迟显示 ----
            item(key = "latency-title") { SmallTitle(text = "延迟") }
            item(key = "latency") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = latencyMs?.let { "实测延迟: $it ms(块时长预算 370ms,实时需 ≤370)" }
                            ?: "实测延迟: 未测(点「测延迟」)",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            // ---- 日志流(反向填充:最新在最上) ----
            item(key = "log-title") { SmallTitle(text = "日志(最多 200 行)") }
            item(key = "log-clear") {
                TextButton(
                    text = "清空日志",
                    onClick = { vm.clearLog() },
                )
            }
            items(logLines.size, key = { logLines.size - 1 - it }) { i ->
                val line = logLines[logLines.size - 1 - i]
                Text(
                    text = line,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** 动作按钮(等宽,填满一行 1/3)。 */
@Composable
private fun ActionButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        modifier = modifier.padding(bottom = 8.dp),
    ) {
        Text(label)
    }
}
