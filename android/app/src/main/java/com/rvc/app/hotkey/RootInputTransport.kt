/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey


/** Pure parser for proc input-device stanzas; only event nodes advertising volume keys qualify. */
object RootInputDeviceDiscovery {
    data class Candidate(val eventPath: String, val name: String, val evidence: Set<Int>)

    fun parse(text: String): List<Candidate> {
        val result = ArrayList<Candidate>()
        var stanza = StringBuilder()
        fun flush() {
            if (stanza.isEmpty()) return
            val body = stanza.toString()
            val handlers = Regex("(?m)^H:.*\\bHandlers=.*$").find(body)?.value.orEmpty()
            val path = Regex("\\bevent(\\d+)\\b").find(handlers)?.groupValues?.getOrNull(1)?.let { "/dev/input/event$it" }
            if (path != null) {
                val keys = Regex("(?m)^B: KEY=([0-9a-fA-F\\s]+)$").findAll(body).map { it.groupValues[1].trim() }.toList()
                val named = buildSet {
                    if (body.contains("KEY_VOLUMEUP")) add(RootInputEventParser.KEY_VOLUMEUP)
                    if (body.contains("KEY_VOLUMEDOWN")) add(RootInputEventParser.KEY_VOLUMEDOWN)
                }
                val evidence = named + keys.flatMap(::volumeCodesFromBitmap)
                if (evidence.isNotEmpty()) {
                    val name = Regex("(?m)^N: Name=\\\"([^\\\"]*)\\\"").find(body)?.groupValues?.getOrNull(1).orEmpty()
                    result += Candidate(path, name.take(128), evidence)
                }
            }
            stanza = StringBuilder()
        }
        for (line in text.lineSequence()) {
            if (line.startsWith("I: ") && stanza.isNotEmpty()) flush()
            stanza.append(line).append('\n')
        }
        flush()
        return result.distinctBy { it.eventPath }
    }

    /** /proc prints the kernel bitmap as high-to-low machine words, usually space-separated. */
    internal fun volumeCodesFromBitmap(hex: String): Set<Int> {
        val normalized = hex.trim().removePrefix("0x").lowercase()
        if (normalized.isEmpty() || normalized.any { it !in '0'..'9' && it !in 'a'..'f' && !it.isWhitespace() }) return emptySet()
        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val result = linkedSetOf<Int>()
        if (tokens.size == 1) {
            val raw = tokens.single().removePrefix("0x")
            val bitmap = runCatching { java.math.BigInteger(raw,16) }.getOrNull() ?: return emptySet()
            for (code in listOf(RootInputEventParser.KEY_VOLUMEDOWN, RootInputEventParser.KEY_VOLUMEUP)) {
                if (bitmap.testBit(code)) result += code
            }
            return result
        }
        for (wordBits in listOf(64,32)) {
            for (code in listOf(RootInputEventParser.KEY_VOLUMEDOWN, RootInputEventParser.KEY_VOLUMEUP)) {
                val wordFromLow = code / wordBits
                val token = tokens.getOrNull(tokens.lastIndex - wordFromLow) ?: continue
                val word = runCatching { java.math.BigInteger(token,16) }.getOrNull() ?: continue
                if (word.testBit(code % wordBits)) result += code
            }
        }
        return result
    }

    /** Prefer common Xiaomi physical-key handlers, retain deterministic numeric/node order. */
    fun prioritize(candidates: List<Candidate>, limit: Int = 4): List<Candidate> = candidates
        .distinctBy { it.eventPath }
        .sortedWith(compareBy<Candidate> { candidate ->
            val name = candidate.name.lowercase()
            when {
                "gpio-keys" in name || "gpio keys" in name -> 0
                "pmic_pon" in name || "pmic pon" in name -> 1
                "volume" in name || "key" in name -> 2
                else -> 3
            }
        }.thenBy { candidate -> candidate.eventPath.substringAfterLast("event").toIntOrNull() ?: Int.MAX_VALUE })
        .take(limit.coerceIn(0, 4))
}

object RootInputRootProbe {
    fun isUidZero(output: String, exitCode: Int): Boolean = exitCode == 0 && Regex("\\buid=0(?:\\(|\\b)").containsMatchIn(output)
    fun failureReason(exitCode: Int, output: String, candidates: List<RootInputDeviceDiscovery.Candidate>): String = when {
        !isUidZero(output, exitCode) -> "未检测到Root，请在KernelSU为当前包名授权"
        candidates.isEmpty() -> "Root已授权，但未发现音量键输入设备"
        else -> "已发现 ${candidates.size} 个音量键输入设备"
    }
}

/** Process-local mutual exclusion. The root path is opt-in; accessibility is the fallback master. */
object RootAccessibilityArbiter {
    @Volatile private var rootActive = false
    @Synchronized fun tryStartRoot(enabled: Boolean): Boolean {
        if (!enabled || rootActive) return false
        rootActive = true
        return true
    }
    @Synchronized fun rootStopped() { rootActive = false }
    fun isRootActive(): Boolean = rootActive
    fun accessibilityMayHandle(): Boolean = !rootActive
}

internal object RootProcessCleanup {
    fun destroyAndWait(process: Process, waitMillis: Long = 150L) {
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(waitMillis.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
}

/** Owns su cat process, event pump, monotonic anchor and long-press timer. Start/stop must be called off UI. */
class RootInputTransport(
    private val onCommand: (VolumeKeyStateMachine.Command) -> Unit,
    private val onState: (Boolean, String) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val machine = VolumeKeyStateMachine()
    @Volatile private var stopped = true
    private val processes = java.util.concurrent.CopyOnWriteArrayList<Process>()
    private val readerThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
    @Volatile private var timer: java.util.concurrent.ScheduledExecutorService? = null
    @Volatile private var longPressFuture: java.util.concurrent.ScheduledFuture<*>? = null

    fun start(enabled: Boolean): Boolean {
        synchronized(lock) {
            if (!stopped) return true
            if (!RootAccessibilityArbiter.tryStartRoot(enabled)) return false
            stopped = false
            onState(true, "正在通过su检测Root权限与音量键设备…")
            val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "whale-root-key-timer").apply { isDaemon = true } }
            timer = scheduler
            val worker = Thread({ discoverAndRead(scheduler) }, "whale-root-input-discovery").apply { isDaemon = true }
            readerThreads += worker
            worker.start()
            return true
        }
    }

    fun stop() {
        val children: List<Process>
        val readers: List<Thread>
        synchronized(lock) {
            if (stopped) return
            stopped = true
            machine.reset()
            longPressFuture?.cancel(true); longPressFuture = null
            timer?.shutdownNow(); timer = null
            children = processes.toList(); processes.clear()
            readers = readerThreads.toList(); readerThreads.clear()
            RootAccessibilityArbiter.rootStopped()
            onState(false, "Root音量键监听已停止")
        }
        children.forEach { RootProcessCleanup.destroyAndWait(it) }
        readers.forEach { thread ->
            thread.interrupt()
            if (thread !== Thread.currentThread()) runCatching { thread.join(750) }
        }
    }

    companion object {
        const val PREF_FILE = "root_volume_input"
        const val PREF_ENABLED = "enabled"
        const val DEFAULT_ENABLED = false
        private val SU_CANDIDATES = listOf("su", "/system/bin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su")
        /** Explicit user opt-in; absent preference is always disabled. */
        fun startIfEnabled(context: android.content.Context, transport: RootInputTransport): Boolean {
            val enabled = context.getSharedPreferences(PREF_FILE, android.content.Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, DEFAULT_ENABLED)
            return transport.start(enabled)
        }
        fun isEnabled(context: android.content.Context): Boolean =
            context.getSharedPreferences(PREF_FILE, android.content.Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, DEFAULT_ENABLED)
        fun setEnabled(context: android.content.Context, enabled: Boolean) {
            context.getSharedPreferences(PREF_FILE, android.content.Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
        }
    }

    private fun discoverAndRead(scheduler: java.util.concurrent.ScheduledExecutorService) {
        var failure = "Root音量键监听已停止"
        try {
            val (idRc, idText) = runAsRoot("id") ?: (-1 to "")
            if (!RootInputRootProbe.isUidZero(idText, idRc)) {
                failure = RootInputRootProbe.failureReason(idRc, idText, emptyList())
                return
            }
            val (devicesRc, devicesText) = runAsRoot("cat /proc/bus/input/devices") ?: (-1 to "")
            if (devicesRc != 0) {
                failure = "Root已授权，但读取/proc/bus/input/devices失败"
                return
            }
            val matches = RootInputDeviceDiscovery.prioritize(RootInputDeviceDiscovery.parse(devicesText), 4)
            if (matches.isEmpty()) {
                failure = RootInputRootProbe.failureReason(idRc, idText, matches)
                return
            }
            val nodes = matches.joinToString(", ") { it.eventPath.substringAfterLast('/') }
            failure = "已监听 $nodes · 双击${VolumeKeyTransportController.expandKeyLabel()}唤出灵动岛"
            onState(true, failure)
            if (stopped) return
            val workers = matches.map { candidate ->
                Thread({ readDeviceLoop(candidate, scheduler) }, "whale-root-${candidate.eventPath.substringAfterLast('/')}").apply {
                    isDaemon = true
                    readerThreads += this
                    start()
                }
            }
            workers.forEach { worker ->
                while (!stopped && worker.isAlive) runCatching { worker.join(250) }
            }
            if (matches.none { processes.any { p -> p.isAlive } }) failure = "Root音量键输入流已断开，请重新启用监听"
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failure = "Root音量键监听已停止"
        } catch (_: Throwable) {
            failure = "Root输入初始化失败，请检查KernelSU授权"
        } finally {
            val children = processes.toList(); processes.clear()
            children.forEach { RootProcessCleanup.destroyAndWait(it) }
            synchronized(lock) {
                timer?.shutdownNow(); timer = null
                longPressFuture = null
                machine.reset()
                if (!stopped) {
                    stopped = true
                    RootAccessibilityArbiter.rootStopped()
                    onState(false, failure)
                }
                readerThreads.remove(Thread.currentThread())
            }
        }
    }

    private fun runAsRoot(command: String): Pair<Int, String>? {
        for (su in SU_CANDIDATES) {
            var child: Process? = null
            try {
                child = ProcessBuilder(su, "-c", "unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG 2>/dev/null; $command").redirectErrorStream(true).start()
                processes += child
                val captured = java.io.ByteArrayOutputStream()
                child.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0 && total < 64 * 1024) {
                            val keep = minOf(count, 64 * 1024 - total)
                            captured.write(buffer, 0, keep)
                            total += keep
                        }
                    }
                }
                val output = captured.toString(Charsets.UTF_8.name())
                val rc = child.waitFor()
                if (rc == 0) return rc to output
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (_: Throwable) {
                child?.let(RootProcessCleanup::destroyAndWait)
            } finally {
                child?.let { processes.remove(it) }
            }
        }
        return null
    }

    private fun startRootInputProcess(eventPath: String): Process? {
        for (su in SU_CANDIDATES) {
            var child: Process? = null
            try {
                child = Runtime.getRuntime().exec(arrayOf(su, "-c", "unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG 2>/dev/null; cat $eventPath"))
                val rc = child.waitForReadyOrExit(150)
                if (rc == 0) return child
                RootProcessCleanup.destroyAndWait(child)
            } catch (_: Throwable) {
                child?.let(RootProcessCleanup::destroyAndWait)
            }
        }
        return null
    }

    private fun Process.waitForReadyOrExit(timeoutMs: Long): Int {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (!isAlive) return exitValue()
            if (inputStream.available() > 0) return 0
            Thread.sleep(10)
        }
        return if (isAlive && inputStream.available() == 0) 0 else if (!isAlive) exitValue() else -1
    }

    private fun readDeviceLoop(candidate: RootInputDeviceDiscovery.Candidate, scheduler: java.util.concurrent.ScheduledExecutorService) {
        var child: Process? = null
        try {
            child = startRootInputProcess(candidate.eventPath) ?: return
            processes += child
            child.inputStream.buffered().use { input ->
                while (!stopped) {
                    val bytes = RootInputEventParser.readFrame(input) ?: break
                    val parsed = RootInputEventParser.parseFrame(bytes) ?: continue
                    val event = parsed.event ?: continue
                    if (event.event.value == RootInputEventParser.VALUE_REPEAT) continue
                    val monotonicMs = RootInputClock.toMonotonicMillis(
                        event.event.seconds, event.event.micros,
                        System.currentTimeMillis(), android.os.SystemClock.uptimeMillis(),
                    ) ?: continue
                    val key = when (event.event.code) {
                        RootInputEventParser.KEY_VOLUMEDOWN -> VolumeKeyStateMachine.Key.VOLUME_DOWN
                        RootInputEventParser.KEY_VOLUMEUP -> VolumeKeyStateMachine.Key.VOLUME_UP
                        else -> continue
                    }
                    val action = if (event.event.value == RootInputEventParser.VALUE_DOWN) VolumeKeyStateMachine.Action.DOWN else VolumeKeyStateMachine.Action.UP
                    var command: VolumeKeyStateMachine.Command? = null
                    synchronized(lock) {
                        if (!stopped) {
                            machine.setExpandKey(VolumeKeyTransportController.currentExpandKey())
                            val wasDown = machine.isDown()
                            val result = machine.onEvent(key, action, monotonicMs)
                            if (machine.shouldScheduleLongPress(wasDown, key, action, result)) {
                                longPressFuture?.cancel(true)
                                longPressFuture = scheduler.schedule({
                                    machine.onLongPress(monotonicMs + 500L).command?.let(onCommand)
                                }, 500, java.util.concurrent.TimeUnit.MILLISECONDS)
                            } else if (key == VolumeKeyStateMachine.Key.VOLUME_DOWN && action == VolumeKeyStateMachine.Action.UP && wasDown) {
                                longPressFuture?.cancel(true); longPressFuture = null
                            }
                            command = result.command
                        }
                    }
                    command?.let(onCommand)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
            // Event payloads and denied input-device details are deliberately never logged.
        } finally {
            child?.let { processes.remove(it); runCatching { it.destroyForcibly() } }
            readerThreads.remove(Thread.currentThread())
        }
    }

}
