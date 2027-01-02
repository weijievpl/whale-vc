/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VoicePro
import com.rvc.app.rack.RackCodec
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 给某个音色存下的一套调音。[code] 是 WV1. 开头的配方码，[extra] 是它写不下的那几样，见 [com.rvc.app.audio.TuningExtra]。 */
internal data class BookShot(val name: String, val roleId: String, val roleName: String, val code: String, val at: Long, val extra: String? = null)

/** 个人档案里真正存着的：几句备注、默认用哪段试音录音、存下的调音。音高统计和各音色现在的样子用到时现看，不在这里另存一份。 */
internal data class BookPage(
    val note: String? = null, val microphone: String? = null, val environment: String? = null, val clipId: String? = null, val shots: List<BookShot> = emptyList(),
)

internal data class PastTuning(val roleId: String, val roleName: String, val tuning: Tuning)

/** AI 某一次动手之前的样子。[page] = null 是没动过档案；[live] 是边听边调的那种，接连几下算一次，只管一个音色。 */
internal data class BookPast(val at: Long, val say: String, val epoch: String, val live: Boolean, val page: BookPage?, val tunings: List<PastTuning>)

/**
 * 个人档案，和 AI 每次动手之前的样子（纯 JVM）。两样写在同一个文件里，一次换上：要么新档案和它的退路都在，要么都还是原来的。
 * 里面没有声纹、钥匙、配对码，也没有文件路径。
 */
internal class McpBook(private val file: () -> File, private val clock: () -> Long = System::currentTimeMillis) {
    private var loaded = false

    /** 有改动还没写进文件。 */
    private var owed = false
    private var now = BookPage()

    /** 旧的在前。 */
    private val pasts = ArrayList<BookPast>()

    /** AI 上次把每个音色调成了什么样。和现在不一样，就是用户自己又动过。 */
    private val left = HashMap<String, Tuning>()
    private var touchedAt = LONG_AGO
    private val seen = MutableStateFlow<BookPast?>(null)

    /** 能退回的最近一次，给界面看；读过一次档案以后才有。 */
    val last: StateFlow<BookPast?> = seen.asStateFlow()

    private val lock = ReentrantLock()

    /** 一次改动从留退路到做完，中间插不进别的改动。里面会等主线程，所以主线程自己从不叫它。 */
    fun <T> alone(work: () -> T): T = lock.withLock(work)

    fun page(): BookPage = alone {
        load()
        now
    }

    /** 还能往回退几次。 */
    fun depth(): Int = alone {
        load()
        pasts.size
    }

    /** 换成 [next]，原来的和 [tunings] 一起留作退路。存不下就整个不换。 */
    fun turn(say: String, epoch: String, next: BookPage, tunings: List<PastTuning> = emptyList()): BookPast = alone {
        load()
        val past = BookPast(clock(), say, epoch, live = false, now, tunings)
        val was = pasts.toList()
        push(past)
        now = next
        if (!save()) {
            now = checkNotNull(past.page)
            pasts.clear()
            pasts += was
            throw McpNo(McpNo.BROKE, "没能存下来，档案还是原来的。看看手机还有没有空间")
        }
        tell()
        past
    }

    /** 刚才那次没做成：当没发生过。 */
    fun undo(past: BookPast) = alone {
        if (pasts.remove(past)) {
            past.page?.let { now = it }
            save()
            tell()
        }
    }

    /**
     * 要动 [before] 这个音色的调音了。边听边调往往一连十几下，只记头一下之前的样子：同一次连接、同一个音色、隔得不久、
     * 中间用户自己没动过，就还算同一次。换了音色另记一次，退的时候各退各的。返回新记的那一笔，不用记就是 null。
     */
    fun touch(say: String, epoch: String, before: PastTuning): BookPast? = alone {
        load()
        val top = pasts.lastOrNull()
        val own = left[before.roleId].let { it == null || it == before.tuning }
        val same = top != null && top.live && top.epoch == epoch && clock() - touchedAt <= ROUND_MS && top.tunings.singleOrNull()?.roleId == before.roleId
        touchedAt = clock()
        if (same && own) return@alone null
        push(BookPast(clock(), say, epoch, live = true, page = null, listOf(before)))
        // 存不下也照样让他调：这次开着应用时还退得回去。
        save()
        tell()
        pasts.last()
    }

    /** 调完了，现在是 [after]，说不准就是 null。[past] 那一笔其实什么都没变的话就划掉。 */
    fun settle(roleId: String, after: Tuning?, past: BookPast?) = alone {
        if (after != null) left[roleId] = after else {
            // 说不准成了什么样，也就看不出用户后来动没动过：下一下另记。
            left.remove(roleId)
            touchedAt = LONG_AGO
        }
        if (past != null && past.tunings.lastOrNull { it.roleId == roleId }?.tuning == after && pasts.remove(past)) {
            // 露出来的是更早的那一次，中间可能隔着用户自己改的：下一下也另记，不并进去。
            touchedAt = LONG_AGO
            save()
            tell()
        }
    }

    /** 做完才知道哪几个音色真的换上了：没换上的不算在 [past] 这一笔里。一样都没变，这一笔就不留。 */
    fun amend(past: BookPast, tunings: List<PastTuning>) = alone {
        val at = pasts.indexOf(past)
        if (at >= 0 && tunings != past.tunings) {
            if (tunings.isEmpty() && past.page == now) pasts.removeAt(at) else pasts[at] = past.copy(tunings = tunings)
            save()
            tell()
        }
    }

    /**
     * 退回最近一次动手之前。[only] 是用户点头时看到的那一笔，已经不是最近的就不退。
     * [restore] 先把手机上的调音换回去，返回这会儿换不回去的；它抛了就什么都不动。
     * 换不回去的留着以后再退；换回去了的从这一笔里拿掉，免得再退时盖掉用户后来改的。
     */
    fun back(only: BookPast? = null, restore: (BookPast) -> List<PastTuning>): BookPast = alone {
        load()
        val past = pasts.lastOrNull() ?: throw McpNo(McpNo.MISSING, "没有能回滚的改动")
        if (only != null && only != past) throw McpNo(McpNo.BUSY, "刚才又有新的改动，看清楚是哪一次再退")
        val stuck = restore(past)
        if (stuck.isEmpty()) undo(past) else {
            past.page?.let { now = it }
            pasts[pasts.lastIndex] = past.copy(live = false, page = null, tunings = stuck)
            save()
            tell()
        }
        past.tunings.forEach { left.remove(it.roleId) }
        // 退过之后再调，是新的一次，不并进更早的那一次里。
        touchedAt = LONG_AGO
        past
    }

    private fun push(past: BookPast) {
        pasts += past
        while (pasts.size > DEEPEST) pasts.removeAt(0)
    }

    private fun tell() {
        seen.value = pasts.lastOrNull()
    }

    // ---- 存

    private fun load() {
        if (loaded) {
            // 上次没写进去的，这次补上。
            if (owed) save()
            return
        }
        val text = try {
            file().takeIf { it.exists() }?.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            // 在，可是这会儿读不出来：不能当它是空的，不然下一次存就把它盖掉了。
            throw McpNo(McpNo.BROKE, "个人档案这会儿读不出来，没有动它，过一会儿再试")
        }
        loaded = true
        // 读得出来但看不懂，就当没有：里面只有备注和退路，手机上的调音一样没少。
        if (text != null) runCatching {
            val root = McpJson.read(text) as Map<*, *>
            check(root["v"] == 1L)
            val page = page(root["page"] as Map<*, *>)
            val old = (root["pasts"] as List<*>).map { past(it as Map<*, *>) }
            now = page
            pasts += old
        }
        tell()
    }

    private fun save(): Boolean {
        val to = file()
        val part = File(to.parentFile, "${to.name}.part")
        return try {
            part.parentFile?.mkdirs()
            FileOutputStream(part).use { out ->
                out.write(McpJson.write(linkedMapOf("v" to 1, "page" to face(now), "pasts" to pasts.map { face(it) })).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(part.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            owed = false
            true
        } catch (_: IOException) {
            part.delete()
            owed = true
            false
        }
    }

    private fun face(it: BookPage): Map<String, Any?> = linkedMapOf(
        "note" to it.note, "microphone" to it.microphone, "environment" to it.environment, "clipId" to it.clipId,
        "shots" to it.shots.map { shot -> linkedMapOf("name" to shot.name, "roleId" to shot.roleId, "roleName" to shot.roleName, "code" to shot.code, "extra" to shot.extra, "at" to shot.at) },
    )

    private fun page(from: Map<*, *>) = BookPage(
        from["note"] as String?, from["microphone"] as String?, from["environment"] as String?, from["clipId"] as String?,
        (from["shots"] as List<*>).map { each ->
            val shot = each as Map<*, *>
            BookShot(shot["name"] as String, shot["roleId"] as String, shot["roleName"] as String, shot["code"] as String, shot["at"] as Long, shot["extra"] as String?)
        },
    )

    private fun face(it: BookPast): Map<String, Any?> = linkedMapOf(
        "at" to it.at, "say" to it.say, "epoch" to it.epoch, "live" to it.live, "page" to it.page?.let { page -> face(page) },
        "tunings" to it.tunings.map { past -> linkedMapOf("roleId" to past.roleId, "roleName" to past.roleName, "tuning" to face(past.tuning)) },
    )

    private fun past(from: Map<*, *>) = BookPast(
        from["at"] as Long, from["say"] as String, from["epoch"] as String, from["live"] as Boolean, (from["page"] as Map<*, *>?)?.let { page(it) },
        (from["tunings"] as List<*>).map { each ->
            val past = each as Map<*, *>
            PastTuning(past["roleId"] as String, past["roleName"] as String, tuning(past["tuning"] as Map<*, *>))
        },
    )

    private fun face(t: Tuning): Map<String, Any?> = linkedMapOf(
        "pitch" to t.pitch, "index" to t.index, "protect" to t.protect, "rms" to t.rms, "formant" to t.formant, "exact" to t.formantExact,
        "vitality" to t.vitality, "rack" to RackCodec.encode(t.rack), "pro" to t.pro.takeIf { it != VoicePro.NONE }?.toJson()?.toString(),
    )

    private fun tuning(from: Map<*, *>): Tuning {
        fun number(name: String) = (from[name] as Number).toFloat()
        return Tuning(
            (from["pitch"] as Number?)?.toInt(), number("index"), number("protect"), number("rms"), number("formant"),
            checkNotNull(RackCodec.decode(from["rack"] as String)), formantExact = from["exact"] as Boolean, vitality = (from["vitality"] as Number?)?.toInt(),
            pro = (from["pro"] as String?)?.let { checkNotNull(VoicePro.decode(it)) } ?: VoicePro.NONE,
        )
    }

    private companion object {
        const val DEEPEST = 10
        const val ROUND_MS = 10 * 60_000L
        const val LONG_AGO = Long.MIN_VALUE / 2
    }
}
