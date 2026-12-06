package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog

/**
 * 【v0.4.21a / 磨砂玻璃 UI】设置页 —— 原型第 5 页复刻，真实数据。
 *
 * 真实数据源：
 *   latencyMs（真实测量延迟，prefs latency_measured_ms）
 *   soc / rootType / appVersion
 *   块长 0.64s + 步进 0.54s（引擎常量，见 AppAudioPreview / onnx_role）
 *   材质四选一 + 深浅色（frost 已实现；eng/clay 下一轮，占位可选）
 */
@Composable
fun GlassSettingsScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onOpenDebug: () -> Unit = {},
    onGoBus: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val latencyMs by vm.latencyMs.collectAsStateWithLifecycle()
    val soc by vm.soc.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val lastBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val themeMode by vm.glassThemeMode.collectAsStateWithLifecycle()
    val skin by vm.glassSkin.collectAsStateWithLifecycle()
    val motionOff by vm.glassReduceMotion.collectAsStateWithLifecycle()
    val f0Backend by vm.f0Backend.collectAsStateWithLifecycle()
    val f0BackendReason by vm.f0BackendReason.collectAsStateWithLifecycle()
    val audioErr by vm.audioErrCount.collectAsStateWithLifecycle()
    val audioErrLast by vm.audioErrLast.collectAsStateWithLifecycle()
    val experimentalAdaptiveGate by vm.experimentalAdaptiveGate.collectAsStateWithLifecycle()
    val blockSecHalf by vm.blockSecSetting.collectAsStateWithLifecycle()
    val experimentalIndex by vm.experimentalIndex.collectAsStateWithLifecycle()
    // 【A3】无 journal 的孤立共享件备份：为空时整块不渲染，正常用户 0 视觉噪音。
    val retainedSummary by vm.retainedSharedSummary.collectAsStateWithLifecycle()
    var confirmPurge by remember { mutableStateOf(false) }
    var taps by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassEntrance(0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "设置",
                    fontSize = GlassPalette.Compact.PageTitle.sp,
                    color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                )
                Spacer(Modifier.weight(1f))
                GlobalEnginePill(
                    running = halActive,
                    fault = halActive && !injectRunning,
                    onClick = onGoBus,
                )
            }
        }

        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel2("端到端延迟")

        // ===== 延迟分解卡（3 轨重叠时间轴） =====
        val blkSec = try { blockSecHalf.toDouble() } catch (_: Throwable) { 0.64 }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
        ) {
            Row(
                modifier = Modifier.padding(top = 16.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    latencyMs?.toIntOrNull()?.let { "%.1f".format(it / 1000f) } ?: "—",
                    fontSize = if (latencyMs == null) 22.sp else 40.sp,
                    color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ink,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = (-.04).sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                )
                Spacer(Modifier.width(6.dp))
                Text("秒", fontSize = 14.sp, color = GlassPalette.Ink3)
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (latencyMs == null) "待实测" else "脉冲回环实测",
                    fontSize = 10.5.sp,
                    color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ok,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                    modifier = Modifier
                        .clip(GlassPalette.PillShape)
                        .background(if (latencyMs == null) GlassPalette.wellBackground() else GlassPalette.okSoft())
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            if (latencyMs == null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "未测量 · 此格只显示端到端实测值，没有就不猜",
                    fontSize = 11.5.sp,
                    color = GlassPalette.Ink3,
                )
                Spacer(Modifier.height(10.dp))
            } else Spacer(Modifier.height(12.dp))
            LatencyTimeline(blockSec = blkSec.toFloat(), lastBlockMs = lastBlockMs, reduceMotion = motionOff)
            Spacer(Modifier.height(8.dp))
            Text(
                "时间轴示意：步进叠在块长内，推理位于块末；总延迟还受系统缓冲影响",
                fontSize = 11.sp,
                color = GlassPalette.Ink3,
            )
            Spacer(Modifier.height(6.dp))
            LatencyInfoRow("块长", "%.2f s".format(blkSec), GlassPalette.Info)
            LatencyInfoRow("步进", "%.2f s".format((blkSec - 0.10).coerceAtLeast(0.05)), GlassPalette.Ok)
            LatencyInfoRow(
                "每块处理耗时",
                if (lastBlockMs > 0) "${lastBlockMs} ms" else "—",
                GlassPalette.Primary, last = true,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "来源：块长/步进=代码常量 BLOCK_SEC/HOP_IN；每块处理耗时=App 内实测；端到端=脉冲回环",
                fontSize = 10.sp,
                color = GlassPalette.Ink3,
            )
        }
        } }

        // ===== 界面材质 =====
        GlassEntrance(2) { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel2("界面材质")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SkinCard("eng", "工程", "细线 · 等宽数字", skin, vm::setGlassSkin)
                SkinCard("frost", "磨砂", "极光背景 · 动态", skin, vm::setGlassSkin)
                SkinCard("clay", "哑光软质", "无模糊 · 最省电", skin, vm::setGlassSkin)
            }
        }
        } }

        // ===== 外观 =====
        GlassEntrance(3) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel2("外观")

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard(frostLevel = FrostLevel.Card)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "减弱动效",
                        fontSize = 15.5.sp,
                        color = GlassPalette.Ink,
                        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text("关闭大部分动画与过渡效果。", fontSize = 12.5.sp, color = GlassPalette.Ink3)
                }
                GlassSwitch(motionOff) { vm.setGlassReduceMotion(it) }
            }

            Text("主题", fontSize = 13.sp, color = GlassPalette.Ink2, fontWeight = androidx.compose.ui.text.font.FontWeight(600), modifier = Modifier.padding(start = 6.dp))
            HtmlSegmentedTheme(themeMode = themeMode, reduceMotion = motionOff) { mode ->
                vm.setGlassThemeMode(mode)
            }
        } }

        // ===== 4. 设备摘要（极简硬件信息，仅保留真正需要一眼看清的项） =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel2("设备")

            val resolvedSoc = (soc ?: RoleManager.effectiveSoc()).ifBlank { "未知" }
            val socDisplay = if (resolvedSoc.equals("sm8750", true)) "骁龙 8 Elite" else resolvedSoc
            val socCode = if (resolvedSoc.equals("sm8750", true)) "sm8750" else null
            val rootOk = rootType.isNotBlank() && !rootType.equals("none", ignoreCase = true) && rootType != "无"
            // 【v236 / A5】音频边界错误 —— **只在真的出错时出现**。
            val audioErrN = audioErr ?: 0

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 16.dp),
            ) {
                DeviceSpecRow(
                    label = "处理器",
                    value = socDisplay,
                    badge = socCode,
                    last = false,
                )
                DeviceSpecRow(
                    label = "Root 权限",
                    value = rootType,
                    statusOk = rootOk,
                    last = audioErrN <= 0,
                )
                if (audioErrN > 0) {
                    GlassInfoRow(
                        label = "音频异常",
                        value = "本次 $audioErrN 块（$audioErrLast）",
                        last = true,
                    )
                }
            }

            // ===== 4.1 【A3】异常残留备份（按需显隐：没有残留时完全不渲染） =====
            if (retainedSummary.names.isNotEmpty()) {
                val retainedMb = retainedSummary.totalBytes / (1024 * 1024)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .padding(horizontal = 16.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { confirmPurge = true }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "异常残留备份",
                                fontSize = 14.sp,
                                color = GlassPalette.Ink,
                                fontWeight = FontWeight(500),
                            )
                            Text(
                                "发现 ${retainedSummary.count} 份 · 约 $retainedMb MB · 点击清理",
                                fontSize = 12.sp,
                                color = GlassPalette.Ink3,
                            )
                        }
                        Text("清理", fontSize = 13.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                    }
                }

                if (confirmPurge) {
                    OverlayDialog(
                        show = true,
                        title = "清理残留备份",
                        summary = "仅删除上次异常中断遗留的孤立共享件备份，不影响当前已安装的音色与运行模型。",
                        onDismissRequest = { confirmPurge = false },
                    ) {
                        TextButton(
                            text = "确认清理",
                            onClick = {
                                confirmPurge = false
                                vm.purgeRetainedSharedTransactions()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            text = "取消",
                            onClick = { confirmPurge = false },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // ===== 5. 高级引擎调优（可折叠抽屉：默认收起保持清爽，展开零截断） =====
            var advancedOpen by remember { mutableStateOf(false) }
            val expActiveCount = if (BuildConfig.DEBUG) {
                (if (experimentalAdaptiveGate) 1 else 0) +
                    (if (experimentalIndex) 1 else 0) +
                    (if (blockSecHalf == "0.32") 1 else 0)
            } else 0
            val activeF0Label = if (f0Backend.equals("HTP", ignoreCase = true)) "HTP" else "CPU"
            val summaryText = if (BuildConfig.DEBUG) {
                "F0 $activeF0Label · ${blockSecHalf}s · B${vm.streamBSetting}/F${vm.streamFutureSetting}"
            } else {
                "F0 $activeF0Label"
            }
            val chevronRot by animateFloatAsState(
                targetValue = if (advancedOpen) 180f else 0f,
                animationSpec = GlassMotion.snappy(motionOff),
                label = "advanced-chevron",
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { advancedOpen = !advancedOpen }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsChipIcon(active = advancedOpen || expActiveCount > 0)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "引擎与实验调优",
                            fontSize = 15.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                        )
                        Text(
                            text = summaryText,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = GlassPalette.Ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expActiveCount > 0) {
                        Text(
                            text = "已开 $expActiveCount 项",
                            fontSize = 10.5.sp,
                            color = GlassPalette.Primary,
                            fontWeight = FontWeight(600),
                            modifier = Modifier
                                .clip(GlassPalette.PillShape)
                                .background(GlassPalette.primarySoft())
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Canvas(
                        Modifier
                            .size(12.dp)
                            .graphicsLayer { rotationZ = chevronRot },
                    ) {
                        val p = Path().apply {
                            moveTo(size.width * .18f, size.height * .34f)
                            lineTo(size.width * .50f, size.height * .68f)
                            lineTo(size.width * .82f, size.height * .34f)
                        }
                        drawPath(
                            p,
                            GlassPalette.Ink3,
                            style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }

                AnimatedVisibility(
                    visible = advancedOpen,
                    enter = if (motionOff) fadeIn(snap()) else expandVertically(tween(260)) + fadeIn(tween(220)),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically(tween(220)) + fadeOut(tween(160)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 14.dp),
                    ) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))

                        // F0 后端（两行清爽展示，告别右侧省略号）
                        val f0Sub = when {
                            f0Backend == null -> "默认 CPU 安全模式 · 点右侧尝试 HTP"
                            f0Backend.equals("CPU", true) -> "当前 CPU · ${f0BackendReason ?: "HTP 对拍未通过"}"
                            else -> "已启用高通 HTP 硬件加速"
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.setF0Backend("htp") }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("F0 计算后端", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(500))
                                Text(f0Sub, fontSize = 11.5.sp, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = activeF0Label,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight(700),
                                color = if (activeF0Label == "HTP") GlassPalette.Ok else GlassPalette.Ink2,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(if (GlassPalette.skin == "eng") 7.dp else 999.dp))
                                    .background(if (activeF0Label == "HTP") GlassPalette.okSoft() else GlassPalette.wellBackground())
                                    .border(
                                        .8.dp,
                                        if (activeF0Label == "HTP") GlassPalette.okRim() else GlassPalette.wellBorder(),
                                        RoundedCornerShape(if (GlassPalette.skin == "eng") 7.dp else 999.dp),
                                    )
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }

                        if (BuildConfig.DEBUG) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
                            SettingsSwitchRow(
                                title = "自适应门限（实验）",
                                subtitle = "相对底噪动态门限，下次启动生效",
                                checked = experimentalAdaptiveGate,
                                onCheckedChange = { vm.setExperimentalAdaptiveGate(it) },
                            )
                            SettingsSwitchRow(
                                title = "独立索引分片（实验）",
                                subtitle = "4 万帧独立分片检索，默认关闭",
                                checked = experimentalIndex,
                                onCheckedChange = { vm.setExperimentalIndex(it) },
                            )
                            // 【OPT-A】块长切换：0.64=原版全块 / 0.32=半块流式
                            SettingsSwitchRow(
                                title = "半块流式（0.32s）",
                                subtitle = "关 = 0.64s 原版 · 开 = 低延迟半块",
                                checked = blockSecHalf == "0.32",
                                onCheckedChange = { vm.setBlockSec(if (it) "0.32" else "0.64") },
                                last = true,
                            )

                            Spacer(Modifier.height(6.dp))
                            // 【OPT-B】流引擎参数：对称双列卡片（彻底告别长文本截断）
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StreamParamTile(
                                    label = "流式块长 B",
                                    value = "${vm.streamBSetting} 帧",
                                    hint = "循环 37·30·25·20",
                                    onClick = { vm.setStreamB(vm.streamBSetting - if (vm.streamBSetting <= 20) -17 else 5) },
                                )
                                StreamParamTile(
                                    label = "流式前瞻 FUTURE",
                                    value = "${vm.streamFutureSetting} 帧",
                                    hint = "循环 12·8·6·4",
                                    onClick = { vm.setStreamFuture(vm.streamFutureSetting - if (vm.streamFutureSetting <= 4) -8 else 2) },
                                )
                            }

                            Spacer(Modifier.height(8.dp))
                            val btnShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(btnShape)
                                    .glassWell(btnShape)
                                    .clickable { vm.measureStreamLatency() }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "测量流引擎延迟",
                                    fontSize = 13.5.sp,
                                    color = GlassPalette.Ink,
                                    fontWeight = FontWeight(600),
                                )
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = if (halActive) "点此测 T_proc" else "需引擎运行中",
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (halActive) GlassPalette.Primary else GlassPalette.Ink3,
                                )
                            }
                        }
                    }
                }
            }

            // ===== 6. 关于与更新（独立归类，节奏舒展） =====
            SectionLabel2("关于")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 16.dp),
            ) {
                // 应用内更新：检查 → 更新说明 → 下载（多镜像 + SHA-256）→ 系统安装器
                UpdateRow()
                // 项目入口：仓库 / 发布页（真实应用该有的“关于”链接）
                val ctx = androidx.compose.ui.platform.LocalContext.current
                GlassInfoRow("GitHub 仓库", "weijievpl/whale-vc", onClick = {
                    runCatching {
                        ctx.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/weijievpl/whale-vc"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                })
                GlassInfoRow("更新日志", "Releases", onClick = {
                    runCatching {
                        ctx.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/weijievpl/whale-vc/releases"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                })
                GlassInfoRow(
                    "版本", "${vm.core.appVersionName()} · ${BuildConfig.GIT_BUILD_METADATA}", last = true,
                    onClick = {
                        taps++
                        if (taps >= 5 && BuildConfig.DEBUG) { taps = 0; onOpenDebug() }
                    },
                )
            }
        } }
    }
}

@Composable
private fun DeviceSpecRow(
    label: String,
    value: String,
    badge: String? = null,
    statusOk: Boolean? = null,
    last: Boolean = false,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(500),
            )
            Spacer(Modifier.weight(1f))
            if (statusOk != null) {
                Box(
                    Modifier
                        .size(6.5.dp)
                        .clip(CircleShape)
                        .background(if (statusOk) GlassPalette.Ok else GlassPalette.Ink3.copy(alpha = .5f)),
                )
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text = value,
                fontSize = 13.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(500),
                color = if (statusOk == true) GlassPalette.Ok else GlassPalette.Ink2,
            )
            if (badge != null) {
                Spacer(Modifier.width(7.dp))
                Text(
                    text = badge,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight(600),
                    color = GlassPalette.Ink3,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(GlassPalette.wellBackground())
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    last: Boolean = false,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(500))
                Text(subtitle, fontSize = 11.5.sp, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            GlassSwitch(on = checked, onChange = onCheckedChange)
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun RowScope.StreamParamTile(
    label: String,
    value: String,
    hint: String,
    onClick: () -> Unit,
) {
    val tileShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .weight(1f)
            .clip(tileShape)
            .glassWell(tileShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(label, fontSize = 11.sp, color = GlassPalette.Ink3, fontWeight = FontWeight(500), maxLines = 1)
        Text(
            text = value,
            fontSize = 16.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight(700),
            color = GlassPalette.Ink,
        )
        Text(hint, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = GlassPalette.Ink3, maxLines = 1)
    }
}

@Composable
private fun SettingsChipIcon(active: Boolean) {
    val shape = RoundedCornerShape(if (GlassPalette.skin == "eng") 8.dp else 10.dp)
    val bg = if (active) GlassPalette.primarySoft() else GlassPalette.wellBackground()
    val rim = if (active) GlassPalette.primaryRim() else GlassPalette.wellBorder()
    val tint = if (active) GlassPalette.Primary else GlassPalette.Ink2
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(shape)
            .background(bg)
            .border(.8.dp, rim, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val sw = 1.55.dp.toPx()
            val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawRoundRect(
                tint,
                topLeft = Offset(w * .24f, h * .24f),
                size = Size(w * .52f, h * .52f),
                cornerRadius = CornerRadius(w * .10f),
                style = stroke,
            )
            for (f in floatArrayOf(.36f, .64f)) {
                drawLine(tint, Offset(w * f, h * .08f), Offset(w * f, h * .24f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * f, h * .76f), Offset(w * f, h * .92f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * .08f, h * f), Offset(w * .24f, h * f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * .76f, h * f), Offset(w * .92f, h * f), sw, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun HtmlSegmentedTheme(
    themeMode: String,
    reduceMotion: Boolean,
    onPick: (String) -> Unit,
) {
    val modes = listOf("auto", "dark", "light")
    val labels = listOf("跟随系统", "深色", "浅色")
    val selected = modes.indexOf(themeMode).coerceAtLeast(0)
    val clay = GlassPalette.skin == "clay"
    val eng = GlassPalette.skin == "eng"
    val outerShape = if (eng) RoundedCornerShape(12.dp) else GlassPalette.PillShape
    val thumbShape = if (eng) RoundedCornerShape(8.dp) else GlassPalette.PillShape
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (clay) Modifier.shadow(
                    3.dp,
                    outerShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .38f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .52f),
                ) else Modifier,
            )
            .clip(outerShape)
            .then(if (GlassPalette.skin == "frost") Modifier.glassWell(outerShape) else Modifier.background(GlassPalette.SurfaceAlt))
            .height(46.dp)
            .padding(4.dp),
    ) {
        val segment = (maxWidth - 8.dp) / 3
        val x by animateDpAsState(
            targetValue = segment * selected,
            animationSpec = GlassMotion.snappy(reduceMotion),
            label = "theme-segment",
        )
        Box(
            modifier = Modifier
                .width(segment)
                .height(38.dp)
                .offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }
                .then(
                    if (clay) Modifier.shadow(
                        3.dp,
                        thumbShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                    ) else if (GlassPalette.skin == "frost") Modifier else Modifier.shadow(2.dp, thumbShape),
                )
                .clip(thumbShape)
                .background(GlassPalette.selectedGlassFill())
                .border(1.2.dp, GlassPalette.selectedGlassRim(), thumbShape),
        )
        Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { index, label ->
                val active = index == selected
                val segmentTextColor by animateColorAsState(
                    targetValue = if (active) GlassPalette.selectedGlassText() else GlassPalette.Ink2,
                    animationSpec = if (reduceMotion) snap() else tween(240),
                    label = "theme-segment-text-$index",
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .semantics { role = Role.Tab; this.selected = active }
                        .clickable { onPick(modes[index]) },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ThemeModeGlyph(mode = modes[index], color = if (active) GlassPalette.Primary else GlassPalette.Ink3)
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = label,
                        fontSize = 13.5.sp,
                        color = segmentTextColor,
                        fontWeight = if (active) androidx.compose.ui.text.font.FontWeight(600)
                        else androidx.compose.ui.text.font.FontWeight.Normal,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeModeGlyph(mode: String, color: Color) {
    Canvas(Modifier.width(13.dp).height(13.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.4.dp.toPx()
        when (mode) {
            "light" -> {
                drawCircle(color, radius = w * .24f, center = Offset(w * .5f, h * .5f))
                for (k in 0 until 8) {
                    val rad = k * Math.PI / 4.0
                    val c = kotlin.math.cos(rad).toFloat()
                    val s = kotlin.math.sin(rad).toFloat()
                    drawLine(
                        color,
                        Offset(w * .5f + c * w * .34f, h * .5f + s * h * .34f),
                        Offset(w * .5f + c * w * .47f, h * .5f + s * h * .47f),
                        1.2.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                }
            }
            "dark" -> {
                drawArc(
                    color, startAngle = 40f, sweepAngle = 240f, useCenter = false,
                    topLeft = Offset(w * .14f, h * .14f),
                    size = androidx.compose.ui.geometry.Size(w * .72f, h * .72f),
                    style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                )
            }
            else -> {
                drawCircle(color, radius = w * .38f, style = Stroke(sw))
                drawArc(
                    color, startAngle = -90f, sweepAngle = 180f, useCenter = true,
                    topLeft = Offset(w * .12f, h * .12f),
                    size = androidx.compose.ui.geometry.Size(w * .76f, h * .76f),
                )
            }
        }
    }
}

@Composable
private fun SectionLabel2(label: String) {
    Text(
        text = label,
        fontSize = 13.sp,
        color = GlassPalette.Ink2,
        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp),
    )
}

/** 界面材质预设卡：工程 / 磨砂 / 哑光软质（带右上角选中勾选徽标）。 */
@Composable
private fun RowScope.SkinCard(
    id: String,
    title: String,
    sub: String,
    selected: String,
    onPick: (String) -> Unit,
) {
    val on = id == selected
    val cardRadDp = if (GlassPalette.skin == "eng") 14.dp else 22.dp
    val cardShape = RoundedCornerShape(cardRadDp)
    val interaction = remember(id) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) .96f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            240, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f),
        ),
        label = "skin-card-press-$id",
    )
    val selectedRim = GlassPalette.selectedGlassRim()
    Column(
        modifier = Modifier
            .weight(1f)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .then(
                when (GlassPalette.skin) {
                    "frost" -> Modifier
                        .glassMaterialCard(cardShape, frostLevel = FrostLevel.Card)
                        .then(if (on) Modifier.glassSelected(cardShape) else Modifier)
                    "clay" -> Modifier.claySculptedSurface(
                        shape = cardShape,
                        radiusDp = cardRadDp,
                        elevation = if (on) 10.dp else 6.dp,
                        accentRim = if (on) selectedRim else null,
                    )
                    else -> Modifier.engPanelSurface(
                        shape = cardShape,
                        radiusDp = cardRadDp,
                        rimColor = if (on) selectedRim else GlassPalette.LineStrong,
                    )
                },
            )
            .clickable(interactionSource = interaction, indication = null) {
                onPick(id)
            }
            .padding(10.dp),
    ) {
        val swatchCorner = if (GlassPalette.skin == "eng") 8.dp else 11.dp
        Box(modifier = Modifier.fillMaxWidth().height(42.dp)) {
            SkinPreview(id, Modifier.fillMaxSize().clip(RoundedCornerShape(swatchCorner)), swatchCorner = swatchCorner)
            if (on) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .width(16.dp)
                        .height(16.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(GlassPalette.Primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.width(9.dp).height(9.dp)) {
                        val p = androidx.compose.ui.graphics.Path().apply {
                            moveTo(size.width * .16f, size.height * .52f)
                            lineTo(size.width * .42f, size.height * .76f)
                            lineTo(size.width * .84f, size.height * .26f)
                        }
                        drawPath(
                            p,
                            Color.White,
                            style = Stroke(
                                1.5.dp.toPx(),
                                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                join = androidx.compose.ui.graphics.StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            fontSize = 14.5.sp,
            color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
            maxLines = 1,
        )
        Text(
            text = sub,
            fontSize = 11.sp,
            color = GlassPalette.Ink3,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SkinPreview(id: String, modifier: Modifier = Modifier, swatchCorner: androidx.compose.ui.unit.Dp = 11.dp) {
    val light = GlassPalette.themeMode == "light"
    Canvas(modifier) {
        when (id) {
            "frost" -> {
                drawRect(if (light) Color(0xFFEFF4FB) else Color(0xFF141824))
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(Color(0xFF2FD3A6).copy(alpha = .78f), Color.Transparent),
                        center = Offset(size.width * .18f, size.height * .25f), radius = size.width * .62f,
                    ),
                    radius = size.width * .62f, center = Offset(size.width * .18f, size.height * .25f),
                )
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(Color(0xFF8E7CFF).copy(alpha = .72f), Color.Transparent),
                        center = Offset(size.width * .84f, size.height * .76f), radius = size.width * .58f,
                    ),
                    radius = size.width * .58f, center = Offset(size.width * .84f, size.height * .76f),
                )
                drawRoundRect(
                    color = if (light) Color.White.copy(alpha = .66f) else Color.White.copy(alpha = .16f),
                    topLeft = Offset(size.width * .16f, size.height * .26f),
                    size = androidx.compose.ui.geometry.Size(size.width * .68f, size.height * .48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                )
                drawRoundRect(
                    color = Color.White.copy(alpha = if (light) .9f else .35f),
                    topLeft = Offset(size.width * .16f, size.height * .26f),
                    size = androidx.compose.ui.geometry.Size(size.width * .68f, size.height * .48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                    style = Stroke(.8.dp.toPx()),
                )
            }
            "clay" -> {
                val inset = 5.dp.toPx()
                val corner = androidx.compose.ui.geometry.CornerRadius(7.dp.toPx())
                drawRoundRect(if (light) Color(0xFFE5D7C9) else Color(0xFF211712), cornerRadius = corner)
                drawRoundRect(
                    if (light) Color(0xFFF8F0E8) else Color(0xFF33251E),
                    topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height * .42f),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    if (light) Color(0xFFC96749).copy(alpha = .45f) else Color(0xFFDF8556).copy(alpha = .55f),
                    topLeft = Offset(inset, size.height * .56f),
                    size = androidx.compose.ui.geometry.Size((size.width - inset * 2) * .62f, size.height * .26f),
                    cornerRadius = corner,
                )
            }
            else -> {
                drawRect(if (light) Color(0xFFEEEFF4) else Color(0xFF0E1118))
                val step = 7.dp.toPx()
                var x = 0f
                while (x <= size.width) {
                    drawLine(GlassPalette.LineStrong.copy(alpha = .52f), Offset(x, 0f), Offset(x, size.height), .6.dp.toPx())
                    x += step
                }
                var y = 0f
                while (y <= size.height) {
                    drawLine(GlassPalette.LineStrong.copy(alpha = .52f), Offset(0f, y), Offset(size.width, y), .6.dp.toPx())
                    y += step
                }
                drawCircle(GlassPalette.Primary, radius = 3.dp.toPx(), center = Offset(size.width * .28f, size.height * .52f))
                drawLine(GlassPalette.Primary, Offset(size.width * .28f, size.height * .52f), Offset(size.width * .72f, size.height * .52f), 1.4.dp.toPx())
            }
        }
        drawRoundRect(GlassPalette.cardBorder, cornerRadius = androidx.compose.ui.geometry.CornerRadius(swatchCorner.toPx()), style = Stroke(.8.dp.toPx()))
    }
}

/** 内凹 3 轨重叠时间轴：真实按当前 blockSec 与实测 inferenceMs 绘制块长 / 步进 / 推理比例与毫秒刻度轴。 */
@Composable
private fun LatencyTimeline(blockSec: Float, lastBlockMs: Long, reduceMotion: Boolean) {
    val blockMs = (blockSec * 1000f).coerceIn(200f, 1200f)
    val hopMs = (blockMs - 100f).coerceAtLeast(80f)
    val inferenceMs = lastBlockMs.coerceAtLeast(0L).toFloat()
    val displayInfMs = if (inferenceMs > 0f) inferenceMs else 60f
    val totalMs = (blockMs + displayInfMs).coerceAtLeast(blockMs + 100f)

    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassWell(wellShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TimelineTrackRow(
            label = "块长",
            startFrac = 0f,
            widthFrac = (blockMs / totalMs).coerceIn(.06f, 1f),
            color = GlassPalette.Info,
            valueLabel = "${blockMs.toInt()}ms",
        )
        TimelineTrackRow(
            label = "步进",
            startFrac = 0f,
            widthFrac = (hopMs / totalMs).coerceIn(.06f, 1f),
            color = GlassPalette.Ok,
            valueLabel = "${hopMs.toInt()}ms",
        )
        TimelineTrackRow(
            label = "推理",
            startFrac = (blockMs / totalMs).coerceIn(0f, .88f),
            widthFrac = (displayInfMs / totalMs).coerceIn(.08f, 1f - (blockMs / totalMs).coerceIn(0f, .88f)),
            color = GlassPalette.Primary.copy(alpha = if (inferenceMs > 0f) 1f else .38f),
            valueLabel = if (inferenceMs > 0f) "${inferenceMs.toInt()}ms" else "—",
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 34.dp, end = 50.dp, top = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("0ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
            Text("${(totalMs * .5f).toInt()}ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
            Text("${totalMs.toInt()}ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun TimelineTrackRow(
    label: String,
    startFrac: Float,
    widthFrac: Float,
    color: Color,
    valueLabel: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            color = GlassPalette.Ink2,
            modifier = Modifier.width(34.dp),
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(GlassPalette.Line),
        ) {
            val startDp = maxWidth * startFrac
            val barW = (maxWidth * widthFrac).coerceAtLeast(10.dp)
            Box(
                modifier = Modifier
                    .offset(x = startDp)
                    .width(barW)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(color),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = valueLabel,
            fontSize = 10.sp,
            color = GlassPalette.Ink2,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(42.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

@Composable
private fun LatencyInfoRow(label: String, value: String, color: Color, last: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(8.dp).height(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color))
            Spacer(Modifier.width(9.dp))
            Text(label, fontSize = 14.5.sp, color = GlassPalette.Ink, fontWeight = androidx.compose.ui.text.font.FontWeight(500))
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 13.sp, color = GlassPalette.Ink, fontFamily = FontFamily.Monospace, fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun GlassInfoRow(
    label: String, value: String, last: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .let { if (onClick != null) it.clickable { onClick() } else it }
                .padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(500),
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = value,
                fontSize = 12.5.sp,
                fontFamily = FontFamily.Monospace,
                color = GlassPalette.Ink2,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
                Spacer(Modifier.width(7.dp))
                Canvas(Modifier.width(8.dp).height(10.dp)) {
                    val p = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width * .20f, size.height * .16f)
                        lineTo(size.width * .78f, size.height * .50f)
                        lineTo(size.width * .20f, size.height * .84f)
                    }
                    drawPath(
                        p,
                        GlassPalette.Ink3,
                        style = Stroke(
                            1.4.dp.toPx(),
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                            join = androidx.compose.ui.graphics.StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}
