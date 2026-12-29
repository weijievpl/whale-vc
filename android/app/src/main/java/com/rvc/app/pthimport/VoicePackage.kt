/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.PlainWords
import com.rvc.app.SafeZipInstaller
import java.io.File
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * T-133：看懂别人打包好的模型压缩包（纯 JVM）。
 *
 * 网上的包什么样都有：模型和索引分在好几层文件夹里，压缩包里再套压缩包，一个包装着好几个音色，夹着苹果电脑留下的
 * 杂物，中文名是老编码，还有把 .pth 直接改名成 .zip 的。这里看清楚里面有什么、谁和谁是一对，再按需要一个个读出来；
 * 转换和安装仍走原来的路。
 *
 * 模型和索引都是边读边转，不先解到硬盘；只有套在里面的压缩包要取出来才能读，取出来一律用自己起的英文名。
 * 包里的路径只用来显示和配对，从不当成手机上的路径去打开。
 */
internal class VoicePackage private constructor(
    /** 包里能装的东西，外加打不开的内层压缩包（导入结果里要交代一声）。 */
    val items: List<Item>,
    private val opened: List<MiniZip>,
) : AutoCloseable {

    sealed interface Item {
        val name: String

        /** 在包里的位置。 */
        val path: String
    }

    /** 一个待转换的音色。[name] 是显示名，角色名由它而来，同一个包里不会重复。 */
    class Voice(
        override val name: String,
        override val path: String,
        /** 和它配对的索引，最合适的在前。 */
        val indexes: List<Index>,
        /** 包里有索引、却没有一个能认定是它的，说明一下。 */
        val indexNote: String?,
        /** 作者放在包里的封面图片。 */
        val picture: PackedPicture?,
        private val source: () -> InputStream,
    ) : Item {
        fun open(): InputStream = source()

        /** 特征是 [dim] 维的模型该用哪个索引。都用不上时给第一个，转换时会说清楚原因；没有索引时不要调用。 */
        fun indexFor(dim: Int): Index = indexes.firstOrNull { it.fits(dim) } ?: indexes.first()
    }

    class Index(val path: String, val size: Long, private val header: FaissImport.Header?, private val source: () -> InputStream) {
        fun open(): InputStream = source()

        fun fits(dim: Int): Boolean = header != null && header.known && IndexConvert.mismatch(header.d, header.vectors, dim) == null
    }

    /** 套在里面的鲸变角色包，照原来的办法安装。 */
    class Pack(override val name: String, override val path: String, val file: File) : Item

    /** 打不开的内层压缩包。 */
    class Broken(override val name: String, override val path: String, val reason: String) : Item

    override fun close() = opened.forEach { it.close() }

    companion object {
        /** 压缩包里最多再套几层压缩包，一共最多打开几个。 */
        const val MAX_DEPTH = 3
        const val MAX_ARCHIVES = 64

        /** [name] 是压缩包自己的文件名；[work] 是空的临时文件夹，由调用方删除。包里没有能导入的东西时抛出原因。 */
        fun open(zip: File, name: String, work: File, isCancelled: () -> Boolean = { false }): VoicePackage {
            val scan = Scan(work, isCancelled)
            try {
                scan.read(zip, name, 0)
                return scan.result(name)
            } catch (t: Throwable) {
                scan.opened.forEach { it.close() }
                throw t
            }
        }
    }

    private class Found(val path: String, val size: Long, val header: FaissImport.Header? = null, val open: () -> InputStream) {
        val filled: Boolean get() = header != null && header.known && header.vectors > 0
    }

    private class Scan(private val work: File, private val isCancelled: () -> Boolean) {
        val opened = ArrayList<MiniZip>()
        private val models = ArrayList<Found>()
        private val indexes = ArrayList<Found>()
        private val packs = ArrayList<Pack>()
        private val broken = ArrayList<Broken>()
        private val pictures = ArrayList<PackedPicture>()
        private val others = HashSet<String>()
        private var extracted = 0L

        /** [where] 是这个压缩包的位置：最外层是它的文件名，里面的是它在最外层包里的路径。 */
        fun read(file: File, where: String, depth: Int) {
            val zip = MiniZip(file).also { opened += it }
            val files = zip.entries().mapNotNull { e -> VoiceNames.tidy(e.name)?.let { it to e } }
            if (depth > 0 && files.any { it.first == "manifest.json" }) {
                packs += Pack(VoiceNames.base(where), where, file)
                return
            }
            // .pth 本身也是压缩包，里面有一个 data.pkl。改名成 .zip 的、或者被解开又压回去的，整个就是一个模型。
            if (files.none { extension(it.first) == "pth" } && files.count { it.first.substringAfterLast('/') == "data.pkl" } == 1) {
                models += Found(where, file.length()) { file.inputStream() }
            }
            for ((path, entry) in files) {
                if (isCancelled()) throw PthImportCancelled()
                val full = if (depth == 0) path else "$where/$path"
                when (val type = extension(path)) {
                    "pth" -> models += Found(full, entry.size) { stream(zip, entry) }
                    "index" -> indexes += Found(full, entry.size, headerOf(zip, entry)) { stream(zip, entry) }
                    "zip" -> readInner(zip, entry, full, depth)
                    else -> {
                        others += type
                        lookAtPicture(zip, entry, full)
                    }
                }
            }
        }

        /** 像封面的先记下来，用得上时才读。 */
        private fun lookAtPicture(zip: MiniZip, entry: MiniZip.Entry, path: String) {
            if (pictures.size >= PackedPicture.MAX_COUNT || PackedPicture.rank(path) == null || !PackedPicture.contained(entry.name)) return
            if (entry.encrypted || entry.size !in 1..PackedPicture.MAX_BYTES.toLong()) return
            pictures += PackedPicture(path) { zip.openStream(entry, PackedPicture.MAX_BYTES.toLong()) }
        }

        private fun extension(path: String): String = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

        private fun stream(zip: MiniZip, entry: MiniZip.Entry): InputStream {
            require(entry.method == 0 || entry.method == 8) { "压缩包用了少见的压缩方式，请先解开，再选里面的 .pth" }
            return zip.openStream(entry)
        }

        private fun headerOf(zip: MiniZip, entry: MiniZip.Entry): FaissImport.Header? =
            runCatching { stream(zip, entry).use { FaissImport.peek(it) } }.getOrNull()

        /** 套在里面的压缩包取出来再看。一个打不开不影响其他的。 */
        private fun readInner(zip: MiniZip, entry: MiniZip.Entry, path: String, depth: Int) {
            try {
                require(depth < MAX_DEPTH) { "压缩包套得太深，请先解开再导入" }
                extracted += entry.size
                require(opened.size < MAX_ARCHIVES && extracted <= SafeZipInstaller.MAX_TOTAL_BYTES) { "里面的压缩包太多或太大，请先解开再导入" }
                require(work.usableSpace == 0L || work.usableSpace > entry.size) { PthImportErrors.ERR_NO_DISK }
                val file = File(work, "z${opened.size}.zip")
                stream(zip, entry).use { input -> file.outputStream().use { PthConvert.copyCancellable(input, it, isCancelled) } }
                read(file, path, depth + 1)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                broken += Broken(path.substringAfterLast('/'), path, PlainWords.why(e))
            }
        }

        fun result(packageName: String): VoicePackage {
            // 训练存档跟着模型一起打包很常见，不提它；只有存档时留一个，让转换那边说明它为什么不能用。
            val exported = models.filterNot { VoiceNames.checkpoint(it.path) }.ifEmpty { models.take(1) }
            // T-197：每一个都照自己的名字再认一遍。有名字干净的就只装它们，另外那些说一声；一个干净的都没有，就让内容说话。
            val clean = exported.filter { model -> FileRefusal.of(model.path).let { it == null || it == FileRefusal.WRONG_KIND } }
            val usable = clean.ifEmpty { exported }
            for (left in exported) if (left !in usable) broken += Broken(VoiceNames.base(left.path), left.path, requireNotNull(FileRefusal.of(left.path)).note)
            require(usable.isNotEmpty() || packs.isNotEmpty()) { nothingFound() }
            val paths = usable.map { it.path }
            val plain = VoiceNames.plain(paths, packageName)
            val names = VoiceNames.unique(plain, paths)
            val pairs = VoiceNames.pair(paths, plain, indexes.map { it.path })
            val strays = indexes.indices.count { i -> pairs.none { i in it } }
            val covers = PackedPicture.assign(paths, plain.map(VoiceNames::stem), packs.map { it.path }, pictures.map { it.path })
            val voices = usable.mapIndexed { i, model ->
                // 名字最像的在前；里面有内容的又排在空的前面。
                val mine = pairs[i].map { indexes[it] }.sortedByDescending { it.filled }
                Voice(
                    names[i], model.path, mine.map { Index(it.path, it.size, it.header, it.open) },
                    if (mine.isEmpty() && strays > 0) "压缩包里有 $strays 个索引，看不出哪个是它的" else null, covers[i]?.let(pictures::get), model.open,
                )
            }
            return VoicePackage(packs + voices + broken, opened)
        }

        private fun nothingFound(): String = when {
            broken.isNotEmpty() -> "里面的「${broken[0].name}」没能打开：${broken[0].reason}"
            indexes.isNotEmpty() -> "压缩包里只有索引（.index），没有模型（.pth）"
            "onnx" in others -> "压缩包里是 .onnx，要用原版的 .pth 模型"
            "rar" in others || "7z" in others -> "压缩包里套着 RAR / 7z，请先解开再导入"
            else -> "压缩包里没有找到模型（.pth）"
        }
    }
}
