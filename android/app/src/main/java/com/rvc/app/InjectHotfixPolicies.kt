package com.rvc.app

/** Distinguishes a complete successful read with zero active targets from an inaccessible read. */
object InjectRecordReadPolicy {
    sealed class Result {
        data class Success(val lines: List<String>) : Result()
        data object Unavailable : Result()
    }

    fun actionForUnavailable(open: Boolean): InjectArbiter.Action =
        InjectArbiter.Action.Keep(if (open) "录音活动读取失败，本轮保持现状" else "录音活动读取失败，本轮不变")
}

object SelfTestTonePlan {
    const val TONE_MS = 200
    const val PAUSE_MS = 180L
    fun shouldFeed(channelOpen: Boolean, probeRunning: Boolean, cancelled: Boolean): Boolean =
        channelOpen && probeRunning && !cancelled
}

/** Pure mode policy used by VirtualMicEngine and verified without Android or Process. */
object InjectModeCleanupPolicy {
    fun needsRootTeardown(oldMode: com.rvc.app.inject.InjectMode): Boolean =
        oldMode == com.rvc.app.inject.InjectMode.ROOT
}

data class InjectModeSwitchState(val busy: Boolean, val accepted: Boolean)
object InjectModeSwitchPolicy {
    fun begin(isBusy: Boolean): InjectModeSwitchState =
        if (isBusy) InjectModeSwitchState(busy = true, accepted = false)
        else InjectModeSwitchState(busy = true, accepted = true)
}

/**
 * 从 `dumpsys audio` 里读录音记录：只截这一段（整份有一千多行），再把每一行录音事件拿出来。Shizuku 和 Root 都走这里。
 * A command-stream read failure is a Keep, never an empty successful snapshot.
 */
object InjectRecordCommandPolicy {
    private const val EXIT_MARKER = "__WVC_RC__="

    /**
     * 这一段的标题。Android 12–16 是第一种；Android 17 把整份输出改成了 Markdown 标题（T-200，小米 15 Pro 实机）：
     * 先是 `## RecordActivityMonitor`，隔两行才是 `### Recording Activity`。
     */
    private val HEADINGS = listOf("Events log: recording activity", "### Recording Activity", "## RecordActivityMonitor")

    /** 后面隔几段的标题，两代都有这个词。读到它才说明没有被半路截断。 */
    private const val END = "AudioDeviceBroker"

    /** 截出这一段。这种写法在小米 15 Pro 自带的 toybox sed 上试过。 */
    internal val CUT = "sed -n -E '/(${HEADINGS.joinToString("|")})/,/$END/p'"

    val COMMAND = "timeout 3 dumpsys audio 2>/dev/null | $CUT"

    /** Shizuku 只还回文字，不给退出码：让命令自己报在最后一行。 */
    val COMMAND_TELLING_STATUS = "$COMMAND; echo $EXIT_MARKER$?"

    /** 读 [COMMAND_TELLING_STATUS] 还回来的东西。 */
    fun parse(output: String): InjectRecordReadPolicy.Result {
        if (output.startsWith("ERR ")) return InjectRecordReadPolicy.Result.Unavailable
        val marker = Regex("(?m)^__WVC_RC__=(-?\\d+)\\s*$").find(output)?.groupValues?.get(1)?.toIntOrNull()
            ?: return InjectRecordReadPolicy.Result.Unavailable
        return parse(marker, output.substringBeforeLast(EXIT_MARKER))
    }

    /** 读 [COMMAND] 还回来的东西，[status] 是它的退出码。认不出标题、没读到结尾，都是没读成，不是「没有应用在录音」。 */
    fun parse(status: Int, text: String): InjectRecordReadPolicy.Result {
        if (status != 0 || HEADINGS.none { it in text } || END !in text) return InjectRecordReadPolicy.Result.Unavailable
        return InjectRecordReadPolicy.Result.Success(text.lines().filter { it.contains(" rec ") })
    }
}
