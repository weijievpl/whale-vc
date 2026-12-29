/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.text.Normalizer
import java.util.Locale

/**
 * 只看文件自己的名字，就知道不用试的那几种（纯 JVM）。社区里挑文件、下载之前、拆开压缩包以后，都照这一份。
 *
 * 只看路径的最后一段：文件夹和仓库叫什么，说明不了这一个文件。名字没毛病也不等于能用，导入时还要看内容。
 */
internal enum class FileRefusal(val note: String) {
    CHECKPOINT("这是训练存档，请选导出的 .pth 或 .zip"),
    OTHER_ENGINE("该文件疑似其他引擎格式，请另选"),
    LOCKED("文件名写着有密码，鲸变打不开，请另选"),
    WRONG_KIND("只能导入 .pth 或 .zip，请另选"),
    ;

    companion object {
        /** 词的两头不能还连着字母和数字：`invitsong` 不是 vits。中文挨着的算断开，`派蒙vits` 是。 */
        private const val HEAD = "(?<![a-z0-9\\u00c0-\\u024f])"
        private const val TAIL = "(?![a-z0-9\\u00c0-\\u024f])"
        private val engines = Regex("$HEAD(?:(?:gpt[-_ ]?)?so[-_ ]?vits|diff[-_ ]svc|fish[-_ ]speech|seed[-_ ]vc|ddsp[-_ ]svc|vits)$TAIL")

        /** 训练工具存的底稿：`G_2333333.pth`、`d_latest.PTH`。 */
        private val drafts = Regex("^[gd]_.*[.]pth$")

        /** 「无解压密码」「未加密」「解压密码：无」「password-free」说的都是反话。「密码：无名」不是，后面还连着字。 */
        private val denials = Regex(
            "(?:没有|没|不用|不需要?|不再?|无需|无|免|非|未经?|去除?|取消|解除)(?:任何|设置?|解压|压缩包)*(?:密码|口令|加密)|" +
                "(?:密码|口令|解压码)[\\s:：=是为_-]*(?:(?:没有|无|空)(?![\\p{L}\\p{N}])|不需要|不用|无需)|" +
                "$HEAD(?:no|not|non|without)[-_ ]+(?:(?:a|any|zip|archive|extraction)[-_ ]+)*(?:password|passwd|encrypted|encryption)$TAIL|" +
                "$HEAD(?:password|passwd|encryption)[-_ ]?(?:free|less)$TAIL|" +
                "$HEAD(?:password|passwd)[\\s:：=_-]*(?:is[ ]+)?(?:none|not[ ]+(?:required|needed))$TAIL",
        )
        private val locked = Regex("$HEAD(?:password|passwd|encrypted)$TAIL|密码|加密")

        /** 去掉说反话的那几处，剩下的再看有没有提到密码。 */
        fun withoutDenials(text: String): String = denials.replace(text.lowercase(Locale.ROOT), " ")

        /** 这个文件为什么不用试了；看不出毛病的为 null。 */
        fun of(path: String): FileRefusal? {
            val name = plain(path)
            return when {
                !name.endsWith(".pth") && !name.endsWith(".zip") -> WRONG_KIND
                drafts.matches(name) || VoiceNames.checkpoint(name) -> CHECKPOINT
                mentionsEngine(name) -> OTHER_ENGINE
                locked.containsMatchIn(withoutDenials(name)) -> LOCKED
                else -> null
            }
        }

        /** [text] 里有没有别的引擎的名字，要写成单独一个词。 */
        fun mentionsEngine(text: String): Boolean = engines.containsMatchIn(plain(text))

        /** 比对用的那一份：全角变半角，大写变小写。找文件还是用原来的路径。 */
        private fun plain(path: String): String =
            Normalizer.normalize(path.replace('\\', '/').substringAfterLast('/'), Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
    }
}
