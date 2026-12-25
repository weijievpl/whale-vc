package com.rvc.app

import com.rvc.app.pthimport.VoiceNames

/** Pure selection helpers for the virtualized ModelScope file picker. */
internal object ModelScopeSelectionPolicy {
    fun directory(path: String): String = path.substringBeforeLast('/', "")

    fun uniqueSiblingIndex(
        pth: ModelHubNetwork.ModelScopeFile,
        files: List<ModelHubNetwork.ModelScopeFile>,
    ): ModelHubNetwork.ModelScopeFile? {
        // 压缩包里的索引装的时候自己配，外面的不掺和。
        if (pth.metadata.kind != ModelScopeCatalog.FileKind.PTH) return null
        val dir = directory(pth.metadata.path)
        val siblings = files.filter {
            it.metadata.kind == ModelScopeCatalog.FileKind.INDEX && directory(it.metadata.path) == dir
        }
        return siblings.singleOrNull()
    }

    /** 装好以后叫什么：文件名说得清就用文件名，叫 model.pth 的用文件夹名，都不行才用仓库名。 */
    fun voiceName(path: String, card: ModelScopeCatalog.ModelCard): String =
        VoiceNames.plain(listOf(path), card.displayName ?: card.name).single()
}
