/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T-231：交给 `su` 的脚本在这里真的用 `sh` 跑：环境变量照本机写、找进程不再一个个起 `cat`、清场不误杀也不留东西。
 * 送进 shell 的字只用英文，结果不随跑测试那台机器的语言设置变。
 */
class RootHelperScriptsTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Ran(val code: Int, val out: String, val err: String) {
        val lines: List<String> get() = out.lines().filter { it.isNotBlank() }
    }

    private fun sh(script: String, path: String? = null): Ran {
        val err = tmp.newFile()
        val builder = ProcessBuilder("/bin/sh", "-c", script).redirectError(err)
        if (path != null) builder.environment()["PATH"] = path
        val process = builder.start()
        val out = process.inputStream.bufferedReader().readText()
        assertTrue("脚本没有跑完", process.waitFor(30, TimeUnit.SECONDS))
        return Ran(process.exitValue(), out, err.readText())
    }

    /** 造一个 /proc：名字、命令行（内核用 \u0000 隔开参数）。 */
    private fun File.process(pid: Int, comm: String, vararg args: String): File = File(this, "$pid").also {
        it.mkdirs()
        File(it, "comm").writeText("$comm\n")
        File(it, "cmdline").writeText(args.joinToString("") { arg -> "$arg\u0000" })
    }

    private fun File.helper(pid: Int) = process(pid, "main", "/system/bin/app_process", "/system/bin", "VmicInject", "0", "app")

    // ---------------------------------------------------------------- 环境变量

    private val shipped by lazy { File("src/main/assets/vmicinject/env.sh").readText() }

    /** 读进 env.sh 以后，shell 里这些变量各是什么；没设的写 `<none>`。 */
    private fun sourced(text: String): Map<String, String> {
        val file = tmp.newFile().apply { writeText(text) }
        val names = RootHelperScripts.ENV_NAMES
        val ran = sh("unset ${names.joinToString(" ")}; . '$file' || exit 9; " +
            names.joinToString("") { "printf '%s\\n' \"\${$it-<none>}\"; " })
        assertEquals("", ran.err)
        assertEquals(0, ran.code)
        return names.zip(ran.out.removeSuffix("\n").split("\n")).toMap()
    }

    @Test fun theClassPathIsThisPhonesOwn() {
        val jars = "/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework-telecom.jar:/system_ext/framework/vendor.xiaomi.hardware.videoservice-V12-java.jar"
        val phone = RootHelperScripts.ENV_NAMES.associateWith { "/$it" } + ("BOOTCLASSPATH" to jars)
        val env = RootHelperScripts.env(phone::get, shipped)
        assertEquals(phone, sourced(env.text))
        assertFalse("旧系统的 jar 一个都不能混进来", env.text.contains("videoservice-V9"))
        assertEquals(12, env.own)
        assertEquals("取自本机 12 项", env.describe())
    }

    @Test fun oddValuesReachTheShellUnchanged() {
        val odd = mapOf(
            "ANDROID_ROOT" to "/it's here", "ANDROID_DATA" to "a  b\tc", "EXTERNAL_STORAGE" to "\$(touch x) `id` \${HOME}",
            "BOOTCLASSPATH" to "'", "ASEC_MOUNTPOINT" to "\"\\\"; exit 3 #",
        )
        val seen = sourced(RootHelperScripts.env(odd::get, "").text)
        assertEquals(odd, seen.filterValues { it != "<none>" })
    }

    @Test fun onlyWhatThePhoneLacksComesFromTheShippedCopy() {
        val phone = mapOf("BOOTCLASSPATH" to "/system/framework/framework.jar", "ANDROID_DATA" to "  ", "ANDROID_ROOT" to "")
        val env = RootHelperScripts.env(phone::get, shipped.replace("\r", "").replace("\n", "\r\n"))
        val seen = sourced(env.text)
        assertEquals("/system/framework/framework.jar", seen["BOOTCLASSPATH"])
        assertEquals("空的也算没给", "/data", seen["ANDROID_DATA"])
        assertEquals("/system", seen["ANDROID_ROOT"])
        assertFalse("那一份是 Windows 换行时，行尾不能带进值里", seen.values.any { '\r' in it })
        assertEquals("两边都没有就不设，不留一个空的", "<none>", seen["SYSTEMSERVERCLASSPATH"])
        assertEquals(1, env.own)
        assertEquals(RootHelperScripts.ENV_NAMES - "BOOTCLASSPATH" - "SYSTEMSERVERCLASSPATH", env.borrowed)
        assertTrue(env.describe().startsWith("取自本机 1 项，旧值补 ANDROID_ROOT、"))
    }

    // ---------------------------------------------------------------- 找进程

    @Test fun aThousandProcessesAreScannedWithoutStartingACommandForEach() {
        val proc = tmp.newFolder("proc")
        for (pid in 1..1_000) proc.process(pid, "sh", "sh", "-c", "… VmicInject …")
        proc.process(2_001, "main", "zygote64")
        // 每条外面的命令换成「先记一笔，再去做」。
        val calls = tmp.newFile()
        val bin = tmp.newFolder("bin")
        for (name in listOf("cat", "tr", "sed", "grep", "head", "ps", "pgrep", "basename")) {
            File(bin, name).apply {
                writeText("#!/bin/sh\necho $name >> '$calls'\nPATH=/usr/bin:/bin exec $name \"\$@\"\n")
                setExecutable(true)
            }
        }
        val none = sh(RootHelperScripts.alive(proc.path) + "alive", path = bin.path)
        assertEquals("一个都不是", 1, none.code)
        assertEquals("", none.err)
        assertEquals("只有名字对上的那一个才去看命令行", listOf("tr"), calls.readLines())
        proc.helper(2_002)
        assertEquals(0, sh(RootHelperScripts.alive(proc.path) + "alive", path = bin.path).code)
        assertEquals(listOf("tr", "tr", "tr"), calls.readLines())
    }

    @Test fun onlyTheInjectorItselfIsTouched() {
        val proc = tmp.newFolder("proc")
        proc.process(1, "init", "/init")
        proc.process(300, "main", "zygote64")
        proc.process(400, "sh", "sh", "-c", "alive() { case VmicInject …")
        proc.process(401, "VmicInject", "VmicInject")
        File(proc, "402").mkdirs()
        proc.process(403, "main").also { File(it, "cmdline").delete() }
        proc.helper(500)
        proc.helper(501)
        val seen = sh(RootHelperScripts.report(proc.path))
        assertEquals(listOf("alive 500", "alive 501"), seen.lines)
        assertEquals("刚退出的进程读不到，不出声", "", seen.err)
        val killed = sh("kill() { echo \"\$*\"; }; " + RootHelperScripts.force(proc.path) + "force")
        assertEquals(listOf("-9 500", "-9 501"), killed.lines)
    }

    // ---------------------------------------------------------------- 清场

    /** 带空格和单引号的目录也要能清。 */
    private inner class Site {
        val proc: File = tmp.newFolder("proc")
        val dir: File = tmp.newFolder("it's vmic")
        val stop = File(dir, "stop")
        val status = File(dir, "inject_status.txt")
        val log = File(dir, "inject.log")
        val boot = File(dir, "helper_boot.log")

        fun setup(fakes: String) = sh(fakes + RootHelperScripts.setup(dir.path, status.path, log.path, boot.path, proc.path))
        fun teardown(fakes: String, revoke: String = "", own: String = "") = sh(fakes + RootHelperScripts.teardown(dir.path, revoke, own, proc.path))

        /** 等的时候不真等，只记下等了多久；[polite] = 看见 stop 就自己退。 */
        fun fakes(polite: Boolean) = "sleep() { echo \"wait \$1\"; " +
            (if (polite) "[ -e ${RootHelperScripts.quoted(stop.path)} ] && rm -rf '$proc'/5*; " else "") + "}; " +
            "kill() { echo \"kill \$2\"; rm -rf '$proc'/\$2; }; "
    }

    @Test fun startingWithNothingLeftOverDoesNotWaitAndDropsTheOldLogs() {
        val site = Site()
        for (old in listOf(site.stop, site.status, site.log, site.boot)) old.writeText("Killed")
        val ran = site.setup(site.fakes(polite = false))
        assertEquals("不等也不杀", emptyList<String>(), ran.lines)
        assertEquals("", ran.err)
        assertEquals("旧日志留着，以前的 Killed 会混进新的失败原因", emptyList<String>(), site.dir.list().orEmpty().toList())
    }

    @Test fun aLeftoverInjectorIsAskedFirstAndKilledOnlyIfItStays() {
        val site = Site()
        site.proc.helper(500)
        assertEquals("自己退了就不杀", listOf("wait 0.2"), site.setup(site.fakes(polite = true)).lines)
        site.proc.helper(501)
        assertEquals(List(8) { "wait 0.2" } + "kill 501" + "wait 0.5", site.setup(site.fakes(polite = false)).lines)
        assertFalse("留着 stop，下一次起来就退", site.stop.exists())
    }

    @Test fun closingRevokesTheLaunchBeforeAskingTheInjectorToLeave() {
        val site = Site()
        val fifo = File(site.dir, "inject.fifo").apply { writeText("") }
        val stop = RootHelperScripts.quoted(site.stop.path)
        val revoke = "if [ -e $stop ]; then echo late; else echo revoke; fi; "
        val own = "if [ -e $stop ]; then echo own; else echo early; fi; "
        site.proc.helper(500)
        assertEquals(listOf("revoke", "wait 0.25", "own"), site.teardown(site.fakes(polite = true), revoke, own).lines)
        assertFalse(site.stop.exists() || fifo.exists())
        assertEquals("本来就没有，马上做完", listOf("revoke", "own"), site.teardown(site.fakes(polite = true), revoke, own).lines)
        site.proc.helper(501)
        assertEquals(listOf("revoke") + List(12) { "wait 0.25" } + "own" + "kill 501" + "wait 0.5", site.teardown(site.fakes(polite = false), revoke, own).lines)
        assertFalse(site.stop.exists())
    }

    /** 不造假：真的进程、真的 /proc。一个听招呼自己退，一个不听被强杀，旁边名字像的不受牵连。 */
    @Test fun realProcessesAreClosedThroughTheRealProc() {
        val dir = tmp.newFolder("vmic")
        val stop = File(dir, "stop")
        val main = File(tmp.newFolder("bin"), "main")
        File("/bin/sh").canonicalFile.copyTo(main)
        main.setExecutable(true)
        fun start(loop: String, marker: String) = ProcessBuilder(main.path, "-c", "echo \$\$; $loop", marker).start().also {
            val pid = it.inputStream.bufferedReader().readLine()
            assertEquals("main", File("/proc/$pid/comm").readText().trim())
        }
        val bystander = start("while :; do sleep 0.1; done", "zygote64")
        try {
            val polite = start("while [ ! -e '$stop' ]; do sleep 0.05; done; exit 7", "VmicInject")
            assertEquals(0, sh(RootHelperScripts.alive() + "alive").code)
            sh(RootHelperScripts.teardown(dir.path, "", ""))
            assertTrue(polite.waitFor(5, TimeUnit.SECONDS))
            assertEquals("是自己退的", 7, polite.exitValue())
            assertEquals(1, sh(RootHelperScripts.alive() + "alive").code)

            val deaf = start("while :; do sleep 0.1; done", "VmicInject")
            sh(RootHelperScripts.setup(dir.path, "$dir/s", "$dir/l", "$dir/b"))
            assertTrue(deaf.waitFor(5, TimeUnit.SECONDS))
            assertEquals("SIGKILL", 128 + 9, deaf.exitValue())
            assertFalse(stop.exists())
            assertTrue("旁边的还在", bystander.isAlive)
        } finally {
            bystander.destroyForcibly()
        }
    }
}
