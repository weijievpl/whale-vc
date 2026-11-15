package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 机架页：效果器链（Echidna DSP 移植）。
 *
 * 链路：麦克风 → [机架: 门→EQ→压缩] → RVC 变声 → [机架后级] → 输出。
 * 参数改动即时生效（重建设备引擎），下次开启试听即应用。
 */
@Composable
fun RackScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val gateOn by vm.gateOn.collectAsStateWithLifecycle()
    val gateTh by vm.gateThresholdDb.collectAsStateWithLifecycle()
    val eqOn by vm.eqOn.collectAsStateWithLifecycle()
    val eqGains by vm.eqGains.collectAsStateWithLifecycle()
    val compOn by vm.compOn.collectAsStateWithLifecycle()
    val compTh by vm.compThresholdDb.collectAsStateWithLifecycle()
    val compRatio by vm.compRatio.collectAsStateWithLifecycle()
    val compMakeup by vm.compMakeupDb.collectAsStateWithLifecycle()
    val hpfOn by vm.highpassOn.collectAsStateWithLifecycle()
    val hpfHz by vm.highpassHz.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(contentPadding),
    ) {
        item(key = "rack-master") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("效果机架")
                        Text(
                            "开：麦克风先过机架再变声，人声更干净更大声",
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Switch(checked = rackEnabled, onCheckedChange = { vm.setRackEnabled(it) })
                }
            }
        }

        if (!rackEnabled) {
            item(key = "rack-off-hint") {
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                    Text(
                        "机架已关闭。打开后以下效果器才会接入音频链。",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            return@LazyColumn
        }

        // ---- 高通滤波（去隆隆声/键盘敲击低频）----
        item(key = "hpf") { SmallTitle(text = "高通滤波（去低频轰隆声）") }
        item(key = "hpf-card") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启用高通")
                            Text("切掉 %d Hz 以下".format(hpfHz.toInt()), modifier = Modifier.padding(top = 4.dp))
                        }
                        Switch(checked = hpfOn, onCheckedChange = { vm.setHighpassOn(it) })
                    }
                    if (hpfOn) {
                        Slider(
                            value = hpfHz,
                            valueRange = 40f..250f,
                            onValueChange = { vm.setHighpassHz(it) },
                        )
                    }
                }
            }
        }

        // ---- 噪声门 ----
        item(key = "gate") { SmallTitle(text = "噪声门（安静时自动静音）") }
        item(key = "gate-card") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启用噪声门")
                            Text("低于 %.0f dB 的声音被静音".format(gateTh), modifier = Modifier.padding(top = 4.dp))
                        }
                        Switch(checked = gateOn, onCheckedChange = { vm.setGateOn(it) })
                    }
                    if (gateOn) {
                        Text("门限 %.0f dB".format(gateTh), modifier = Modifier.padding(top = 8.dp))
                        Slider(
                            value = gateTh,
                            valueRange = -80f..-20f,
                            onValueChange = { vm.setGateThresholdDb(it) },
                        )
                    }
                }
            }
        }

        // ---- EQ ----
        item(key = "eq") { SmallTitle(text = "均衡器（调音色）") }
        item(key = "eq-card") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) { Text("启用均衡器") }
                        Switch(checked = eqOn, onCheckedChange = { vm.setEqOn(it) })
                    }
                    if (eqOn) {
                        val labels = listOf("低频 120", "中低 400", "中频 1k", "中高 3k", "高频 8k")
                        labels.forEachIndexed { i, label ->
                            val g = eqGains.getOrElse(i) { 0f }
                            Text("%s: %+.1f dB".format(label, g), modifier = Modifier.padding(top = 8.dp))
                            Slider(
                                value = g,
                                valueRange = -12f..12f,
                                onValueChange = { vm.setEqGain(i, it) },
                            )
                        }
                    }
                }
            }
        }

        // ---- 压缩器 ----
        item(key = "comp") { SmallTitle(text = "压缩器（人声更大更稳）") }
        item(key = "comp-card") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启用压缩")
                            Text("小声放大、大声压平", modifier = Modifier.padding(top = 4.dp))
                        }
                        Switch(checked = compOn, onCheckedChange = { vm.setCompOn(it) })
                    }
                    if (compOn) {
                        Text("门限 %.0f dB".format(compTh), modifier = Modifier.padding(top = 8.dp))
                        Slider(value = compTh, valueRange = -48f..0f,
                            onValueChange = { vm.setCompThresholdDb(it) })
                        Text("压缩比 %.1f : 1".format(compRatio))
                        Slider(value = compRatio, valueRange = 1f..10f,
                            onValueChange = { vm.setCompRatio(it) })
                        Text("补偿增益 %+.1f dB（调大更响）".format(compMakeup))
                        Slider(value = compMakeup, valueRange = 0f..18f,
                            onValueChange = { vm.setCompMakeupDb(it) })
                    }
                }
            }
        }

        item(key = "rack-note") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
                Text(
                    "提示：以上全部在 App 内生效。注入到微信/游戏（虚拟声卡）将在 QNN 加速版上线后开放。",
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}
