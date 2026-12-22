package com.rvc.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.20a / 磨砂玻璃 UI】通用组件库。
 * 全部按原型（RVC Mobile.html frost 皮肤）规格实现，数据一律真实接入。
 */

/**
 * 区块错峰入场。【去 AI 味 G5】只在冷启动首屏播放一次（[EntrancePolicy]）：之后切 Tab、首次进入其它页
 * 一律零延迟直出，不再每页一串淡入上浮；减弱动效时从不播放。
 */
@Composable
fun GlassEntrance(index: Int, content: @Composable () -> Unit) {
    // 纯平档也直接出内容：淡入要把每一段先画进离屏缓冲，正是这一档要省掉的。
    val reduceMotion = LocalGlassReduceMotion.current || GlassPalette.flatMaterial()
    val animate = remember { EntrancePolicy.shouldAnimate(android.os.SystemClock.uptimeMillis(), reduceMotion) }
    if (!animate) {
        content()
        return
    }
    val state = remember { MutableTransitionState(false).apply { targetState = true } }
    val delay = EntrancePolicy.delayMs(index)
    AnimatedVisibility(
        visibleState = state,
        enter = fadeIn(
            animationSpec = tween(EntrancePolicy.FADE_MS, delayMillis = delay, easing = FastOutSlowInEasing),
        ) + slideInVertically(
            animationSpec = tween(EntrancePolicy.SLIDE_MS, delayMillis = delay, easing = FastOutSlowInEasing),
            initialOffsetY = { 14 },
        ),
        label = "glass-entrance-$index",
    ) { content() }
}

/** Frost 表面按信息层级而非“所有东西都玻璃化”区分。 */
enum class FrostLevel { Control, Card, Hero, Bar }

/** 120Hz 卡片材质：液态玻璃启用轻量顶光渐变与斜向镜面高光边（零离屏模糊），工程/哑光保持纯净实体面。 */
@Composable
fun Modifier.glassMaterialCard(
    shape: RoundedCornerShape? = null,
    frostAlpha: Float = GlassPalette.SurfaceAlpha,
    frostRim: Color = GlassPalette.frostRim(),
    frostLevel: FrostLevel = FrostLevel.Card,
): Modifier {
    val radDp = GlassPalette.cardRadius().dp
    val effectiveShape = shape ?: RoundedCornerShape(radDp)
    return if (GlassPalette.layeredGlass()) {
        this.clip(effectiveShape)
            .background(GlassPalette.liquidGlassCardBrush(), effectiveShape)
            .materialEdge(effectiveShape, rim = 1.dp)
            .border(1.dp, GlassPalette.liquidGlassRimBrush(), effectiveShape)
    } else {
        this.clip(effectiveShape)
            .background(GlassPalette.Surface, effectiveShape)
            .border(1.dp, GlassPalette.LineStrong, effectiveShape)
    }
}

/**
 * 磨砂卡片：半透明表面 + 1px 亮边框 + 顶部高光。
 * 等价原型 `[data-skin=frost] .pn` 规则。
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    alpha: Float = GlassPalette.SurfaceAlpha,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .glassMaterialCard(frostAlpha = alpha)
            .padding(16.dp),
        content = content,
    )
}

/** 紧凑内凹参数微芯片（KEY 0 / IDX 0.95 / RMS 0.25） */
@Composable
fun ParamChip(label: String, value: String, modifier: Modifier = Modifier) {
    val shape = WhaleRadius.Small
    Row(
        modifier = modifier
            .clip(shape)
            .background(GlassPalette.wellBackground())
            .border(.8.dp, GlassPalette.wellBorder(), shape)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink3,
            fontWeight = FontWeight(600),
        )
        Text(
            text = value,
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink,
            fontWeight = FontWeight(600),
            style = WhaleType.Tabular,
        )
    }
}

/**
 * 双波形（WaveScope）：直接铺在主卡上的示波区 + 刻度参考线 + 输入/输出图例 + 待命胶囊。
 * 【T-119】不再套一层内凹槽；输入波（青绿描边）+ 输出波（强调色到藤紫的渐变填充 + 亮顶边），随真实 RMS 起伏；
 * 值只来自真实 RMS：无输入/无输出时波形收敛到中线，绝不捏造波形。
 *
 * 【第一波 3】数据来自 [LiveLevelHistory]（首页叶子组件 20Hz 采样），[drawTick] 只在下面的
 * onDrawBehind 里读取：每次采样只让这块画布重绘，不触发任何重组。旧版左右羽化用的
 * Offscreen + DstIn 离屏遮罩已移除，改为振幅羽化窗 + 参考线水平渐变，零离屏；
 * 路径、画笔都在 drawWithCache 里只建一次，逐帧零分配。
 */
@Composable
fun WaveCanvas(
    history: LiveLevelHistory,
    drawTick: IntState,
    running: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    modeLabel: String? = null,
    modeLabelColor: Color? = null,
) {
    val gridCol = GlassPalette.Line
    val midCol = GlassPalette.LineStrong
    val inCol = GlassPalette.waveInput()
    val endCol = GlassPalette.waveOutputEnd()

    Box(modifier = modifier) {
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                // 上边让出图例一行，波形再大也不压字；中线落在 52dp，待命胶囊按同一条线居中。
                .padding(top = 24.dp, bottom = 8.dp)
                // T-121：自成一层。原来每 50ms 采样一次，整张主卡的字、封面与光晕都要跟着重录一遍。
                .isolateRedraw()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val mid = h / 2f
                    val count = history.points
                    val dx = w / (count - 1)
                    val edge = LiveLevelHistory.EDGE_FRACTION
                    val gridBrush = Brush.horizontalGradient(
                        0f to Color.Transparent, edge to gridCol, 1f - edge to gridCol, 1f to Color.Transparent,
                    )
                    val midBrush = Brush.horizontalGradient(
                        0f to Color.Transparent, edge to midCol, 1f - edge to midCol, 1f to Color.Transparent,
                    )
                    val ampScale = h * 0.42f
                    val fillBrush = Brush.verticalGradient(
                        listOf(accent.copy(alpha = .56f), accent.copy(alpha = .16f), endCol.copy(alpha = .48f)),
                        startY = mid - ampScale,
                        endY = mid + ampScale,
                    )
                    val hair = 1.dp.toPx()
                    val tickHalf = 3.dp.toPx()
                    val idleDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                    val edgeStroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
                    val inputStroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round)
                    val inputArea = Path()
                    val outputArea = Path()
                    val outputTop = Path()
                    val outputTopBrush = Brush.horizontalGradient(listOf(accent, endCol, accent))
                    val inputCol = inCol.copy(alpha = .86f)
                    onDrawBehind {
                        // 绘制阶段读取：每次 20Hz 采样只让这块画布重绘，整页零重组。
                        drawTick.intValue
                        // 淡水平 dB 参考线（两端渐隐，替代离屏羽化）
                        drawLine(gridBrush, Offset(0f, h * .22f), Offset(w, h * .22f), hair * .7f)
                        drawLine(gridBrush, Offset(0f, h * .78f), Offset(w, h * .78f), hair * .7f)
                        drawLine(midBrush, Offset(0f, mid), Offset(w, mid), hair, pathEffect = if (!running) idleDash else null)
                        // 水平时间刻度微点
                        val tickStep = w / 8f
                        for (k in 1..7) {
                            val tx = tickStep * k
                            drawLine(gridCol, Offset(tx, mid - tickHalf), Offset(tx, mid + tickHalf), hair * .8f)
                        }
                        if (running) {
                            buildScopeRibbon(history, output = false, area = inputArea, top = null, mid = mid, dx = dx, ampScale = ampScale)
                            drawPath(inputArea, inputCol, style = inputStroke)
                            buildScopeRibbon(history, output = true, area = outputArea, top = outputTop, mid = mid, dx = dx, ampScale = ampScale)
                            drawPath(outputArea, fillBrush)
                            drawPath(outputTop, outputTopBrush, style = edgeStroke)
                        }
                    }
                },
        )

        // 顶部示波微图例（输入/输出 + 模式徽标）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(10.dp).height(2.dp).clip(CircleShape).background(inCol))
            Spacer(Modifier.width(4.dp))
            Text("输入", fontSize = WhaleType.Micro, color = GlassPalette.Ink2, fontWeight = FontWeight(500))
            Spacer(Modifier.width(12.dp))
            Box(Modifier.width(10.dp).height(2.5.dp).clip(CircleShape).background(accent))
            Spacer(Modifier.width(4.dp))
            Text("输出", fontSize = WhaleType.Micro, color = GlassPalette.Ink2, fontWeight = FontWeight(500))
            // T-106：模式徽标自己占满剩余宽度并右对齐、左侧固定留白——长标签只会在自己的格子里省略，
            // 不会再把「输出」和标签挤成「输出变声启动失败…」一串（旧写法 Spacer(weight) 被长文本挤成 0 宽）。
            Text(
                text = modeLabel ?: if (running) "48 kHz · LIVE" else "48 kHz · 待命",
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                fontSize = WhaleType.Micro,
                color = modeLabelColor ?: if (running) GlassPalette.PrimaryInk else GlassPalette.Ink2,
                fontWeight = FontWeight(600),
                style = WhaleType.Tabular,
                // 第一波 1b：启动进度（如「原生角色就绪：长音色名 · 300ms」）也走这里，单行省略不挤图例。
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 待命居中胶囊（三材质自适应底色，消灭空洞感且绝不伪造假波形）
        if (!running) {
            val pillShape = GlassPalette.PillShape
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(top = 16.dp)
                    .clip(pillShape)
                    .background(GlassPalette.pillFloatingSurface())
                    .border(.8.dp, GlassPalette.wellBorder(), pillShape)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Canvas(Modifier.size(8.dp)) {
                    drawCircle(GlassPalette.Primary.copy(alpha = .24f), radius = size.minDimension * .5f)
                    drawCircle(GlassPalette.Primary, radius = size.minDimension * .26f)
                }
                Text(
                    if (modeLabelColor == null) "启动后显示实时波形" else "等待重新启动",
                    fontSize = WhaleType.Micro,
                    color = GlassPalette.Ink2,
                    fontWeight = FontWeight(500),
                )
            }
        }
    }
}

/** dB 文案：以 -60dBFS 作为显示下限 */
fun levelToDb(v: Float): String =
    if (v > 0.001f) "%.1f dB".format(20 * kotlin.math.log10(v + 1e-9))
    else "−∞ dB"

/** 示波器振幅的最小像素：静音时保留一条细线。 */
private const val MIN_SCOPE_AMP_PX = 1.2f

/** 振幅（像素）：显示增益 × 两端羽化窗，最小保留一条细线。 */
private fun LiveLevelHistory.scopeAmp(k: Int, output: Boolean, ampScale: Float): Float {
    val v = if (output) outputAt(k) else inputAt(k)
    return (LiveLevelHistory.displayGain(v) * ampScale * LiveLevelHistory.edgeWindow(k, points))
        .coerceAtLeast(MIN_SCOPE_AMP_PX)
}

/**
 * 把电平历史铺成上下对称的丝带：上沿从最旧（左）到最新（右），下沿镜像返回；
 * 以采样点为控制点、相邻点中点为端点做二次曲线平滑。只 reset 并追加到传入的 Path，零分配。
 */
internal fun buildScopeRibbon(
    history: LiveLevelHistory,
    output: Boolean,
    area: Path,
    top: Path?,
    mid: Float,
    dx: Float,
    ampScale: Float,
) {
    val n = history.points
    area.reset()
    top?.reset()
    var px = 0f
    var pa = history.scopeAmp(0, output, ampScale)
    area.moveTo(px, mid - pa)
    top?.moveTo(px, mid - pa)
    for (k in 1 until n) {
        val x = k * dx
        val a = history.scopeAmp(k, output, ampScale)
        val mx = (px + x) / 2f
        val my = mid - (pa + a) / 2f
        area.quadraticTo(px, mid - pa, mx, my)
        top?.quadraticTo(px, mid - pa, mx, my)
        px = x
        pa = a
    }
    area.lineTo(px, mid - pa)
    top?.lineTo(px, mid - pa)
    area.lineTo(px, mid + pa)
    for (k in n - 2 downTo 0) {
        val x = k * dx
        val a = history.scopeAmp(k, output, ampScale)
        val mx = (px + x) / 2f
        val my = mid + (pa + a) / 2f
        area.quadraticTo(px, mid + pa, mx, my)
        px = x
        pa = a
    }
    area.lineTo(px, mid + pa)
    area.close()
}

/**
 * 16 段精密 LED 玻璃电平表（带峰值保持刻度）：
 * 空闲时仍保留内凹分段玻璃槽位，呈现真实专业音频台质感；
 * 仅对真实 RMS 响应，绝不捏造电平。
 *
 * 【第一波 3】显示值与峰值来自 [LiveLevelHistory]（20Hz：起音即时、回落平滑、峰值保持），
 * [drawTick] 只在 Canvas 绘制阶段读取：每次采样只重绘这一条电平，不重组；
 * 不再用 animateFloatAsState 在组合里逐帧推进。
 */
@Composable
fun LevelBar(history: LiveLevelHistory, drawTick: IntState, accent: Boolean, segments: Int = 16) {
    val grooveBg = GlassPalette.meterGrooveBg()
    val unlitCol = GlassPalette.meterUnlitSegment()
    val okCol = GlassPalette.Ok
    val warnCol = GlassPalette.Warn
    // T-119：过载段固定用危险色，不跟着强调色变；输入段与波形里的输入线同色。
    val hotCol = GlassPalette.Danger
    val inputCol = GlassPalette.waveInput()

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(WhaleRadius.Pill)
            .background(grooveBg)
            .padding(horizontal = 2.dp, vertical = 2.dp),
    ) {
        // 绘制阶段读取：每次 20Hz 采样只重绘这条电平，不触发重组。
        drawTick.intValue
        val displayed = if (accent) history.outputMeter else history.inputMeter
        val peak = if (accent) history.outputPeak else history.inputPeak
        val gap = 2.dp.toPx()
        val segW = ((size.width - gap * (segments - 1)) / segments).coerceAtLeast(1f)
        val segH = size.height
        val cr = CornerRadius(1.5.dp.toPx())
        val litCount = (displayed * segments).toInt()
        val peakIdx = if (peak > 0.04f) ((peak * segments).toInt() - 1).coerceIn(0, segments - 1) else -1

        for (i in 0 until segments) {
            val frac = (i + 1).toFloat() / segments
            val litColor = if (accent) {
                when {
                    frac <= 0.62f -> okCol
                    frac <= 0.84f -> warnCol
                    else -> hotCol
                }
            } else {
                when {
                    frac <= 0.62f -> inputCol
                    frac <= 0.84f -> okCol
                    else -> warnCol
                }
            }
            val isLit = i < litCount
            val isPeak = i == peakIdx && !isLit
            val color = when {
                isLit -> litColor
                isPeak -> litColor.copy(alpha = .78f)
                else -> unlitCol
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(i * (segW + gap), 0f),
                size = Size(segW, segH),
                cornerRadius = cr,
            )
        }
    }
}

private val TileWashDraw: CacheDrawScope.(Color) -> DrawResult = { wash ->
    val fade = Brush.verticalGradient(listOf(wash, wash.copy(alpha = 0f)))
    onDrawBehind { drawRect(fade) }
}

/** 状态格（2×2 语义状态矩阵）：图标 + 轻语义柔光 + 等宽数字（tnum），不单靠颜色区分状态。颜色随读数当场换，不逐帧过渡。 */
@Composable
fun StatusTile(label: String, value: String, on: Boolean, warn: Boolean = false) {
    val valueColor = when {
        warn -> GlassPalette.WarnInk
        on -> GlassPalette.OkInk
        else -> GlassPalette.Ink2
    }
    val wash = when {
        warn -> GlassPalette.warnSoft()
        on -> GlassPalette.okSoft()
        else -> null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (wash == null) Modifier else Modifier.drawCached(wash, TileWashDraw))
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            StatusGlyph(on = on, warn = warn)
            Text(label, fontSize = WhaleType.Micro, color = GlassPalette.Ink3, fontWeight = FontWeight(500))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            fontSize = WhaleType.Body,
            fontWeight = FontWeight(600),
            style = WhaleType.Tabular,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class StatusMark(val on: Boolean, val warn: Boolean, val ink: Color)

private val StatusMarkDraw: CacheDrawScope.(StatusMark) -> DrawResult = { mark ->
    val w = size.width
    val h = size.height
    val line = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val ring = Stroke(1.3.dp.toPx())
    val soft = mark.ink.copy(alpha = .20f)
    val faint = mark.ink.copy(alpha = .55f)
    val figure = Path().apply {
        if (mark.warn) {
            moveTo(w * .50f, h * .12f)
            lineTo(w * .88f, h * .84f)
            lineTo(w * .12f, h * .84f)
            close()
        } else {
            moveTo(w * .26f, h * .52f)
            lineTo(w * .44f, h * .70f)
            lineTo(w * .76f, h * .34f)
        }
    }
    onDrawBehind {
        when {
            mark.warn -> {
                drawPath(figure, soft)
                drawPath(figure, mark.ink, style = line)
            }
            mark.on -> {
                drawCircle(soft, radius = w * .46f)
                drawPath(figure, mark.ink, style = line)
            }
            else -> drawCircle(faint, radius = w * .34f, style = ring)
        }
    }
}

/** 非纯色语义状态微图标：○ 待命 / ✓ 正常活跃 / ▲ 需注意 */
@Composable
private fun StatusGlyph(on: Boolean, warn: Boolean) {
    val ink = when {
        warn -> GlassPalette.Warn
        on -> GlassPalette.Ok
        else -> GlassPalette.Ink3
    }
    Spacer(Modifier.size(12.dp).drawCached(StatusMark(on, warn, ink), StatusMarkDraw))
}

/** 信号链路节点四态：待命 / 活跃 / 旁路（虚线） / 故障（红圈感叹号） */
enum class FlowNodeState { Idle, Active, Bypass, Fault }

/** 节点圆底与圆环；两种颜色都在渐变，只在绘制阶段读。[bevel] 不为空时是哑光待命态的立体圆环。 */
private data class FlowRing(val state: FlowNodeState, val fill: State<Color>, val rim: State<Color>, val bevel: Pair<Color, Color>?)

private val FlowRingDraw: CacheDrawScope.(FlowRing) -> DrawResult = { ring ->
    val lit = ring.state == FlowNodeState.Active || ring.state == FlowNodeState.Fault
    val width = if (lit) 1.6.dp.toPx() else 1.2.dp.toPx()
    val radius = size.minDimension / 2f - width / 2f
    val dash = if (ring.state == FlowNodeState.Bypass) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null
    val line = Stroke(width = width, pathEffect = dash)
    val bevel = ring.bevel?.let { (top, foot) -> Brush.linearGradient(listOf(top, Color.Transparent, foot)) }
    val bevelLine = Stroke(width = 1.3.dp.toPx())
    onDrawBehind {
        drawRect(ring.fill.value)
        if (bevel != null) drawCircle(bevel, radius, style = bevelLine) else drawCircle(ring.rim.value, radius, style = line)
    }
}

/** 节点右上角的 ✓ / ! 角标。 */
private data class FlowBadge(val fault: Boolean, val ink: Color)

private val FlowBadgeDraw: CacheDrawScope.(FlowBadge) -> DrawResult = { badge ->
    val w = size.width
    val h = size.height
    val line = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val dot = .95.dp.toPx()
    val figure = Path().apply {
        if (badge.fault) {
            moveTo(w * .5f, h * .18f)
            lineTo(w * .5f, h * .58f)
        } else {
            moveTo(w * .18f, h * .52f)
            lineTo(w * .42f, h * .76f)
            lineTo(w * .84f, h * .26f)
        }
    }
    onDrawBehind {
        drawPath(figure, badge.ink, style = line)
        if (badge.fault) drawCircle(badge.ink, radius = dot, center = Offset(w * .5f, h * .80f))
    }
}

/**
 * 流程图节点（采集→机架→变声→注入），支持 4 态非纯色表达与点击直达对应页面。
 * 【T-121】启停时四个节点、三条连线一起渐变，颜色全部只在绘制阶段读：不重组，也不再每帧新建路径与画笔。
 */
@Composable
fun FlowNode(
    icon: String,
    label: String,
    sub: String,
    active: Boolean,
    state: FlowNodeState = if (active) FlowNodeState.Active else FlowNodeState.Idle,
    onClick: (() -> Unit)? = null,
) {
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    val light = GlassPalette.themeMode == "light"
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) .93f else 1f,
        animationSpec = if (reduceMotion) snap() else tween(160, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f)),
        label = "flow-node-press-$label",
    )

    val nodeBorder = animateColorAsState(
        targetValue = when (state) {
            FlowNodeState.Active -> GlassPalette.Ok
            FlowNodeState.Fault -> GlassPalette.Danger
            FlowNodeState.Bypass -> GlassPalette.Ink3.copy(alpha = .55f)
            FlowNodeState.Idle -> GlassPalette.flowNodeIdleBorder()
        },
        animationSpec = if (reduceMotion) snap() else tween(280),
        label = "flow-node-border-$label",
    )
    val nodeBackground = animateColorAsState(
        targetValue = when (state) {
            FlowNodeState.Active -> GlassPalette.okSoft()
            FlowNodeState.Fault -> GlassPalette.dangerSoft()
            FlowNodeState.Bypass -> Color.Transparent
            FlowNodeState.Idle -> if (clay) GlassPalette.pillFloatingSurface()
            else if (GlassPalette.skin == "eng") GlassPalette.Surface
            else if (light) Color.White.copy(alpha = .74f)
            else Color.White.copy(alpha = .07f)
        },
        animationSpec = if (reduceMotion) snap() else tween(280),
        label = "flow-node-background-$label",
    )
    val nodeIconColor = animateColorAsState(
        targetValue = when (state) {
            FlowNodeState.Active -> GlassPalette.Ok
            FlowNodeState.Fault -> GlassPalette.Danger
            FlowNodeState.Bypass -> GlassPalette.Ink3
            FlowNodeState.Idle -> GlassPalette.Ink2
        },
        animationSpec = if (reduceMotion) snap() else tween(280),
        label = "flow-node-icon-$label",
    )
    val subColor = when (state) {
        FlowNodeState.Active -> GlassPalette.OkInk
        FlowNodeState.Fault -> GlassPalette.DangerInk
        FlowNodeState.Bypass -> GlassPalette.Ink3
        FlowNodeState.Idle -> GlassPalette.Ink3
    }

    Column(
        modifier = Modifier
            .width(58.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .then(
                if (onClick != null) Modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                else Modifier,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(modifier = Modifier.size(52.dp), contentAlignment = Alignment.Center) {
            val bevel = if (clay && state == FlowNodeState.Idle) GlassPalette.clayBevelTop() to GlassPalette.flowNodeIdleBorder() else null
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .materialShadow(
                        elevation = if (clay && state != FlowNodeState.Bypass) 4.dp else 0.dp,
                        shape = CircleShape,
                        ambient = GlassPalette.ClayShadow.copy(alpha = .38f),
                        spot = GlassPalette.ClayShadow.copy(alpha = .48f),
                    )
                    .clip(CircleShape)
                    .drawCached(FlowRing(state, nodeBackground, nodeBorder, bevel), FlowRingDraw),
                contentAlignment = Alignment.Center,
            ) {
                FlowGlyph(icon, nodeIconColor)
            }

            // 右上角非纯色状态角标（✓ 活跃 / ! 故障）
            if (state == FlowNodeState.Active || state == FlowNodeState.Fault) {
                val badgeBg = if (state == FlowNodeState.Active) GlassPalette.Ok else GlassPalette.Danger
                // T-111：深色主题的绿 / 红都是亮色，白勾压上去看不清；改用卡片底色，与角标外圈同色。
                val badgeInk = if (light) Color.White else GlassPalette.Surface
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-2).dp)
                        .size(17.dp)
                        .clip(CircleShape)
                        .background(badgeBg)
                        .border(1.5.dp, badgeInk, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Spacer(Modifier.size(9.dp).drawCached(FlowBadge(state == FlowNodeState.Fault, badgeInk), FlowBadgeDraw))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            fontSize = WhaleType.Callout,
            color = if (state == FlowNodeState.Bypass) GlassPalette.Ink2 else GlassPalette.Ink,
            fontWeight = FontWeight(600),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = sub,
            fontSize = WhaleType.Micro,
            color = subColor,
            style = WhaleType.Tabular,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class FlowMark(val kind: String, val ink: State<Color>)

private val FlowMarkDraw: CacheDrawScope.(FlowMark) -> DrawResult = { mark ->
    val w = size.width
    val h = size.height
    val line = Stroke(width = 1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val figure = Path().apply {
        fun stick(x1: Float, y1: Float, x2: Float, y2: Float) {
            moveTo(w * x1, h * y1)
            lineTo(w * x2, h * y2)
        }
        when (mark.kind) {
            "mic" -> {
                addRoundRect(RoundRect(w * .36f, h * .12f, w * .64f, h * .58f, CornerRadius(w * .14f)))
                addArc(Rect(w * .22f, h * .34f, w * .78f, h * .74f), 0f, 180f)
                stick(.50f, .74f, .50f, .90f)
                stick(.34f, .90f, .66f, .90f)
            }
            "sliders" -> {
                stick(.14f, .32f, .64f, .32f)
                stick(.84f, .32f, .90f, .32f)
                stick(.14f, .70f, .24f, .70f)
                stick(.44f, .70f, .90f, .70f)
                addOval(Rect(center = Offset(w * .74f, h * .32f), radius = w * .10f))
                addOval(Rect(center = Offset(w * .34f, h * .70f), radius = w * .10f))
            }
            "wave" -> {
                stick(.12f, .50f, .18f, .50f)
                stick(.31f, .32f, .31f, .68f)
                stick(.49f, .16f, .49f, .84f)
                stick(.67f, .30f, .67f, .70f)
                stick(.84f, .42f, .84f, .58f)
            }
            else -> {
                moveTo(w * .14f, h * .39f)
                lineTo(w * .34f, h * .39f)
                lineTo(w * .58f, h * .20f)
                lineTo(w * .58f, h * .80f)
                lineTo(w * .34f, h * .61f)
                lineTo(w * .14f, h * .61f)
                close()
                addArc(Rect(w * .53f, h * .31f, w * .81f, h * .69f), -52f, 104f)
                addArc(Rect(w * .55f, h * .16f, w * .95f, h * .84f), -52f, 104f)
            }
        }
    }
    onDrawBehind { drawPath(figure, mark.ink.value, style = line) }
}

/** 线性音频向量图标：使用 dp 转换线宽，确保在 320-600dpi 真机上饱满清晰；每枚图标是一条建好就不变的路径。 */
@Composable
private fun FlowGlyph(kind: String, color: State<Color>) {
    Spacer(Modifier.size(22.dp).drawCached(FlowMark(kind, color), FlowMarkDraw))
}

private val FlowArrowDraw: CacheDrawScope.(State<Color>) -> DrawResult = { ink ->
    val y = size.height / 2f
    val inset = 3.dp.toPx()
    val head = 4.2.dp.toPx()
    val endX = (size.width - inset).coerceAtLeast(inset + 4f)
    val line = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val arrow = Path().apply {
        moveTo(inset, y)
        lineTo(endX, y)
        moveTo(endX - head, y - head * .78f)
        lineTo(endX, y)
        lineTo(endX - head, y + head * .78f)
    }
    onDrawBehind { drawPath(arrow, ink.value, style = line) }
}

/** 方向性信号链路箭头连接线：严格对齐 52dp 圆心，左右对称留白 + 清晰右向箭头，0 持续动画开销。 */
@Composable
fun FlowConnector(
    active: Boolean,
    delayMillis: Int = 0,
    fault: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = LocalGlassReduceMotion.current
    val lineColor = animateColorAsState(
        targetValue = when {
            fault -> GlassPalette.Danger.copy(alpha = .78f)
            active -> GlassPalette.Ok.copy(alpha = .82f)
            else -> GlassPalette.LineStrong
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "flow-line-color-$delayMillis",
    )
    Spacer(modifier.height(52.dp).isolateRedraw().drawCached(lineColor, FlowArrowDraw))
}
