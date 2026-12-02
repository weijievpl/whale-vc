package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.snap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import java.util.Locale

/**
 * 【v0.4.20a / 磨砂玻璃 UI】总线页（原型首页 frost 复刻，真实数据）。
 *
 * 数据源（全部真实，无演示值）：
 *   halActive / injectRunning / engineStats / injectStats / notice
 *   AppAudioPreview.inputLevel / outputLevel（新增电平字段）
 *   roles + currentRoleId（当前角色名与参数）
 *   _injectTargets（注入路数）
 *   captureSourceName / rootType
 */
@Composable
fun GlassBusScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoModel: () -> Unit,
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val inputLevel by vm.inputLevel.collectAsStateWithLifecycle()
    val outputLevel by vm.outputLevel.collectAsStateWithLifecycle()
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val injectStats by vm.injectStats.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val captureName by vm.captureSourceName.collectAsStateWithLifecycle()
    // 【v224 / R2】执行路径（HTP / CPU + 失败原因）。来源是引擎自报的 engineInfo，
    // 不新增业务状态，只是把已有字符串解析成三个字段。
    val engineMode by vm.engineMode.collectAsStateWithLifecycle()
    val engineCtxOk by vm.engineCtxOk.collectAsStateWithLifecycle()
    val engineFailReason by vm.engineFailReason.collectAsStateWithLifecycle()

    val running = halActive
    val heroClay = GlassPalette.skin == "clay"
    val curRole = roles.firstOrNull { it.modelId == currentRoleId } ?: roles.firstOrNull()
    // 原型 body.run .hero：边框与环境光以 600ms 进入；只由真实引擎状态驱动。
    val heroBorder by animateColorAsState(
        // clay `.pn` 明确没有 border；运行态的强调色仍由环境光和流程状态
        // 表达，不能把工程/磨砂的卡片轮廓带进软质 Hero。
        targetValue = when {
            heroClay -> Color.Transparent
            running -> GlassPalette.Primary.copy(alpha = .45f)
            else -> GlassPalette.cardBorder
        },
        animationSpec = if (LocalGlassReduceMotion.current) {
            androidx.compose.animation.core.snap()
        } else {
            tween(600)
        },
        label = "hero-border",
    )

    // StateFlow 每秒输入真实 RMS；WaveCanvas 在帧循环中平滑插值，保持网页 60fps 的运动感。
    // A stopped engine must never render stale RMS/peak values from the previous run.
    val inLevel = if (running) inputLevel else 0f
    val outLevel = if (running) outputLevel else 0f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ===== 顶栏 =====
        GlassEntrance(0) {
            val captureActive = running
            // 机架可以旁路，变声仍可运行；因此不能再把四个节点都错误地绑定到 halActive。
            val voiceActive = captureActive
            val injectActive = voiceActive && injectRunning && injectTargets.isNotEmpty()
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("总线", fontSize = GlassPalette.Compact.PageTitle.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Spacer(Modifier.weight(1f))
                GlassChip(
                    "Root · ${vm.rootType.collectAsStateWithLifecycle().value}",
                    ok = true,
                )
            }
        }

        // ===== hero 卡（角色 + 波形 + 启停按钮） =====
        val heroElevation by androidx.compose.animation.core.animateDpAsState(
            targetValue = when {
                running -> 18.dp
                heroClay -> 10.dp
                else -> 0.dp
            },
            animationSpec = if (LocalGlassReduceMotion.current) {
                androidx.compose.animation.core.snap()
            } else {
                tween(600)
            },
            label = "hero-elevation",
        )
        GlassEntrance(1) { Column(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = heroElevation,
                    shape = RoundedCornerShape(GlassPalette.RHero.dp),
                    ambientColor = if (heroClay) GlassPalette.ClayShadow.copy(alpha = .62f)
                    else GlassPalette.Primary.copy(alpha = .24f),
                    spotColor = if (running) GlassPalette.Primary.copy(alpha = .34f)
                    else if (heroClay) GlassPalette.ClayShadow
                    else Color.Transparent,
                )
                .clip(RoundedCornerShape(GlassPalette.RHero.dp))
                // Hero 与普通 frost 卡共享同一材质管线。旧版在共享模糊
                // Surface 上又单独补了一张半透明背景和第二条 border，导致
                // 截图里的“卡里再套一张白卡”。
                .then(
                    if (GlassPalette.skin == "frost") Modifier.frostBackdrop(
                        RoundedCornerShape(GlassPalette.RHero.dp),
                        heroBorder,
                        FrostLevel.Hero,
                    ) else Modifier
                        .background(GlassPalette.heroSurface())
                        .border(1.dp, heroBorder, RoundedCornerShape(GlassPalette.RHero.dp)),
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 网页 `.role` 本身没有第二层卡片或额外内边距：仅 40dp 头像、12dp
            // 间距与内容，避免此前 Compose 多出一层 58dp 高的“角色小卡”。
            val roleInteraction = remember { MutableInteractionSource() }
            val rolePressed by roleInteraction.collectIsPressedAsState()
            val roleScale by animateFloatAsState(
                targetValue = if (rolePressed) .98f else 1f,
                animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(180),
                label = "bus-role-press",
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { scaleX = roleScale; scaleY = roleScale }
                    .clickable(interactionSource = roleInteraction, indication = null) { onGoModel() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 原型首页 #rav 与模型轮播共用同一角色视觉，不应退回音乐符号。
                // 真实头像存在就裁切显示；不存在才走 RoleAvatar 的名字渐变回退。
                RoleAvatarView(
                    name = curRole?.name ?: "?",
                    dir = curRole?.dir,
                    size = 40.dp,
                    corner = GlassPalette.RSm.dp,
                    revision = avatarRevision,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(curRole?.name ?: "未选择模型", fontSize = 16.sp,
                        color = GlassPalette.Ink,
                        fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                    if (curRole == null) {
                        Text("去模型页选择", fontSize = 12.sp, color = GlassPalette.Ink3)
                    } else {
                        Box(Modifier.padding(top = 5.dp)) {
                            ProParamChips(
                                key = formatSigned(vm.paramsKey()),
                                idx = "%.2f".format(vm.paramsIdx()),
                                rms = "%.2f".format(vm.paramsRms()),
                            )
                        }
                    }
                }
                Text("›", fontSize = 18.sp, color = GlassPalette.Ink3)
            }
            // 波形
            // 原型：波形不是一个裸画布，而是**内凹玻璃槽**；未运行时槽还在，
            // 中间浮一颗「引擎待命」胶囊——空态不该看起来像坏了。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(GlassPro.wellBackground())
                    .border(1.dp, GlassPro.wellBorder(), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                WaveCanvas(
                    inputLevel = inLevel, outputLevel = outLevel,
                    running = running, accent = GlassPalette.Primary,
                    modifier = Modifier.fillMaxWidth().height(104.dp),
                )
                if (!running) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (GlassPalette.themeMode == "light") Color(0xF2FFFFFF)
                                else Color(0x33FFFFFF)
                            )
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            "引擎待命 · 点击下方启动变声",
                            fontSize = 12.sp,
                            color = GlassPalette.Ink2,
                        )
                    }
                }
            }
            // 网页 `.mm` 是两列并排，而非两行。该点会直接决定 hero 的高度和
            // 视觉密度；每列内部仍只展示真实 RMS。
            val animIn by animateFloatAsState(
                inLevel.coerceIn(0f, 1f), tween(GlassPalette.DurFast), label = "in")
            val animOut by animateFloatAsState(
                outLevel.coerceIn(0f, 1f), tween(GlassPalette.DurFast), label = "out")
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                BusMeter("输入", levelToDb(inLevel), animIn, running, false, Modifier.weight(1f))
                BusMeter("输出", levelToDb(outLevel), animOut, running, true, Modifier.weight(1f))
            }
            // 启停主按钮（原型 .go）
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val goInteraction = androidx.compose.runtime.remember { MutableInteractionSource() }
            val goPressed by goInteraction.collectIsPressedAsState()
            val reduceMotion = LocalGlassReduceMotion.current
            val goScale by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (goPressed) .97f else 1f,
                animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else {
                    androidx.compose.animation.core.tween(
                        250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                    )
                },
                label = "bus-go-press",
            )
            // 原型 `.go` 在 run 状态变换时以 .35s 改变背景和文字颜色；状态仍
            // 完全由真实 halActive 派生，动画只消除异步回调到达时的硬切。
            val clay = GlassPalette.skin == "clay"
            val goBackground by animateColorAsState(
                // 网页 clay `.go` 停止态是浮起 s1，而 frost/engineering 才以
                // Ink 作为深色主按钮。沿用 Ink 会让暖棕主题突然出现黑色块。
                targetValue = when {
                    // 原型：运行中切成"深色沉稳停机条"，与未运行的暖珊瑚彻底区分，
                    // 眯眼/灰度下也能一眼看出状态（不只是换个色号）。
                    running -> if (clay) GlassPalette.Ink else Color(0xFF14161F)
                    clay -> GlassPalette.Surface
                    else -> GlassPalette.Primary.copy(alpha = .78f)
                },
                animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(350),
                label = "bus-go-background",
            )
            val goContentColor by animateColorAsState(
                targetValue = when {
                    running -> Color.White
                    clay -> GlassPalette.Ink
                    else -> Color.White
                },
                animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(350),
                label = "bus-go-content",
            )
            val goShadow by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (clay && running) 12f else if (clay) 7f else 0f,
                animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(350),
                label = "bus-go-clay-shadow",
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(GlassPalette.Compact.PrimaryButtonHeight.dp)
                    .then(
                        if (clay) Modifier.shadow(
                            goShadow.dp,
                            RoundedCornerShape(GlassPalette.RHero.dp),
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .62f),
                            spotColor = if (running) GlassPalette.Primary.copy(alpha = .46f)
                            else GlassPalette.ClayShadow,
                        ) else Modifier,
                    )
                    .graphicsLayer { scaleX = goScale; scaleY = goScale }
                    .clip(GlassPalette.PillShape).background(goBackground)
                    .clickable(interactionSource = goInteraction, indication = null) {
                        scope.launch(Dispatchers.Main) { vm.setHalActive(!running) }
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BusActionGlyph(
                    running = running,
                    color = goContentColor,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (running) "停止变声" else "启动变声",
                    fontSize = 15.sp,
                    color = goContentColor,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                )
            }
        } }

        // ===== 流程图（采集→机架→变声→注入，真实状态上色） =====
        val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
        GlassEntrance(2) { Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 网页 `.flow` 是 top16 / horizontal14 / bottom14；此前两侧
                // 对称14会让第一排节点相对 Hero 少2dp 顶部呼吸。
                .padding(start = 14.dp, top = 16.dp, end = 14.dp, bottom = 14.dp),
        ) {
            val captureActive = running
            // 机架可以旁路，变声仍可运行；因此不能再把四个节点都错误地绑定到 halActive。
            val voiceActive = captureActive
            val injectActive = voiceActive && injectRunning && injectTargets.isNotEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowNode("mic", "采集", "48k", active = captureActive)
                FlowConnector(captureActive, delayMillis = 0, modifier = Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode("sliders", "机架", if (rackEnabled) "开" else "旁路", active = captureActive && rackEnabled)
                FlowConnector(voiceActive, delayMillis = 200, modifier = Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode(
                    "wave", "变声",
                    if (inferenceBlockMs > 0L) "${inferenceBlockMs}ms" else "—",
                    active = voiceActive,
                )
                FlowConnector(injectActive, delayMillis = 400, modifier = Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode("speaker", "注入", "×${injectTargets.size} 类", active = injectActive)
            }
        } }

        // ===== 状态 2×2 格（真实数据） =====
        GlassEntrance(3) { Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard(),
        ) {
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    StatusTile("音频引擎",
                        if (running) "运行中" else "未运行", on = running)
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(GlassPalette.cardBorder))
                Box(Modifier.weight(1f)) {
                    StatusTile("注入通道",
                        if (injectRunning) "已注册" else "未启用", on = injectRunning)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.cardBorder))
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    StatusTile("引擎输出",
                        if (running) engineStats else "未运行", on = running)
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(GlassPalette.cardBorder))
                Box(Modifier.weight(1f)) {
                    StatusTile("注入送达",
                        when {
                            !running -> "引擎未运行"
                            injectRunning -> injectStats
                            else -> "未注入"
                        }, on = running && injectRunning)
                }
            }
            // 【v224 / R2】执行路径一行：必须一眼看出是不是真在跑 HTP，
            // 以及四个 ctx 都加载成功没有。失败要说清缺什么/错什么码，
            // 不允许只显示一个模糊的"运行中"。
            // 组件链：GlassAppShell → GlassBusScreen → EngineModeLine
            Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.cardBorder))
            EngineModeLine(
                mode = engineMode,
                ctxOk = engineCtxOk,
                failReason = engineFailReason,
            )
        } }

    }
}

private fun formatSigned(value: Int): String = if (value > 0) "+$value" else value.toString()

/**
 * 【v224 / R2】执行路径一行。
 *
 * 显示规则（必须能一眼判断"到底在跑什么"）：
 *   · HTP 且四个 ctx 全 OK  → 「mode=HTP（ctxOk=4/4）」＋ 珊瑚色
 *   · HTP 但 ctx 不全        → 「mode=HTP（ctxOk=3/4）· 缺 xxx」＋ 琥珀色
 *   · CPU 回退              → 「mode=CPU（原因：…）」＋ 危险色
 *   · 引擎未运行            → 「未运行」＋ 弱化色
 *
 * 为什么不做成自动推断：引擎自报的 mode 字符串本身已经包含 `HTP(...)` /
 * `ORT(CPU)`，再叠加推断规则容易与真实状态脱节（v219/v220 的教训）。
 * 这里只做**忠实呈现**，不猜。
 */
@Composable
private fun EngineModeLine(mode: String?, ctxOk: String?, failReason: String?) {
    val isHtp = mode?.contains("HTP", ignoreCase = true) == true
    val isCpu = mode?.contains("CPU", ignoreCase = true) == true
    val parts = ctxOk?.split('/')
    val okCount = parts?.getOrNull(0)?.toIntOrNull() ?: -1
    val totCount = parts?.getOrNull(1)?.toIntOrNull() ?: -1
    val allCtxOk = okCount >= 0 && okCount == totCount

    var text: String
    var color: androidx.compose.ui.graphics.Color
    if (mode == null) {
        text = "执行路径 —（引擎未启动）"
        color = GlassPalette.Ink3
    } else if (isHtp && allCtxOk) {
        text = "mode=HTP（ctxOk=$ctxOk）"
        color = GlassPalette.Primary
    } else if (isHtp && ctxOk != null) {
        text = "mode=HTP（ctxOk=$ctxOk）" + (failReason?.let { " · $it" } ?: " · 有 ctx 未加载")
        color = GlassPalette.Warn
    } else if (isHtp) {
        text = "mode=HTP"
        color = GlassPalette.Primary
    } else if (isCpu) {
        text = "mode=CPU（原因：" + (failReason ?: "HTP ctx 不可用") + "）"
        color = GlassPalette.Danger
    } else {
        text = "mode=$mode"
        color = GlassPalette.Ink3
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.width(7.dp).height(7.dp)) {
            drawCircle(color)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            fontSize = 11.5.sp,
            color = color,
            fontFamily = FontFamily.Monospace,
            maxLines = 2,
        )
    }
}

/** 原型 #i-play / #i-stop：按钮状态由真实 halActive 决定，图标不承担控制逻辑。 */
@Composable
private fun BusActionGlyph(running: Boolean, color: Color) {
    Canvas(Modifier.width(22.dp).height(22.dp)) {
        if (running) {
            drawRoundRect(
                color = color,
                topLeft = Offset(size.width * .25f, size.height * .25f),
                size = androidx.compose.ui.geometry.Size(size.width * .50f, size.height * .50f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
            )
        } else {
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(size.width * .30f, size.height * .18f)
                lineTo(size.width * .78f, size.height * .50f)
                lineTo(size.width * .30f, size.height * .82f)
                close()
            }
            drawPath(path, color)
        }
    }
}

/** 原型 `.m`：标签/数值同行，4dp 电平条占下一整行。 */
@Composable
private fun BusMeter(
    label: String,
    db: String,
    level: Float,
    running: Boolean,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 12.sp, color = GlassPalette.Ink2)
            Text(
                db,
                fontSize = 12.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = if (running) GlassPalette.Ink else GlassPalette.Ink3,
            )
        }
        ProVuBar(level, accent)
    }
}
