package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Text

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
    vm: RvcViewModel = viewModel(),
) {
    val latencyMs by vm.latencyMs.collectAsStateWithLifecycle()
    val soc by vm.soc.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val lastBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val themeMode by vm.glassThemeMode.collectAsStateWithLifecycle()
    val skin by vm.glassSkin.collectAsStateWithLifecycle()
    val motionOff by vm.glassReduceMotion.collectAsStateWithLifecycle()
    val f0Backend by vm.f0Backend.collectAsStateWithLifecycle()
    val f0BackendReason by vm.f0BackendReason.collectAsStateWithLifecycle()
    // 【v236 / A5】音频边界错误计数。null=引擎没跑，0=跑过且干净，>0=有坏块。
    val audioErr by vm.audioErrCount.collectAsStateWithLifecycle()
    val audioErrLast by vm.audioErrLast.collectAsStateWithLifecycle()
    val experimentalAdaptiveGate by vm.experimentalAdaptiveGate.collectAsStateWithLifecycle()
    val blockSecHalf by vm.blockSecSetting.collectAsStateWithLifecycle()
    val experimentalIndex by vm.experimentalIndex.collectAsStateWithLifecycle()
    var taps by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassEntrance(0) { Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp)) {
            Text("设置", fontSize = GlassPalette.Compact.PageTitle.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        } }

        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel2("端到端延迟")

        // ===== 延迟分解卡（原型 .lat 三色条） =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 原型延迟 `.pn` 是数字区自身 top16，卡片只额外保留 bottom6；
                // 用通用v14会让46px数字顶端距离过近、底部又比网页更松。
                .padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
        ) {
            Row(
                modifier = Modifier.padding(top = 16.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    latencyMs?.toIntOrNull()?.let { "%.1f".format(it / 1000f) } ?: "—",
                    // 原型 .big 是 46px 等宽且略收紧，延迟是设置页的视觉锚点。
                    fontSize = if (latencyMs == null) 20.sp else 40.sp,
                    color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ink,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = (-.04).sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                )
                Spacer(Modifier.width(6.dp))
                Text("秒", fontSize = 14.sp, color = GlassPalette.Ink3)
            }
            if (latencyMs == null) {
                Text("未测量 · 此格只显示端到端实测值，没有就不猜",
                    fontSize = 12.sp, color = GlassPalette.Ink3)
                Spacer(Modifier.height(8.dp))
            } else Spacer(Modifier.height(14.dp))
            // 这是构成参考而非线性求和：块长与步进本身会重叠。
            LatencyTimeline(lastBlockMs = lastBlockMs, reduceMotion = motionOff)
            Spacer(Modifier.height(8.dp))
            Text("时间轴示意：步进叠在块长内，推理位于块末；总延迟还受系统缓冲影响", fontSize = 11.sp, color = GlassPalette.Ink3)
            // 网页是三条完整 kv 行，不是横向图例；窄屏也能稳定阅读。
            Spacer(Modifier.height(8.dp))
            // 【v224 / C3】每行标明"来源"：是实测、是常量、还是系统回报。
            // 上一轮只写数字不写来源，导致"0.64 s"被当成实测延迟读。
            // 【OPT-A 修】块长/步进改为读用户设置（此前硬编码 0.64/0.54，
            // 半块模式启动后这里仍显示 0.64，误导排查——trace 与 UI 打架两轮）。
            val _blkSec = try { blockSecHalf.toDouble() } catch (_: Throwable) { 0.64 }
            LatencyInfoRow("块长", "%.2f s".format(_blkSec), GlassPalette.Ink)
            LatencyInfoRow("步进", "%.2f s".format(_blkSec - 0.10), GlassPalette.Ink3)
            // 【v223.3 / M3】口径写清楚：这是"每块处理耗时"，不是端到端延迟。
            // 之前这里只写"推理"，与上方"端到端延迟"标题混在一起，
            // 容易被当成延迟总量读。
            LatencyInfoRow(
                "每块处理耗时",
                if (lastBlockMs > 0) "${lastBlockMs} ms" else "—",
                GlassPalette.Primary, last = true,
            )
            Spacer(Modifier.height(6.dp))
            Text("来源：块长/步进=代码常量 BLOCK_SEC/HOP_IN；每块处理耗时=App 内实测；" +
                 "端到端=脉冲回环（本轮未测）", fontSize = 10.sp, color = GlassPalette.Ink3)
        }
        } }

        // ===== 界面材质（网页原型 .sk 四张卡；真实保存偏好） =====
        GlassEntrance(2) { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel2("界面材质")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 移除液态后不再留下第二行半张空卡，三种材质并排，减少页面纵向体积。
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SkinCard("eng", "工程", "细线 · 等宽数字", skin, vm::setGlassSkin)
                SkinCard("frost", "磨砂", "极光背景 · 动态", skin, vm::setGlassSkin)
                SkinCard("clay", "哑光软质", "无模糊 · 最省电", skin, vm::setGlassSkin)
            }
        }
        } }

        // 外观区必须是一个连续的纵向信息组。旧结构把主题 Box 提前关掉，
        // “减弱动效”行落到外层，入场/测量时会与前一个区块争抢空间。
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
                    Text("减弱动效", fontSize = 16.sp, color = GlassPalette.Ink,
                        fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                    Spacer(Modifier.height(2.dp))
                    Text("关闭大部分动画与过渡效果。", fontSize = 13.sp, color = GlassPalette.Ink3)
                }
                // 视觉轨道 48×28，外层热区由 GlassSwitch 保持 48dp；不再用
                // offset 或固定父高度，字体放大时文字会自然占据更多行高。
                GlassSwitch(motionOff) { vm.setGlassReduceMotion(it) }
            }

            // 主题选择独立成下方完整一行，不能与开关卡共享 Row / Box 约束。
            Text("主题", fontSize = 13.sp, color = GlassPalette.Ink2, modifier = Modifier.padding(start = 6.dp))
            HtmlSegmentedTheme(themeMode = themeMode, reduceMotion = motionOff) { mode ->
                vm.setGlassThemeMode(mode)
            }
        } }

        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel2("设备")

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 设备卡同网页 `.pn` 一样直接容纳 `.kv`，行自身已有 14dp
                // 垂直节奏，不应再叠一层 8dp 容器留白。
                .padding(horizontal = 16.dp),
        ) {
            GlassInfoRow("SoC", (soc ?: RoleManager.effectiveSoc() ?: "未知").let { if (it.equals("sm8750", true)) "骁龙 8 Elite（sm8750）" else it })
            GlassInfoRow("Root", rootType)
            // 【v237/R3】只显示引擎实际自报的后端；CPU 是安全回退，不是未启用。
            if (f0Backend != null) {
                GlassInfoRow(
                    "F0 后端",
                    if (f0Backend.equals("CPU", true)) {
                        "CPU · ${f0BackendReason ?: "HTP 对拍未通过"}"
                    } else "HTP",
                )
            }
            // 设置项：HTP 仍可见但在 guard 未通过时拒绝写入正式路径，避免
            // "藏掉选项"造成下一轮又误以为后端未被审计。
            GlassInfoRow(
                "F0 选择",
                "CPU（默认安全） / HTP（对拍通过后可用）",
                onClick = { vm.setF0Backend("htp") },
            )
            if (BuildConfig.DEBUG) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("门限：自适应（实验）", fontSize = 14.sp, color = GlassPalette.Ink)
                        Text("默认当前阈值；开=相对底噪门限，仅下次启动生效", fontSize = 11.sp, color = GlassPalette.Ink3)
                    }
                    GlassSwitch(experimentalAdaptiveGate) { vm.setExperimentalAdaptiveGate(it) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("索引：开（实验）", fontSize = 14.sp, color = GlassPalette.Ink)
                        Text("独立 4 万帧分片；默认关闭，复制失败不会启动", fontSize = 11.sp, color = GlassPalette.Ink3)
                    }
                    GlassSwitch(experimentalIndex) { vm.setExperimentalIndex(it) }
                }
                // 【OPT-A】块长切换：0.64=原版全块 / 0.32=半块流式
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("块长：0.32s 半块流式", fontSize = 14.sp, color = GlassPalette.Ink)
                        Text("关=0.64s 原版；开=低延迟半块，仅下次启动生效", fontSize = 11.sp, color = GlassPalette.Ink3)
                    }
                    GlassSwitch(blockSecHalf == "0.32") { vm.setBlockSec(if (it) "0.32" else "0.64") }
                }
                // 【OPT-B】生产流引擎(RVCStream)块长/前瞻 + 实时延迟测量
                GlassInfoRow(
                    "流式块长 B（帧）",
                    "当前 %d · 点击 37→30→25→20 循环；延迟≈(B+前瞻)×10ms".format(vm.streamBSetting),
                    onClick = { vm.setStreamB(vm.streamBSetting - if (vm.streamBSetting <= 20) -17 else 5) },
                )
                GlassInfoRow(
                    "流式前瞻 FUTURE（帧）",
                    "当前 %d · 点击 12→8→6→4 循环；越小越快、边界质量风险越大".format(vm.streamFutureSetting),
                    onClick = { vm.setStreamFuture(vm.streamFutureSetting - if (vm.streamFutureSetting <= 4) -8 else 2) },
                )
                GlassInfoRow(
                    "测量流引擎延迟",
                    "需引擎运行中；实测稳态每块处理耗时 T_proc",
                    onClick = { vm.measureStreamLatency() },
                )
            }
            // 【v236 / A5】音频边界错误 —— **只在真的出错时出现**。
            //
            // 为什么不常驻：用户明确说过"诊断行很影响观感"，而这一项 99.9%
            // 的时间是 0（健康）。常驻一个永远显示"0 次"的行，只会稀释
            // 真正需要看的 SoC / Root / 版本三行。
            // 但一旦非 0，它必须显眼：这意味着 Kotlin→Python 的音频块
            // 又解释不了了（jarray 事故的签名），模型收到的不是人声。
            // 这正是"存在三周没人发现"要反过来修的：从沉默改成必现。
            val audioErrN = audioErr ?: 0
            if (audioErrN > 0) {
                GlassInfoRow(
                    "音频错误",
                    "本次 $audioErrN 块（$audioErrLast）",
                )
            }
            // 应用内更新：检查 → 更新说明 → 下载（多镜像 + SHA-256）→ 系统安装器
            UpdateRow()
            // 项目入口：仓库 / 发布页（真实应用该有的“关于”链接）
            val ctx = androidx.compose.ui.platform.LocalContext.current
            GlassInfoRow("GitHub 仓库", "github.com/weijievpl/whale-vc", onClick = {
                runCatching {
                    ctx.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://github.com/weijievpl/whale-vc"),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            })
            GlassInfoRow("发布与更新日志", "releases", onClick = {
                runCatching {
                    ctx.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://github.com/weijievpl/whale-vc/releases"),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            })
            GlassInfoRow(
                "版本", "${vm.core.appVersionName()} · ${BuildConfig.GIT_BUILD_METADATA}", last = true,
                onClick = {
                    taps++
                    if (taps >= 5 && BuildConfig.DEBUG) { taps = 0; onOpenDebug() }
                })
        }
        } }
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
    val outerShape = GlassPalette.PillShape
    val thumbShape = GlassPalette.PillShape
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            // 网页 clay `.seg` 是内凹轨道；此前仅换色，少了 ins 层次，主题
            // 切换控件仍像普通扁平 segmented control。
            .then(
                if (clay) Modifier.shadow(
                    3.dp,
                    outerShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .38f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .52f),
                ) else Modifier,
            )
            .clip(outerShape)
            .then(if (GlassPalette.skin == "frost") Modifier.glassSmall(outerShape) else Modifier.background(GlassPalette.SurfaceAlt))
            .height(44.dp)
            .padding(4.dp),
    ) {
        val segment = (maxWidth - 8.dp) / 3
        val x by animateDpAsState(
            targetValue = segment * selected,
            animationSpec = if (reduceMotion) snap() else tween(450),
            label = "theme-segment",
        )
        Box(
            modifier = Modifier
                .width(segment)
                .height(36.dp)
                .offset(x = x)
                // shadow 必须在 clip/background 之前：Compose Modifier 是外层
                // 先应用，原来的顺序会把 clay 选中滑块的软影裁在自身内容内，
                // 看起来像普通平面块而不是网页的 s1 凸起实体。
                .then(
                    if (clay) Modifier.shadow(
                        3.dp,
                        thumbShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                    // Frost 的主题 thumb 是 Level 1 控件，不使用外投影；原先
                    // 2dp 灰影在浅色模糊背景上会被放大成一圈脏灰弧。
                    ) else if (GlassPalette.skin == "frost") Modifier else Modifier.shadow(2.dp, thumbShape),
                )
                .clip(thumbShape)
                .then(if (GlassPalette.skin == "frost") Modifier.glassSmall(thumbShape, selected = true) else Modifier.background(GlassPalette.selectedGlassFill()))
                .border(1.dp, GlassPalette.selectedGlassRim(), thumbShape),
        )
        Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { index, label ->
                val active = index == selected
                // 网页 `.seg button` 以 .3s 变色；滑块已经在移动，文字若硬切会
                // 显得先于材质/主题状态落位。
                val segmentTextColor by animateColorAsState(
                    // 未选项也必须可读；Ink3 是说明文字层级，不能用于可操作 tab。
                    targetValue = if (active) GlassPalette.selectedGlassText() else GlassPalette.Ink2,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "theme-segment-text-$index",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .semantics { role = Role.Tab; this.selected = active }
                        .clickable { onPick(modes[index]) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        fontSize = 14.sp,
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
private fun SectionLabel2(label: String) {
    Text(label, fontSize = 13.sp, color = GlassPalette.Ink2,
        // Compose 的 PaddingValues 明确禁止负值；网页的 margin-bottom:-2px
        // 不能直接搬过来，否则进入设置页会抛 IllegalArgumentException。
        // 保持上方 8dp 的标签节奏，底部交给外层 12dp section gap 收敛。
        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp))
}

/** 原型 `.sk button`：四个材质预设卡。真实状态存于 rvc_prefs。 */
@Composable
private fun RowScope.SkinCard(
    id: String,
    title: String,
    sub: String,
    selected: String,
    onPick: (String) -> Unit,
) {
    val on = id == selected
    val clay = GlassPalette.skin == "clay"
    val cardShape = RoundedCornerShape(24.dp)
    val interaction = remember(id) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) .96f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            300, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f),
        ),
        label = "skin-card-press-$id",
    )
    // 原型 `.sk button` 有 .3s transition；选择态的细边框/底材应跟随真实
    // glassSkin 偏好平滑切换，而不是点下去后一帧跳变。
    val cardBackground by animateColorAsState(
        targetValue = when {
            on -> GlassPalette.selectionSurface()
            id == "frost" -> GlassPalette.Surface.copy(alpha = 0.65f)
            else -> GlassPalette.Surface
        },
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "skin-card-background-$id",
    )
    val cardBorder by animateColorAsState(
        // 统一 1dp rim：选中用半透明强调色，而非突兀的实色粗橙框。
        targetValue = if (on) GlassPalette.selectedGlassRim() else GlassPalette.LineStrong,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "skin-card-border-$id",
    )
    Column(
        modifier = Modifier
            .weight(1f)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            // 网页切到 clay 后 `.sk button` 也属于浮起软质实体；此前选择
            // 卡仍是普通平面描边，预览卡与实际选中的暖棕界面割裂。
            .then(
                if (clay) Modifier.shadow(
                    6.dp,
                    cardShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .45f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .62f),
                ) else Modifier,
            )
            .then(if (GlassPalette.skin == "frost") Modifier.glassMaterialCard(cardShape, frostLevel = FrostLevel.Card) else Modifier)
            .clip(cardShape)
            .background(if (GlassPalette.skin == "frost") Color.Transparent else cardBackground)
            .then(if (on) Modifier.glassSelected(cardShape) else Modifier.border(1.dp, cardBorder, cardShape))
            .clickable(interactionSource = interaction, indication = null) {
                onPick(id)
            }
            .padding(10.dp),
    ) {
        // 网页材质卡的 36px preview 不是简单换色；这里把工程网格、磨砂
        // 极光与哑光双向阴影各自画出来，让选择前就能感知材质差异。
        SkinPreview(id, Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.height(6.dp))
        // 网页 `.sk button` 标题是15px，small 为12px；之前14/11会让三张
        // 材质卡在紧凑布局里显得偏轻、与其它15px控制项不在同一层级。
        Text(title, fontSize = 15.sp, color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        Text(sub, fontSize = 12.sp, color = GlassPalette.Ink3)
    }
}

@Composable
private fun SkinPreview(id: String, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        when (id) {
            "frost" -> {
                drawRect(GlassPalette.SurfaceAlt)
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(GlassPalette.Primary.copy(alpha = .92f), Color.Transparent),
                        center = Offset(size.width * .20f, size.height * .30f), radius = size.width * .62f,
                    ),
                    radius = size.width * .62f, center = Offset(size.width * .20f, size.height * .30f),
                )
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(GlassPalette.Aurora().c2.copy(alpha = .72f), Color.Transparent),
                        center = Offset(size.width * .85f, size.height * .72f), radius = size.width * .55f,
                    ),
                    radius = size.width * .55f, center = Offset(size.width * .85f, size.height * .72f),
                )
            }
            "clay" -> {
                // 哑光不是两条不可解释的黑线：以低光泽暖色圆角块 + 很轻的
                // 上亮下暗层表达软质压实感，尺寸与其它两张 preview 一致。
                val inset = 4.dp.toPx()
                val corner = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx())
                drawRoundRect(GlassPalette.SurfaceAlt, cornerRadius = corner)
                drawRoundRect(
                    GlassPalette.ClayPreviewLight.copy(alpha = .30f),
                    topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height * .42f),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    GlassPalette.ClayPreviewDark.copy(alpha = .28f),
                    topLeft = Offset(inset, size.height * .54f),
                    size = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height * .30f),
                    cornerRadius = corner,
                )
            }
            else -> {
                drawRect(GlassPalette.SurfaceAlt)
                val step = 7.dp.toPx()
                var x = 0f
                while (x <= size.width) { drawLine(GlassPalette.LineStrong, Offset(x, 0f), Offset(x, size.height), .6.dp.toPx()); x += step }
                var y = 0f
                while (y <= size.height) { drawLine(GlassPalette.LineStrong, Offset(0f, y), Offset(size.width, y), .6.dp.toPx()); y += step }
            }
        }
        drawRoundRect(GlassPalette.cardBorder, cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()), style = Stroke(.8.dp.toPx()))
    }
}

/** 块长与步进并非串联：用重叠时间轴避免三段首尾相加的误导。 */
@Composable
private fun LatencyTimeline(lastBlockMs: Long, reduceMotion: Boolean) {
    // Real units drive every position: 640ms block, 540ms hop overlaps from t=0,
    // inference begins at the block end. No hard-coded dp offsets.
    val blockMs = 640f
    val hopMs = 540f
    val inferenceMs = lastBlockMs.coerceAtLeast(0L).toFloat()
    val totalMs = (blockMs + inferenceMs).coerceAtLeast(760f)
    BoxWithConstraints(Modifier.fillMaxWidth().height(24.dp)) {
        fun fraction(ms: Float) = (ms / totalMs).coerceIn(.04f, 1f)
        val blockWidth = maxWidth * fraction(blockMs)
        val hopWidth = maxWidth * fraction(hopMs)
        val inferenceWidth = maxWidth * fraction(if (inferenceMs > 0f) inferenceMs else 40f)
        val inferenceStart = maxWidth * fraction(blockMs)
        Box(Modifier.width(blockWidth).height(7.dp).align(Alignment.TopStart)
            .clip(RoundedCornerShape(4.dp)).background(GlassPalette.Ink.copy(alpha = .22f)))
        Box(Modifier.width(hopWidth).height(7.dp).align(Alignment.TopStart)
            .clip(RoundedCornerShape(4.dp)).background(GlassPalette.Ink2.copy(alpha = .34f)))
        Box(Modifier.width(inferenceWidth).height(7.dp).align(Alignment.TopStart)
            .offset(x = inferenceStart, y = 11.dp).clip(RoundedCornerShape(4.dp))
            .background(GlassPalette.Primary.copy(alpha = if (inferenceMs > 0f) .58f else .22f)))
    }
}

@Composable
private fun RowScope.LatSeg(weight: Float, color: Color, reduceMotion: Boolean) {
    // 网页 `.lat i` 在进入时从左向右生长；这里不伪造延迟值，仅动画真实
    // 分段自身的已计算比例。减弱动效时立即落位。
    val visibleWeight by animateFloatAsState(
        targetValue = weight.coerceAtLeast(.05f),
        animationSpec = if (reduceMotion) snap() else tween(900, delayMillis = 150),
        label = "latency-segment",
    )
    Box(
        Modifier.weight(visibleWeight).height(8.dp)
            .clip(RoundedCornerShape(4.dp)).background(color),
    )
}

@Composable
private fun LatencyInfoRow(label: String, value: String, color: Color, last: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(8.dp).height(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color))
            Spacer(Modifier.width(9.dp))
            Text(label, fontSize = 15.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 13.sp, color = GlassPalette.Ink2, fontFamily = FontFamily.Monospace)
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
                // 网页 `.kv` 是 14px 上下空间，设置设备卡之前只有 8dp，
                // 三行信息挤在一起且没有网页的分隔节奏。
                .padding(vertical = 14.dp)
                .let { if (onClick != null) it.clickable { onClick() } else it },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = 15.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = GlassPalette.Ink2)
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}
