package com.rvc.app.inject

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件裁剪移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/inject/ShortRing.kt），
 * 裁剪说明：只保留环形缓冲本体（write/read/clear/size/stats）；删除 silencePaceCredit、
 * trimSilentPrefix、trimQuietPrefix、spliceOut、compressSilence、trimTo、pullForSession
 *（均服务于 MicMask 输入积压管理，M1 的 outRing 用不上）。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

/** 简单的线程安全 16bit 环形缓冲（满了丢最旧的）。 */
class ShortRing(cap: Int) {
    init { require(cap > 0) }
    private val buf = ShortArray(cap)
    private var r = 0
    private var n = 0
    val capacity get() = buf.size
    @Volatile var writtenSamples = 0L; private set
    @Volatile var overwrittenSamples = 0L; private set
    @Volatile var trimmedSamples = 0L; private set

    data class Stats(val queued: Int, val written: Long, val overwritten: Long, val trimmed: Long)
    @Synchronized fun stats() = Stats(n, writtenSamples, overwrittenSamples, trimmedSamples)
    @Synchronized fun size() = n
    @Synchronized fun clear() { r = 0; n = 0; writtenSamples = 0; overwrittenSamples = 0; trimmedSamples = 0 }

    /** Consumer/service-loop trim: discard oldest samples and retain only the newest [maxSamples]. */
    @Synchronized fun trimToLatest(maxSamples: Int): Int {
        require(maxSamples >= 0)
        val keep = minOf(n, maxSamples, buf.size)
        val dropped = n - keep
        if (dropped > 0) {
            r = (r + dropped) % buf.size
            n = keep
            trimmedSamples += dropped.toLong()
        }
        return dropped
    }

    @Synchronized fun write(src: ShortArray, off: Int, len: Int) {
        require(off in 0..src.size && len in 0..src.size - off)
        val count = minOf(len, buf.size)
        val keep = minOf(n, buf.size - count)
        val skip = len - count
        if (keep < n || skip > 0) overwrittenSamples += (n - keep).toLong() + skip
        r = (r + n - keep) % buf.size
        val w = (r + keep) % buf.size
        val first = minOf(count, buf.size - w)
        System.arraycopy(src, off + skip, buf, w, first)
        System.arraycopy(src, off + skip + first, buf, 0, count - first)
        n = keep + count
        writtenSamples += len
    }

    /** 读最多 len 个，返回实际个数。 */
    @Synchronized fun read(dst: ShortArray, off: Int, len: Int): Int {
        require(off in 0..dst.size && len in 0..dst.size - off)
        val k = minOf(len, n)
        val first = minOf(k, buf.size - r)
        System.arraycopy(buf, r, dst, off, first)
        System.arraycopy(buf, 0, dst, off + first, k - first)
        r = (r + k) % buf.size
        n -= k
        return k
    }
}
