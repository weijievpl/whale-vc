/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.net.URLDecoder
import java.util.Locale

/** 一条音色真正放在哪（纯 JVM）。VoiceModels 只登记链接，文件都在别处。 */
sealed interface VoiceLink {
    /** 存进手机里的写法，[read] 读得回来。 */
    val url: String

    /** 比对是不是同一个文件用的。 */
    val same: String

    /** 在 HuggingFace 的 main 版本里。[path] 是仓库里的哪个文件，[folder] 为真时是哪个文件夹；空串是整个仓库。 */
    data class Hosted(val owner: String, val repo: String, val path: String = "", val folder: Boolean = path.isEmpty()) : VoiceLink {
        /** 指的就是这一个文件；指着文件夹或整个仓库的为 null。 */
        val file: String? get() = path.takeUnless { folder }

        /** 要去看哪个文件夹的清单，空串是仓库最外面。 */
        val directory: String get() = if (folder) path else path.substringBeforeLast('/', "")

        override val url: String
            get() = when {
                path.isEmpty() -> HuggingFaceCatalog.repoPage(owner, repo)
                folder -> HuggingFaceCatalog.folderPage(owner, repo, path)
                else -> HuggingFaceCatalog.fileAt(owner, repo, path)
            }
        override val same: String get() = sameHosted("$owner/$repo", path)
    }

    /** 在别的网盘上，或者指明了 HuggingFace 上 main 以外的某个版本。鲸变不去那里下载，只告诉人在哪一家。 */
    data class Outside(override val url: String, val host: String) : VoiceLink {
        override val same: String get() = "out:$url"
    }

    companion object {
        /** HuggingFace 的仓库名不分大小写，里面的文件名分。 */
        fun sameHosted(repoId: String, path: String = ""): String = "hf:${repoId.lowercase(Locale.ROOT)}" + (if (path.isEmpty()) "" else "/$path")

        private val address = Regex("https?://([^/?#\\\\\\s]+)([^?#\\s]*)(\\S*)", RegexOption.IGNORE_CASE)
        private val site = Regex("(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,24}")
        private val huggingFace = setOf("huggingface.co", "hf.co", "hf-mirror.com")
        private val segment = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")
        private val percent = Regex("%[0-9A-Fa-f]{2}")
        private val asked = Regex("\\?download=[A-Za-z0-9]*", RegexOption.IGNORE_CASE)
        private val pages = setOf("resolve", "blob", "raw", "tree")

        /** 后面一段写着是哪个版本的：上面那几种，和提交记录。 */
        private val dated = pages + setOf("commit", "commits", "blame")
        private const val CURRENT = "main"

        /** 这些不是作者：数据集、演示和站里的其他页面。 */
        private val notOwners = setOf("datasets", "spaces", "models", "docs", "api", "blog", "papers", "collections", "tasks", "organizations", "settings", "posts", "join", "login")
        private const val MAX_URL = 2_048

        /**
         * 把一条链接认成 [Hosted] 或 [Outside]；不是网页地址的（`javascript:`、半截的、假装成别家的）返回 null。
         *
         * 同一个文件有好几种写法：`blob`、`raw` 是看的页面，`resolve` 才是下载；`?download=true` 有人写两遍，
         * 前一遍还被当成文件名包了起来（`x.zip%3Fdownload%3Dtrue?download=true`）。都归成一种。
         *
         * 指明了 main 以外的版本（`v1.0`、某个分支、某次提交）的是 [Outside]，原来的地址一个字不改：鲸变只会按 main 查文件和校验值，
         * 换成 main 的话，下来的是另一份文件，校验还照样通过。
         */
        fun read(raw: String): VoiceLink? {
            // 文件名里没包好的空格（`/My Voice.zip`）先包上。
            val text = raw.trim().replace(" ", "%20")
            if (text.length > MAX_URL) return null
            val (place, path, rest) = address.matchEntire(text)?.destructured ?: return null
            // 带账号、带端口的过不了 [site]：`huggingface.co@别处.com` 去的不是 HuggingFace。
            val host = place.lowercase(Locale.ROOT).removePrefix("www.")
            if (!site.matches(host)) return null
            return (if (host in huggingFace) hosted(path) else null) ?: Outside("https://$host$path$rest", host)
        }

        private fun hosted(address: String): Hosted? {
            // 先照原样分段，后面的文件路径才还原：版本名里的斜杠写成 %2F，先还原的话，`main%2Farchive` 这个标签就成了 main 里的 archive 文件夹。
            val parts = address.split('/').filter { it.isNotEmpty() }
            // 作者、仓库、哪种页面，这三段本来就用不着包；包了的说不准是什么，不猜。
            if (parts.size < 2 || !parts.take(3).all { segment.matches(it) } || parts[0].lowercase(Locale.ROOT) in notOwners) return null
            val kind = parts.getOrNull(2)?.lowercase(Locale.ROOT)
            if (kind in dated && parts.size > 3 && parts[3] != CURRENT) return null
            val once = decode(parts.drop(4).joinToString("/"))
            // 包了两层的（%2520）再拆一层。
            val plain = if (percent.containsMatchIn(once)) decode(once) else once
            val path = plain.replace(asked, "").split('/').filter { it.isNotEmpty() }.joinToString("/")
            if (kind !in pages || path.isEmpty()) return Hosted(parts[0], parts[1])
            return if (ModelScopeCatalog.normalizeSafePath(path) == path) Hosted(parts[0], parts[1], path, folder = kind == "tree") else null
        }

        /** 网址里的加号就是加号，不是空格。写坏的百分号原样留着。 */
        private fun decode(text: String): String = runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)
    }
}
