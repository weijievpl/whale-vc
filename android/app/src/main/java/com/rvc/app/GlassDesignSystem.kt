package com.rvc.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

/** 渐变中的底色只在绘制阶段读。 */
private val ButtonFillDraw: CacheDrawScope.(State<Color>) -> DrawResult = { fill ->
    onDrawBehind { drawRect(fill.value) }
}

/**
 * 第三轮统一设计系统的公共控件。
 * 几何结构只在这里定义，三种材质只读取 [GlassPalette] 的 token，页面不得再复制
 * 主按钮/状态行的按压、颜色和语义表达。
 */
@Composable
fun GlassPrimaryButton(
    text: String,
    enabled: Boolean = true,
    statusDescription: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduceMotion = LocalGlassReduceMotion.current
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) .97f else 1f,
        animationSpec = if (reduceMotion) snap() else tween(160),
        label = "primary-button-press",
    )
    val background = animateColorAsState(
        targetValue = when {
            !enabled -> GlassPalette.SurfaceAlt
            else -> GlassPalette.Primary
        },
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "primary-button-surface",
    )
    val labelColor = if (enabled) Color.White else GlassPalette.Ink3
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(GlassPalette.Compact.PrimaryButtonHeight.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(GlassPalette.PillShape)
            .drawCached(background, ButtonFillDraw)
            .semantics {
                role = Role.Button
                contentDescription = statusDescription ?: text
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .debugBounds("primary-button", BuildConfig.DEBUG),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = labelColor)
    }
}

/** 统一状态行：状态永远同时具备语义色圆点和可读文字，不能只靠颜色。 */
@Composable
fun GlassStatusRow(
    label: String,
    value: String,
    state: GlassStatus = GlassStatus.Neutral,
    last: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tone = when (state) {
        GlassStatus.Ok -> GlassPalette.Ok
        GlassStatus.Warning -> GlassPalette.Warn
        GlassStatus.Error -> GlassPalette.Danger
        GlassStatus.Info -> GlassPalette.Info
        GlassStatus.Neutral -> GlassPalette.Ink2
    }
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(8.dp).height(8.dp).clip(CircleShape).background(tone))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 14.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = tone)
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).padding(start = 16.dp, end = 16.dp).background(GlassPalette.Line))
    }
}

enum class GlassStatus { Ok, Warning, Error, Info, Neutral }

/** Debug-only Gallery：从隐藏调试页进入，用于逐材质/主题核对公共组件。 */
@Composable
fun GlassUiGallery(onClose: () -> Unit, onSelectTheme: (skin: String, mode: String) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { FrostTwinPrototype.markFirstFrame(context) }
    val options = listOf(
        "eng" to "light", "eng" to "dark", "frost" to "light",
        "frost" to "dark", "clay" to "light", "clay" to "dark",
    )
    Column(
        Modifier
            .background(GlassPalette.Bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("UI Gallery · Debug", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink)
        Text("切换六种材质/主题组合，检查公共组件的几何、对比度与触控状态。", fontSize = 12.sp, color = GlassPalette.Ink2)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.chunked(3).first().forEach { (skin, theme) ->
                GallerySelector("${skin}/${theme}") { onSelectTheme(skin, theme) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.chunked(3).last().forEach { (skin, theme) ->
                GallerySelector("${skin}/${theme}") { onSelectTheme(skin, theme) }
            }
        }
        GlassCard {
            Text("卡片与状态", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink)
            Spacer(Modifier.height(8.dp))
            GlassStatusRow("音频引擎", "运行中", GlassStatus.Ok)
            GlassStatusRow("注入通道", "未启用", GlassStatus.Neutral)
            GlassStatusRow("策略状态", "需要注意", GlassStatus.Warning, last = true)
        }
        GlassCard {
            Text("控件", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink)
            Spacer(Modifier.height(12.dp))
            GlassPrimaryButton("启动变声", statusDescription = "启动变声示例", onClick = { /* Gallery 仅展示样式 */ })
            Spacer(Modifier.height(8.dp))
            GlassPrimaryButton("不可用示例", enabled = false, statusDescription = "不可用示例", onClick = { /* disabled */ })
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("开关", color = GlassPalette.Ink, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                GlassSwitch(on = true, onChange = { _ -> /* Gallery 仅展示样式 */ })
            }
        }
        Text("长按/多击设置版本号进入调试页，再点 UI Gallery 返回本页。", fontSize = 12.sp, color = GlassPalette.Ink2)
        Text("‹ 返回调试", color = GlassPalette.Primary, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button, onClick = onClose))
    }
}

@Composable
private fun GallerySelector(label: String, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 11.sp,
        color = GlassPalette.Ink,
        modifier = Modifier
            .clip(RoundedCornerShape(GlassPalette.RIc.dp))
            .background(GlassPalette.SurfaceAlt)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
    )
}
