/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.InputStream

/**
 * 压缩包里作者自己带的那张图片（纯 JVM）：哪些算、归哪个音色、内容信不信得过。
 *
 * 只认名字写明了是封面的（cover、avatar、icon、thumb），别的截图、说明图一概不碰。
 * 包里的路径只拿来比对，从不当成手机上的路径：读出来的内容由调用方存成自己起的名字。
 */
internal class PackedPicture(val path: String, private val source: () -> InputStream) {
    /** 整张读出来。比声明的大、不是图片、读不出来的，都抛出原因。 */
    fun read(): ByteArray {
        val bytes = source().use { it.readBytes() }
        require(bytes.size in 1..MAX_BYTES && genuine(bytes)) { "不是能用的图片" }
        return bytes
    }

    companion object {
        /** 一张最多这么大。声明得更大的不读，声明得小、解出来却更大的读到一半就停（[MiniZip.openStream]）。 */
        const val MAX_BYTES = 2 * 1024 * 1024

        /** 一个包里最多看这么多张。 */
        const val MAX_COUNT = 512

        private val types = setOf("jpg", "jpeg", "png", "webp")

        /** 越靠前越像封面。 */
        private val names = listOf("cover", "封面", "avatar", "头像", "thumb", "thumbnail", "icon")
        private val gaps = Regex("[^\\p{L}]+")

        /** [path] 有多像封面，0 最像；不是封面返回 null。 */
        fun rank(path: String): Int? {
            val file = path.substringAfterLast('/').lowercase()
            if (file.substringAfterLast('.', "") !in types) return null
            val words = file.substringBeforeLast('.').split(gaps)
            return names.indexOfFirst { it in words }.takeIf { it >= 0 }
        }

        /** 条目 [raw]（包里原来的写法）老老实实待在包里。想用 `../`、盘符、开头的斜杠往外面写的，整张不要。 */
        fun contained(raw: String): Boolean {
            val path = raw.replace('\\', '/')
            return !path.startsWith('/') && ':' !in path && '\u0000' !in path && path.split('/').none { it == ".." }
        }

        /** 开头几个字节真的是 JPEG / PNG / WebP。改了后缀的别的东西不交给系统去解。 */
        fun genuine(bytes: ByteArray): Boolean {
            fun at(from: Int, vararg wanted: Int) = bytes.size >= from + wanted.size && wanted.indices.all { bytes[from + it] == wanted[it].toByte() }
            return at(0, 0xFF, 0xD8, 0xFF) || at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) || (at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50))
        }

        /**
         * 每个音色用 [pictures] 里的哪一张（下标），没有的为 null。[who] 是每个音色是谁，一样的算同一个人（几个轮次）；[others] 是包里的其他角色包。
         * 从音色自己的文件夹往外找，一直找到开始有别人的那一层为止：几个人放在一起时，那张图说不清是谁的，宁可不配。
         */
        fun assign(voices: List<String>, who: List<String>, others: List<String>, pictures: List<String>): List<Int?> {
            if (pictures.isEmpty()) return voices.map { null }
            fun inside(folder: String, path: String) = folder.isEmpty() || path.startsWith("$folder/")
            return voices.indices.map { v ->
                generateSequence(folderOf(voices[v])) { if (it.isEmpty()) null else folderOf(it) }
                    .takeWhile { folder ->
                        voices.indices.all { it == v || !inside(folder, voices[it]) || (who[v].isNotEmpty() && who[it] == who[v]) } && others.none { inside(folder, it) }
                    }
                    .firstNotNullOfOrNull { folder ->
                        pictures.indices.filter { inside(folder, pictures[it]) && rank(pictures[it]) != null }
                            .minWithOrNull(compareBy<Int>({ depth(pictures[it]) }, { rank(pictures[it]) }, { pictures[it] }))
                    }
            }
        }

        private fun folderOf(path: String): String = path.substringBeforeLast('/', "")
        private fun depth(path: String): Int = path.count { it == '/' }
    }
}
