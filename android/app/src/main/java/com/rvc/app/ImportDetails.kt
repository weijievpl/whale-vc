/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.pthimport.FastDecoder
import com.rvc.app.pthimport.ModelPassport
import com.rvc.app.pthimport.ModelPassport.Row
import java.io.File

/**
 * 导入成功卡上「查看详情」展开的那几行（纯 JVM）：都是从文件里读到的，读不到的不写。
 * 一行都没有的时候，「查看详情」也不摆出来。
 */
internal object ImportDetails {
    /** 要翻文件才知道的：快速声码器用不上的原因（用得上为 null）、还缺哪些文件。 */
    data class Checked(val slow: String?, val missing: List<String> = emptyList())

    /** 要把快速声码器的权重整个读一遍，只在后台线程调用。[half] 是这颗芯片能不能算半精度。 */
    fun check(dir: File, half: Boolean): Checked {
        // 芯片算不了的，权重好不好都一样，也不劝人重新导入。
        val slow = if (!half) FastDecoder.NO_HALF else FastDecoder.find(dir).let { if (it.pack != null) null else it.reason ?: FastDecoder.OLD_VOICE }
        return Checked(slow?.let(PlainWords::reason), ModelIntegrity.missing(dir))
    }

    /** [checked] 为 null 就是还没翻完。没有体检记录、也不缺文件的，返回空的。 */
    fun rows(voice: ImportCard.Voice, done: ImportDone, checked: Checked?): List<Row> {
        val found = voice.role.passport?.let { known(it, checked) }.orEmpty() +
            listOfNotNull(checked?.missing?.takeIf { it.isNotEmpty() }?.let { Row("缺的文件", "${it.size} 个", it.joinToString("、")) })
        return if (found.isEmpty()) found else found + source(voice, done)
    }

    private fun known(passport: ModelPassport, checked: Checked?): List<Row> = listOfNotNull(
        Row("版本", "RVC ${passport.version}", "${passport.features} 维特征"),
        Row("训练采样率", "${passport.sampleRate / 1000} kHz", "每秒 100 帧，变声时统一输出 48 kHz"),
        passport.indexRow(),
        when {
            checked == null -> Row("快速声码器", "正在看…")
            checked.slow == null -> Row("快速声码器", "已就绪", "第一次变声时和原来的模型比一次，更快才用它")
            else -> Row("快速声码器", "暂用常规路线", checked.slow)
        },
        if (passport.pitched) Row("音调", "上下各 ${VoiceParamDefaults.PITCH_LIMIT.toInt()} 个半音", "首页滑杆到 ${VoiceDial.PITCH.max.toInt()}，再往外在「全部参数」里")
        else Row("音调", "不能移调", "训练时没有带音高，语调由模型决定"),
        Row("说话人", "${passport.speakers} 个", "固定用第 1 个").takeIf { passport.speakers > 1 },
    )

    private fun source(voice: ImportCard.Voice, done: ImportDone): Row {
        val file = voice.file?.ifBlank { null }
        return when (done.from) {
            ImportFrom.LOCAL -> Row("来源", "手机里的文件", file)
            ImportFrom.COMMUNITY -> Row("来源", done.repo?.hub ?: "社区", listOfNotNull(done.repo?.id, file).joinToString(" · ").ifEmpty { null })
            ImportFrom.BUILTIN -> Row("来源", "试机音色", file)
            ImportFrom.BLEND -> Row("来源", "音色调色盘", file)
        }
    }
}
