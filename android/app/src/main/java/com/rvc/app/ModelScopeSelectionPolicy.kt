package com.rvc.app

/** Pure selection helpers for the virtualized ModelScope file picker. */
internal object ModelScopeSelectionPolicy {
    fun directory(path: String): String = path.substringBeforeLast('/', "")

    fun uniqueSiblingIndex(
        pth: ModelHubNetwork.ModelScopeFile,
        files: List<ModelHubNetwork.ModelScopeFile>,
    ): ModelHubNetwork.ModelScopeFile? {
        val dir = directory(pth.metadata.path)
        val siblings = files.filter {
            it.metadata.kind == ModelScopeCatalog.FileKind.INDEX && directory(it.metadata.path) == dir
        }
        return siblings.singleOrNull()
    }
}
