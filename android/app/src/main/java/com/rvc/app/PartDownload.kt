/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthHead
import com.rvc.app.pthimport.PthImportErrors
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 拉一下就断线的绳子：正在连、正在收的都能从别的线程断开，不用等满超时。断过以后再接上的，当场也断。 */
internal class PartCord {
    private var cut = false
    private var hangUp: (() -> Unit)? = null

    @Synchronized fun hold(pull: () -> Unit) {
        if (cut) pull() else hangUp = pull
    }

    @Synchronized fun pull() {
        cut = true
        hangUp?.invoke()
        hangUp = null
    }
}

/** 向对方要一段：[start] 到 [end]，两头都算。[whole] 是整个文件。[ifRange] 是文件的记号，对方那份换过了就不会给错的一段。 */
internal class PartAsk(val start: Long, val end: Long, val ifRange: String?, val cord: PartCord, val whole: Boolean = false) {
    val range: String? get() = if (whole) null else "bytes=$start-$end"
}

/** 对方的一次回答：[range] 是 Content-Range，[length] 是正文多长，没说为负；[place] 见 [PartLedger.placeOf]。 */
internal class PartReply(
    val code: Int,
    val range: String?,
    val length: Long,
    val body: () -> InputStream,
    private val hangUp: () -> Unit = {},
    val etag: String? = null,
    val encoding: String? = null,
    val retryAfter: String? = null,
    val place: String = "",
) : Closeable {
    override fun close() = hangUp()
}

/** 钟和等待，单测里换成假的。 */
internal interface PartClock {
    /** 只往前走的钟，算隔了多久。 */
    fun now(): Long

    /** 墙上的钟，对方让等到几点几分时用。 */
    fun wall(): Long
    fun sleep(ms: Long)

    object Real : PartClock {
        override fun now(): Long = System.nanoTime() / 1_000_000L
        override fun wall(): Long = System.currentTimeMillis()
        override fun sleep(ms: Long) = Thread.sleep(ms)
    }
}

/**
 * 断了能接着下的一个文件，大的分四段一起下（阻塞读写，不碰 android.*）。
 *
 * 没下完的放在 [folder]，用内容的 SHA-256 起名，旁边一本账（[PartLedger]）记着每段收到哪里。先只要 1 个字节，
 * 看对方肯不肯从中间给、文件的记号靠不靠得住：都行才分段，不行就老老实实一条连接从头下。接着下之前，记号要一模一样。
 * 大小和 SHA-256 全对上了才交出去；目标位置上原来的文件，在新的到位之前一直都在。
 *
 * 一个文件不管开几条连接，决定都由调用 [fetch] 的这个线程来做：什么时候开、什么时候停、什么时候记账。
 */
internal class PartDownload(
    private val folder: File,
    private val size: Long,
    sha256: String,
    private val checkActive: () -> Unit,
    /** 收到开头 [PthHead.BYTES] 个字节时看一眼，抛出就不再往下收。 */
    private val inspect: (ByteArray) -> Unit = {},
    /** 有话要告诉用户（改成慢一点下、对方让等着）；null 是没什么特别的了。 */
    private val say: (String?) -> Unit = {},
    private val clock: PartClock = PartClock.Real,
    /** 收到多少、一共多少。没核对完之前最多报到 99%。 */
    private val onProgress: (Long, Long?) -> Unit,
) {
    /** 换个地址再问也一样，或者不该换地址再问：文件本身不对、对方不肯给、对方嫌问得太勤。 */
    var settled = false
        private set

    private val name = sha256.lowercase(Locale.ROOT)
    private val part = File(folder, "$name.part")
    private val meta = File(folder, "$name.meta")

    @Volatile private var ledger = blank()

    /** 开头几个字节看过了，没问题。 */
    @Volatile private var looked = false

    /** 账本上已经记下的那一份：是哪本账、每段到哪里。 */
    private var saved: Pair<PartLedger, List<Long>>? = null
    private var shown = -1L

    // 一次 fetch 里共用的几样。
    private var lanes = PartLedger.LANES
    private var tries = 0
    private var waits = 0
    private var wholeOnly = false
    private var roughAt: Long? = null

    /** [open] 去要这个文件的一段，在后台线程上调用，会同时来好几个。 */
    fun fetch(dest: File, open: (PartAsk) -> PartReply) {
        // 刚取消的那次可能还没收拾完，等它放手，别两边写同一个文件。
        val held = listOf(name, dest.absolutePath)
        for ((i, key) in held.withIndex()) {
            while (!busy.add(key)) {
                try {
                    checkActive()
                    clock.sleep(TICK_MS)
                } catch (t: Throwable) {
                    held.take(i).forEach { busy.remove(it) }
                    throw t
                }
            }
        }
        try {
            lanes = PartLedger.LANES
            tries = 0
            waits = 0
            wholeOnly = false
            roughAt = null
            if (dest.length() == size && digest(dest) == name) return finish()
            check(folder.isDirectory || folder.mkdirs()) { "没能创建临时文件夹" }
            recall()
            makeRoom()
            report()
            while (!ledger.full) receive(open)
            commit(dest)
            finish()
        } catch (stopped: Stopped) {
            throw stopped.reason
        } catch (spoiled: Spoiled) {
            settled = true
            throwAway()
            throw spoiled.reason
        } finally {
            held.forEach { busy.remove(it) }
        }
    }

    private fun blank(etag: String? = null, place: String = "", spans: List<PartSpan> = listOf(PartSpan(0L, size - 1L))) = PartLedger(name, size, etag, place, spans)

    // ---- 一趟一趟地要 ----

    private fun receive(open: (PartAsk) -> PartReply) {
        still()
        try {
            val tag = if (!wholeOnly && (size >= SharedDownloader.RANGE_MIN_SIZE || ledger.etag != null && ledger.done > 0L)) probe(open) else null
            if (tag == null) whole(open) else pieces(open)
        } catch (e: Exception) {
            goOn(e)
        }
    }

    /** 这一趟没走完：能接着来的，等一会儿、换个稳当的办法再来；不能的抛出去。 */
    private fun goOn(e: Exception) {
        when {
            e is Stopped || e is Spoiled -> throw e
            // 给的不是要的那一段，或者文件的记号变了。手里的全都不能要，改成一条连接从头整个下。
            e is Misfit -> {
                if (wholeOnly) throw IllegalStateException(WRONG_ANSWER)
                wholeOnly = true
                startOver()
            }
            e is Refused -> refused(e)
            e is IOException && (e is Unreached || noSpace(e)) -> {
                if (noSpace(e)) settled = true
                throw dropped(if (e is Unreached) e.reason else e)
            }
            e is IOException -> {
                if (rough(e) && lanes > 1 && soonAgain()) slowDown()
                again(e)
            }
            else -> throw e
        }
    }

    private fun refused(e: Refused) {
        val plain = IllegalStateException("模型下载失败（HTTP ${e.code}）")
        val asked = PartLedger.waitMs(e.retryAfter, clock.wall())
        when {
            e.code == 429 || e.code == 503 && asked != null -> {
                // 嫌太勤了：不去别的地址绕开它，往后也只开一条连接。
                lanes = 1
                if (waits == RETRIES) {
                    settled = true
                    throw plain
                }
                val wait = asked ?: (FIRST_WAIT_MS shl waits)
                if (wait > LONGEST_WAIT_MS) {
                    settled = true
                    throw IOException(later(wait))
                }
                waits++
                rest(wait.coerceAtLeast(1_000L)) { left -> say("对方说问得太勤，$left 秒后接着下") }
                say(null)
            }
            e.code >= 500 -> again(plain)
            else -> {
                settled = e.code in setOf(401, 403, 404, 410)
                throw plain
            }
        }
    }

    /** 暂时的毛病，歇一会儿再来。整个文件一共只有 [RETRIES] 次，中间下得再多也不重新算。 */
    private fun again(e: Exception) {
        if (tries == RETRIES) throw if (e is IOException) dropped(e) else e
        rest(FIRST_WAIT_MS shl tries++)
    }

    private fun rest(ms: Long, tell: (Long) -> Unit = {}) {
        val until = clock.now() + ms
        var said = -1L
        while (true) {
            still()
            val left = until - clock.now()
            if (left <= 0L) return
            val seconds = (left + 999L) / 1_000L
            if (seconds != said) tell(seconds)
            said = seconds
            clock.sleep(minOf(left, 200L))
        }
    }

    private fun rough(e: Exception): Boolean = e is SocketTimeoutException || e is SocketException

    /** 不久前刚断过一回。 */
    private fun soonAgain(): Boolean {
        val now = clock.now()
        val before = roughAt
        roughAt = now
        return before != null && now - before <= ROUGH_MS
    }

    private fun slowDown() {
        lanes = 1
        say(ONE_BY_ONE)
    }

    private fun noSpace(e: Exception): Boolean = generateSequence<Throwable>(e) { it.cause }.any { "ENOSPC" in it.message.orEmpty() || "No space left" in it.message.orEmpty() }

    /** 手机存满了是另一回事，照实说；没有记号的半截下次接不上，也不能说留着。 */
    private fun dropped(e: IOException): IOException = if (ledger.etag != null && ledger.done > 0L && !noSpace(e)) IOException(DROPPED, e) else e

    // ---- 三种要法 ----

    /** 只要第一个字节，看能不能分段。能，返回文件的记号，账本也对好了；不能返回 null。 */
    private fun probe(open: (PartAsk) -> PartReply): String? {
        var found: PartReply? = null
        Crew().use { crew ->
            crew.send(null) { lane -> ask(open, PartAsk(0L, 0L, null, lane.cord)).use { reply -> if (splits(reply)) found = reply } }
            while (crew.size > 0) turn(crew)
        }
        val reply = found ?: return null
        val tag = PartLedger.strong(reply.etag)
        if (ledger.etag != tag || ledger.place != reply.place) {
            startOver()
            ledger = blank(tag, reply.place, PartLedger.plan(size))
        }
        return tag
    }

    /** 只要 1 个字节的那次，对方答得够不够规矩：给的正好是它，说清了一共多长，记号靠得住。 */
    private fun splits(reply: PartReply): Boolean {
        if (reply.code == 200 || reply.code == 416) return false
        if (reply.code != 206) throw Refused(reply.code, reply.retryAfter)
        val said = SharedDownloader.parseContentRange(reply.range) ?: return false
        if (said.start != 0L || said.endInclusive != 0L) return false
        check(said.total == size) { CHANGED }
        if (!plain(reply) || PartLedger.strong(reply.etag) == null || reply.length >= 0L && reply.length != 1L) return false
        return reply.body().use { it.read() >= 0 && it.read() < 0 }
    }

    /** 一条连接从头整个要。对方答得不像样时，手里原来的半截不动。 */
    private fun whole(open: (PartAsk) -> PartReply) = onFile { file ->
        Crew().use { crew ->
            crew.send(null) { lane ->
                ask(open, PartAsk(0L, size - 1L, null, lane.cord, whole = true)).use { reply ->
                    val all = reply.code == 200 || SharedDownloader.acceptsRangeResponse(reply.code, reply.range, 0L, size - 1L, size)
                    if (!all) throw if (reply.code == 206 || reply.code == 416) IllegalStateException(WRONG_ANSWER) else Refused(reply.code, reply.retryAfter)
                    // 上网要先登录的地方，会拿一张网页冒充文件。
                    check((reply.length < 0L || reply.length == size) && plain(reply)) { WRONG_SIZE }
                    meta.delete()
                    looked = false
                    val span = PartSpan(0L, size - 1L)
                    ledger = blank(PartLedger.strong(reply.etag), reply.place, listOf(span))
                    pour(lane, reply, span, file, crew) { Spoiled(IllegalStateException(WRONG_SIZE)) }
                    // 没说多长又好好地结束了：那就是另一个文件，别一遍遍要。
                    if (!span.full && !lane.stopped) throw if (reply.length < 0L) Spoiled(IllegalStateException(WRONG_SIZE)) else IOException("Connection ended at ${span.next}")
                }
            }
            while (crew.size > 0) turn(crew, file)
        }
    }

    /** 按账本把缺的几段补齐。开头那一段先走，看过不是用不了的文件，别的才开始。 */
    private fun pieces(open: (PartAsk) -> PartReply) = onFile { file ->
        val book = ledger
        val waiting = ArrayDeque(book.spans.filterNot { it.full })
        looked = false
        look(file, book.spans.first().next)
        Crew().use { crew ->
            while (true) {
                while (waiting.isNotEmpty() && crew.size < (if (looked) lanes else 1)) crew.send(waiting.removeFirst()) { lane -> piece(open, lane, file, crew) }
                if (crew.size == 0) break
                val fallen = turn(crew, file) { lane, e ->
                    // 只断了一条，别的照走，这一段重新排队。
                    val alone = lanes > 1 && rough(e) && tries < RETRIES && !soonAgain()
                    if (!alone && lanes > 1 && rough(e)) slowDown()
                    alone
                }
                if (fallen != null) {
                    tries++
                    fallen.span?.let(waiting::addFirst)
                }
            }
        }
    }

    private fun piece(open: (PartAsk) -> PartReply, lane: Lane, file: FileChannel, crew: Crew) {
        val span = checkNotNull(lane.span)
        val from = span.next
        open(PartAsk(from, span.end, ledger.etag, lane.cord)).use { reply ->
            if (reply.code !in setOf(200, 206, 416)) throw Refused(reply.code, reply.retryAfter)
            val fits = SharedDownloader.acceptsRangeResponse(reply.code, reply.range, from, span.end, size) &&
                PartLedger.strong(reply.etag) == ledger.etag && plain(reply) && (reply.length < 0L || reply.length == span.end - from + 1L)
            if (!fits) throw Misfit()
            pour(lane, reply, span, file, crew) { Misfit() }
            if (!span.full && !lane.stopped) throw IOException("Connection ended at ${span.next}")
        }
    }

    private fun plain(reply: PartReply): Boolean = reply.encoding.isNullOrBlank() || reply.encoding.trim().equals("identity", ignoreCase = true)

    private fun ask(open: (PartAsk) -> PartReply, what: PartAsk): PartReply = try {
        open(what)
    } catch (e: IOException) {
        throw Unreached(e)
    }

    /** 收下来写到各自的位置。几条连接写的地方互不重叠，也不共用一个指针。 */
    private fun pour(lane: Lane, reply: PartReply, span: PartSpan, file: FileChannel, crew: Crew, tooMuch: () -> Exception) = reply.body().use { input ->
        val buffer = ByteArray(BUFFER)
        while (!lane.stopped) {
            val count = input.read(buffer)
            if (count < 0) break
            if (span.next + count > span.end + 1L) throw tooMuch()
            val bytes = ByteBuffer.wrap(buffer, 0, count)
            var at = span.next
            while (bytes.hasRemaining()) at += file.write(bytes, at)
            if (span.start == 0L && !looked && look(file, at)) crew.nudge()
            span.next = at
        }
    }

    private fun look(file: FileChannel, arrived: Long): Boolean {
        if (looked || arrived < PthHead.BYTES) return false
        val head = ByteBuffer.allocate(PthHead.BYTES)
        while (head.hasRemaining()) if (file.read(head, head.position().toLong()) < 0) return false
        try {
            inspect(head.array())
        } catch (e: Exception) {
            throw Spoiled(e)
        }
        looked = true
        return true
    }

    // ---- 几条连接一起走 ----

    private class Lane(val span: PartSpan?) {
        val cord = PartCord()
        private val begun = AtomicBoolean()

        @Volatile var stopped = false
            private set

        fun begin(): Boolean = begun.compareAndSet(false, true)

        /** 断开。返回 true 是它还没轮到跑，不用等它。 */
        fun stop(): Boolean {
            stopped = true
            cord.pull()
            return begin()
        }
    }

    private class News(val lane: Lane?, val trouble: Exception?)

    /** 正在走的几条连接。[close] 会把它们全断开，并且等到一条都不剩：在那以后，谁也不会再写文件。 */
    private class Crew : Closeable {
        private val news = LinkedBlockingQueue<News>()
        private val running = ArrayList<Lane>()
        val size: Int get() = running.size

        fun send(span: PartSpan?, work: (Lane) -> Unit) {
            val lane = Lane(span)
            running += lane
            crewmen.execute {
                if (!lane.begin()) return@execute
                val trouble = try {
                    work(lane)
                    null
                } catch (e: Exception) {
                    e
                } catch (t: Throwable) {
                    IllegalStateException(t)
                }
                news.put(News(lane, trouble))
            }
        }

        /** 叫醒等消息的那一边。 */
        fun nudge() = news.put(News(null, null))

        /** 等一小会儿，看有没有哪条停下来。 */
        fun listen(): News? = news.poll(TICK_MS, TimeUnit.MILLISECONDS)?.also { heard -> heard.lane?.let { running.remove(it) } }

        override fun close() {
            for (lane in running.toList()) if (lane.stop()) running.remove(lane)
            while (running.isNotEmpty()) news.take().lane?.let { running.remove(it) }
        }
    }

    /** 走一小步：听听消息，该记账就记账，报一次进度。哪条出了事就抛出来；[spare] 说不要紧的，返回那一条。 */
    private fun turn(crew: Crew, file: FileChannel? = null, spare: (Lane, Exception) -> Boolean = { _, _ -> false }): Lane? {
        still()
        val heard = crew.listen()
        val lane = heard?.lane
        val trouble = heard?.trouble
        val spared = lane != null && trouble != null && spare(lane, trouble)
        if (trouble != null && !spared) throw trouble
        if (file != null) {
            save(file, everything = false)
            report()
        }
        return lane.takeIf { spared }
    }

    private fun still() = try {
        checkActive()
    } catch (e: Exception) {
        throw Stopped(e)
    }

    private fun report() {
        val sofar = minOf(ledger.done, (size * 99L + 99L) / 100L, size - 1L)
        if (sofar == shown) return
        shown = sofar
        // 对方在这里也会查有没有取消。
        try {
            onProgress(sofar, size)
        } catch (e: Exception) {
            throw Stopped(e)
        }
    }

    // ---- 存着的半截 ----

    /** 停下来之前，不管为什么停，都把收到的记下来。 */
    private fun onFile(work: (FileChannel) -> Unit) = FileChannel.open(part.toPath(), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE).use { file ->
        try {
            work(file)
        } finally {
            runCatching { save(file, everything = true) }
        }
    }

    /** 先把内容存稳，再改账本：账上写着有的，手机里一定有。 */
    private fun save(file: FileChannel, everything: Boolean) {
        val book = ledger
        if (book.etag == null) return
        val nexts = book.spans.map { it.next }
        val before = saved?.takeIf { it.first === book }?.second ?: book.spans.map { it.start }
        val due = book.spans.indices.any { nexts[it] - before[it] >= if (everything || book.spans[it].full) 1L else STEP }
        if (!due) return
        file.force(false)
        val fresh = File(folder, "$name.tmp")
        FileOutputStream(fresh).use { out ->
            out.write(book.write(nexts).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        Files.move(fresh.toPath(), meta.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        saved = book to nexts
    }

    /** 把上次留下的认回来。 */
    private fun recall() {
        saved = null
        looked = false
        shown = -1L
        // 以前的版本把半截直接放在外面一层，没有记号，接不上；已经下满的还能用。
        val old = File(folder.parentFile, "$name.part")
        if (old.isFile && (part.exists() || old.length() != size || !old.renameTo(part)) && old.delete() && !part.exists()) say(RESTART)
        val kept = meta.takeIf { it.length() in 1L..PartLedger.MAX_BYTES }?.let { PartLedger.read(it.readText(), name, size, part.length()) }
        if (kept != null) {
            ledger = kept
            saved = kept to kept.spans.map { it.next }
            return
        }
        meta.delete()
        if (part.length() == size && digest(part) == name) {
            ledger = blank(spans = listOf(PartSpan(0L, size - 1L, next = size)))
            return
        }
        part.delete()
        ledger = blank()
    }

    /** 手里的不算数了，从头来。 */
    private fun startOver() {
        if (ledger.done > 0L) say(RESTART)
        meta.delete()
        looked = false
        ledger = blank()
    }

    private fun throwAway() {
        part.delete()
        meta.delete()
        File(folder, "$name.tmp").delete()
    }

    /** 别的没下完的只留最近几个；空间不够时先让给这一个。半截和它的账本一起留、一起走。 */
    private fun makeRoom() {
        val others = folder.listFiles { file -> file.isFile }.orEmpty().groupBy { it.name.substringBefore('.') }
            .filterKeys { it !in busy }.values.sortedByDescending { files -> files.maxOf { it.lastModified() } }
        val old = System.currentTimeMillis() - KEEP_MS
        others.filterIndexed { i, files -> i >= KEEP || files.maxOf { it.lastModified() } < old }.flatten().forEach { it.delete() }
        folder.parentFile?.listFiles { file -> file.isFile && file.name.endsWith(".part") && file.lastModified() < old }.orEmpty().forEach { it.delete() }
        if (short()) others.flatten().forEach { it.delete() }
        if (short()) {
            settled = true
            error(PthImportErrors.ERR_NO_DISK)
        }
    }

    /** 0 是系统没说还剩多少。 */
    private fun short(): Boolean = folder.usableSpace in 1L..(size - ledger.done)

    // ---- 核对、交出去 ----

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                still()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun commit(dest: File) {
        if (part.length() != size || digest(part) != name) throw Spoiled(IllegalStateException("模型下载 SHA-256 校验失败"))
        dest.absoluteFile.parentFile?.mkdirs()
        // 从这里往后不再接受取消。
        still()
        try {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            copyAcross(dest)
        }
        dest.absoluteFile.parentFile?.let { runCatching { FileChannel.open(it.toPath(), StandardOpenOption.READ).use { folder -> folder.force(true) } } }
    }

    /** 不在同一块存储上：先抄到目标旁边，把抄好的那份再核对一遍，才换上去。 */
    private fun copyAcross(dest: File) {
        val folder = checkNotNull(dest.absoluteFile.parentFile) { "没能创建临时文件夹" }
        check(folder.usableSpace !in 1L..size) { PthImportErrors.ERR_NO_DISK }
        val copy = File.createTempFile("whale-", ".tmp", folder)
        try {
            part.inputStream().use { input -> FileOutputStream(copy).use { out -> input.copyTo(out, BUFFER); out.fd.sync() } }
            check(digest(copy) == name) { "模型下载 SHA-256 校验失败" }
            Files.move(copy.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            copy.delete()
        }
    }

    private fun finish() {
        throwAway()
        onProgress(size, size)
    }

    /** 外面叫停了。[reason] 是外面自己的说法，原样还给它。 */
    private class Stopped(val reason: Exception) : Exception(reason)

    /** 文件内容不对，留着也没用。[reason] 是给外面的原因。 */
    private class Spoiled(val reason: Exception) : Exception(reason)

    /** 给的不是要的那一段。 */
    private class Misfit : Exception()

    /** 一句回答都没等到。 */
    private class Unreached(val reason: IOException) : IOException(reason)
    private class Refused(val code: Int, val retryAfter: String?) : Exception("HTTP $code")

    companion object {
        /** 除了正在下的，还留几个没下完的，留几天。 */
        const val KEEP = 2
        const val KEEP_MS = 3L * 24 * 60 * 60 * 1000

        /** 一段里每多收这么多，记一次账。 */
        const val STEP = 1024L * 1024
        const val RETRIES = 3
        const val FIRST_WAIT_MS = 2_000L

        /** 对方让等得比这还久，就先停下，让用户自己决定什么时候再来。 */
        const val LONGEST_WAIT_MS = 60_000L

        /** 这么短的时间里断了两回，就不再几段一起下。 */
        const val ROUGH_MS = 10_000L

        const val DROPPED = "下载断了，已经下好的还留着，再点一次接着下"
        const val WRONG_SIZE = "收到的文件大小不对，没有用它，请稍后再试"
        const val WRONG_ANSWER = "对方给的内容对不上，没有用它，请稍后再试"
        const val CHANGED = "作者换过这个文件，请退回去重新打开这个仓库再下载"
        const val RESTART = "没下完的那一半接不上了，从头下载"
        const val ONE_BY_ONE = "连接不稳定，改成一段一段慢慢下"
        private const val BUFFER = 64 * 1024
        private const val TICK_MS = 100L

        fun later(waitMs: Long): String = "对方说问得太勤，要等 ${(waitMs + 59_999L) / 60_000L} 分钟，到时再点一次"

        /** 正在下的：内容的 SHA-256，和要放到哪里。 */
        private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** 整个应用下载社区文件一共只有这几个线程，也就最多同时开这么多条连接。 */
        private val crewmen = ThreadPoolExecutor(PartLedger.LANES, PartLedger.LANES, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
            Thread(work, "whale-part").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
}
