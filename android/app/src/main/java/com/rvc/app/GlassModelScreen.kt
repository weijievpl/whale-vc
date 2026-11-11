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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.21a / 磨砂玻璃 UI】模型页 —— 原型第 2 页复刻，真实数据。
 *
 * 对应原型结构：
 *   · 顶部 chip = 模型数量（真实 scanRoles 结果数）
 *   · 轮播卡片（原型 .car/.mc）→ 横向 LazyRow，点击选中
 *   · dots 指示条
 *   · 「使用中/使用它」按钮 → vm.setCurrentRole
 *   · 参数四滑块（key/rms/idx/prot）→ 真实 _debugKey/_debugRms/_debugIdx/_debugProt
 *   · 「恢复预设」→ 恢复默认值
 *   · 「按我的声音调校」入口（VoiceProfiler 已有功能，跳旧页）
 */
@Composable
fun GlassModelScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val roles by vm.roles.collectAsState()
    val currentRoleId by vm.currentRoleId.collectAsState()
    var selIdx by remember { mutableIntStateOf(
        roles.indexOfFirst { it.modelId == currentRoleId }.takeIf { it >= 0 } ?: 0) }

    // 参数滑块（真实值）
    var keyVal by remember { mutableFloatStateOf(vm.paramsKey().toFloat()) }
    var rmsVal by remember { mutableFloatStateOf(vm.paramsRms()) }
    var idxVal by remember { mutableFloatStateOf(vm.paramsIdx()) }
    var protVal by remember { mutableFloatStateOf(vm.paramsProt()) }
    // 原型 p0 基线（恢复预设用）
    val keyBase = remember { keyVal }
    val rmsBase = remember { rmsVal }
    val idxBase = remember { idxVal }
    val protBase = remember { protVal }
    val dirty = keyVal != keyBase || rmsVal != rmsBase || idxVal != idxBase || protVal != protBase

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("模型", fontSize = 24.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(700))
            Spacer(Modifier.weight(1f))
            GlassChip("${roles.size} 个", ok = roles.isNotEmpty())
        }

        // ===== 轮播卡片 =====
        androidx.compose.foundation.lazy.LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp),
        ) {
            items(roles.size) { i ->
                val r = roles[i]
                val sel = i == selIdx
                val act = r.modelId == currentRoleId
                Column(
                    modifier = Modifier
                        .width(148.dp)
                        .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                        .background(
                            if (sel) GlassPalette.Surface.copy(alpha = 0.62f)
                            else GlassPalette.Surface.copy(alpha = 0.30f))
                        .border(
                            1.dp,
                            if (act) GlassPalette.Aurora().c1
                            else if (sel) GlassPalette.LineStrong else GlassPalette.Line,
                            RoundedCornerShape(GlassPalette.RBig.dp))
                        .clickable {
                            selIdx = i
                            // 原型：轮播居中即选中（vib + ui()）
                        }
                        .padding(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(104.dp)
                            .clip(RoundedCornerShape(GlassPalette.RIc.dp))
                            .background(GlassPalette.SurfaceAlt.copy(alpha = 0.7f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        // 头像：RoleAvatar 已有查找逻辑；这里先用首字大字
                        Text(
                            r.name.take(1),
                            fontSize = 34.sp,
                            color = if (act) GlassPalette.Aurora().c1 else GlassPalette.Ink2,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(r.name, fontSize = 15.sp, color = GlassPalette.Ink,
                        fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                    Text(if (act) "使用中" else r.modelId.removePrefix("disk:"),
                        fontSize = 11.sp, color = GlassPalette.Ink3)
                }
            }
        }

        // dots（选中指示）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            roles.forEachIndexed { i, _ ->
                Box(
                    modifier = Modifier
                        .padding(horizontal = 3.dp)
                        .width(if (i == selIdx) 20.dp else 6.dp)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(
                            if (i == selIdx) GlassPalette.Aurora().c1
                            else GlassPalette.LineStrong),
                )
            }
        }

        // ===== 使用按钮 =====
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val selRole = roles.getOrNull(selIdx)
        val isAct = selRole != null && selRole.modelId == currentRoleId
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(RoundedCornerShape(GlassPalette.RBtn.dp))
                .background(
                    if (isAct) GlassPalette.SurfaceAlt.copy(alpha = 0.7f)
                    else GlassPalette.Aurora().c1)
                .clickable(enabled = !isAct && selRole != null) {
                    scope.launch(Dispatchers.Main) { selRole?.let { vm.setCurrentRole(it.modelId) } }
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (isAct) "当前使用中" else "使用「${selRole?.name ?: "-"}」",
                fontSize = 15.sp,
                color = if (isAct) GlassPalette.Ink3 else androidx.compose.ui.graphics.Color.White,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600),
            )
        }

        // ===== 参数卡 =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth()) {
                Text("参数 · ${selRole?.name ?: "-"}", fontSize = 14.sp, color = GlassPalette.Ink)
                Spacer(Modifier.weight(1f))
                if (dirty) {
                    Text("恢复预设", fontSize = 13.sp, color = GlassPalette.Aurora().c1,
                        modifier = Modifier.clickable {
                            keyVal = keyBase; rmsVal = rmsBase
                            idxVal = idxBase; protVal = protBase
                        })
                }
            }
            Spacer(Modifier.height(10.dp))
            GlassSlider("变调", "key", keyVal, -12f, 12f, 1f, showPlus = true, dec = 0) {
                keyVal = it; vm.setDebugKey(it.toInt().toString())
            }
            GlassSlider("音量混合", "rms", rmsVal, 0f, 1f, 0.05f, dec = 2) {
                rmsVal = it; vm.setDebugRms("%.2f".format(it))
            }
            GlassSlider("音色强度", "idx", idxVal, 0f, 1f, 0.05f, dec = 2) {
                idxVal = it; vm.setDebugIdx("%.2f".format(it))
            }
            GlassSlider("保护强度", "prot", protVal, 0f, 0.5f, 0.05f, dec = 2) {
                protVal = it; vm.setDebugProt("%.2f".format(it))
            }
        }

        // ===== 按我的声音调校（跳旧页入口，功能已有） =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(RoundedCornerShape(GlassPalette.RBtn.dp))
                .background(GlassPalette.Surface.copy(alpha = 0.30f))
                .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(GlassPalette.RBtn.dp))
                .clickable { vm.showNotice("录音调校在「变声」页：右上角「按我的声音调校」") },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("按我的声音调校 · 录 3 分钟纯人声", fontSize = 15.sp, color = GlassPalette.Ink)
        }
    }
}

/**
 * 原型 .sl 滑块复刻：label + 值（等宽字体）+ 轨道。
 * 写入走 vm.setDebugXxx（onParamsChanged 自动停旧会话，语义与旧页一致）。
 */
@Composable
private fun GlassSlider(
    label: String, sub: String, value: Float,
    min: Float, max: Float, step: Float,
    showPlus: Boolean = false, dec: Int = 0,
    onWrite: (Float) -> Unit,
) {
    var drag by remember { mutableFloatStateOf(0f) }
    Column(Modifier.padding(vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, color = GlassPalette.Ink)
            Spacer(Modifier.width(4.dp))
            Text(sub, fontSize = 11.sp, color = GlassPalette.Ink3)
            Spacer(Modifier.weight(1f))
            Text(
                (if (showPlus && value > 0) "+" else "") +
                    "%.{}f".format(dec).format(value),
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = if (drag > 0f) GlassPalette.Aurora().c1 else GlassPalette.Ink2,
            )
        }
        Spacer(Modifier.height(6.dp))
        top.yukonga.miuix.kmp.basic.Slider(
            value = value, onValueChange = { drag = 1f; onWrite(it) },
            onValueChangeFinished = { drag = 0f },
            valueRange = min..max,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
