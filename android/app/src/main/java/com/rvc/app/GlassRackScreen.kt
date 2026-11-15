package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.21a / 磨砂玻璃 UI】机架页 —— 原型第 3 页复刻，真实数据。
 *
 * 真实数据源（全部已有，零新增业务）：
 *   rackEnabled / highpassOn+highpassHz / gateOn+gateThresholdDb /
 *   eqOn / compOn+compThresholdDb+compRatio+compMakeupDb
 * pills（输入→高通→噪声门→均衡→压缩→输出）按各模块真实开关上色。
 */
@Composable
fun GlassRackScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val hpOn by vm.highpassOn.collectAsStateWithLifecycle()
    val hpHz by vm.highpassHz.collectAsStateWithLifecycle()
    val gateOn by vm.gateOn.collectAsStateWithLifecycle()
    val gateTh by vm.gateThresholdDb.collectAsStateWithLifecycle()
    val eqOn by vm.eqOn.collectAsStateWithLifecycle()
    val compOn by vm.compOn.collectAsStateWithLifecycle()
    val compTh by vm.compThresholdDb.collectAsStateWithLifecycle()
    val compRatio by vm.compRatio.collectAsStateWithLifecycle()
    val compMakeup by vm.compMakeupDb.collectAsStateWithLifecycle()
    // 网页 `#mods` 以 .3s opacity 表达总机架旁路；直接赋 alpha 会让整块
    // 参数区在开关切换时闪断，也失去原型的“保留参数、暂不可调”层次。
    val rackContentAlpha by animateFloatAsState(
        targetValue = if (rackEnabled) 1f else .58f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "rack-content-alpha",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassEntrance(0) { Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp)) {
            Text("机架", fontSize = GlassPalette.Compact.PageTitle.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        } }

        // ===== 总开关卡 =====
        GlassEntrance(1) { Row(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 网页 `.mh` 是 14px×16px，不是四边统一 16；缩短纵向可让
                // 总开关卡回到原型紧凑高度，同时不压缩右侧 48dp 热区。
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("效果机架", fontSize = 15.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text("麦克风先过机架再变声，人声更干净更大声",
                    fontSize = 12.sp, color = GlassPalette.Ink3)
            }
            GlassSwitch(rackEnabled) { vm.setRackEnabled(it) }
        } }

        // ===== pills 链路 =====
        // 外层卡固定占满可用宽度；横向滚动只作用于内层内容，不能把卡片的
        // 测量宽度收缩成最后一颗 chip，从而挤坏“压缩 / 输出”。
        GlassEntrance(2) { Box(
            modifier = Modifier.fillMaxWidth().glassMaterialCard().padding(vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassPill("输入", true); ChainArrow()
                GlassPill("高通", rackEnabled && hpOn); ChainArrow()
                GlassPill("噪声门", rackEnabled && gateOn); ChainArrow()
                GlassPill("均衡", rackEnabled && eqOn); ChainArrow()
                GlassPill("压缩", rackEnabled && compOn); ChainArrow()
                GlassPill("输出", rackEnabled)
            }
        } }
        Text("亮起的阶段已启用", fontSize = 12.sp, color = GlassPalette.glassInkSecondary(), modifier = Modifier.padding(start = 12.dp))

        if (!rackEnabled) {
            Text("开启效果机架后可调整", fontSize = 12.sp, color = GlassPalette.glassInkSecondary(),
                modifier = Modifier
                    .clip(RoundedCornerShape(50.dp))
                    .glassSmall(RoundedCornerShape(50.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp))
        }

        // 网页 #mods 是一个连续机架容器，不是四张散卡。总机架旁路时仍保留
        // 当前已展开参数，只降透明度并禁止修改，方便用户做 A/B 对比。
        GlassEntrance(3) { Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                .animateContentSize()
                .graphicsLayer { alpha = rackContentAlpha },
        ) {
            GlassModuleSection("高通滤波", "去低频轰隆声", hpOn,
                enabled = rackEnabled, onToggle = { vm.setHighpassOn(it) }) {
                RackSlider("切频", hpHz, 20f, 300f, 5f, unit = " Hz", dec = 0,
                    onWrite = { vm.setHighpassHz(it) })
            }
            RackDivider()
            GlassModuleSection("噪声门", "安静时自动静音", gateOn,
                enabled = rackEnabled, onToggle = { vm.setGateOn(it) }) {
                RackSlider("门限", gateTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                    onWrite = { vm.setGateThresholdDb(it) })
            }
            RackDivider()
            // 引擎仍保留真实五段参数；首页级信息架构对齐网页，避免把实现细节
            // 误当作用户任务标题。
            GlassModuleSection("均衡器", "调音色", eqOn,
                enabled = rackEnabled, onToggle = { vm.setEqOn(it) }) {
                val gains by vm.eqGains.collectAsStateWithLifecycle()
                val labels = listOf("低频", "中低", "中频", "中高", "高频")
                labels.forEachIndexed { i, label ->
                    RackSlider(label, gains.getOrElse(i) { 0f }, -12f, 12f, 0.5f,
                        unit = " dB", dec = 1, showPlus = true,
                        onWrite = { vm.setEqGain(i, it) })
                }
            }
            RackDivider()
            GlassModuleSection("压缩器", "小声放大、大声压平", compOn,
                enabled = rackEnabled, onToggle = { vm.setCompOn(it) }) {
                RackSlider("门限", compTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                    onWrite = { vm.setCompThresholdDb(it) })
                RackSlider("压缩比", compRatio, 1f, 10f, 0.5f, unit = ":1", dec = 1,
                    onWrite = { vm.setCompRatio(it) })
                RackSlider("补偿", compMakeup, 0f, 12f, 0.5f, unit = " dB", dec = 1, showPlus = true,
                    onWrite = { vm.setCompMakeupDb(it) })
            }
        } }
    }
}

/** 原型 .sw 开关（药丸滑块） */
@Composable
fun GlassSwitch(
    on: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduceMotion = LocalGlassReduceMotion.current
    val pressScale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) .94f else 1f,
        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap()
        else tween(180, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f)),
        label = "switch-press",
    )
    // 原型 `.sw` 背景以 300ms 改变；开关位置已经缓动，底色也不能硬切。
    val clay = GlassPalette.skin == "clay"
    // 开启态仍有明确强调，但先由二级表面托住，避免深色模式变成刺眼橙色胶囊。
    val targetTrackColor = GlassPalette.switchTrack(on).copy(alpha = if (enabled) 1f else .45f)
    val trackColor by animateColorAsState(
        targetValue = targetTrackColor,
        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(300),
        label = "switch-track-color",
    )
    Box(
        modifier = Modifier
            .width(48.dp)
            .height(48.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .semantics {
                role = Role.Switch
                stateDescription = if (on) "已开启" else "已关闭"
            }
                        // .clickable(enabled = enabled) 的禁用语义必须保留；interactionSource 只用于按压动画。
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) { onChange(!on) }
              .debugBounds("switch", BuildConfig.DEBUG),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(46.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(trackColor),
        ) {
            val x by animateDpAsState(
                targetValue = if (on) 22.dp else 3.dp,
                animationSpec = if (reduceMotion) androidx.compose.animation.core.snap()
                else tween(450, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f)),
                label = "switch-thumb",
            )
            Box(
                Modifier
                    .offset(x = x, y = 3.dp)
                    .width(20.dp)
                    .height(20.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    // clay 的 thumb 属于“凸起实体”，网页用 sh2（比卡片短、
                    // 更紧的双向阴影）；通用 2dp 阴影会让暖棕开关仍像系统控件。
                    .then(
                        if (clay) Modifier.shadow(
                            4.dp,
                            androidx.compose.foundation.shape.CircleShape,
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .56f),
                            spotColor = GlassPalette.ClayShadow,
                        // Frost 的开关 thumb 只需纯白实体与轨道对比；小阴影在
                        // 模糊场景会泛成灰色圆弧，工程皮肤仍保留原有轻阴影。
                        ) else if (GlassPalette.skin == "frost") Modifier else Modifier.shadow(2.dp, androidx.compose.foundation.shape.CircleShape),
                    )
                    // 网页 clay `.sw::after` 的关闭态为 s1，而开启态明确提亮为
                    // 白色：这是哑光开关“从内凹轨道抬起”的关键对比。此前两个
                    // 状态都用 Surface，导致开启时缺少原型的精致高光层次。
                    .background(GlassPalette.switchThumb().copy(alpha = if (enabled) 1f else .45f)),
            )
        }
    }
}

@Composable
private fun GlassPill(label: String, on: Boolean) {
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    // 原型 `.fp` 的前景/背景共用 .35s transition；真实机架状态变化时不应硬跳。
    val pillTextColor by animateColorAsState(
        targetValue = if (on) GlassPalette.Primary else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(350),
        label = "rack-pill-text-$label",
    )
    val pillBackground by animateColorAsState(
        // clay 的未激活 pill 是浮起的 s1；激活后网页使用内凹 ins，而不是
        // frost/engineering 共用的半透明强调底。先保留强调色语义，再将它向
        // Surface 收敛，令暖棕效果链像同一块软质机架的一部分。
        targetValue = when {
            clay && on -> androidx.compose.ui.graphics.lerp(
                GlassPalette.Surface,
                GlassPalette.Primary,
                .13f,
            )
            clay -> GlassPalette.Surface
            on -> GlassPalette.Primary.copy(alpha = .17f)
            else -> GlassPalette.SurfaceAlt
        },
        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(350),
        label = "rack-pill-background-$label",
    )
    val pillShape = RoundedCornerShape(99.dp)
    Text(
        label,
        fontSize = 13.sp,
        color = pillTextColor,
        modifier = Modifier
            .then(
                if (clay && on) Modifier.shadow(
                    3.dp,
                    pillShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .40f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .56f),
                ) else if (clay) Modifier.shadow(
                    3.dp,
                    pillShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .30f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .42f),
                ) else Modifier,
            )
            .clip(pillShape)
            // 网页 .fp.on = 主题色 17% 混入 s2，并非不透明绿色标签。
            .background(pillBackground)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ChainArrow() {
    Box(Modifier.width(8.dp).height(1.dp).background(GlassPalette.LineStrong))
}

/** 原型 .mod 展开卡：标题 + 开关 + 展开内容（开才显示滑块） */
@Composable
private fun GlassModuleSection(
    title: String, sub: String, on: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        // 网页 `.mb` 以 400ms/.2,.8,.2,1 从 0fr 展开；默认
        // animateContentSize 使用弹簧，会让参数区出现额外回弹，不像原型。
        modifier = Modifier.fillMaxWidth().animateContentSize(
            animationSpec = if (LocalGlassReduceMotion.current) {
                androidx.compose.animation.core.snap()
            } else {
                tween(400, easing = CubicBezierEasing(.2f, .8f, .2f, 1f))
            },
        ),
    ) {
        Row(
            // 连续机架内各 `.mh` 仍是网页规格 h16/v14；此前沿用16四边会
            // 让四个模块头累计膨胀8dp以上，打开参数时尤其不像原型。
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text(sub, fontSize = 13.sp, color = GlassPalette.Ink3)
            }
            GlassSwitch(on = on, enabled = enabled, onChange = onToggle)
        }
        if (on) {
            // 网页 `.mb .in > div` 是 h16/b8；12dp 底部会使每个模块参数区
            // 额外拖长，压缩器/均衡器尤为明显。
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), content = content)
        }
    }
}

@Composable
private fun RackDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))

@Composable
private fun RackSlider(
    label: String, value: Float, min: Float, max: Float, step: Float,
    unit: String, dec: Int = 0, showPlus: Boolean = false,
    onWrite: (Float) -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    val reduceMotion = LocalGlassReduceMotion.current
    // 原型 `.sl output` 拖动时以 .2s 进入强调色；机架参数写入真实 Flow
    // 的频率较高，用颜色过渡可以避免读数随每次采样突跳。
    val valueColor by animateColorAsState(
        targetValue = if (dragging) GlassPalette.Primary else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "rack-slider-value-$label",
    )
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(
                (if (showPlus && value > 0) "+" else "") +
                    ("%." + dec + "f").format(value) + unit,
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = valueColor,
            )
        }
        // 对齐网页 input[type=range]：30dp 热区、4dp 轨、22dp thumb；
        // Miuix Slider 的材质和 thumb 尺寸不等价，改用同类 Canvas 手势层，
        // 仍通过 onWrite 回写同一个真实离散机架参数。
        RackHtmlRange(
            value = value,
            min = min,
            max = max,
            onDragState = { dragging = it },
            onWrite = { onWrite(snapRackStep(it, min, max, step)) },
            valueRange = min..max,
        )
    }
}

@Composable
private fun RackHtmlRange(
    value: Float,
    min: Float,
    max: Float,
    onDragState: (Boolean) -> Unit,
    onWrite: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
) {
    var widthPx by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    val clay = GlassPalette.skin == "clay"
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.25f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            250, easing = CubicBezierEasing(.3f, 1.6f, .5f, 1f),
        ),
        label = "rack-range-thumb-scale",
    )
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(min, max, widthPx) {
                fun writeAt(x: Float) {
                    if (widthPx <= 0) return
                    onWrite(min + (max - min) * (x / widthPx).coerceIn(0f, 1f))
                }
                detectDragGestures(
                    onDragStart = { pos -> dragging = true; onDragState(true); writeAt(pos.x) },
                    onDragEnd = { dragging = false; onDragState(false) },
                    onDragCancel = { dragging = false; onDragState(false) },
                    onDrag = { change, _ -> change.consume(); writeAt(change.position.x) },
                )
            },
    ) {
        val pct = ((value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f, 1f)
        val y = size.height / 2f
        val thumbX = size.width * pct
        val accent = GlassPalette.Primary
        val trackWidth = if (clay) 8.dp.toPx() else 4.dp.toPx()
        if (clay) {
            drawLine(GlassPalette.SurfaceAlt, Offset(0f, y), Offset(size.width, y), trackWidth, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        } else {
            drawLine(GlassPalette.LineStrong, Offset(0f, y), Offset(size.width, y), trackWidth)
        }
        drawLine(accent, Offset(0f, y), Offset(thumbX, y), trackWidth, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        // 命中层仍为30dp，仅收紧可见 thumb，避免参数区显得像系统大控件。
        val radius = 11.dp.toPx() * thumbScale
        drawCircle(if (clay) GlassPalette.Surface else GlassPalette.sliderThumb(), radius, Offset(thumbX, y))
        drawCircle(GlassPalette.LineStrong, radius, Offset(thumbX, y), style = Stroke(.7.dp.toPx()))
    }
}

/** 原型 range 的 step 不能在原生滑块上悄悄退化为连续写入。 */
private fun snapRackStep(value: Float, min: Float, max: Float, step: Float): Float =
    (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)
