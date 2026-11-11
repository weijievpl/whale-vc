package com.rvc.app

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    val rackEnabled by vm.rackEnabled.collectAsState()
    val hpOn by vm.highpassOn.collectAsState()
    val hpHz by vm.highpassHz.collectAsState()
    val gateOn by vm.gateOn.collectAsState()
    val gateTh by vm.gateThresholdDb.collectAsState()
    val eqOn by vm.eqOn.collectAsState()
    val compOn by vm.compOn.collectAsState()
    val compTh by vm.compThresholdDb.collectAsState()
    val compRatio by vm.compRatio.collectAsState()
    val compMakeup by vm.compMakeupDb.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(top = 20.dp, start = 2.dp, end = 2.dp, bottom = 4.dp)) {
            Text("机架", fontSize = 30.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        }

        // ===== 总开关卡 =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("效果机架", fontSize = 15.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text("麦克风先过机架再变声，人声更干净更大声",
                    fontSize = 12.sp, color = GlassPalette.Ink3)
            }
            GlassSwitch(rackEnabled) { vm.setRackEnabled(it) }
        }

        // ===== pills 链路 =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassPill("输入", true)
            ChainArrow()
            GlassPill("高通", rackEnabled && hpOn)
            ChainArrow()
            GlassPill("噪声门", rackEnabled && gateOn)
            ChainArrow()
            GlassPill("均衡", rackEnabled && eqOn)
            ChainArrow()
            GlassPill("压缩", rackEnabled && compOn)
            ChainArrow()
            GlassPill("输出", rackEnabled)
        }

        // ===== 模块展开卡（仅 rackEnabled 时可交互） =====
        GlassModuleCard("高通滤波", "去低频轰隆声", hpOn,
            enabled = rackEnabled, onToggle = { vm.setHighpassOn(it) }) {
            RackSlider("切频", hpHz, 20f, 300f, 5f, unit = " Hz", dec = 0,
                onWrite = { vm.setHighpassHz(it) })
        }
        GlassModuleCard("噪声门", "安静时自动静音", gateOn,
            enabled = rackEnabled, onToggle = { vm.setGateOn(it) }) {
            RackSlider("门限", gateTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                onWrite = { vm.setGateThresholdDb(it) })
        }
        GlassModuleCard("均衡器", "五段音色修饰", eqOn,
            enabled = rackEnabled, onToggle = { vm.setEqOn(it) }) {
            val gains by vm.eqGains.collectAsState()
            val labels = listOf("低频", "中低", "中频", "中高", "高频")
            labels.forEachIndexed { i, label ->
                RackSlider(label, gains.getOrElse(i) { 0f }, -12f, 12f, 0.5f,
                    unit = " dB", dec = 1, showPlus = true,
                    onWrite = { vm.setEqGain(i, it) })
            }
        }
        GlassModuleCard("压缩器", "小声放大、大声压平", compOn,
            enabled = rackEnabled, onToggle = { vm.setCompOn(it) }) {
            RackSlider("门限", compTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                onWrite = { vm.setCompThresholdDb(it) })
            RackSlider("压缩比", compRatio, 1f, 10f, 0.5f, unit = ":1", dec = 1,
                onWrite = { vm.setCompRatio(it) })
            RackSlider("补偿", compMakeup, 0f, 12f, 0.5f, unit = " dB", dec = 1, showPlus = true,
                onWrite = { vm.setCompMakeupDb(it) })
        }
    }
}

/** 原型 .sw 开关（药丸滑块） */
@Composable
fun GlassSwitch(
    on: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .width(46.dp)
            .height(27.dp)
            .clip(RoundedCornerShape(99.dp))
            .background(
                (if (on) GlassPalette.Ok else GlassPalette.LineStrong)
                    .copy(alpha = if (enabled) 1f else 0.45f)
            )
            .clickable(enabled = enabled) { onChange(!on) }
            .padding(3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .width(21.dp)
                .height(21.dp)
                .clip(androidx.compose.foundation.shape.CircleShape)
                .background(Color.White),
        )
    }
}

@Composable
private fun GlassPill(label: String, on: Boolean) {
    Text(
        label,
        fontSize = 11.sp,
        color = if (on) Color.White else GlassPalette.Ink3,
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(if (on) GlassPalette.Ok.copy(alpha = 0.85f) else GlassPalette.Line)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun ChainArrow() {
    Text("·", fontSize = 12.sp, color = GlassPalette.Ink3)
}

/** 原型 .mod 展开卡：标题 + 开关 + 展开内容（开才显示滑块） */
@Composable
private fun GlassModuleCard(
    title: String, sub: String, on: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GlassPalette.RBig.dp))
            .background(GlassPalette.cardSurface())
            .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
            .animateContentSize(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text(sub, fontSize = 13.sp, color = GlassPalette.Ink3)
            }
            GlassSwitch(on = on, enabled = enabled, onChange = onToggle)
        }
        if (on && enabled) {
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), content = content)
        }
    }
}

@Composable
private fun RackSlider(
    label: String, value: Float, min: Float, max: Float, step: Float,
    unit: String, dec: Int = 0, showPlus: Boolean = false,
    onWrite: (Float) -> Unit,
) {
    Column(Modifier.padding(vertical = 6.dp)) {
        Row {
            Text(label, fontSize = 13.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(
                (if (showPlus && value > 0) "+" else "") +
                    ("%." + dec + "f").format(value) + unit,
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = GlassPalette.Ink2,
            )
        }
        top.yukonga.miuix.kmp.basic.Slider(
            value = value,
            onValueChange = { onWrite(snapRackStep(it, min, max, step)) },
            valueRange = min..max,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 原型 range 的 step 不能在原生滑块上悄悄退化为连续写入。 */
private fun snapRackStep(value: Float, min: Float, max: Float, step: Float): Float =
    (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)
