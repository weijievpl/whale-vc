package com.rvc.app

import com.rvc.app.pthimport.VoiceNames

/** 社区仓库的文件列表里，选中一个模型时替用户做的两件小事：配索引、起名字（纯 JVM，两家共用）。 */
internal object ModelScopeSelectionPolicy {
    fun directory(path: String): String = path.substringBeforeLast('/', "")

    /**
     * 自动勾上哪个索引。只在两种时候替用户选：同一个文件夹里就一个模型、一个索引；或者索引和它同名。
     * 其余的留空：配错人的索引比没有索引更糟，用户自己还能点。
     *
     * [whole] 为 false 是文件列表不全（见 [ModelHubNetwork.ModelScopeFilesResult.whole]）：看着只有一个模型，
     * 不等于真的只有一个，这时只认同名的。
     */
    fun uniqueSiblingIndex(
        pth: ModelHubNetwork.ModelScopeFile,
        files: List<ModelHubNetwork.ModelScopeFile>,
        whole: Boolean,
    ): ModelHubNetwork.ModelScopeFile? {
        // 压缩包里的索引装的时候自己配，外面的不掺和。
        if (pth.metadata.kind != ModelScopeCatalog.FileKind.PTH) return null
        val dir = directory(pth.metadata.path)
        val near = files.filter { directory(it.metadata.path) == dir }
        val indexes = near.filter { it.metadata.kind == ModelScopeCatalog.FileKind.INDEX }
        if (whole && indexes.size == 1 && near.count { it.metadata.kind == ModelScopeCatalog.FileKind.PTH } == 1) return indexes.single()
        return VoiceNames.namesake(pth.metadata.path, indexes.map { it.metadata.path })?.let(indexes::get)
    }

    /** 装好以后叫什么：文件名说得清就用文件名，叫 model.pth 的用文件夹名，都不行才用仓库名。 */
    fun voiceName(path: String, card: ModelScopeCatalog.ModelCard): String =
        VoiceNames.plain(listOf(path), card.displayName ?: card.name).single()
}
