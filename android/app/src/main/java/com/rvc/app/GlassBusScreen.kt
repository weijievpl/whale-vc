package com.rvc.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import java.util.Locale

/**
 * 【v0.4.20a / 磨砂玻璃 UI】总线页（原型首页 frost 复刻，真实数据）。
 *
 * 数据源（全部真实，无演示值）：
 *   halActive / injectRunning / engineStats / injectStats / notice
 *   AppAudioPreview.inputLevel / outputLevel（新增电平字段）
 *   roles + currentRoleId（当前角色名与参数）
 *   _injectTargets（注入路数）
 *   captureSourceName / rootType
 */
@Composable
fun GlassBusScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoModel: () -> Unit,
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsState()
    val injectRunning by vm.injectRunning.collectAsState()
    val engineStats by vm.engineStats.collectAsState()
    val inputLevel by vm.inputLevel.collectAsState()
    val outputLevel by vm.outputLevel.collectAsState()
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsState()
    val injectStats by vm.injectStats.collectAsState()
    val roles by vm.roles.collectAsState()
    val currentRoleId by vm.currentRoleId.collectAsState()
    val injectTargets by vm.injectTargets.collectAsState()
    val captureName by vm.captureSourceName.collectAsState()

    val running = halActive
    val curRole = roles.firstOrNull { it.modelId == currentRoleId } ?: roles.firstOrNull()

    // StateFlow 每秒输入真实 RMS；WaveCanvas 在帧循环中平滑插值，保持网页 60fps 的运动感。
    val inLevel = inputLevel
    val outLevel = outputLevel

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ===== 顶栏 =====
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp, start = 2.dp, end = 2.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("总线", fontSize = 30.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
            Spacer(Modifier.weight(1f))
            GlassChip(
                "Root · ${vm.rootType.collectAsState().value}",
                ok = true,
            )
        }

        // ===== hero 卡（角色 + 波形 + 启停按钮） =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RHero.dp))
                .background(GlassPalette.Surface.copy(alpha = GlassPalette.HeroAlpha))
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RHero.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 角色条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(GlassPalette.RSm.dp))
                    .background(GlassPalette.SurfaceAlt.copy(alpha = 0.5f))
                    .clickable { onGoModel() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "🙂",
                    fontSize = 22.sp,
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(curRole?.name ?: "未选择模型", fontSize = 16.sp,
                        color = GlassPalette.Ink,
                        fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                    Text(
                        curRole?.modelId?.removePrefix("disk:") ?: "去模型页选择",
                        fontSize = 12.sp, color = GlassPalette.Ink3,
                    )
                }
                Text("›", fontSize = 18.sp, color = GlassPalette.Ink3)
            }
            // 波形
            WaveCanvas(
                inputLevel = inLevel, outputLevel = outLevel,
                running = running, accent = GlassPalette.Aurora().c1,
                modifier = Modifier.fillMaxWidth().height(116.dp),
            )
            // dB 双条
            val animIn by animateFloatAsState(
                inLevel.coerceIn(0f, 1f), tween(GlassPalette.DurFast), label = "in")
            val animOut by animateFloatAsState(
                outLevel.coerceIn(0f, 1f), tween(GlassPalette.DurFast), label = "out")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("输入", fontSize = 12.sp, color = GlassPalette.Ink2, modifier = Modifier.width(34.dp))
                Text(levelToDb(inLevel), fontSize = 12.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = if (running) GlassPalette.Ok else GlassPalette.Ink3)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) { LevelBar(animIn, accent = false) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("输出", fontSize = 12.sp, color = GlassPalette.Ink2, modifier = Modifier.width(34.dp))
                Text(levelToDb(outLevel), fontSize = 12.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = if (running) GlassPalette.Ok else GlassPalette.Ink3)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) { LevelBar(animOut, accent = true) }
            }
            // 启停主按钮（原型 .go）
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
                    .clip(RoundedCornerShape(GlassPalette.RHero.dp))
                    .background(
                        if (running) GlassPalette.Aurora().c1 else GlassPalette.Ink
                    )
                    .clickable {
                        scope.launch(Dispatchers.Main) { vm.setHalActive(!running) }
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (running) "停止变声" else "启动变声",
                    fontSize = 17.sp,
                    color = if (running) Color.White else GlassPalette.Bg,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                )
            }
        }

        // ===== 流程图（采集→机架→变声→注入，真实状态上色） =====
        val rackEnabled by vm.rackEnabled.collectAsState()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp))
                .padding(vertical = 14.dp, horizontal = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowNode("mic", "采集", "48k", active = running)
                FlowConnector(running, Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode("sliders", "机架", if (rackEnabled) "开" else "关", active = rackEnabled && running)
                FlowConnector(running, Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode(
                    "wave", "变声",
                    if (inferenceBlockMs > 0L) "${inferenceBlockMs}ms" else "—",
                    active = running,
                )
                FlowConnector(running, Modifier.weight(1f).padding(horizontal = 4.dp))
                FlowNode("speaker", "注入", "×${injectTargets.size}", active = injectRunning)
            }
        }

        // ===== 状态 2×2 格（真实数据） =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(GlassPalette.RBig.dp))
                .background(GlassPalette.cardSurface())
                .border(1.dp, GlassPalette.cardBorder, RoundedCornerShape(GlassPalette.RBig.dp)),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                Box(Modifier.weight(1f)) {
                    StatusTile("音频引擎",
                        if (running) "运行中" else "未运行", on = running)
                }
                Box(Modifier.weight(1f)) {
                    StatusTile("注入通道",
                        if (injectRunning) "已注册" else "未启用", on = injectRunning)
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                Box(Modifier.weight(1f)) {
                    StatusTile("引擎输出",
                        if (running) engineStats else "未运行", on = running)
                }
                Box(Modifier.weight(1f)) {
                    StatusTile("注入送达",
                        when {
                            !running -> "引擎未运行"
                            injectRunning -> injectStats
                            else -> "未注入"
                        }, on = running && injectRunning)
                }
            }
        }

        // ===== 采集源信息行 =====
        GlassCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("采集源", fontSize = 13.sp, color = GlassPalette.Ink2)
                Text(captureName, fontSize = 13.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = GlassPalette.Ink2, textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
}
