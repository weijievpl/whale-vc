/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context

/**
 * 开箱试机音色：一个中文女声、一个中文男声，只用来先把变声试通。想要更多音色，去魔搭社区挑，或导入自己的。
 *
 * 这两条的下载地址、大小、校验值和试听音频都随安装包带着：第一次打开、读不到网上的目录时也照样能挑、能听、能下载。
 * 网上的官方目录读到了，就用目录里的那一条（地址换了能跟上）。
 */
object StarterVoices {
    private const val ASSET = "starter_voices.json"

    /** 内置列表的标题：这两个是干什么用的、能不能放心用，说在最前面。 */
    const val TITLE = "开箱试机音色（合规开源）"

    /** 顺序就是显示顺序：先女声，后男声。 */
    val IDS = listOf("yinlai_female_gentle", "yinlai_male_deep")

    /** 以前也摆在内置列表里、现在不再推荐下载的九个。已经装在手机里的照常能用，这里只是不再往外摆。 */
    val RETIRED = setOf(
        "yinlai_female_bright", "yinlai_male_young", "maobailing", "rio",
        "vctk_p340_young_female", "vctk_p323_young_female", "vctk_p280_mature_female", "vctk_p226_male", "vctk_p274_male",
    )

    /** 随安装包带着的两段试听：目录里的地址 → 安装包里的文件。目录换了新的录音，地址就对不上，照常去下载。 */
    private val PREVIEWS = IDS.associate { "${PreviewAudioPolicy.OFFICIAL_PREVIEWS}$it.m4a?v=20261218" to "starter_previews/$it.m4a" }

    fun previewAsset(url: String?): String? = PREVIEWS[url]

    /**
     * 内置列表里摆哪些：两个试机音色在前，[official] 里没有就用安装包里的 [bundled]；
     * 官方目录以后新加的照常显示，[RETIRED] 里的不显示。
     */
    fun shown(
        official: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
        bundled: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
    ): List<UniversalVoiceCatalog.UniversalVoiceEntry> {
        val starters = IDS.mapNotNull { id -> official.firstOrNull { it.id == id } ?: bundled.firstOrNull { it.id == id } }
        return starters + official.filter { it.id !in RETIRED && it.id !in IDS }
    }

    @Volatile private var loaded: List<UniversalVoiceCatalog.UniversalVoiceEntry> = emptyList()

    /** 安装包里的两条，读过一次就留着。在 IO 线程上调用。 */
    fun bundled(context: Context): List<UniversalVoiceCatalog.UniversalVoiceEntry> = loaded.ifEmpty {
        val text = context.assets.open(ASSET).use(VoicePlazaController::readBoundedCatalog)
        UniversalVoiceCatalog.parse(text).catalog?.voices.orEmpty().also { loaded = it }
    }
}

/** 音色卡片上的那行小标签：是什么声音、从哪来。全站只有这一处写法，内置的、魔搭来的、自己导入的长得一样。 */
internal object VoiceLabel {
    enum class Origin(val text: String) {
        STARTER("试机音色"),
        OFFICIAL("官方下载"),
        CUSTOM("自定义源"),
        SOURCE("音色源"),
        COMMUNITY("魔搭导入"),
        STORAGE("手机存储"),
        LOCAL("本地导入"),
    }

    private val LANGUAGES = listOf("中文", "粤语", "英文", "日文", "韩文")

    /** [catalogId] 是安装时写下的目录编号，没有就不是从内置列表装的。 */
    fun originOf(roleId: String, catalogId: String?, community: Boolean): Origin = when (catalogId) {
        null -> if (community) Origin.COMMUNITY else if (roleId.startsWith("disk:")) Origin.STORAGE else Origin.LOCAL
        in StarterVoices.IDS -> Origin.STARTER
        in StarterVoices.RETIRED -> Origin.OFFICIAL
        else -> Origin.SOURCE
    }

    /** 语言和男女声合成一个词，如「中文女声」；没写明的不猜。 */
    fun line(raw: Collection<String>, origin: Origin?): String {
        val tags = RoleTags.normalizeAll(raw)
        val language = LANGUAGES.firstOrNull { it in tags }.orEmpty()
        val gender = listOf(RoleTags.FEMALE, RoleTags.MALE).filter { it in tags }.joinToString("、")
        val rest = tags.filter { it !in LANGUAGES && it != RoleTags.FEMALE && it != RoleTags.MALE && it != RoleTags.CHARACTER }
        return (listOf(language + gender) + rest.take(MAX_EXTRA) + origin?.text.orEmpty()).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** 除了语言和男女声，最多再写两个，一行放得下。 */
    private const val MAX_EXTRA = 2
}
