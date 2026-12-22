/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 要一张封面时的全部条件。 */
internal data class CoverRequest(val dir: String?, val targetPx: Int, val fallbackUrl: String?)

/** 一张封面的来历：本地文件的路径、修改时间、字节数任何一个变了都算换过图；远程封面只有地址。 */
internal data class CoverOrigin(val path: String, val modifiedMs: Long = 0L, val bytes: Long = 0L)

/** 封面取图的结果：[done] 之前只铺底板，确定没有封面才换成默认插画，避免先闪一张插画再变成照片。 */
internal class CoverLoad<out I : Any>(val done: Boolean, val image: I?, val origin: CoverOrigin?)

/**
 * 角色封面的内存缓存。
 *
 * 找一张封面要核对十几个文件名，还要解码一次图片，全部放在后台；取过的留在内存里。
 * 卡片滚回来、切页回来，第一帧就是照片，随后在后台核对一次文件：没换过图就还是同一个对象，
 * 界面一次都不重组，也不再解码。
 */
internal class CoverCache<I : Any>(
    maxBytes: Long,
    bytesOf: (I) -> Long,
    private val worker: CoroutineDispatcher,
    private val find: (dir: String) -> CoverOrigin?,
    private val decode: (file: CoverOrigin, targetPx: Int) -> I?,
    private val linkedUrl: (dir: String) -> String?,
) {
    private val loads = ByteLru<CoverRequest, CoverLoad<I>>(maxBytes) { load -> load.image?.let(bytesOf) ?: 0L }

    /** 主线程可调：只查内存，绝不碰文件。还没取过时 [CoverLoad.done] 为 false。 */
    fun peek(request: CoverRequest): CoverLoad<I> = loads.get(request) ?: CoverLoad(done = false, image = null, origin = null)

    /**
     * 本地封面 > 调用方给的远程封面 > 内置关联文件里记录的目录封面。
     * 来历没变就原样返回内存里的那一个；上次没取到图的每次都再试，仍然没有也还是同一个。
     */
    suspend fun load(request: CoverRequest, fetch: suspend (url: String, targetPx: Int) -> I?): CoverLoad<I> = withContext(worker) {
        val known = loads.get(request)
        val file = request.dir?.let(find)
        val origin = file ?: (request.fallbackUrl ?: request.dir?.let(linkedUrl))?.let { url -> CoverOrigin(url) }
        val same = known != null && known.origin == origin
        if (known != null && same && known.image != null) return@withContext known
        val image = when {
            file != null -> decode(file, request.targetPx)
            origin != null -> fetch(origin.path, request.targetPx)
            else -> null
        }
        if (known != null && same && image == null) known
        else CoverLoad(done = true, image = image, origin = origin).also { loads.put(request, it) }
    }

    /** 界面用：首帧直接给内存里的结果；[revision] 变了只是让它再核对一次文件。 */
    @Composable
    fun observe(request: CoverRequest, revision: Long, fetch: suspend (url: String, targetPx: Int) -> I?): State<CoverLoad<I>> =
        produceState(remember(request) { peek(request) }, request, revision) { value = load(request, fetch) }

    /** 退到后台时放掉。正在显示的封面由界面自己拿着，回来不用重新解码。 */
    fun clear() = loads.clear()
}

/** 按字节数封顶的最近使用缓存。纯 JVM，能直接单测（android 的 LruCache 在单测里只是空壳）。 */
internal class ByteLru<K : Any, V : Any>(private val maxBytes: Long, private val bytesOf: (V) -> Long) {
    private val entries = LinkedHashMap<K, V>(16, .75f, true)
    private var held = 0L

    @Synchronized
    fun get(key: K): V? = entries[key]

    @Synchronized
    fun put(key: K, value: V) {
        entries.put(key, value)?.let { replaced -> held -= cost(replaced) }
        held += cost(value)
        val oldest = entries.values.iterator()
        while (held > maxBytes && oldest.hasNext()) {
            held -= cost(oldest.next())
            oldest.remove()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        held = 0L
    }

    /** 「没有封面」这样的结果也算一点：角色再多，这张表也有上限。 */
    private fun cost(value: V): Long = bytesOf(value).coerceAtLeast(MIN_ENTRY_BYTES)

    internal companion object {
        const val MIN_ENTRY_BYTES = 1024L
    }
}

private const val MIB = 1024L * 1024

/** 全站共用的一份。最多两张同时解码：快速滑动时还在排队的封面，卡片一离开屏幕就取消，不和渲染、音频线程抢核心。 */
internal val RoleCovers = CoverCache<ImageBitmap>(
    maxBytes = (Runtime.getRuntime().maxMemory() / 16).coerceIn(4 * MIB, 24 * MIB),
    bytesOf = { it.width * it.height * 4L },
    worker = Dispatchers.IO.limitedParallelism(2),
    find = { dir -> RoleAvatar.find(File(dir))?.let { CoverOrigin(it.path, it.lastModified(), it.length()) } },
    // 解码完就在后台交给显卡：第一次画它的那一帧不用再等上传。
    decode = { file, targetPx -> RoleAvatar.decodeScaled(File(file.path), targetPx)?.asImageBitmap()?.also { it.prepareToDraw() } },
    linkedUrl = { dir -> BuiltinVoiceLink.coverUrlOf(File(dir)) },
)
