/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader.Source
import java.io.IOException

/**
 * 同一个文件有好几个下载地址时，先用谁、什么时候换（纯 JVM，可单测）。
 *
 * 大小和 SHA-256 由调用方钉死，换地址换不了内容，所以这里只管快慢和通不通。
 * 自己托管的排前面，别人仓库里的原始地址只兜底：对方哪天删了文件，新用户照样装得上。
 */
object BaseModelMirrors {
    /** 一个文件的全部地址：[own] 是我们自己的发布页和它的国内加速，[lastResort] 是别人那里的原始地址，没有就是 null。 */
    data class Plan(val own: List<Source>, val lastResort: Source?) {
        val all: List<Source> get() = own + listOfNotNull(lastResort)
    }

    /**
     * 排先后：
     * 1. 上次下到一半的那个地址先接着下，免得从头再来；
     * 2. 自己的地址里测速最快的在前，其余照原顺序跟着；
     * 3. 原始地址最后。只有自己的地址一个都探不通时才提到前面，不让人干等着挨个超时。
     */
    fun order(plan: Plan, fastestOwn: Source?, resumable: Source? = null): List<Source> {
        val own = plan.own.sortedBy { if (it.url == fastestOwn?.url) 0 else 1 }
        val spare = listOfNotNull(plan.lastResort)
        val normal = if (fastestOwn != null) own + spare else spare + own
        return normal.sortedBy { if (it.url == resumable?.url) 0 else 1 }
    }

    /**
     * 挨个试，返回下成的那个地址；全都不成返回 null。
     * 后面还有别的地址可换时才限速度，最后一个再慢也让它下完；[Plan.lastResort] 也不限，换回去只会更糟。
     */
    fun run(
        plan: Plan,
        sources: List<Source>,
        clockMs: () -> Long,
        onProgress: (Long, Long?) -> Unit,
        fetch: (Source, (Long, Long?) -> Unit) -> Boolean,
    ): Source? {
        sources.forEachIndexed { index, source ->
            val gate = SpeedGate(clockMs).takeIf { index < sources.lastIndex && source.url != plan.lastResort?.url }
            val ok = try {
                fetch(source) { done, total -> gate?.check(done); onProgress(done, total) }
            } catch (_: TooSlow) {
                false
            }
            if (ok) return source
        }
        return null
    }

    class TooSlow : IOException("这个下载地址太慢，换一个")

    /**
     * 通是通、却慢得没法用的地址（国内直连 GitHub 常这样）：连着 [windowMs] 平均不到 [minBytesPerSecond] 就放弃。
     * 一旦判慢就一直是慢：分段下载有好几个线程，得让它们都停下来。完全没数据时由读超时处理，不归这里。
     */
    class SpeedGate(
        private val clockMs: () -> Long,
        private val minBytesPerSecond: Long = MIN_BYTES_PER_SECOND,
        private val windowMs: Long = WINDOW_MS,
    ) {
        private var fromMs = -1L
        private var fromBytes = 0L
        private var tripped = false

        @Synchronized
        fun check(done: Long) {
            if (tripped) throw TooSlow()
            val now = clockMs()
            // 分段下不成改单线时，字节数会退回去，重新计时。
            if (fromMs < 0L || done < fromBytes) { fromMs = now; fromBytes = done; return }
            val elapsed = now - fromMs
            if (elapsed < windowMs) return
            if ((done - fromBytes) * 1000L / elapsed < minBytesPerSecond) { tripped = true; throw TooSlow() }
            fromMs = now
            fromBytes = done
        }
    }

    /** 每秒 100 KB：HuBERT 约 118 MB，再慢就要等二十分钟以上。 */
    const val MIN_BYTES_PER_SECOND = 100L * 1024
    const val WINDOW_MS = 20_000L
}
