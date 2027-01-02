/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * T-237：给装好的音色改名字、换头像（纯 JVM）。只动鲸变自己目录里的音色，没有「删掉音色」这回事。
 * [squeeze] 是真的去解码、居中裁方、压成 WebP 的那一步；[covers] 每换一次图片加一，认着它的页面都会重新读文件。
 */
internal class VoiceMakeover(private val home: () -> File, private val covers: MutableStateFlow<Long>, private val squeeze: (File) -> ByteArray) {
    /** 只改清单里的名字，编号、目录、调音都不动。返回没改成的原因。 */
    fun rename(id: String, old: String, next: String): String? {
        RoleManager.ownDir(home(), id) ?: return ELSEWHERE
        if (!PresetStore.keepPitch(home(), id, old, next)) return "没能记住原来的音调，名字先不改。看看手机还有没有空间"
        return if (RoleManager.renameRole(home(), id, next)) null else "没能改名，过一会儿再试"
    }

    /** 换上 [picture]。先在旁边做好，再一次换上：中途出了错，原来那张还在。返回没换成的原因。 */
    fun wear(id: String, picture: ByteArray): String? {
        val dir = RoleManager.ownDir(home(), id) ?: return ELSEWHERE
        val turn = turns.incrementAndGet()
        val source = File(dir, ".cover-src-ai-$turn.tmp")
        val made = File(dir, ".cover-out-ai-$turn.tmp")
        return try {
            source.writeBytes(picture)
            made.writeBytes(squeeze(source))
            RoleManager.placeCover(made, dir, keepOld = false)
            covers.update { it + 1 }
            null
        } catch (_: IOException) {
            "没能存下来，看看手机还有没有空间"
        } catch (e: RuntimeException) {
            e.message?.takeIf { it.startsWith("图片") || it.startsWith("所选") } ?: "这张图片没能用上，换一张试试"
        } finally {
            source.delete()
            made.delete()
        }
    }

    /** 去掉放上去的那张，回到声纹记号。本来就没有返回 false；不归这里管的（见 [ELSEWHERE]）返回 null。 */
    fun bare(id: String): Boolean? {
        val dir = RoleManager.ownDir(home(), id) ?: return null
        val gone = File(dir, CustomCoverPolicy.FILE_NAME).let { it.isFile && it.delete() }
        if (gone) covers.update { it + 1 }
        return gone
    }

    companion object {
        const val ELSEWHERE = "这个音色不在鲸变自己的目录里，不能改"
        private val turns = AtomicLong()
    }
}
