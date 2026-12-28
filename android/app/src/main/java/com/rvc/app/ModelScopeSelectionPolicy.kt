package com.rvc.app

import com.rvc.app.pthimport.VoiceNames

/** 社区仓库的文件列表里，选中一个模型时替用户做的两件小事：配索引、起名字（纯 JVM，两家共用）。 */
internal object ModelScopeSelectionPolicy {
    fun directory(path: String): String = path.substringBeforeLast('/', "")

    /**
     * 每个 .pth 自动配上哪个索引，按 .pth 的路径找；没配上的不在里面。只在两种时候替用户选：同一个文件夹里就一个模型、一个索引；或者索引和它同名。
     * 其余的留空：配错人的索引比没有索引更糟，用户自己还能点。
     *
     * [whole] 为 false 是文件列表不全（见 [ModelHubNetwork.ModelScopeFilesResult.whole]）：看着只有一个模型，
     * 不等于真的只有一个，这时一个模型配一个索引还要过 [sureAlone]。[holes] 是可能还有文件没列出来的那些文件夹，
     * 那里面只认名字一字不差、又写得出是谁的一对一（见 [onlyOwner]）：没露面的那个模型，可能才是这份索引的主人。
     */
    fun siblingIndexes(files: List<ModelHubNetwork.ModelScopeFile>, whole: Boolean, holes: Set<String> = emptySet()): Map<String, ModelHubNetwork.ModelScopeFile> = buildMap {
        val folders = files.groupBy { directory(it.metadata.path) }
        // 里面还套着文件夹的，不是专门放一个音色的地方。
        val parents = if (whole) emptySet() else folders.keys.flatMapTo(HashSet()) { folder -> generateSequence(directory(folder)) { directory(it) }.takeWhile { it.isNotEmpty() }.toList() }
        for ((folder, near) in folders) {
            val indexes = near.filter { it.metadata.kind == ModelScopeCatalog.FileKind.INDEX }
            // 压缩包里的索引装的时候自己配，外面的不掺和。
            val voices = near.filter { it.metadata.kind == ModelScopeCatalog.FileKind.PTH }.map { it.metadata.path }
            if (indexes.isEmpty()) continue
            if (whole && indexes.size == 1 && voices.size == 1) {
                put(voices.single(), indexes.single())
                continue
            }
            val names = VoiceNames.Namesakes(indexes.map { it.metadata.path })
            val alike = voices.mapNotNull { voice -> names.of(voice)?.let { voice to indexes[it] } }
            for ((voice, index) in alike) if (folder !in holes || onlyOwner(voice, index, alike)) put(voice, index)
            val voice = voices.singleOrNull()
            val index = indexes.singleOrNull()
            if (voice != null && index != null && voice !in this && folder.isNotEmpty() && folder !in parents && folder !in holes && sureAlone(folder, voice, index.metadata.path)) put(voice, index)
        }
    }

    /**
     * 没列全的文件夹里，名字一样的这一对能不能信：两边都得写着是谁（`model.pth` 配 `model.index`、都叫 `default_exp_name` 的不算），
     * 而且只有这一个模型能认领它。同一个人的几个轮次抢一份索引，说不准是哪一个的，留给人自己点。
     */
    private fun onlyOwner(voice: String, index: ModelHubNetwork.ModelScopeFile, alike: List<Pair<String, ModelHubNetwork.ModelScopeFile>>): Boolean =
        VoiceNames.stem(voice).isNotEmpty() && VoiceNames.says(index.metadata.path).isNotEmpty() && alike.count { it.second === index } == 1

    /**
     * 列表不全、但这个最里层的文件夹是列全了的，里面这一对能不能信。索引上没写名字的（`default_exp_name`）信；
     * 写着别的名字的，得是文件夹和模型同名（`云堇/云堇.pth`），索引上的也像这个名字。
     */
    private fun sureAlone(folder: String, voice: String, index: String): Boolean {
        val name = VoiceNames.stem(voice)
        val said = VoiceNames.says(index)
        return said.isEmpty() || (name.isNotEmpty() && VoiceNames.stem(folder) == name && VoiceNames.akin(said, name))
    }

    /** 装好以后叫什么：文件名说得清就用文件名，叫 model.pth 的用文件夹名，都不行才用仓库名。 */
    fun voiceName(path: String, card: ModelScopeCatalog.ModelCard): String =
        VoiceNames.plain(listOf(path), card.displayName ?: card.name).single()
}
