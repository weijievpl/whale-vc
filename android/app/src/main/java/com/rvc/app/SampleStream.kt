/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 这段样音不能放，消息能直接给人看。 */
internal class SampleRefused(message: String) : IOException(message)

/** 去要一段样音，对方回了什么。[length] 没说为负；[hangUp] 断开连接，断过再断没有关系。 */
internal class SampleReply(
    val code: Int,
    val type: String?,
    val encoding: String?,
    val range: String?,
    val length: Long,
    val body: () -> InputStream,
    val hangUp: () -> Unit,
)

/**
 * 一段样音在内存里的样子（纯 JVM）：一头边收边放进来，另一头播放器想从哪读就从哪读。读到还没收到的地方，等着。
 * 一个字节都不落到手机存储里；[close] 以后等着的马上放走，占的内存也还回去。
 */
internal class SampleTank(val size: Int) {
    private val lock = ReentrantLock()
    private val more = lock.newCondition()
    private var data = ByteArray(size)
    private var broken: IOException? = null

    /** 已经不放了：播放器自己收了场，或者人停下的。 */
    @Volatile var closed = false
        private set

    /** 收到了多少。 */
    @Volatile var got = 0
        private set

    /** 正等着的有几个。 */
    @Volatile var waiting = 0
        private set

    fun put(bytes: ByteArray, count: Int): Unit = lock.withLock {
        if (closed) return
        if (count > size - got) throw SampleRefused(SampleFetch.UNFIT)
        bytes.copyInto(data, got, 0, count)
        got += count
        more.signalAll()
    }

    /** 从 [position] 起最多读 [count] 个字节，读到几个算几个；到头了、已经不放了为 -1，收到一半断了的抛出。 */
    fun read(position: Long, into: ByteArray, offset: Int, count: Int): Int = lock.withLock {
        if (count == 0) return 0
        waiting++
        try {
            while (!closed && broken == null && position in got.toLong()..<size) more.awaitUninterruptibly()
        } finally {
            waiting--
        }
        if (closed || position !in 0L..<size) return -1
        if (position >= got) throw broken ?: SampleRefused(SampleFetch.UNFIT)
        val from = position.toInt()
        val some = minOf(count, got - from)
        data.copyInto(into, offset, from, from + some)
        return some
    }

    /** 后面的不会再来了。 */
    fun fail(why: IOException): Unit = lock.withLock {
        broken = why
        more.signalAll()
    }

    fun close(): Unit = lock.withLock {
        closed = true
        data = ByteArray(0)
        more.signalAll()
    }
}

/** 开头是不是 MP3：要么是一块写着歌名的 ID3，要么直接就是声音。 */
internal object Mp3Head {
    const val BYTES = 10

    /** [size] 是整段多长。还看不出来为 null。 */
    fun fits(head: ByteArray, got: Int, size: Int): Boolean? {
        fun at(i: Int) = head[i].toInt() and 0xff
        if (got < 4) return if (got == size) false else null
        if (at(0) == 'I'.code && at(1) == 'D'.code && at(2) == '3'.code) {
            if (got < BYTES) return if (got == size) false else null
            // 长度每个字节只用低 7 位；后面还得放得下声音。
            if (at(3) == 0xff || at(4) == 0xff || (6..9).any { at(it) >= 0x80 }) return false
            val tag = (6..9).fold(0) { sum, i -> (sum shl 7) or at(i) }
            return BYTES + tag + 4 <= size
        }
        val sync = at(0) == 0xff && at(1) and 0xe0 == 0xe0
        val version = at(1) shr 3 and 3
        val layer = at(1) shr 1 and 3
        val rate = at(2) shr 4
        return sync && version != 1 && layer != 0 && rate != 0 && rate != 0xf && at(2) shr 2 and 3 != 3
    }
}

/**
 * 把一段样音收进内存（纯 JVM）：先要 1 个字节问清楚一共多长，再整个要过来。
 * 太长的、没说多长的、不是声音的、说的和给的对不上的，一律不要；断了也不自己重来，用户想听会再点。
 */
internal class SampleFetch(private val open: (url: String, range: String?, cord: PartCord) -> SampleReply) {
    /**
     * 开头像样就把 [SampleTank] 交给 [onTank]，那时后面的还在路上；整段收完才返回。
     * 半路出错：已经交出去的 [SampleTank] 先放走等着的人，再抛出。
     * 那头已经不放了，剩下的就不收了，也不算出错：为什么停的，由那头去说。
     */
    fun run(url: String, cord: PartCord, still: () -> Unit, onTank: (SampleTank) -> Unit) {
        val probe = open(url, "bytes=0-0", cord)
        val told = try {
            still()
            if (probe.code == 200) return fill(probe, sizeOf(probe), still, onTank)
            learn(probe)
        } finally {
            probe.hangUp()
        }
        still()
        val whole = open(url, null, cord)
        try {
            still()
            val size = sizeOf(whole)
            if (size != told) throw SampleRefused(UNFIT)
            fill(whole, size, still, onTank)
        } finally {
            whole.hangUp()
        }
    }

    /** 从只要 1 个字节的回答里看出一共多长。 */
    private fun learn(reply: SampleReply): Int {
        if (reply.code != 206) throw refused(reply.code)
        plain(reply)
        val total = reply.range?.let(one::matchEntire)?.groupValues?.get(1)?.toLongOrNull() ?: throw SampleRefused(UNFIT)
        if (reply.body().use { it.read() < 0 }) throw SampleRefused(CUT)
        return checked(total)
    }

    private fun sizeOf(reply: SampleReply): Int {
        if (reply.code != 200) throw refused(reply.code)
        plain(reply)
        return checked(reply.length)
    }

    private fun checked(size: Long): Int = if (size in 1L..MAX_BYTES) size.toInt() else throw SampleRefused(UNFIT)

    private fun plain(reply: SampleReply) {
        val type = reply.type?.substringBefore(';')?.trim()
        if (!type.equals("audio/mpeg", ignoreCase = true)) throw SampleRefused(UNFIT)
        if (reply.encoding != null && !reply.encoding.trim().equals("identity", ignoreCase = true)) throw SampleRefused(UNFIT)
    }

    private fun fill(reply: SampleReply, size: Int, still: () -> Unit, onTank: (SampleTank) -> Unit) {
        val tank = SampleTank(size)
        val head = ByteArray(Mp3Head.BYTES)
        var handed = false
        try {
            reply.body().use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    still()
                    val count = input.read(buffer)
                    if (count < 0) break
                    val before = tank.got
                    if (before < head.size) buffer.copyInto(head, before, 0, minOf(count, head.size - before))
                    tank.put(buffer, count)
                    if (tank.closed) return
                    if (!handed) {
                        val fits = Mp3Head.fits(head, minOf(head.size, tank.got), size) ?: continue
                        if (!fits) throw SampleRefused(UNFIT)
                        handed = true
                        onTank(tank)
                    }
                }
            }
            if (tank.got != size) throw SampleRefused(CUT)
        } catch (t: Throwable) {
            tank.fail(t as? IOException ?: IOException(CUT, t))
            if (t is IOException && tank.closed) return
            throw t
        }
    }

    private fun refused(code: Int): IOException = SampleRefused(if (code == 403 || code == 404 || code == 410) GONE else CUT)

    companion object {
        /** 一段样音实测 20 KB 上下，给足余量。 */
        const val MAX_BYTES = 3_000_000L
        const val UNFIT = "这段样音放不了，换一段试试"
        const val GONE = "这段样音已经不在了，换一段试试"
        const val CUT = "样音没取到，检查一下网络，再点一次"
        private const val BUFFER = 16 * 1024
        private val one = Regex("bytes 0-0/([0-9]{1,18})")
    }
}
