package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import java.io.File

/**
 * 「按我的声音调校」对话框（v0.2.8）。
 *
 * 流程：
 *   录音（默认 180s，可提前结束）→ 16k 重采样 → [VoiceProfiler.analyze]
 *   → [VoiceProfiler.toPreset] → 存成该模型的 auto 预设
 *
 * 为什么用系统 AudioRecord 而不是复用 RVC 引擎的采集：
 *   引擎的采集链路已经做了 DF3 降噪 + 48k→16k 抗混叠，会改变原始音色统计量。
 *   调校需要的是**用户本来的声音**，所以这里单独开一路干净采集。
 */
@Composable
fun VoiceProfileDialog(
    onDismiss: () -> Unit,
    onResult: (ModelPreset, String) -> Unit,
    /** 【v223.3 / P5】当前模型目录：用于读 `config.json` 的 `f0_center`。 */
    modelDir: java.io.File? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var phase by remember { mutableStateOf("idle") }   // idle / recording / analyzing / done
    var elapsed by remember { mutableStateOf(0) }
    var msg by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<ModelPreset?>(null) }
    var recordJob by remember { mutableStateOf<Job?>(null) }
    var stopFlag by remember { mutableStateOf(false) }

    val targetSec = 180

    // 退出时务必释放录音，避免占用麦克风
    DisposableEffect(Unit) {
        onDispose {
            stopFlag = true
            recordJob?.cancel()
        }
    }

    OverlayDialog(
        show = true,
        onDismissRequest = {
            stopFlag = true
            recordJob?.cancel()
            onDismiss()
        },
        title = "按我的声音调校",
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text(
                "录 3 分钟你的真实声音。下面会滚动显示该念什么，" +
                    "跟着念就行，不用背稿。",
                fontSize = 13.sp,
            )
            Text(
                "脚本包含中音/低音/高音/情感起伏/语气词/齿音六段 —— " +
                    "刻意做得比随手念更全，所以 3 分钟能顶别人 15 秒的效果。",
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp),
            )

            Spacer(Modifier.height(12.dp))
            Text(
                when (phase) {
                    "recording" -> "录音中 $elapsed s / $targetSec s"
                    "analyzing" -> "正在分析…"
                    "done" -> "完成"
                    else -> "准备就绪"
                },
                fontWeight = FontWeight.Medium,
            )
            if (msg.isNotEmpty()) {
                Text(msg, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }

            // ---------- 朗读引导（录制中才显示） ----------
            if (phase == "recording") {
                val cur = VoiceScript.lineAt(elapsed)
                Spacer(Modifier.height(12.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        if (cur != null) {
                            val (sec, line) = cur
                            Text(
                                sec.title,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                            )
                            Text(
                                sec.hint,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "「$line」",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        } else {
                            Text("录音完成 —— 可以点「停止并分析」", fontSize = 13.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row {
                if (phase == "idle" || phase == "done") {
                    TextButton(
                        text = "开始录音",
                        onClick = {
                            if (ContextCompat.checkSelfPermission(
                                    ctx, Manifest.permission.RECORD_AUDIO
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                msg = "缺少录音权限，请先在设置里授予"
                                return@TextButton
                            }
                            phase = "recording"
                            elapsed = 0
                            msg = ""
                            result = null
                            stopFlag = false
                            recordJob = scope.launch {
                                val pcm = recordBlocking(ctx, targetSec) { sec ->
                                    elapsed = sec
                                }
                                phase = "analyzing"
                                val preset = withContext(Dispatchers.Default) {
                                    buildPreset(pcm, modelDir)
                                }
                                if (preset == null) {
                                    phase = "idle"
                                    msg = "分析失败：录音太短或全是静音，建议录满 2 分钟以上"
                                } else {
                                    result = preset
                                    phase = "done"
                                    msg = "已生成适配参数：key=${preset.key} " +
                                        "idx=%.2f rms=%.2f prot=%.2f".format(
                                            preset.idx, preset.rms, preset.prot)
                                }
                            }
                        },
                    )
                }
                if (phase == "recording") {
                    TextButton(
                        text = "停止并分析",
                        onClick = { stopFlag = true },
                    )
                }
                Spacer(Modifier.width(8.dp))
                val doneResult = result
                if (phase == "done" && doneResult != null) {
                    TextButton(
                        text = "应用",
                        onClick = {
                            onResult(doneResult, "已按你的声音调校完成")
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                TextButton(
                    text = "关闭",
                    onClick = {
                        stopFlag = true
                        recordJob?.cancel()
                        onDismiss()
                    },
                )
            }
        }
    }
}

/** 阻塞录音到内存（16k mono float）。返回 16k FloatArray。 */
private suspend fun recordBlocking(
    ctx: android.content.Context,
    maxSec: Int,
    onProgress: (Int) -> Unit,
): FloatArray = withContext(Dispatchers.IO) {
    val sr = 16000
    val minBuf = AudioRecord.getMinBufferSize(
        sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(sr / 2)
    val rec = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        minBuf * 2,
    )
    val out = ArrayList<Short>(sr * 8)
    try {
        rec.startRecording()
        val buf = ShortArray(minBuf)
        var total = 0
        val maxSamples = sr * maxSec
        while (total < maxSamples) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) break
            for (i in 0 until n) out.add(buf[i])
            total += n
            onProgress(total / sr)
        }
    } finally {
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }
    val arr = FloatArray(out.size)
    for (i in out.indices) arr[i] = out[i] / 32768f
    arr
}

/** 分析并生成预设（跑在后台线程）。
 *
 * 【v223.3 / P5】f0 中心从模型目录的 `config.json` 读（`f0_center`），
 * 没有就用 VoiceProfiler.DEFAULT_F0_CENTER（经验值 210Hz）。
 * 这里不读就不改：config 缺失时行为与之前完全一致。 */
private fun buildPreset(a16: FloatArray, modelDir: java.io.File?): ModelPreset? {
    val a = VoiceProfiler.analyze(a16)
    if (!a.usable) return null
    return VoiceProfiler.toPreset(a, VoiceProfiler.resolveF0Center(modelDir))
}
