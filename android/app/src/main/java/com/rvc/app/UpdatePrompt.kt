/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.SharedPreferences
import com.rvc.app.update.Updater
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 自己查更新要记住的两样。 */
internal interface UpdateMemory {
    /** 上一次自己去查是什么时候；0 是还没查过。 */
    var checkedAtMs: Long

    /** 用户跳过的那一版。 */
    var skipped: String?
}

internal class PrefsUpdateMemory(private val prefs: SharedPreferences) : UpdateMemory {
    override var checkedAtMs: Long
        get() = prefs.getLong("update_auto_checked_at", 0L)
        set(value) = prefs.edit().putLong("update_auto_checked_at", value).apply()
    override var skipped: String?
        get() = prefs.getString("update_skip_version", null)
        set(value) = prefs.edit().putString("update_skip_version", value).apply()
}

/**
 * 启动后悄悄查一次更新，有新版本才拿给人看（纯逻辑，联网、下载、安装都由外面给）。
 *
 * - 装好后头一次打开不查，那一次只管带人听自己的变声。
 * - 24 小时最多查一次，没查成也算一次；没网、对方没答上来都不出声。
 * - 只认更高的 versionCode；跳过的那一版不再提，再往上的版本照样提。
 */
internal class UpdatePrompt(
    private val memory: UpdateMemory,
    private val currentCode: Long,
    private val check: suspend () -> Updater.Result,
    private val fetch: suspend (Updater.Info, onPercent: (Int) -> Unit) -> File,
    private val install: (File) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    sealed interface Step {
        data object Offered : Step
        data class Downloading(val percent: Int) : Step

        /** 下好了，也核对过了。[allowed] 为 false 是系统还没允许鲸变安装应用。 */
        data class Ready(val allowed: Boolean) : Step
        data class Failed(val why: String) : Step
    }

    private val _offer = MutableStateFlow<Updater.Info?>(null)
    private val _step = MutableStateFlow<Step>(Step.Offered)

    /** 该拿给人看的新版本；null 是没有，或者收起来了。 */
    val offer: StateFlow<Updater.Info?> = _offer.asStateFlow()
    val step: StateFlow<Step> = _step.asStateFlow()
    private var ready: File? = null

    suspend fun look(firstOpen: Boolean) {
        val at = now()
        if (firstOpen || !due(memory.checkedAtMs, at) || _step.value is Step.Downloading) return
        memory.checkedAtMs = at
        val found = try {
            check()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        val info = (found as? Updater.Result.Newer)?.info ?: return
        if (info.versionCode <= currentCode || info.version == memory.skipped) return
        ready = null
        _step.value = Step.Offered
        _offer.value = info
    }

    /** 「更新」和「安装」：没下过的先下载，下好了就交给系统安装。 */
    suspend fun update() {
        val info = _offer.value ?: return
        if (_step.value is Step.Downloading) return
        var file = ready?.takeIf { it.isFile }
        if (file == null) {
            _step.value = Step.Downloading(0)
            file = try {
                fetch(info) { _step.value = Step.Downloading(it) }
            } catch (cancel: CancellationException) {
                _step.value = Step.Offered
                throw cancel
            } catch (e: Exception) {
                _step.value = Step.Failed(PlainWords.why(e))
                _offer.value = info
                return
            }
            ready = file
            // 下载途中收起来了：不突然跳出安装界面，把抽屉请回来，由人来点「安装」。
            if (_offer.value == null) {
                _step.value = Step.Ready(allowed = true)
                _offer.value = info
                return
            }
        }
        _step.value = Step.Ready(allowed = install(file))
    }

    fun skip() {
        memory.skipped = _offer.value?.version ?: return
        _offer.value = null
    }

    /** 收起来。正在下载的接着下。 */
    fun close() {
        _offer.value = null
    }

    companion object {
        const val INTERVAL_MS = 24L * 60 * 60 * 1000

        /** 上次的时间比现在还晚，是手机时间被往回调过，不能因此再也不查。 */
        fun due(checkedAtMs: Long, nowMs: Long): Boolean = checkedAtMs > nowMs || nowMs - checkedAtMs >= INTERVAL_MS
    }
}

/** 发布说明是给网页写的 Markdown：抽屉里只留标题和前几条，去掉记号（纯 JVM）。 */
internal object UpdateNotes {
    data class Line(val text: String, val heading: Boolean)

    /** [left] 是还有几条没列出来。 */
    data class Brief(val lines: List<Line>, val left: Int)

    const val MAX_POINTS = 8
    private val heading = Regex("^#{1,6}\\s+")
    private val bullet = Regex("^(?:[-*+]|\\d+[.)、])\\s+")
    private val rule = Regex("^[-*_=]{3,}$")
    private val link = Regex("!?\\[([^\\[\\]]*)]\\([^()]*\\)")

    fun brief(notes: String): Brief {
        val lines = ArrayList<Line>()
        var title: Line? = null
        var points = 0
        for (raw in notes.lines()) {
            val line = raw.trim()
            // 引用块里是版本号、提交范围这些，抽屉上面已经写了版本。
            if (line.isEmpty() || line.startsWith(">") || rule.matches(line)) continue
            if (heading.containsMatchIn(line)) {
                title = Line(plain(line.replace(heading, "")), heading = true)
                continue
            }
            val text = plain(line.replace(bullet, ""))
            if (text.isEmpty() || ++points > MAX_POINTS) continue
            // 一条都没有的小标题不单独摆着。
            title?.let { lines += it }
            title = null
            lines += Line(text, heading = false)
        }
        return Brief(lines, (points - MAX_POINTS).coerceAtLeast(0))
    }

    private fun plain(text: String): String = text.replace(link, "$1").replace(Regex("\\*\\*|__|`"), "").trim()
}

/** 新版本抽屉里会变的字（纯 JVM）。 */
internal object UpdateCopy {
    fun status(step: UpdatePrompt.Step, sizeBytes: Long): String = when (step) {
        UpdatePrompt.Step.Offered -> "安装包 ${"%.1f".format(sizeBytes / 1048576.0)} MB。下好会先核对，不是鲸变官方的不装。"
        is UpdatePrompt.Step.Downloading -> "正在下载 ${step.percent}%，收起来也会接着下。"
        is UpdatePrompt.Step.Ready ->
            if (step.allowed) "已经下好，核对过了。没看到安装界面就再点一次「安装」。" else "请先允许鲸变「安装未知应用」，回来再点「安装」。"
        is UpdatePrompt.Step.Failed -> "没下成：${step.why}"
    }

    fun action(step: UpdatePrompt.Step): String = when (step) {
        is UpdatePrompt.Step.Downloading -> "下载中"
        is UpdatePrompt.Step.Ready -> "安装"
        else -> "更新"
    }
}
