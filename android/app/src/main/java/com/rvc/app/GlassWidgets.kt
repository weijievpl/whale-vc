package com.rvc.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.20a / 磨砂玻璃 UI】通用组件库。
 * 全部按原型（RVC Mobile.html frost 皮肤）规格实现，数据一律真实接入。
 */

/**
 * 轻快顺滑的区块错峰入场：使用 24ms 紧凑错峰 + 240ms 快速减速曲线，
 * 消除旧版 550ms 拖沓感；减弱动效时零延迟直出。
 */
@Composable
fun GlassEntrance(index: Int, content: @Composable () -> Unit) {
    val reduceMotion = LocalGlassReduceMotion.current
    if (reduceMotion) {
        content()
        return
    }
    val state = remember { MutableTransitionState(false).apply { targetState = true } }
    val delay = (index * 24).coerceAtMost(96)
    AnimatedVisibility(
        visibleState = state,
        enter = fadeIn(
            animationSpec = tween(220, delayMillis = delay, easing = FastOutSlowInEasing),
        ) + slideInVertically(
            animationSpec = tween(260, delayMillis = delay, easing = FastOutSlowInEasing),
            initialOffsetY = { 14 },
        ),
        label = "glass-entrance-$index",
    ) { content() }
}

/**
 * 极光背景层（GPU 零分配优化版）：
 * 三个极光光斑通过 drawWithCache 仅构建一次 Brush，运行时仅靠硬件层 graphicsLayer 位移，
 * 零每帧 Brush 分配；引擎运行中或减弱动效时自动进入静态零 CPU 损耗模式，守住实时音频红线。
 */
@Composable
fun AuroraBackground(running: Boolean, modifier: Modifier = Modifier) {
    val reduceMotion = LocalGlassReduceMotion.current
    val staticMode = reduceMotion || running
    val aurora = GlassPalette.Aurora()
    val primary = GlassPalette.Primary
    val light = GlassPalette.themeMode == "light"
    val boost = if (light) 1.06f else .88f

    if (staticMode) {
        Box(
            modifier
                .fillMaxSize()
                .drawWithCache {
                    val s = size
                    val b1 = Brush.radialGradient(
                        listOf(aurora.c1.copy(alpha = (.54f * boost).coerceAtMost(.64f)), Color.Transparent),
                        center = Offset(s.width * .14f, s.height * .14f),
                        radius = s.width * .90f,
                    )
                    val b2 = Brush.radialGradient(
                        listOf(aurora.c2.copy(alpha = (.46f * boost).coerceAtMost(.56f)), Color.Transparent),
                        center = Offset(s.width * .88f, s.height * .43f),
                        radius = s.width * .86f,
                    )
                    val b3 = Brush.radialGradient(
                        listOf(aurora.c3.copy(alpha = (.44f * boost).coerceAtMost(.54f)), Color.Transparent),
                        center = Offset(s.width * .20f, s.height * .76f),
                        radius = s.width * .92f,
                    )
                    val b4 = Brush.radialGradient(
                        listOf(primary.copy(alpha = (.28f * boost).coerceAtMost(.36f)), Color.Transparent),
                        center = Offset(s.width * .58f, s.height * .54f),
                        radius = s.width * .56f,
                    )
                    onDrawBehind {
                        drawRect(b1)
                        drawRect(b2)
                        drawRect(b3)
                        drawRect(b4)
                    }
                },
        )
        return
    }

    val t = rememberInfiniteTransition(label = "aurora")
    val w1 by t.animateFloat(
        -1f, 1f, infiniteRepeatable(tween(18000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a1",
    )
    val w2 by t.animateFloat(
        -1f, 1f, infiniteRepeatable(tween(23000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a2",
    )
    val w3 by t.animateFloat(
        -1f, 1f, infiniteRepeatable(tween(20000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a3",
    )
    Box(modifier.fillMaxSize()) {
        // 光斑 1（左上）：1.28x 硬件层过采样 + 圆形径向渐变，平移 ±6% 永不露边
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = 1.28f
                    scaleY = 1.28f
                    translationX = w1 * size.width * .06f
                    translationY = w1 * size.height * .04f
                }
                .drawWithCache {
                    val c = Offset(size.width * .18f, size.height * .18f)
                    val r = size.width * .82f
                    val b = Brush.radialGradient(
                        listOf(aurora.c1.copy(alpha = (.52f * boost).coerceAtMost(.60f)), Color.Transparent),
                        center = c,
                        radius = r,
                    )
                    onDrawBehind { drawCircle(brush = b, radius = r, center = c) }
                },
        )
        // 光斑 2（右中）
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = 1.28f
                    scaleY = 1.28f
                    translationX = -w2 * size.width * .055f
                    translationY = w2 * size.height * .045f
                }
                .drawWithCache {
                    val c = Offset(size.width * .82f, size.height * .44f)
                    val r = size.width * .78f
                    val b = Brush.radialGradient(
                        listOf(aurora.c2.copy(alpha = (.44f * boost).coerceAtMost(.54f)), Color.Transparent),
                        center = c,
                        radius = r,
                    )
                    onDrawBehind { drawCircle(brush = b, radius = r, center = c) }
                },
        )
        // 光斑 3（左下 + 中央柔光）
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = 1.28f
                    scaleY = 1.28f
                    translationX = w3 * size.width * .05f
                    translationY = -w3 * size.height * .04f
                }
                .drawWithCache {
                    val c3 = Offset(size.width * .24f, size.height * .76f)
                    val r3 = size.width * .84f
                    val b3 = Brush.radialGradient(
                        listOf(aurora.c3.copy(alpha = (.42f * boost).coerceAtMost(.52f)), Color.Transparent),
                        center = c3,
                        radius = r3,
                    )
                    val c4 = Offset(size.width * .56f, size.height * .54f)
                    val r4 = size.width * .52f
                    val b4 = Brush.radialGradient(
                        listOf(primary.copy(alpha = (.24f * boost).coerceAtMost(.32f)), Color.Transparent),
                        center = c4,
                        radius = r4,
                    )
                    onDrawBehind {
                        drawCircle(brush = b3, radius = r3, center = c3)
                        drawCircle(brush = b4, radius = r4, center = c4)
                    }
                },
        )
    }
}

/**
 * 原型 `.app::before`：工程皮肤不使用三色球，而是在顶部保留一束随运行态
 * 增亮的强调色环境光。它只反映真实 halActive，不额外创建持续动画。
 */
@Composable
fun AppAmbientGlow(running: Boolean, modifier: Modifier = Modifier) {
    val targetAlpha = if (running) .90f else .60f
    val alpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(800),
        label = "app-ambient-glow",
    )
    val c1 = GlassPalette.Aurora().c1
    Box(
        modifier.drawWithCache {
            val radius = size.width * .92f
            val brush = Brush.radialGradient(
                listOf(c1.copy(alpha = alpha * .28f), Color.Transparent),
                center = Offset(size.width * .5f, -70.dp.toPx()),
                radius = radius,
            )
            onDrawBehind { drawRect(brush) }
        },
    )
}

/**
 * 磨砂玻璃微细颗粒层（drawWithCache + 批量 drawPoints，单次 GPU 批绘制，0 帧抖动）。
 */
@Composable
fun FrostGrain(modifier: Modifier = Modifier) {
    val light = GlassPalette.themeMode == "light"
    val col = if (light) Color.White.copy(alpha = .08f) else Color.White.copy(alpha = .045f)
    Box(
        modifier.drawWithCache {
            val step = 9.dp.toPx()
            val pts = ArrayList<Offset>(900)
            var y = 0f
            var row = 0
            while (y < size.height) {
                var x = if (row % 2 == 0) 0f else step * .5f
                var colIdx = 0
                while (x < size.width) {
                    if (((row * 17 + colIdx * 31) % 11) < 3) {
                        pts.add(Offset(x, y))
                    }
                    x += step
                    colIdx++
                }
                y += step
                row++
            }
            val ptWidth = 1.1.dp.toPx()
            onDrawBehind {
                drawPoints(
                    points = pts,
                    pointMode = PointMode.Points,
                    color = col,
                    strokeWidth = ptWidth,
                    cap = StrokeCap.Round,
                )
            }
        },
    )
}

/** 工程皮肤精密标尺点阵底纹（drawWithCache 预缓存 + 72dp 极淡校准十字准星，0% 持续 CPU 开销）。 */
@Composable
fun EngGridBackdrop(modifier: Modifier = Modifier) {
    val light = GlassPalette.themeMode == "light"
    val dotCol = GlassPalette.engGridDot()
    val crossCol = GlassPalette.engGridCross()
    Box(
        modifier.drawWithCache {
            val step = 18.dp.toPx()
            val dotW = 1.7.dp.toPx()
            val pts = ArrayList<Offset>(600)
            val crosses = ArrayList<Offset>(60)
            var y = step * .5f
            var rIdx = 0
            while (y < size.height) {
                var x = step * .5f
                var cIdx = 0
                while (x < size.width) {
                    if (rIdx % 4 == 2 && cIdx % 4 == 2) {
                        crosses.add(Offset(x, y))
                    } else {
                        pts.add(Offset(x, y))
                    }
                    x += step
                    cIdx++
                }
                y += step
                rIdx++
            }
            val arm = 2.6.dp.toPx()
            val sw = .85.dp.toPx()
            onDrawBehind {
                drawPoints(pts, PointMode.Points, dotCol, strokeWidth = dotW, cap = StrokeCap.Round)
                crosses.forEach { c ->
                    drawLine(crossCol, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), sw)
                    drawLine(crossCol, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), sw)
                }
            }
        },
    )
}

/** Frost 表面按信息层级而非“所有东西都玻璃化”区分。 */
enum class FrostLevel { Control, Card, Hero, Bar }

/** 磨砂玻璃透光梯度：兼顾真实磨砂透色与高对比可读性。 */
enum class GlassLevel(val radius: androidx.compose.ui.unit.Dp, val fillTop: Float, val fillBottom: Float) {
    Hero(30.dp, .68f, .48f), Card(24.dp, .56f, .36f), Inset(16.dp, 0f, 0f), Bar(32.dp, .74f, .56f),
}

/**
 * 三种材质各自拥有鲜明且克制的表面语言：
 * - frost: 半透明极光磨砂玻璃 + 顶部镜面高光；
 * - eng: 收紧机械圆角 + 1dp 精密细线 + 仪器面板质感；
 * - clay: 暖陶渐变 + 左上象牙倒角高光 + 柔暖双层落影。
 */
@Composable
fun Modifier.glassMaterialCard(
    shape: RoundedCornerShape? = null,
    frostAlpha: Float = GlassPalette.SurfaceAlpha,
    frostRim: Color = GlassPalette.frostRim(),
    frostLevel: FrostLevel = FrostLevel.Card,
): Modifier {
    val radDp = GlassPalette.cardRadius().dp
    val effectiveShape = shape ?: RoundedCornerShape(radDp)
    return when (GlassPalette.skin) {
        "frost" -> this.frostBackdrop(effectiveShape, frostRim, frostLevel)
        "clay" -> this.claySculptedSurface(effectiveShape, radiusDp = radDp, elevation = 8.dp)
        else -> this.engPanelSurface(effectiveShape, radiusDp = radDp, rimColor = GlassPalette.LineStrong)
    }
}

/**
 * 底栏三种皮肤共享同一个同心胶囊几何容器；材质各自独立表达。
 */
@Composable
fun Modifier.glassTabsMaterial(): Modifier {
    val shape = GlassPalette.PillShape
    return when (GlassPalette.skin) {
        "frost" -> this.frostBackdrop(shape, frostLevel = FrostLevel.Bar)
        "clay" -> this.claySculptedSurface(shape, radiusDp = 32.dp, elevation = 10.dp)
        else -> this.engPanelSurface(shape, radiusDp = 32.dp, rimColor = GlassPalette.LineStrong, isHero = false)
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

/** 状态点：原型 .dot / .dot.ok（扩展支持 warn / danger 语义） */
@Composable
fun StatusDot(
    ok: Boolean,
    modifier: Modifier = Modifier,
    warn: Boolean = false,
    danger: Boolean = false,
) {
    // 网页的 .dot 本体始终 7px；ok 外扩是 box-shadow，不参与 flex 布局。
    // 这里在固定7dp本体外 drawBehind，避免状态切换时把 chip 文本推开。
    val lit = ok || warn || danger
    val ringRadius by animateFloatAsState(
        targetValue = if (lit) 6.5f else 3.5f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(260),
        label = "status-dot-ring",
    )
    val baseColor = when {
        danger -> GlassPalette.Danger
        warn -> GlassPalette.Warn
        ok -> GlassPalette.Ok
        else -> GlassPalette.Ink3
    }
    val dotColor by animateColorAsState(
        targetValue = baseColor,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(260),
        label = "status-dot-color",
    )
    val ringColor by animateColorAsState(
        targetValue = if (lit) baseColor.copy(alpha = .24f) else Color.Transparent,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(260),
        label = "status-dot-ring-color",
    )
    Box(
        modifier = modifier
            .width(7.dp).height(7.dp)
            .drawBehind {
                drawCircle(
                    color = ringColor,
                    radius = ringRadius.dp.toPx(),
                    center = center,
                )
            }
            .clip(CircleShape)
            .background(dotColor),
        contentAlignment = Alignment.Center,
    ) {}
}

/** chip 徽标（顶栏 Root · KernelSU / 模型数量等） */
@Composable
fun GlassChip(text: String, ok: Boolean = false, warn: Boolean = false) {
    val frost = GlassPalette.skin == "frost"
    val clay = GlassPalette.skin == "clay"
    val shape = GlassPalette.PillShape
    val rim = when {
        warn -> GlassPalette.warnRim()
        ok -> GlassPalette.okRim()
        frost -> GlassPalette.frostOuterOutline()
        else -> GlassPalette.cardBorder
    }
    Row(
        modifier = Modifier
            .then(
                if (clay) Modifier.shadow(
                    3.dp,
                    shape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .50f),
                ) else Modifier,
            )
            .clip(shape)
            .then(
                if (frost) Modifier.background(GlassPalette.frostControlSurface()).border(1.dp, rim, shape)
                else Modifier.background(GlassPalette.Surface)
                    .then(if (clay) Modifier else Modifier.border(1.dp, rim, shape)),
            )
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(ok = ok, warn = warn)
        Spacer(Modifier.width(7.dp))
        Text(
            text = text,
            fontSize = 12.sp,
            color = if (ok || warn) GlassPalette.Ink else GlassPalette.Ink2,
            fontWeight = FontWeight(500),
        )
    }
}

/** 跨页面常驻的紧凑引擎状态胶囊：让 5 个 Tab 任何时候都能一眼判断引擎是否在跑。 */
@Composable
fun GlobalEnginePill(
    running: Boolean,
    fault: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val shape = GlassPalette.PillShape
    val reduceMotion = LocalGlassReduceMotion.current
    val bg by animateColorAsState(
        targetValue = when {
            running && fault -> GlassPalette.dangerSoft()
            running -> GlassPalette.okSoft()
            GlassPalette.skin == "frost" -> GlassPalette.frostControlSurface()
            else -> GlassPalette.Surface
        },
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "global-engine-pill-bg",
    )
    val rim by animateColorAsState(
        targetValue = when {
            running && fault -> GlassPalette.dangerRim()
            running -> GlassPalette.okRim()
            GlassPalette.skin == "frost" -> GlassPalette.frostOuterOutline()
            else -> GlassPalette.cardBorder
        },
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "global-engine-pill-rim",
    )
    val textColor by animateColorAsState(
        targetValue = when {
            running && fault -> GlassPalette.Danger
            running -> GlassPalette.Ok
            else -> GlassPalette.Ink2
        },
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "global-engine-pill-text",
    )
    val label = when {
        running && fault -> "注入异常"
        running -> "变声运行中"
        else -> "待命"
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, rim, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(ok = running && !fault, danger = running && fault)
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 11.5.sp, color = textColor, fontWeight = FontWeight(600))
    }
}

/** 紧凑内凹参数微芯片（KEY 0 / IDX 0.95 / RMS 0.25） */
@Composable
fun ParamChip(label: String, value: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(GlassPalette.wellBackground())
            .border(.8.dp, GlassPalette.wellBorder(), shape)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            color = GlassPalette.Ink3,
            fontWeight = FontWeight(600),
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = value,
            fontSize = 11.sp,
            color = GlassPalette.Ink,
            fontWeight = FontWeight(600),
            fontFamily = FontFamily.Monospace,
        )
    }
}

/**
 * 双波形仪器槽（WaveScope）：内凹玻璃示波槽 + 刻度参考线 + 输入/输出图例 + 待命胶囊。
 * 输入波（灰描边）+ 输出波（主色梯度填充 + 亮顶边），随真实 RMS 起伏；
 * 值只来自真实 RMS：无输入/无输出时波形收敛到中线，绝不捏造波形。
 */
@Composable
fun WaveCanvas(
    inputLevel: Float,
    outputLevel: Float,
    running: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    modeLabel: String? = null,
) {
    val N = 44
    val bi = remember { FloatArray(N + 2) }
    val bo = remember { FloatArray(N + 2) }
    var env by remember { mutableFloatStateOf(0f) }
    var phase by remember { mutableFloatStateOf(0f) }
    var waveTick by remember { mutableIntStateOf(0) }
    val latestInput by rememberUpdatedState(inputLevel.coerceIn(0f, 1f))
    val latestOutput by rememberUpdatedState(outputLevel.coerceIn(0f, 1f))

    val reduceMotion = LocalGlassReduceMotion.current

    LaunchedEffect(running, reduceMotion) {
        if (!running) {
            env = 0f
            phase = 0f
            bi.fill(0f)
            bo.fill(0f)
            waveTick++
            return@LaunchedEffect
        }
        if (reduceMotion) {
            while (true) {
                env += (latestInput - env) * 0.65f
                System.arraycopy(bi, 1, bi, 0, bi.size - 1)
                bi[bi.size - 1] = env
                System.arraycopy(bo, 1, bo, 0, bo.size - 1)
                bo[bo.size - 1] = latestOutput
                waveTick++
                kotlinx.coroutines.delay(180L)
            }
        }
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { t: Long ->
                val dt = if (last == 0L) 0f else (t - last) / 1_000_000_000f
                last = t
                val target = if (running) latestInput else 0f
                env += (target - env) * 0.5f
                phase += dt * 13f
                var stepped = false
                while (phase >= 1f) {
                    phase -= 1f
                    System.arraycopy(bi, 1, bi, 0, bi.size - 1)
                    bi[bi.size - 1] = env
                    System.arraycopy(bo, 1, bo, 0, bo.size - 1)
                    bo[bo.size - 1] = latestOutput
                    stepped = true
                }
                if (stepped) waveTick++
            }
        }
    }

    val scopeShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    val gridCol = GlassPalette.Line
    val midCol = GlassPalette.LineStrong
    val inCol = GlassPalette.Ink2

    Box(
        modifier = modifier.glassWell(scopeShape),
    ) {
        // 示波主画布（带左右边缘羽化）
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 18.dp, bottom = 6.dp)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        brush = Brush.horizontalGradient(
                            0f to Color.Transparent,
                            0.08f to Color.Black,
                            0.92f to Color.Black,
                            1f to Color.Transparent,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                },
        ) {
            @Suppress("UNUSED_EXPRESSION")
            waveTick
            val mid = size.height / 2f
            val dx = size.width / (N - 1)

            // 淡水平 dB 参考线
            drawLine(gridCol, Offset(0f, size.height * .22f), Offset(size.width, size.height * .22f), 1.dp.toPx() * .7f)
            drawLine(gridCol, Offset(0f, size.height * .78f), Offset(size.width, size.height * .78f), 1.dp.toPx() * .7f)
            drawLine(
                midCol,
                Offset(0f, mid),
                Offset(size.width, mid),
                1.dp.toPx(),
                pathEffect = if (!running) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) else null,
            )

            // 水平时间刻度微点
            val tickStep = size.width / 8f
            for (k in 1..7) {
                val tx = tickStep * k
                drawLine(gridCol, Offset(tx, mid - 3.dp.toPx()), Offset(tx, mid + 3.dp.toPx()), 1.dp.toPx() * .8f)
            }

            if (running) {
                fun dispGain(v: Float): Float {
                    val db = 20.0 * kotlin.math.log10(v.coerceAtLeast(1e-6f).toDouble())
                    val norm = ((db + 60.0) / 40.0).coerceIn(0.0, 1.0)
                    return kotlin.math.sqrt(norm.toFloat())
                }

                fun drawRibbon(buf: FloatArray, sc: Float, fill: Boolean, col: Color) {
                    val p = Path()
                    val topEdge = Path()
                    val pts = buf.mapIndexed { i, v ->
                        val x = ((i - phase + N) % (N + 1) - 1) * dx
                        Offset(x, mid - (dispGain(v) * sc).coerceAtLeast(1.2f))
                    }
                    val firstAmp = (dispGain(buf[0]) * sc).coerceAtLeast(1.2f)
                    p.moveTo(pts.first().x, mid - firstAmp)
                    topEdge.moveTo(pts.first().x, mid - firstAmp)
                    for (i in 1 until pts.size - 1) {
                        val cx = pts[i].x
                        val cy = mid - (dispGain(buf[i]) * sc).coerceAtLeast(1.2f)
                        val nx = (pts[i].x + pts[i + 1].x) / 2f
                        val ny = mid - ((dispGain(buf[i]) + dispGain(buf[i + 1])) / 2f * sc).coerceAtLeast(1.2f)
                        p.quadraticTo(cx, cy, nx, ny)
                        topEdge.quadraticTo(cx, cy, nx, ny)
                    }
                    p.lineTo(pts.last().x, mid + (dispGain(buf.last()) * sc).coerceAtLeast(1.2f))
                    for (i in pts.size - 2 downTo 1) {
                        val cx = pts[i].x
                        val cy = mid + (dispGain(buf[i]) * sc).coerceAtLeast(1.2f)
                        val nx = (pts[i].x + pts[i - 1].x) / 2f
                        val ny = mid + ((dispGain(buf[i]) + dispGain(buf[i - 1])) / 2f * sc).coerceAtLeast(1.2f)
                        p.quadraticTo(cx, cy, nx, ny)
                    }
                    p.close()
                    if (fill) {
                        drawPath(
                            p,
                            Brush.verticalGradient(
                                listOf(col.copy(alpha = .78f), col.copy(alpha = .24f), col.copy(alpha = .78f)),
                            ),
                        )
                        drawPath(topEdge, col.copy(alpha = .95f), style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round))
                    } else {
                        drawPath(p, col.copy(alpha = .58f), style = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round))
                    }
                }

                val ampScale = size.height * 0.42f
                drawRibbon(bi, ampScale, false, inCol)
                drawRibbon(bo, ampScale, true, accent)
            }
        }

        // 顶部示波微图例（输入/输出 + 模式徽标）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(10.dp).height(2.dp).clip(CircleShape).background(GlassPalette.Ink3))
            Spacer(Modifier.width(4.dp))
            Text("输入", fontSize = 10.sp, color = GlassPalette.Ink3)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.width(10.dp).height(2.5.dp).clip(CircleShape).background(accent))
            Spacer(Modifier.width(4.dp))
            Text("输出", fontSize = 10.sp, color = GlassPalette.Ink2, fontWeight = FontWeight(500))
            Spacer(Modifier.weight(1f))
            Text(
                text = modeLabel ?: if (running) "48 kHz · LIVE" else "48 kHz · 待命",
                fontSize = 10.sp,
                color = if (running) accent else GlassPalette.Ink3,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(600),
            )
        }

        // 待命居中胶囊（三材质自适应底色，消灭空洞感且绝不伪造假波形）
        if (!running) {
            val pillShape = GlassPalette.PillShape
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(top = 12.dp)
                    .clip(pillShape)
                    .background(GlassPalette.pillFloatingSurface())
                    .border(.8.dp, GlassPalette.wellBorder(), pillShape)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Canvas(Modifier.size(8.dp)) {
                    drawCircle(GlassPalette.Primary.copy(alpha = .24f), radius = size.minDimension * .5f)
                    drawCircle(GlassPalette.Primary, radius = size.minDimension * .26f)
                }
                Text(
                    "引擎待命 · 点击下方启动变声",
                    fontSize = 11.sp,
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

/**
 * 16 段精密 LED 玻璃电平表（带峰值保持刻度）：
 * 空闲时仍保留内凹分段玻璃槽位，呈现真实专业音频台质感；
 * 仅对真实 RMS 响应，绝不捏造电平。
 */
@Composable
fun LevelBar(level: Float, accent: Boolean, segments: Int = 16) {
    val reduceMotion = LocalGlassReduceMotion.current
    val target = level.coerceIn(0f, 1f)
    // 与波形一致采用对数 dB 视觉映射，让正常说话 (-36..-12 dBFS) 清晰可见
    val visualLevel = remember(target) {
        if (target <= 0.001f) 0f
        else {
            val db = 20.0 * kotlin.math.log10(target.coerceAtLeast(1e-6f).toDouble())
            ((db + 58.0) / 48.0).coerceIn(0.0, 1.0).toFloat()
        }
    }
    val displayed by animateFloatAsState(
        targetValue = visualLevel,
        animationSpec = if (reduceMotion) snap() else tween(if (visualLevel > 0f) 45 else 240, easing = LinearEasing),
        label = "level-fill-${if (accent) "output" else "input"}",
    )
    // 峰值保持：仅随真实电平抬升并缓慢回落，空闲立即归零
    var peak by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(visualLevel) {
        if (visualLevel <= 0.001f) {
            peak = 0f
        } else if (visualLevel >= peak) {
            peak = visualLevel
        } else {
            kotlinx.coroutines.delay(220)
            peak = (peak - 0.08f).coerceAtLeast(visualLevel)
        }
    }

    val grooveBg = GlassPalette.meterGrooveBg()
    val unlitCol = GlassPalette.meterUnlitSegment()
    val okCol = GlassPalette.Ok
    val warnCol = GlassPalette.Warn
    val hotCol = GlassPalette.Primary
    val inputCol = GlassPalette.Info

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(grooveBg)
            .padding(horizontal = 2.dp, vertical = 2.dp),
    ) {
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

/** 状态格（2×2 语义状态矩阵）：图标 + 轻语义柔光 + 等宽数值，不单靠颜色区分状态。 */
@Composable
fun StatusTile(label: String, value: String, on: Boolean, warn: Boolean = false) {
    val reduceMotion = LocalGlassReduceMotion.current
    val valueColor by animateColorAsState(
        targetValue = when {
            warn -> GlassPalette.Warn
            on -> GlassPalette.Ok
            else -> GlassPalette.Ink2
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "status-tile-color-$label",
    )
    val washColor by animateColorAsState(
        targetValue = when {
            warn -> GlassPalette.warnSoft()
            on -> GlassPalette.okSoft()
            else -> Color.Transparent
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "status-tile-wash-$label",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                if (washColor.alpha > 0.001f) {
                    drawRect(Brush.verticalGradient(listOf(washColor, Color.Transparent)))
                }
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            StatusGlyph(on = on, warn = warn)
            Text(label, fontSize = 11.5.sp, color = GlassPalette.Ink3, fontWeight = FontWeight(500))
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = value,
            fontSize = 14.sp,
            style = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight(600)),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 非纯色语义状态微图标：○ 待命 / ✓ 正常活跃 / ▲ 需注意 */
@Composable
private fun StatusGlyph(on: Boolean, warn: Boolean) {
    val col = when {
        warn -> GlassPalette.Warn
        on -> GlassPalette.Ok
        else -> GlassPalette.Ink3
    }
    Canvas(Modifier.size(12.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.4.dp.toPx()
        when {
            warn -> {
                val p = Path().apply {
                    moveTo(w * .50f, h * .12f)
                    lineTo(w * .88f, h * .84f)
                    lineTo(w * .12f, h * .84f)
                    close()
                }
                drawPath(p, col.copy(alpha = .20f))
                drawPath(p, col, style = Stroke(sw, join = StrokeJoin.Round))
            }
            on -> {
                drawCircle(col.copy(alpha = .20f), radius = w * .46f)
                val p = Path().apply {
                    moveTo(w * .26f, h * .52f)
                    lineTo(w * .44f, h * .70f)
                    lineTo(w * .76f, h * .34f)
                }
                drawPath(p, col, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            else -> {
                drawCircle(col.copy(alpha = .55f), radius = w * .34f, style = Stroke(1.3.dp.toPx()))
            }
        }
    }
}

/** 信号链路节点四态：待命 / 活跃 / 旁路（虚线） / 故障（红圈感叹号） */
enum class FlowNodeState { Idle, Active, Bypass, Fault }

/** 流程图节点（采集→机架→变声→注入），支持 4 态非纯色表达与点击直达对应页面。 */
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

    val nodeBorder by animateColorAsState(
        targetValue = when (state) {
            FlowNodeState.Active -> GlassPalette.Ok
            FlowNodeState.Fault -> GlassPalette.Danger
            FlowNodeState.Bypass -> GlassPalette.Ink3.copy(alpha = .55f)
            FlowNodeState.Idle -> GlassPalette.flowNodeIdleBorder()
        },
        animationSpec = if (reduceMotion) snap() else tween(280),
        label = "flow-node-border-$label",
    )
    val nodeBackground by animateColorAsState(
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
    val nodeIconColor by animateColorAsState(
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
        FlowNodeState.Active -> GlassPalette.Ok
        FlowNodeState.Fault -> GlassPalette.Danger
        FlowNodeState.Bypass -> GlassPalette.Ink3
        FlowNodeState.Idle -> GlassPalette.Ink3
    }

    Column(
        modifier = Modifier
            .width(58.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .then(
                if (onClick != null) Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick)
                else Modifier,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(modifier = Modifier.size(52.dp), contentAlignment = Alignment.Center) {
            val bevelTop = GlassPalette.clayBevelTop()
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .then(
                        if (clay && state != FlowNodeState.Bypass) Modifier.shadow(
                            4.dp,
                            CircleShape,
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .38f),
                            spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                        ) else Modifier,
                    )
                    .clip(CircleShape)
                    .background(nodeBackground)
                    .drawBehind {
                        val sw = if (state == FlowNodeState.Active || state == FlowNodeState.Fault) 1.6.dp.toPx() else 1.2.dp.toPx()
                        val effect = if (state == FlowNodeState.Bypass) {
                            PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                        } else null
                        if (clay && state == FlowNodeState.Idle) {
                            drawCircle(
                                brush = Brush.linearGradient(listOf(bevelTop, Color.Transparent, nodeBorder)),
                                radius = size.minDimension / 2f - sw / 2f,
                                style = Stroke(width = 1.3.dp.toPx()),
                            )
                        } else {
                            drawCircle(
                                color = nodeBorder,
                                radius = size.minDimension / 2f - sw / 2f,
                                style = Stroke(width = sw, pathEffect = effect),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                FlowGlyph(icon, nodeIconColor)
            }

            // 右上角非纯色状态角标（✓ 活跃 / ! 故障）
            if (state == FlowNodeState.Active || state == FlowNodeState.Fault) {
                val badgeBg = if (state == FlowNodeState.Active) GlassPalette.Ok else GlassPalette.Danger
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-2).dp)
                        .size(17.dp)
                        .clip(CircleShape)
                        .background(badgeBg)
                        .border(1.5.dp, if (light) Color.White else GlassPalette.Surface, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(9.dp)) {
                        val w = size.width
                        val h = size.height
                        if (state == FlowNodeState.Active) {
                            val p = Path().apply {
                                moveTo(w * .18f, h * .52f)
                                lineTo(w * .42f, h * .76f)
                                lineTo(w * .84f, h * .26f)
                            }
                            drawPath(p, Color.White, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        } else {
                            drawLine(Color.White, Offset(w * .5f, h * .18f), Offset(w * .5f, h * .58f), 1.6.dp.toPx(), cap = StrokeCap.Round)
                            drawCircle(Color.White, radius = .95.dp.toPx(), center = Offset(w * .5f, h * .80f))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = label,
            fontSize = 12.5.sp,
            color = if (state == FlowNodeState.Bypass) GlassPalette.Ink2 else GlassPalette.Ink,
            fontWeight = FontWeight(600),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = sub,
            fontSize = 10.5.sp,
            color = subColor,
            fontFamily = FontFamily.Monospace,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 线性音频向量图标：使用 dp 转换线宽，确保在 320-600dpi 真机上饱满清晰。 */
@Composable
private fun FlowGlyph(kind: String, color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val sw = 1.75.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val w = size.width
        val h = size.height
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x1, y1), Offset(x2, y2), sw, cap = StrokeCap.Round)
        when (kind) {
            "mic" -> {
                drawRoundRect(
                    color,
                    topLeft = Offset(w * .36f, h * .12f),
                    size = Size(w * .28f, h * .46f),
                    cornerRadius = CornerRadius(w * .14f),
                    style = stroke,
                )
                drawArc(
                    color, 0f, 180f, false,
                    topLeft = Offset(w * .22f, h * .34f),
                    size = Size(w * .56f, h * .40f),
                    style = stroke,
                )
                line(w * .50f, h * .74f, w * .50f, h * .90f)
                line(w * .34f, h * .90f, w * .66f, h * .90f)
            }
            "sliders" -> {
                line(w * .14f, h * .32f, w * .64f, h * .32f)
                line(w * .84f, h * .32f, w * .90f, h * .32f)
                line(w * .14f, h * .70f, w * .24f, h * .70f)
                line(w * .44f, h * .70f, w * .90f, h * .70f)
                drawCircle(color, radius = w * .10f, center = Offset(w * .74f, h * .32f), style = stroke)
                drawCircle(color, radius = w * .10f, center = Offset(w * .34f, h * .70f), style = stroke)
            }
            "wave" -> {
                line(w * .12f, h * .50f, w * .18f, h * .50f)
                line(w * .31f, h * .32f, w * .31f, h * .68f)
                line(w * .49f, h * .16f, w * .49f, h * .84f)
                line(w * .67f, h * .30f, w * .67f, h * .70f)
                line(w * .84f, h * .42f, w * .84f, h * .58f)
            }
            else -> {
                val p = Path().apply {
                    moveTo(w * .14f, h * .39f)
                    lineTo(w * .34f, h * .39f)
                    lineTo(w * .58f, h * .20f)
                    lineTo(w * .58f, h * .80f)
                    lineTo(w * .34f, h * .61f)
                    lineTo(w * .14f, h * .61f)
                    close()
                }
                drawPath(p, color, style = stroke)
                drawArc(
                    color, -52f, 104f, false,
                    topLeft = Offset(w * .53f, h * .31f),
                    size = Size(w * .28f, h * .38f),
                    style = stroke,
                )
                drawArc(
                    color, -52f, 104f, false,
                    topLeft = Offset(w * .55f, h * .16f),
                    size = Size(w * .40f, h * .68f),
                    style = stroke,
                )
            }
        }
    }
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
    val lineColor by animateColorAsState(
        targetValue = when {
            fault -> GlassPalette.Danger.copy(alpha = .78f)
            active -> GlassPalette.Ok.copy(alpha = .82f)
            else -> GlassPalette.LineStrong
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "flow-line-color-$delayMillis",
    )
    Canvas(modifier.height(52.dp)) {
        val y = size.height / 2f
        val sw = 1.6.dp.toPx()
        val inset = 3.dp.toPx()
        val arrowLen = 4.2.dp.toPx()
        val startX = inset
        val endX = (size.width - inset).coerceAtLeast(startX + 4f)
        drawLine(
            color = lineColor,
            start = Offset(startX, y),
            end = Offset(endX, y),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
        val arrowPath = Path().apply {
            moveTo(endX - arrowLen, y - arrowLen * .78f)
            lineTo(endX, y)
            lineTo(endX - arrowLen, y + arrowLen * .78f)
        }
        drawPath(
            path = arrowPath,
            color = lineColor,
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun accent(): Color = GlassPalette.Aurora().c1
