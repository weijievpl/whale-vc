package com.rvc.app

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
import androidx.compose.runtime.mutableIntStateOf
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

    // 5 连击进调试（旧页同语义）
    var taps by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Text("设置", fontSize = 24.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(700))
        }

        SectionLabel2("端到端延迟")

        // ===== 延迟分解卡（原型 .lat 三色条） =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    if (latencyMs != null)
                        "%.1f".format((latencyMs!!.toIntOrNull() ?: 1300) / 1000f)
                    else "1.3",
                    fontSize = 40.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                )
                Spacer(Modifier.width(6.dp))
                Text("秒", fontSize = 14.sp, color = GlassPalette.Ink3,
                    modifier = Modifier.padding(bottom = 8.dp))
            }
            Spacer(Modifier.height(10.dp))
            // 三段延迟条：块长 0.64 / 步进 0.54 / 推理 ~0.22（引擎常量，真实）
            // 三段延迟条（fillMaxWidth 比例 → 视觉近似原型 flex）
            Row(
                modifier = Modifier.fillMaxWidth().height(10.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(Modifier.fillMaxWidth(0.40f).height(10.dp).clip(RoundedCornerShape(3.dp)).background(GlassPalette.Ink))
                Box(Modifier.fillMaxWidth(0.56f).height(10.dp).clip(RoundedCornerShape(3.dp)).background(GlassPalette.Ink3))
                Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(3.dp)).background(GlassPalette.Aurora().c1))
            }
            Spacer(Modifier.height(12.dp))
            Row {
                Legend("块长", "0.64 s", GlassPalette.Ink)
                Spacer(Modifier.width(18.dp))
                Legend("步进", "0.54 s", GlassPalette.Ink3)
                Spacer(Modifier.width(18.dp))
                Legend("推理", "0.22 s", GlassPalette.Aurora().c1)
            }
        }

        SectionLabel2("外观")

        // ===== 深浅色（跟随系统默认，与本 Activity 主题一致） =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("跟随系统", "深色", "浅色").forEachIndexed { i, label ->
                val on = i == 1   // 磨砂 UI 当前深色实现
                Text(
                    label,
                    fontSize = 13.sp,
                    color = if (on) Color.White else GlassPalette.Ink2,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(GlassPalette.RBtn.dp))
                        .background(
                            if (on) GlassPalette.SurfaceAlt.copy(alpha = 0.9f)
                            else Color.Transparent)
                        .clickable {
                            if (i == 0) {
                                // 版本 5 连击 = 进调试（与旧页一致）
                                vm.showNotice("深浅色跟随系统主题（磨砂 UI 当前为深色版）")
                            } else {
                                vm.showNotice("深浅色跟随系统主题（磨砂 UI 当前为深色版）")
                            }
                        }
                        .padding(vertical = 10.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }

        SectionLabel2("设备")

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            GlassInfoRow("SoC", soc ?: RoleManager.effectiveSoc() ?: "未知")
            GlassInfoRow("Root", rootType)
            GlassInfoRow(
                "版本", "0.4.21a（5 连击进调试）", last = true,
                onClick = {
                    taps++
                    if (taps >= 5) { taps = 0; onOpenDebug() }
                })        }
    }
}

@Composable
private fun SectionLabel2(label: String) {
    Text(label, fontSize = 13.sp, color = GlassPalette.Ink2,
        modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun Legend(label: String, value: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(8.dp).height(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.width(5.dp))
        Text("$label ", fontSize = 12.sp, color = GlassPalette.Ink2)
        Text(value, fontSize = 12.sp, color = GlassPalette.Ink2,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}

@Composable
private fun GlassInfoRow(
    label: String, value: String, last: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .let { if (onClick != null) it.clickable { onClick() } else it },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = GlassPalette.Ink)
        Spacer(Modifier.weight(1f))
        Text(value, fontSize = 13.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            color = GlassPalette.Ink2)
    }
}
