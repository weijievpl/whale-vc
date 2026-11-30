package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 首次启动引导。
 *
 * 为什么需要：这 App 不是"装上就能用"——它需要①自备音色模型（放 /sdcard/models/）、
 * ②Root（虚拟麦克风靠 AudioPolicy 注入）、③在总线页手动"启动变声 + 开注入"。
 * 三件事任一没做，用户看到的就是"没声音"，而界面上没有任何地方一次讲清。
 *
 * 只显示一次（prefs `onboarded`）；调试页/设置页可随时回看要点。
 */
@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(GlassPalette.Bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 40.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            "鲸变",
            fontSize = 34.sp,
            fontWeight = FontWeight.SemiBold,
            color = GlassPalette.Ink,
        )
        Text(
            "WhaleVC · 安卓实时 AI 变声",
            fontSize = 13.sp,
            color = GlassPalette.Ink3,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            "本地 RVC 推理 · 高通 NPU 加速 · 声音直接进微信/QQ/游戏",
            fontSize = 12.sp,
            color = GlassPalette.Ink3,
            modifier = Modifier.padding(top = 4.dp),
        )

        Spacer(Modifier.height(28.dp))

        StepRow(
            index = "1",
            title = "准备音色模型",
            body = "把标准 RVC 模型目录放到 /sdcard/models/<名字>/，\n" +
                "至少包含 hutao.onnx、hubert768v2.onnx、rmvpe.onnx、contentvec_10240.onnx。\n" +
                "放好后回到「模型」页就能看到它。",
        )
        StepRow(
            index = "2",
            title = "授予 Root 权限",
            body = "虚拟麦克风靠 AudioPolicy 注入实现，需要 Root\n" +
                "（SukiSU / KernelSU / Magisk 均可）。\n" +
                "没有 Root 时只能用本地监听与文件变声。",
            tone = GlassPalette.Warn,
        )
        StepRow(
            index = "3",
            title = "开始变声",
            body = "回「总线」页点「启动变声」，等状态变成「运行中」，\n" +
                "再打开「注入」开关。之后在微信/QQ 里按住说话，\n" +
                "对方听到的就是变声后的声音。",
        )

        Spacer(Modifier.height(8.dp))
        Text(
            "提示：戴耳机效果最好；外放可能啸叫。设置页有「检查更新」，\n" +
                "以后有新版本可以直接在 App 内升级。",
            fontSize = 11.sp,
            color = GlassPalette.Ink3,
            modifier = Modifier.padding(top = 8.dp),
        )

        Spacer(Modifier.height(32.dp))
        TextButton(
            text = "知道了，开始使用",
            onClick = onDone,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun StepRow(
    index: String,
    title: String,
    body: String,
    tone: Color = GlassPalette.Primary,
) {
    Row(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        Column(
            Modifier
                .size(26.dp)
                .background(tone.copy(alpha = 0.18f), CircleShape),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(index, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = tone)
        }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = GlassPalette.Ink)
            Text(
                body,
                fontSize = 12.sp,
                color = GlassPalette.Ink2,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}
