package com.rvc.app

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
    val latencyMs by vm.latencyMs.collectAsState()
    val soc by vm.soc.collectAsState()
    val rootType by vm.rootType.collectAsState()
    val lastBlockMs by vm.inferenceBlockMs.collectAsState()
    val themeMode by vm.glassThemeMode.collectAsState()
    val skin by vm.glassSkin.collectAsState()
    val motionOff by vm.glassReduceMotion.collectAsState()
    var taps by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GlassEntrance(0) { Row(modifier = Modifier.fillMaxWidth().padding(top = 20.dp, start = 2.dp, end = 2.dp, bottom = 4.dp)) {
            Text("设置", fontSize = 30.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        } }

        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                    fontSize = 46.sp, color = GlassPalette.Ink,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = (-.04).sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                )
                Spacer(Modifier.width(6.dp))
                Text("秒", fontSize = 14.sp, color = GlassPalette.Ink3,
                    modifier = Modifier.padding(bottom = 8.dp))
            }
            Spacer(Modifier.height(14.dp))
            // 三段延迟条：块长 0.64 / 步进 0.54 / 推理实时耗时。
            Row(
                modifier = Modifier.fillMaxWidth().height(8.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                LatSeg(0.64f / 1.4f, GlassPalette.Ink, motionOff)
                LatSeg(0.54f / 1.4f, GlassPalette.Ink3, motionOff)
                LatSeg(((lastBlockMs / 1000f).coerceAtLeast(0.01f)) / 1.4f,
                    GlassPalette.Aurora().c1, motionOff)
            }
            // 网页是三条完整 kv 行，不是横向图例；窄屏也能稳定阅读。
            Spacer(Modifier.height(8.dp))
            LatencyInfoRow("块长", "0.64 s", GlassPalette.Ink)
            LatencyInfoRow("步进", "0.54 s", GlassPalette.Ink3)
            LatencyInfoRow("推理", if (lastBlockMs > 0) "${lastBlockMs} ms" else "—", GlassPalette.Aurora().c1, last = true)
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

        GlassEntrance(3) { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel2("外观")

        // ===== 深浅色：真实写 prefs，Activity 重建后由主题读取 =====
        // 原型 `.seg`：底层 s2、4dp 内边距、真实移动的 1/3 宽滑块。
        // 旧版只是给选中文字染底色，缺了整个分段控件最显眼的层次。
        Box(
            Modifier.fillMaxWidth().glassMaterialCard().padding(6.dp),
        ) {
            HtmlSegmentedTheme(themeMode = themeMode, reduceMotion = motionOff) { mode ->
                vm.setGlassThemeMode(mode)
            }
        }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("减弱动效", fontSize = 16.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text("关闭大部分动画与过渡", fontSize = 13.sp, color = GlassPalette.Ink3)
            }
            GlassSwitch(motionOff) {
                vm.setGlassReduceMotion(it)
            }
        } }

        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel2("设备")

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 设备卡同网页 `.pn` 一样直接容纳 `.kv`，行自身已有 14dp
                // 垂直节奏，不应再叠一层 8dp 容器留白。
                .padding(horizontal = 16.dp),
        ) {
            GlassInfoRow("SoC", soc ?: RoleManager.effectiveSoc() ?: "未知")
            GlassInfoRow("Root", rootType)
            GlassInfoRow(
                "版本", vm.core.appVersionName(), last = true,
                onClick = {
                    taps++
                    if (taps >= 5) { taps = 0; onOpenDebug() }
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
    val outerShape = RoundedCornerShape(GlassPalette.RIc.dp)
    val thumbShape = RoundedCornerShape(11.dp)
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
            .background(GlassPalette.SurfaceAlt)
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
                .height(40.dp)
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
                    ) else Modifier.shadow(2.dp, thumbShape),
                )
                .clip(thumbShape)
                .background(GlassPalette.Surface),
        )
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { index, label ->
                val active = index == selected
                // 网页 `.seg button` 以 .3s 变色；滑块已经在移动，文字若硬切会
                // 显得先于材质/主题状态落位。
                val segmentTextColor by animateColorAsState(
                    targetValue = if (active) GlassPalette.Ink else GlassPalette.Ink3,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "theme-segment-text-$index",
                )
                Text(
                    label,
                    fontSize = 14.sp,
                    color = segmentTextColor,
                    fontWeight = if (active) androidx.compose.ui.text.font.FontWeight(600)
                    else androidx.compose.ui.text.font.FontWeight.Normal,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        // 网页可见选择块是 40px；Android 点按热区扩大到 48dp，
                        // 不牺牲视觉比例，也不留下难点的小目标。
                        .height(48.dp)
                        .semantics { role = Role.Tab; this.selected = active }
                        .clickable { onPick(modes[index]) }
                        .padding(top = 14.dp),
                )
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
    val cardShape = RoundedCornerShape(16.dp)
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
        targetValue = if (id == "frost") GlassPalette.Surface.copy(alpha = 0.65f)
        else GlassPalette.Surface,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "skin-card-background-$id",
    )
    val cardBorder by animateColorAsState(
        targetValue = if (on) GlassPalette.Aurora().c1 else GlassPalette.LineStrong,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "skin-card-border-$id",
    )
    val selectedRing by animateColorAsState(
        targetValue = if (on) GlassPalette.Aurora().c1.copy(alpha = .72f) else Color.Transparent,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(300),
        label = "skin-card-ring-$id",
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
            .clip(cardShape)
            .background(cardBackground)
            .border(1.dp, cardBorder, cardShape)
            // `.sk button.on` 还有一层 inset accent ring；不要只靠改边框色，
            // 否则暖棕实体卡在选中时缺少网页那种贴合感。
            .border(1.dp, selectedRing, cardShape)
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
                        listOf(GlassPalette.Aurora().c1.copy(alpha = .92f), Color.Transparent),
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
                drawRoundRect(GlassPalette.Surface, cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()))
                // 不用 RenderEffect 做重阴影；preview 内用两条低对比边缘提示哑光凹凸。
                drawLine(GlassPalette.ClayPreviewLight.copy(alpha = .55f), Offset(4.dp.toPx(), 4.dp.toPx()),
                    Offset(size.width - 4.dp.toPx(), 4.dp.toPx()), 1.dp.toPx())
                drawLine(GlassPalette.ClayPreviewDark.copy(alpha = .65f), Offset(4.dp.toPx(), size.height - 4.dp.toPx()),
                    Offset(size.width - 4.dp.toPx(), size.height - 4.dp.toPx()), 2.dp.toPx())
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
