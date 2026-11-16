package com.rvc.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.20a / 磨砂玻璃 UI】通用组件库。
 * 全部按原型（RVC Mobile.html frost 皮肤）规格实现，数据一律真实接入。
 */

/**
 * 网页 `.page.on > *` 的入场层：每个顶级稳定区块按 45ms 递增，使用原型
 * 550ms/.2,.8,.2,1 的 rise。不要包裹逐帧刷新的 RMS/吞吐子节点，避免真实
 * 状态更新时重播动效；仅供页面的标题、卡片、固定分区使用。
 */
@Composable
fun GlassEntrance(index: Int, content: @Composable () -> Unit) {
    val reduceMotion = LocalGlassReduceMotion.current
    AnimatedVisibility(
        visible = true,
        enter = fadeIn(
            animationSpec = if (reduceMotion) snap() else tween(550, delayMillis = index * 45),
        ) + slideInVertically(
            animationSpec = if (reduceMotion) snap() else tween(
                550,
                delayMillis = index * 45,
                easing = androidx.compose.animation.core.CubicBezierEasing(.2f, .8f, .2f, 1f),
            ),
            initialOffsetY = { 10 },
        ),
        label = "glass-entrance-$index",
    ) { content() }
}

/** 极光背景层：三色球 + 呼吸漂移动画（原型 d1/d2/d3 17s/22s/19s）。 */
@Composable
fun AuroraBackground(running: Boolean, modifier: Modifier = Modifier) {
    val reduceMotion = LocalGlassReduceMotion.current
    // “减弱动效”不能把无限 transition 压成 1ms——那样画面看起来静止，
    // 但 Choreographer 仍在高频调度，既耗电又违背开关目的。改为静态极光，
    // 不创建 InfiniteTransition。
    if (reduceMotion) {
        Canvas(modifier.fillMaxSize()) {
            fun staticBlob(cx: Float, cy: Float, r: Float, c: Color) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(c, Color.Transparent), center = Offset(cx, cy), radius = r,
                    ),
                    radius = r,
                    center = Offset(cx, cy),
                )
            }
            staticBlob(size.width * .14f, size.height * .14f, size.width * .88f, GlassPalette.Aurora().c1.copy(alpha = .52f))
            staticBlob(size.width * .58f, size.height * .54f, size.width * .54f, GlassPalette.Primary.copy(alpha = .30f))
            staticBlob(size.width * .88f, size.height * .43f, size.width * .84f, GlassPalette.Aurora().c2.copy(alpha = .43f))
            staticBlob(size.width * .22f, size.height * .74f, size.width * .92f, GlassPalette.Aurora().c3.copy(alpha = .39f))
            staticBlob(size.width * .86f, size.height * .92f, size.width * .70f, GlassPalette.Aurora().c1.copy(alpha = .30f))
        }
        return
    }
    val t = rememberInfiniteTransition(label = "aurora")
    val w1 by t.animateFloat(
        0f, 1f, infiniteRepeatable(tween(if (running) 9000 else 17000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a1")
    val w2 by t.animateFloat(
        0f, 1f, infiniteRepeatable(tween(if (running) 9000 else 22000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a2")
    val w3 by t.animateFloat(
        0f, 1f, infiniteRepeatable(tween(if (running) 9000 else 19000, easing = LinearEasing), RepeatMode.Reverse),
        label = "a3")
    Canvas(modifier.fillMaxSize()) {
        val s = size
        fun blob(cx: Float, cy: Float, r: Float, c: Color, k: Float) {
            // 呼吸 = 半径与中心做小幅漂移（原型 animation alternate）
            val ox = (k - 0.5f) * s.width * 0.18f
            val oy = (k - 0.5f) * s.height * 0.12f
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(c, Color.Transparent),
                    center = Offset(cx + ox, cy + oy), radius = r,
                ),
                radius = r, center = Offset(cx + ox, cy + oy),
            )
        }
        // 卡片要能读，极光只做氛围而不是一层高饱和底图；运行中仍通过周期
        // 由 17/22/19 秒收敛至 9 秒来表达真实引擎状态。
        blob(s.width * .14f, s.height * .14f, s.width * .88f, GlassPalette.Aurora().c1.copy(alpha = .52f), w1)
        blob(s.width * .58f, s.height * .54f, s.width * .54f, GlassPalette.Primary.copy(alpha = .30f), w3)
        blob(s.width * .88f, s.height * .43f, s.width * .84f, GlassPalette.Aurora().c2.copy(alpha = .43f), w2)
        blob(s.width * .22f, s.height * .74f, s.width * .92f, GlassPalette.Aurora().c3.copy(alpha = .39f), w3)
        blob(s.width * .86f, s.height * .92f, s.width * .70f, GlassPalette.Aurora().c1.copy(alpha = .30f), w2)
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
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(1000),
        label = "app-ambient-glow",
    )
    Canvas(modifier) {
        val radius = size.width * .92f
        drawCircle(
            brush = Brush.radialGradient(
                listOf(GlassPalette.Aurora().c1.copy(alpha = alpha * .30f), Color.Transparent),
                center = Offset(size.width * .5f, -70.dp.toPx()),
                radius = radius,
            ),
            radius = radius,
            center = Offset(size.width * .5f, -70.dp.toPx()),
        )
    }
}

/**
 * frost 原型 `.bgx::after` 的 7% 细颗粒。用稳定的稀疏像素阵列替代 SVG
 * turbulence，避免每帧随机噪点抖动和额外位图分配；只在 frost 背景层绘制。
 */
@Composable
fun FrostGrain(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val step = 7.dp.toPx()
        var y = 0f
        var row = 0
        while (y < size.height) {
            var x = if (row % 2 == 0) 0f else step * .5f
            var col = 0
            while (x < size.width) {
                // 固定 hash，保持纹理可复现，也不会在重组时“闪雪花”。
                val visible = ((row * 17 + col * 31) % 11) < 3
                if (visible) drawCircle(Color.White.copy(alpha = .035f), radius = .55.dp.toPx(), center = Offset(x, y))
                x += step
                col++
            }
            y += step
            row++
        }
    }
}

/** Frost 表面按信息层级而非“所有东西都玻璃化”区分。 */
enum class FrostLevel { Control, Card, Hero, Bar }

/** V3 surface hierarchy. Geometry is shared; material only changes rendering tokens. */
enum class GlassLevel(val radius: androidx.compose.ui.unit.Dp, val fillTop: Float, val fillBottom: Float) {
    Hero(30.dp, .66f, .46f), Card(24.dp, .56f, .38f), Inset(16.dp, 0f, 0f), Bar(32.dp, .55f, .42f),
}

/**
 * 三种材质各自使用不同的表面逻辑：
 * - frost: 半透明、顶边高光，背景极光会透进来；
 * - eng: 实色、细线、零阴影，像仪器面板；
 * - clay: 不透明暖色、双向柔影，强调软质按压感。
 *
 * 统一放在这里，避免每页各写一套导致切材质时只换了颜色没有换质感。
 */
@Composable
fun Modifier.glassMaterialCard(
    shape: RoundedCornerShape = RoundedCornerShape(GlassPalette.RBig.dp),
    frostAlpha: Float = GlassPalette.SurfaceAlpha,
    frostRim: Color = GlassPalette.frostRim(),
    frostLevel: FrostLevel = FrostLevel.Card,
): Modifier = when (GlassPalette.skin) {
    // Keep the receiver chain: the old Modifier.frostBackdrop() discarded fillMaxWidth.
    "frost" -> this.frostBackdrop(shape, frostRim, frostLevel)
    "clay" -> this.shadow(10.dp, shape, ambientColor = GlassPalette.ClayShadow.copy(alpha = .52f), spotColor = GlassPalette.ClayShadow)
        .clip(shape).background(GlassPalette.Surface)
    else -> this.clip(shape).background(GlassPalette.Surface).border(.5.dp, GlassPalette.LineStrong, shape)
}

/**
 * v208：底栏三种皮肤共享同一个几何容器；这里只有材质绘制的差别。
 * 选中矩形的位置/尺寸/圆角由 GlassAppShell 的 Geometry 单点定义，不能在此分叉。
 */
@Composable
fun Modifier.glassTabsMaterial(): Modifier {
    val shape = GlassPalette.PillShape
    return when (GlassPalette.skin) {
        "frost" -> Modifier.frostBackdrop(shape, frostLevel = FrostLevel.Bar)
        "clay" -> shadow(8.dp, shape, ambientColor = GlassPalette.ClayShadow.copy(alpha = .55f), spotColor = GlassPalette.ClayShadow)
            .clip(shape).background(GlassPalette.Bg)
        else -> clip(shape).background(GlassPalette.Bg.copy(alpha = .94f)).border(.5.dp, GlassPalette.Line, shape)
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
    androidx.compose.foundation.layout.Column(
        modifier = modifier
            .glassMaterialCard(frostAlpha = alpha)
            .padding(16.dp),
        content = content,
    )
}

/** 状态点：原型 .dot / .dot.ok */
@Composable
fun StatusDot(ok: Boolean, modifier: Modifier = Modifier) {
    // 网页的 .dot 本体始终 7px；ok 外扩是 box-shadow，不参与 flex 布局。
    // 之前把外环扩成13dp layout，会在状态切换时把 chip 文本推开，反而偏离
    // 原型。这里在固定7dp本体外 drawBehind，几何与网页 shadow 一致。
    val ringRadius by animateFloatAsState(
        targetValue = if (ok) 6.5f else 3.5f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "status-dot-ring",
    )
    val dotColor by animateColorAsState(
        targetValue = if (ok) GlassPalette.Ok else GlassPalette.Ink3,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "status-dot-color",
    )
    val ringColor by animateColorAsState(
        targetValue = if (ok) GlassPalette.Ok.copy(alpha = .22f) else Color.Transparent,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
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
    ) {
        // 内容为空：本体与外环由同一个 Canvas-backed modifier 绘制，避免
        // 外环成为会改变 Row 宽度的真实子节点。
    }
}

/** chip 徽标（顶栏 Root · KernelSU 等） */
@Composable
fun GlassChip(text: String, ok: Boolean = false) {
    val frost = GlassPalette.skin == "frost"
    val clay = GlassPalette.skin == "clay"
    val shape = GlassPalette.PillShape
    Row(
        modifier = Modifier
            // 网页 chip 不是只有半透明底色：frost 同时有内高光与一枚很轻
            // 的卡片阴影，顶栏才能从极光背景中抬起，而非像普通文字标签。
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
                // chip 是轻量控件，不应继承 Card 的 blur/rim/shadow 三件套；
                // 只保留透明底和文字对比，避免每个顶部 chip 外圈出现灰弧。
                if (frost) Modifier.background(GlassPalette.frostControlSurface())
                else Modifier.background(GlassPalette.Surface)
                    .then(if (clay) Modifier else Modifier.border(1.dp, GlassPalette.cardBorder, shape)),
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(ok)
        Spacer(Modifier.width(7.dp))
        Text(text, fontSize = 13.sp, color = GlassPalette.Ink2)
    }
}

/**
 * 双波形画布：原型 canvas#cv 的 Compose 复刻。
 * 输入波（灰描边）+ 输出波（acc 填充），随真实电平起伏；
 * 值只来自真实 RMS：无输入/无输出时波形收敛到中线，不能为了“好看”
 * 捏造底噪或随机说话状态。
 */
@Composable
fun WaveCanvas(
    inputLevel: Float,
    outputLevel: Float,
    running: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    // 环形缓冲与原型一致 N=44
    val N = 44
    var bi by remember { mutableStateOf(FloatArray(N + 2)) }
    var bo by remember { mutableStateOf(FloatArray(N + 2)) }
    var env by remember { mutableStateOf(0f) }
    var phase by remember { mutableStateOf(0f) }
    // LaunchedEffect 的协程不应捕获首次组合时的旧 RMS；用 updated state
    // 确保每帧实际读取 ViewModel 刚推送的电平。
    val latestInput by rememberUpdatedState(inputLevel.coerceIn(0f, 1f))
    val latestOutput by rememberUpdatedState(outputLevel.coerceIn(0f, 1f))

    // 键必须是 running 本身：true→false 时 Compose 会取消旧循环协程。
    // 两个分支各写 LaunchedEffect(Unit) 会复用同一 key，旧循环不一定取消。
    androidx.compose.runtime.LaunchedEffect(running) {
        if (!running) {
            env = 0f
            phase = 0f
            bi = FloatArray(N + 2)
            bo = FloatArray(N + 2)
            return@LaunchedEffect
        }
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { t: Long ->
                val dt = if (last == 0L) 0f else (t - last) / 1_000_000_000f
                last = t
                val target = if (running) latestInput else 0f
                env += (target - env) * 0.5f
                phase += dt * 13f
                while (phase >= 1f) {
                    phase -= 1f
                    val nb = bi.copyOf()
                    System.arraycopy(nb, 1, bi, 0, nb.size - 1)
                    bi[nb.size - 1] = env
                    // 输出 = 输入延迟 8 格 ×0.92（原型 bo.push(bi[N-8]*.92)）
                    val ob = bo.copyOf()
                    System.arraycopy(ob, 1, bo, 0, ob.size - 1)
                    // 输出使用独立真实 RMS 包络，不能以输入波形缩放伪造输出；
                    // 否则输入已静音时会错误抹掉引擎尚存的真实输出尾音。
                    bo[ob.size - 1] = latestOutput
                }
            }
        }
    }

    Canvas(modifier) {
        val mid = size.height / 2
        val dx = size.width / (N - 1)
        val lineCol = GlassPalette.LineStrong
        // 中线
        drawLine(lineCol, Offset(0f, mid), Offset(size.width, mid), 1f)
        fun shape(
            buf: FloatArray,
            sc: Float,
            fill: Boolean,
            col: Color,
            alpha: Float,
            disp: (Float) -> Float,
        ) {
            val p = Path()
            val pts = buf.mapIndexed { i, v ->
                // phase 让波形缓慢横向滚动（原型 pos += dt*13）
                val x = ((i - phase + N) % (N + 1) - 1) * dx
                Offset(x, mid - (disp(v) * sc).coerceAtLeast(1.5f).toFloat())
            }
            p.moveTo(pts.first().x, mid - disp(buf[0]) * sc)
            for (i in 1 until pts.size - 1) {
                p.quadraticBezierTo(
                    pts[i].x, mid - disp(buf[i]) * sc,
                    (pts[i].x + pts[i + 1].x) / 2, mid - (disp(buf[i]) + disp(buf[i + 1])) / 2 * sc,
                )
            }
            p.lineTo(pts.last().x, mid + disp(buf.last()) * sc)
            for (i in pts.size - 2 downTo 1) {
                p.quadraticBezierTo(
                    pts[i].x, mid + disp(buf[i]) * sc,
                    (pts[i].x + pts[i - 1].x) / 2, mid + (disp(buf[i]) + disp(buf[i - 1])) / 2 * sc,
                )
            }
            p.close()
            if (fill) {
                drawPath(p, col.copy(alpha = 0.92f * alpha))
            } else {
                drawPath(p, col.copy(alpha = 0.8f * alpha),
                    style = Stroke(width = 1.3f, cap = StrokeCap.Round))
            }
        }
        // 【v228】波形纵向增益。
        // 原实现直接用 *0.42 画，而真实语音 RMS 只有 0.05~0.2 ——
        // 0.15 * 0.42 = 0.063，在 200px 高的画布上只有 12px，
        // 视觉上就是一条贴着中线的直线（用户原话"我说话他都是一个直线"）。
        // 这里加一个基于 dB 的显示增益：把 -40dBFS(0.01) 映射到 0.08 高度，
        // 把 -20dBFS(0.1) 映射到 0.8 高度。只影响**显示**，不碰任何音频数据。
        fun dispGain(v: Float): Float {
            val db: Double = 20.0 * kotlin.math.log10(v.coerceAtLeast(1e-6f))
            // -60dB → 0，-20dB → 1，线性映射后开方提升小信号可见度
            val norm: Double = ((db + 60.0) / 40.0).coerceIn(0.0, 1.0)
            return kotlin.math.sqrt(norm.toFloat())
        }
        shape(bi, size.height * 0.42f, false, GlassPalette.Ink2, 1f, ::dispGain)
        shape(bo, size.height * 0.42f, true, accent, 1f, ::dispGain)
        // 对齐网页 canvas 的 destination-in 两侧羽化。用与当前背景相融的
        // 覆盖渐变近似，避免真实波形在 0/100% 边缘显得生硬。
        drawRect(
            brush = Brush.horizontalGradient(
                0f to Color.Transparent,
                .13f to Color.Transparent,
                .87f to Color.Transparent,
                1f to Color.Transparent,
            ),
        )
    }
}

/** dB 文案：原型 db(v)
 *
 * 【v228 修】原阈值 v>0.03 才换算 dB，低于一律显示 "−∞ dB"。
 * 真机实测说话时 20ms 电平中位数只有 0.053、轻声段 0.01~0.03 ——
 * 也就是说用户正常说话时，界面上大部分时间都是 **−∞**，
 * 叠加波形只看每秒一次的快照，看起来就是"我说话他是一条直线"。
 * 这不是"采集没信号"（block_diag 的 in_rms 证明有信号），
 * 而是显示阈值把真实信号切掉了。
 *
 * 正确口径：以 -60dBFS 作为显示下限（16bit 动态范围的下沿），
 * 低于它才是真正的无声。0.001 对应 -60dB，与人耳可闻下限一致。
 */
fun levelToDb(v: Float): String =
    if (v > 0.001f) "%.1f dB".format(20 * kotlin.math.log10(v + 1e-9))
    else "−∞ dB"

/** 电平条：原型 .bar/.bar i（scaleX 动画由调用处用 animateFloatAsState） */
@Composable
fun LevelBar(level: Float, accent: Boolean) {
    // The neutral track is always visible; only real signal fills from the left.
    // This avoids the old inverted “−∞ = full coral” presentation.
    val reduceMotion = LocalGlassReduceMotion.current
    val target = level.coerceIn(0f, 1f)
    val displayed by animateFloatAsState(
        targetValue = target,
        animationSpec = if (reduceMotion) snap() else tween(if (target > 0f) 40 else 280, easing = LinearEasing),
        label = "level-fill-${if (accent) "output" else "input"}",
    )
    Box(
        modifier = Modifier
            .height(8.dp)
            .fillMaxSize()
            .clip(GlassPalette.PillShape)
            .background(if (GlassPalette.themeMode == "light") Color.Black.copy(alpha = .06f) else Color.White.copy(alpha = .10f)),
    ) {
        if (displayed > .001f) {
            Box(
                modifier = Modifier
                    .fillMaxSize(displayed)
                    .align(Alignment.CenterStart)
                    .background(Brush.horizontalGradient(listOf(GlassPalette.Primary.copy(alpha = .72f), GlassPalette.Primary))),
            )
        }
    }
}

/** 状态格（原型 .st 2×2）：四个真实状态 */
@Composable
fun StatusTile(label: String, value: String, on: Boolean) {
    // 网页 `.st b` 是 transition:color .3s；状态从未运行/未注入切到绿色时
    // 不能瞬跳，否则实时状态栏会显得生硬。
    val valueColor by animateColorAsState(
        targetValue = if (on) GlassPalette.Ok else GlassPalette.Ink2,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "status-tile-color-$label",
    )
    androidx.compose.foundation.layout.Column(
        // 对齐 `.st > div { padding:14px 16px }`，状态格不能贴外框。
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(label, fontSize = 12.sp, color = GlassPalette.Ink3)
        // 网页 `.st > div` 是 flex column gap:6px；此前3dp把标题和值挤在
        // 一起，使2×2状态格不像原型的清晰两层信息。
        Spacer(Modifier.height(6.dp))
        Text(
            value, fontSize = 14.sp,
            style = TextStyle(fontFamily = FontFamily.Monospace),
            color = valueColor,
        )
    }
}

/** 流程图节点（原型 .flow：采集→机架→变声→注入） */
@Composable
fun FlowNode(icon: String, label: String, sub: String, active: Boolean) {
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    val nodeShape = CircleShape
    // 网页 `.ic` 对图标、边框和底材统一使用 .5s transition；总线真实运行态
    // 变化时四个节点应像同一条链路被唤醒，而不是逐个硬跳。
    val nodeBorder by animateColorAsState(
        targetValue = if (active) GlassPalette.Primary else GlassPalette.cardBorder,
        animationSpec = if (reduceMotion) snap() else tween(500),
        label = "flow-node-border-$label",
    )
    val nodeBackground by animateColorAsState(
        targetValue = if (active) {
            androidx.compose.ui.graphics.lerp(
                GlassPalette.Surface,
                GlassPalette.Primary,
                .13f,
            )
        } else {
            // 网页 clay `.ic` 是浮起 s1 小实体；沿用 s2 会把流程节点压成
            // 背景槽，和暖棕底栏/开关的材质语言相冲突。
            if (clay) GlassPalette.Surface else GlassPalette.SurfaceAlt.copy(alpha = .8f)
        },
        animationSpec = if (reduceMotion) snap() else tween(500),
        label = "flow-node-background-$label",
    )
    val nodeIconColor by animateColorAsState(
        targetValue = if (active) GlassPalette.Primary else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) snap() else tween(500),
        label = "flow-node-icon-$label",
    )
    androidx.compose.foundation.layout.Column(
        // 网页 `.nd` 固定 width:56px；不能让文字长度决定节点宽度，否则四段
        // 流程和三根 connector 会在中文标签下被挤压得不均匀。
        modifier = Modifier.width(56.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .width(56.dp).height(56.dp)
                .then(
                    if (clay && active) Modifier.shadow(
                        3.dp,
                        nodeShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.Aurora().c1.copy(alpha = .42f),
                    ) else if (clay) Modifier.shadow(
                        3.dp,
                        nodeShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .32f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                    ) else Modifier,
                )
                .clip(nodeShape)
                .background(nodeBackground)
                .border(1.dp, nodeBorder, nodeShape),
            contentAlignment = Alignment.Center,
        ) {
            FlowGlyph(icon, nodeIconColor)
        }
        // 网页 `.nd` 以 gap:7px 串联44px图标、13px标题和11px副值；4dp
        // 会让流程节点标签贴得过近，削弱总线流程的呼吸感。
        Spacer(Modifier.height(7.dp))
        Text(label, fontSize = 13.sp, color = GlassPalette.Ink)
        Text(sub, fontSize = 11.sp, color = GlassPalette.Ink3)
    }
}

/**
 * 网页首页的 SVG 图标是 1.7px round stroke，不是 emoji。之前用 emoji 会随
 * 系统字体变形、占位和色彩都不受控，因此改为原生 Canvas 的同类线性 glyph。
 */
@Composable
private fun FlowGlyph(kind: String, color: Color) {
    Canvas(Modifier.width(22.dp).height(22.dp)) {
        val stroke = Stroke(width = 1.7f, cap = StrokeCap.Round)
        val w = size.width
        val h = size.height
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x1, y1), Offset(x2, y2), 1.7f, cap = StrokeCap.Round)
        when (kind) {
            "mic" -> {
                drawRoundRect(color, topLeft = Offset(w * .36f, h * .12f),
                    size = androidx.compose.ui.geometry.Size(w * .28f, h * .48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .14f), style = stroke)
                line(w * .22f, h * .49f, w * .22f, h * .55f)
                line(w * .78f, h * .49f, w * .78f, h * .55f)
                line(w * .22f, h * .55f, w * .22f, h * .55f)
                drawArc(color, 0f, 180f, false, Offset(w * .22f, h * .38f),
                    androidx.compose.ui.geometry.Size(w * .56f, h * .42f), style = stroke)
                line(w * .5f, h * .80f, w * .5f, h * .94f)
                line(w * .34f, h * .94f, w * .66f, h * .94f)
            }
            "sliders" -> {
                line(w * .15f, h * .30f, w * .72f, h * .30f); line(w * .84f, h * .30f, w * .92f, h * .30f)
                line(w * .15f, h * .72f, w * .27f, h * .72f); line(w * .43f, h * .72f, w * .92f, h * .72f)
                drawCircle(color, radius = w * .10f, center = Offset(w * .77f, h * .30f), style = stroke)
                drawCircle(color, radius = w * .10f, center = Offset(w * .35f, h * .72f), style = stroke)
            }
            "wave" -> {
                line(w * .10f, h * .50f, w * .18f, h * .50f); line(w * .31f, h * .32f, w * .31f, h * .68f)
                line(w * .48f, h * .14f, w * .48f, h * .86f); line(w * .65f, h * .32f, w * .65f, h * .68f)
                line(w * .82f, h * .41f, w * .82f, h * .59f); line(w * .90f, h * .50f, w * .93f, h * .50f)
            }
            else -> {
                // speaker
                val p = Path().apply {
                    moveTo(w * .14f, h * .40f); lineTo(w * .34f, h * .40f); lineTo(w * .60f, h * .20f)
                    lineTo(w * .60f, h * .80f); lineTo(w * .34f, h * .60f); lineTo(w * .14f, h * .60f); close()
                }
                drawPath(p, color, style = stroke)
                drawArc(color, -55f, 110f, false, Offset(w * .53f, h * .30f),
                    androidx.compose.ui.geometry.Size(w * .30f, h * .40f), style = stroke)
                drawArc(color, -55f, 110f, false, Offset(w * .54f, h * .12f),
                    androidx.compose.ui.geometry.Size(w * .43f, h * .76f), style = stroke)
            }
        }
    }
}

/** 原型 `.ln::after`：运行时沿线路径扫过的一束主题色。 */
@Composable
fun FlowConnector(active: Boolean, delayMillis: Int = 0, modifier: Modifier = Modifier) {
    val reduceMotion = LocalGlassReduceMotion.current
    // `.ln` 的基线也属于运行态反馈：网页运行时三条链路一起转为强调色，
    // 扫光只是其上的短暂高亮。先做 300ms 基线变色，再叠 1.4s 扫光。
    val lineColor by animateColorAsState(
        targetValue = if (active) GlassPalette.Primary.copy(alpha = .50f)
        else GlassPalette.LineStrong,
        animationSpec = if (reduceMotion) snap() else tween(300),
        label = "flow-line-color-$delayMillis",
    )
    val transition = if (active && !reduceMotion) rememberInfiniteTransition(label = "flow-sweep") else null
    val position = transition?.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        // 网页后三段连线分别延后 .2s / .4s 扫过，传递方向才清晰，而不是
        // 三条光束同时闪烁。
        animationSpec = infiniteRepeatable(
            tween(1400, delayMillis = delayMillis, easing = LinearEasing),
        ),
        label = "flow-position",
    )?.value ?: 0f
    Canvas(modifier.height(75.dp)) {
        // 节点 = 44 图标 + 7 间隔 + 标题/副值；连线固定经过图标中心(22dp)，不随文字落到底部。
        val y = 22.dp.toPx()
        drawLine(lineColor, Offset(0f, y), Offset(size.width, y), 2f)
        if (active) {
            val x = position * (size.width + 36f) - 18f
            drawLine(
                GlassPalette.Primary.copy(alpha = .9f),
                Offset(x - 14f, y), Offset(x + 14f, y), 2f,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun accent(): Color = GlassPalette.Aurora().c1
