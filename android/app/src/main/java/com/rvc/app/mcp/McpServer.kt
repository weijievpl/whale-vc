/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 守着端口的那一个（纯 JVM）。开一次用一次，[close] 以后不能再开。次序是定死的：从哪来的 → 配对码 → 地址和写法 → 正文。
 * 前一关没过，后一关什么都不透露。
 */
internal class McpServer(
    private val reach: McpReach, private val key: McpKey, private val protocol: McpProtocol, private val files: McpFiles, private val log: McpLog,
    /** 一份回答最多发这么久。 */
    private val sendMs: Long = SEND_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val door = ServerSocket()
    private val guests: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val hands = ThreadPoolExecutor(0, MOST_AT_ONCE, 20, TimeUnit.SECONDS, SynchronousQueue<Runnable>(), ThreadFactory { work -> thread("whale-mcp", work) })

    /** 对方不收、也不走，写就一直卡着。到点替它挂断，免得位置占满了，连急停都进不来。 */
    private val timer = ScheduledThreadPoolExecutor(1, ThreadFactory { work -> thread("whale-mcp-timer", work) }).apply { removeOnCancelPolicy = true }

    private val keeper = thread("whale-mcp-door", Runnable { welcome() })

    /** 大的正文一次只收一份，免得几份一起占内存。 */
    private val roomy = Semaphore(1)

    @Volatile private var closed = false
    val port: Int get() = door.localPort

    /** 端口被占着就抛 [IOException]。[port] = 0 时随便挑一个空的，只有单测这么用。 */
    fun open(port: Int) {
        door.reuseAddress = true
        try {
            door.bind(if (reach == McpReach.LOCAL) InetSocketAddress(InetAddress.getByName("127.0.0.1"), port) else InetSocketAddress(port), BACKLOG)
        } catch (e: IOException) {
            close()
            throw e
        }
        keeper.start()
    }

    /**
     * 门和还没说完的连接一起关。守门的线程还停在系统里等人时，端口其实还开着；等它出来才算关好，
     * 不然换配对码时同一个端口开不回来，还会怪到别的应用头上。
     */
    fun close() {
        closed = true
        runCatching { door.close() }
        guests.forEach { runCatching { it.close() } }
        hands.shutdown()
        timer.shutdownNow()
        if (Thread.currentThread() === keeper) return
        try {
            keeper.join(CLOSE_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun welcome() {
        while (!closed) {
            val guest = try {
                door.accept()
            } catch (_: IOException) {
                if (closed || door.isClosed) return
                // 一时打不开新连接（比如打开的文件太多），缓一缓再接着守。
                Thread.sleep(200)
                continue
            }
            guests += guest
            if (closed) return leave(guest)
            try {
                hands.execute { attend(guest) }
            } catch (_: RejectedExecutionException) {
                runCatching { HttpWriter.write(guest.getOutputStream(), plain(503, "同时来的太多了")) }
                leave(guest)
            }
        }
    }

    private fun attend(guest: Socket) {
        try {
            guest.soTimeout = READ_MS
            guest.tcpNoDelay = true
            if (!McpDoor.lets(reach, guest.inetAddress, through(guest))) return
            val out = guest.getOutputStream()
            val answer = try {
                answer(HttpReader(guest.getInputStream(), clock() + WHOLE_MS, { left -> guest.soTimeout = minOf(left, READ_MS.toLong()).toInt() }, clock)) { HttpWriter.goOn(out) }
            } catch (no: HttpTrouble) {
                plain(no.status, no.message.orEmpty())
            }
            // 发录音的时候，按大小多给一些。
            val bell = timer.schedule(Runnable { runCatching { guest.close() } }, sendMs + (answer.file?.length() ?: 0L) / SLOWEST_PER_MS, TimeUnit.MILLISECONDS)
            try {
                HttpWriter.write(out, answer)
            } finally {
                bell.cancel(false)
            }
            goodbye(guest)
        } catch (_: IOException) {
            // 对方先走了，或者太久不收。
        } catch (_: RejectedExecutionException) {
            // 这边关门了。
        } finally {
            leave(guest)
        }
    }

    private fun answer(from: HttpReader, goOn: () -> Unit): HttpAnswer {
        val head = from.head()
        if (!McpDoor.hostFine(head.one("Host")) || !McpDoor.originFine(head.one("Origin"))) return plain(403, "不收网页发来的请求")
        if (!key.opens(head.one("Authorization"))) {
            log.turnedAway()
            return plain(401, "配对码不对", listOf("WWW-Authenticate" to "Bearer realm=\"WhaleVC\""))
        }
        if (files.knows(head.path)) return files.answer(head, from, goOn)
        if (head.path != PATH) return plain(404, "没有这个地址")
        if (head.method != "POST") return plain(405, "只收 POST", listOf("Allow" to "POST"))
        if (head.one("Content-Type")?.substringBefore(';')?.trim()?.equals(HttpAnswer.JSON, ignoreCase = true) != true) return plain(415, "正文要是 application/json")
        head.one("Content-Encoding")?.let { if (!it.equals("identity", ignoreCase = true)) return plain(415, "不收压缩过的正文") }
        head.all("Accept")?.lowercase()?.let { if ("application/json" !in it && "application/*" !in it && "*/*" !in it) return plain(406, "这里只回 application/json") }
        val length = head.one("Content-Length")?.toLongOrNull()
        if (length != null && length <= MOST_BODY || !protocol.takesMore()) return protocol.answer(head, from.body(head, MOST_BODY, goOn))
        if (!roomy.tryAcquire(READ_MS.toLong(), TimeUnit.MILLISECONDS)) return plain(503, "前一份还没传完，过一会儿再来")
        val body = try {
            from.patient(MORE_MS)
            from.body(head, MORE_BODY, goOn)
        } finally {
            roomy.release()
        }
        return protocol.answer(head, body)
    }

    /** 从哪张网卡进来的。只在局域网模式下问，本机的用不着。 */
    private fun through(guest: Socket): String? =
        if (reach == McpReach.LOCAL || guest.inetAddress.isLoopbackAddress) null else runCatching { NetworkInterface.getByInetAddress(guest.localAddress)?.name }.getOrNull()

    /** 正文没收完就关，对方可能连回答都看不到。先说完，再把剩下的倒掉一些。 */
    private fun goodbye(guest: Socket) {
        guest.shutdownOutput()
        guest.soTimeout = LINGER_MS
        val until = clock() + LINGER_MS
        val sink = ByteArray(4_096)
        var left = MOST_BODY * 2
        while (left > 0 && clock() < until) {
            val n = guest.getInputStream().read(sink)
            if (n < 0) return
            left -= n
        }
    }

    private fun leave(guest: Socket) {
        guests -= guest
        runCatching { guest.close() }
    }

    /** 让着变声的线程：音频那边一忙，这里就等着。 */
    private fun thread(name: String, work: Runnable) = Thread(work, name).apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY + 1
    }

    companion object {
        const val PATH = "/mcp"
        const val MOST_AT_ONCE = 8
        const val MOST_BODY = 64 * 1024

        /** 允许传录音、改档案时，一个请求最多这么大：3 MB 的 WAV 写成 Base64 再加上外面那层。 */
        const val MORE_BODY = 4 * 1024 * 1024 + MOST_BODY
        private const val MORE_MS = 30_000L
        private const val BACKLOG = 16
        private const val READ_MS = 5_000
        private const val SEND_MS = 10_000L
        private const val SLOWEST_PER_MS = 256L
        private const val WHOLE_MS = 10_000L
        private const val LINGER_MS = 500
        private const val CLOSE_MS = 1_000L

        private fun plain(status: Int, why: String, extra: List<Pair<String, String>> = emptyList()) = McpProtocol.refused(status, status, why, extra = extra)
    }
}
