package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.21 / 组件增强】按外援原型（shell/index.html + components.html）落地的组件层。
 *
 * 为什么单独一个文件：原型里 Hero / Card / Inset 是**三层表面**，
 * 现有 GlassWidgets 只有一层卡片。先在这里补"凹槽(inset)"与两个新控件，
 * 旧屏继续用旧控件，逐屏替换，避免一次性改动把五屏全弄坏。
 *
 * 数值全部来自原型 CSS（浅色 frost）：
 *   well  bg rgba(24,35,64,.045)  border rgba(24,35,64,.065)
 *   chip  高 22dp 圆角 8dp 字号 11
 *   VU    16 段 段高 7dp 间距 2dp 圆角 2dp
 */
object GlassPro {

    /** 凹槽底：波形槽 / VU 轨道 / 参数微胶囊 共用。 */
    fun wellBackground(): Color =
        if (GlassPalette.themeMode == "light") Color(0x0C182340)
        else Color(0x47000000)

    fun wellBorder(): Color =
        if (GlassPalette.themeMode == "light") Color(0x11182340)
        else Color(0x12FFFFFF)

    /** 电平分段配色：绿 → 琥珀 → 珊瑚（与原型一致）。 */
    fun segmentColor(i: Int, total: Int, on: Boolean): Color {
        if (!on) return if (GlassPalette.themeMode == "light") Color(0x14182340) else Color(0x1FFFFFFF)
        val t = i.toFloat() / (total - 1).coerceAtLeast(1)
        return when {
            t < 0.62f -> GlassPalette.Ok
            t < 0.84f -> GlassPalette.Warn
            else -> GlassPalette.Primary
        }
    }
}

/**
 * 16 段玻璃 VU 电平表。
 *
 * 原型要点：**静音时不是一条灰线**——轨道仍在，只是所有段熄灭，
 * 所以"没声"和"坏了"在视觉上能分开。
 *
 * @param level 0..1 的实时电平（来自真实 RMS）
 * @param accent true = 输出（珊瑚色峰值段更早亮）
 */
@Composable
fun ProVuBar(
    level: Float,
    accent: Boolean = false,
    segments: Int = 16,
    modifier: Modifier = Modifier,
) {
    val v = level.coerceIn(0f, 1f)
    val lit = (v * segments).toInt().coerceIn(0, segments)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(7.dp))
            .background(GlassPro.wellBackground())
            .border(1.dp, GlassPro.wellBorder(), RoundedCornerShape(7.dp))
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (i in 0 until segments) {
            val on = i < lit
            Box(
                Modifier
                    .weight(1f)
                    .height(7.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(GlassPro.segmentColor(i, segments, on)),
            )
        }
    }
}

/**
 * 参数胶囊行：`KEY 0` `IDX 0.95` `RMS 0.25`。
 *
 * 原型把原来一行灰字拆成三颗等宽微胶囊——键和值分层，扫读时不会把
 * 0.95 看成 0 的一部分，跳动时也不会整行抖。
 */
@Composable
fun ProParamChips(
    key: String,
    idx: String,
    rms: String,
    modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ProChip("KEY", key)
        ProChip("IDX", idx)
        ProChip("RMS", rms)
    }
}

@Composable
private fun ProChip(label: String, value: String) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(GlassPro.wellBackground())
            .border(1.dp, GlassPro.wellBorder(), RoundedCornerShape(8.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 9.5.sp, color = GlassPalette.Ink3, fontWeight = FontWeight.Medium)
        Box(Modifier.width(4.dp))
        Text(
            value,
            fontSize = 11.5.sp,
            color = GlassPalette.Ink2,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * 语义状态点：`○ 未运行` / `● 运行中`。
 * 原型用"形状 + 颜色 + 文字"三重表达，色弱也能分清。
 */
@Composable
fun ProStatusValue(
    text: String,
    tone: ProTone,
    modifier: Modifier = Modifier,
) {
    val c = when (tone) {
        ProTone.Idle -> GlassPalette.Ink3
        ProTone.Ok -> GlassPalette.Ok
        ProTone.Warn -> GlassPalette.Warn
        ProTone.Bad -> GlassPalette.Danger
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .width(7.dp)
                .height(7.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(c),
        )
        Box(Modifier.width(7.dp))
        Text(text, fontSize = 13.5.sp, color = if (tone == ProTone.Idle) GlassPalette.Ink2 else GlassPalette.Ink)
    }
}

enum class ProTone { Idle, Ok, Warn, Bad }
