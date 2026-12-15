/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Shizuku bindUserService endpoint; the service process runs as shell (uid 2000). */
@androidx.annotation.Keep
class VolumeKeyUserService : Binder() {
    @Volatile private var running = false
    @Volatile private var callback: IBinder? = null
    private val readers = CopyOnWriteArrayList<Process>()
    private val workers = CopyOnWriteArrayList<Thread>()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            TX_START -> {
                val client = data.readStrongBinder()
                val probe = start(client)
                reply?.writeNoException()
                reply?.writeInt(if (probe.groupInput) 1 else 0)
                reply?.writeInt(if (probe.selinuxShell) 1 else 0)
                reply?.writeInt(probe.openableNodeCount)
                true
            }
            TX_STOP, DESTROY_TRANSACTION -> {
                stop()
                reply?.writeNoException()
                true
            }
            TX_GRANT_LONG_PRESS -> {
                val pkg = data.readString().orEmpty()
                val granted = grantLongPressPermission(pkg)
                reply?.writeNoException()
                reply?.writeInt(if (granted) 1 else 0)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    private fun grantLongPressPermission(packageName: String): Boolean {
        if (!SAFE_PACKAGE_REGEX.matches(packageName)) return false
        val perm = "android.permission.SET_VOLUME_KEY_LONG_PRESS_LISTENER"
        val commands = listOf(
            listOf("/system/bin/cmd", "package", "grant", packageName, perm),
            listOf("/system/bin/pm", "grant", packageName, perm),
        )
        for (argv in commands) {
            val ok = runCatching {
                val proc = ProcessBuilder(argv).redirectErrorStream(true).start()
                val finished = proc.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                val code = if (finished) proc.exitValue() else -1
                if (!finished) VolumeKeyUserProcessCleanup.stop(proc, 100L)
                finished && code == 0
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private data class Probe(val groupInput: Boolean, val selinuxShell: Boolean, val openableNodeCount: Int)

    @Synchronized private fun start(client: IBinder): Probe {
        stop()
        callback = client
        val groupInput = runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("Groups:") }
                    ?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.contains("1004") == true
            }
        }.getOrDefault(false)
        val selinuxShell = runCatching { File("/proc/self/attr/current").readText().trim() == "u:r:shell:s0" }.getOrDefault(false)
        val candidates = runCatching {
            RootInputDeviceDiscovery.prioritize(RootInputDeviceDiscovery.parse(File("/proc/bus/input/devices").readText()), 4)
        }.getOrDefault(emptyList())
        val openable = candidates.filter { candidate -> runCatching { File(candidate.eventPath).inputStream().use { } ; true }.getOrDefault(false) }
        if (openable.isEmpty()) return Probe(groupInput, selinuxShell, 0)
        running = true
        openable.forEach { candidate ->
            val worker = Thread({ readEvents(candidate.eventPath) }, "whale-shizuku-volume").apply { isDaemon = true }
            workers += worker
            worker.start()
        }
        return Probe(groupInput, selinuxShell, openable.size)
    }

    private fun readEvents(path: String) {
        var process: Process? = null
        try {
            process = ProcessBuilder("/system/bin/cat", path).redirectErrorStream(true).start()
            readers += process
            process.inputStream.use { input ->
                while (running) {
                    val raw = RootInputEventParser.readFrame(input) ?: break
                    val parsed = RootInputEventParser.parseFrame(raw)?.event ?: continue
                    // Privacy boundary: discard all non-EV_KEY and non-volume records before IPC,
                    // logging or persistence. Kernel autorepeat value=2 is also discarded here.
                    if (parsed.event.code !in VOLUME_CODES || parsed.event.value == VALUE_REPEAT) continue
                    if (parsed.event.value != VALUE_PRESS && parsed.event.value != VALUE_RELEASE) continue
                    val eventUptime = RootInputClock.toMonotonicMillis(
                        parsed.event.seconds, parsed.event.micros,
                        System.currentTimeMillis(), android.os.SystemClock.uptimeMillis(),
                    ) ?: continue
                    val callback = callback ?: continue
                    val data = Parcel.obtain()
                    try {
                        data.writeInt(parsed.event.code)
                        data.writeInt(parsed.event.value)
                        data.writeLong(eventUptime)
                        callback.transact(TX_EVENT, data, null, IBinder.FLAG_ONEWAY)
                    } finally { data.recycle() }
                }
            }
        } catch (_: Throwable) {
            // Do not log input payloads, device names, or denied event details.
        } finally {
            process?.let { readers.remove(it); VolumeKeyUserProcessCleanup.stop(it) }
        }
    }

    @Synchronized private fun stop() {
        running = false
        callback = null
        readers.toList().forEach(VolumeKeyUserProcessCleanup::stop)
        readers.clear()
        workers.forEach { it.interrupt() }
        workers.clear()
    }

    companion object {
        const val TX_START = 0x565301
        const val TX_STOP = 0x565302
        const val TX_EVENT = 0x565303
        const val TX_GRANT_LONG_PRESS = 0x565304
        const val VALUE_PRESS = 1
        const val VALUE_RELEASE = 0
        const val VALUE_REPEAT = 2
        const val DESTROY_TRANSACTION = 16_777_114
        private val VOLUME_CODES = setOf(VolumeKeyTransportArbiter.KEY_VOLUME_DOWN, VolumeKeyTransportArbiter.KEY_VOLUME_UP)
        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]{3,128}$")
    }
}

internal object VolumeKeyUserProcessCleanup {
    fun stop(process: Process, waitMillis: Long = 150L) {
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(waitMillis.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
}
