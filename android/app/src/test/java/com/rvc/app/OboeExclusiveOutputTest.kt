package com.rvc.app

import com.rvc.app.nativeengine.AudioTimelineTelemetry
import com.rvc.app.nativeengine.HostNativeBuild
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-141 #15：Oboe 输出先试独占声卡，被收走时自动改共享；输出端的抖动缓冲按写入早晚自己定大小。
 * 缓冲是出货的 C++，在主机上真编译、真跑；Oboe 和声卡主机上没有，那一半只能锁结构，效果待真机验证。
 */
class OboeExclusiveOutputTest {
    private fun src(path: String) = HostNativeBuild.appFile("src/main/$path").readText().replace("\r\n", "\n")
    private fun code(text: String) = text.lines().joinToString("\n") { it.substringBefore("//") }

    private val engine by lazy { src("cpp/oboe_audio_engine.cpp") }
    private fun body(from: String, to: String): String {
        assertEquals(from, 1, Regex(Regex.escape(from)).findAll(engine).count())
        return code(engine.substringAfter(from).substringBefore(to))
    }

    /** 平稳、后台、被抢三种环境新老对照，外加换流、静音、钟差、各种回调大小、两个线程真的同时跑。 */
    @Test fun theCushionBreaksUpLessAndNeverCutsHard() {
        val (exit, log) = HostNativeBuild.runSanitizedCushionSelfTest()
        log.lines().filter { it.isNotBlank() }.forEach { HostNativeBuild.note("[T-141 抖动缓冲] $it") }
        assertEquals(log, 0, exit)
        assertTrue(log, log.contains("output cushion selftest OK"))
        assertEquals("三种环境都要有新老对照", 3, log.lines().count { it.startsWith("BENCH ") })
    }

    @Test fun theAudioCallbackTakesNoLockAndAllocatesNothing() {
        val callback = body("oboe::DataCallbackResult onAudioReady(", "void onErrorBeforeClose(")
        val header = code(src("cpp/whale_output_cushion.hpp"))
        val banned = listOf(
            "mutex", "lock_guard", "unique_lock", "try_lock", "control_", "new ", "malloc", "calloc", "make_shared", "make_unique",
            "std::vector", "std::string", "std::function", "throw", "sleep", "printf", "__android_log", "outputStream_", "XRun", "setBufferSize",
        )
        for (word in banned) {
            assertFalse("回调里不能有 $word", callback.contains(word))
            assertFalse("抖动缓冲里不能有 $word", header.contains(word))
        }
        assertTrue("静音也交给缓冲淡出，不硬切", callback.contains("cushion_.render(outputRing_"))
        assertFalse("只有一处取输出：缓冲", engine.contains("outputRing_.read("))
    }

    @Test fun exclusiveIsTriedFirstAndSharedIsAlwaysTheWayBack() {
        val start = body("bool start(bool exclusive) {", "bool stop() {")
        val opened = start.substringAfter("const bool opened =").substringBefore(";")
        val exclusive = opened.indexOf("(exclusive && startOutput(oboe::SharingMode::Exclusive))")
        val shared = opened.indexOf("startOutput(oboe::SharingMode::Shared)")
        assertTrue("开关打开才试独占，不成就共享", exclusive in 0 until shared)
        // 拿到流但起不来，也要先关掉再试下一种，不能留着半开的独占流占住声卡。
        val output = body("bool startOutput(oboe::SharingMode wanted) {", "bool openStream(")
        assertTrue(output.indexOf("requestStart() == oboe::Result::OK) return true;") in 0 until output.indexOf("closeOutput();"))
    }

    @Test fun losingTheExclusiveStreamReopensSharedInsteadOfFailing() {
        val before = body("void onErrorBeforeClose(oboe::AudioStream* stream, oboe::Result) override {", "void onErrorAfterClose(")
        assertTrue(before.contains("getSharingMode() == oboe::SharingMode::Exclusive) {\n                replacing_.store(true"))
        assertTrue("共享流坏了照旧交给 AudioTrack", before.contains("} else {\n                fail();"))
        val after = body("void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result) override {", "private:")
        val lock = after.indexOf("lock_guard")
        val stale = after.indexOf("stream != current_.load(")
        val restart = after.indexOf("cushion_.restart();")
        val reopen = after.indexOf("startOutput(oboe::SharingMode::Shared)")
        assertTrue("先排队，再认是不是现在这条流，再换", lock in 0 until stale && stale < restart && restart < reopen)
        assertFalse("被收走一次就不再抢独占，免得和对方来回拉锯", after.contains("Exclusive"))
        assertTrue("共享也开不了才算坏", after.substringAfter("} else {").contains("fail();"))
        // 换流期间没人取：写的一方照常走，不写进环形缓冲，也不会因为「写不进」改走 AudioTrack。
        val write = body("size_t writeOutput(const float* source, size_t frames) noexcept {", "size_t readInput(")
        assertTrue(write.indexOf("if (replacing_.load(") in 0 until write.indexOf("outputRing_.write("))
        assertTrue(write.contains("return frames;"))
    }

    @Test fun theEngineOutlivesALateErrorThread() {
        assertTrue(engine.contains("public std::enable_shared_from_this<OboeAudioEngine>"))
        assertTrue(engine.contains("setDataCallback(std::shared_ptr<oboe::AudioStreamDataCallback>(shared_from_this()))"))
        assertTrue(engine.contains("setErrorCallback(std::shared_ptr<oboe::AudioStreamErrorCallback>(shared_from_this()))"))
        val destroy = body("Java_com_rvc_app_OboeAudioBridge_nativeDestroy(", "nativeReadStats(")
        assertTrue("先关流（流也拿着引擎），再放手", destroy.indexOf("(*holder)->stop();") in 0 until destroy.indexOf("delete holder;"))
        assertTrue("抄实况拿不到锁就算了，播放线程不等换流", body("void readStats(", "oboe::DataCallbackResult onAudioReady(").contains("std::try_to_lock"))
    }

    @Test fun theReportSaysWhatTheOutputIsDoing() {
        val values = intArrayOf(OboeOutputStats.EXCLUSIVE, 1, 96, 192, 0, 720, 144, 2, 240, 48, 1)
        assertEquals("与原生层的格数一致", OboeOutputStats.FIELDS, values.size)
        val fields = engine.substringAfter("enum StatField : size_t {").substringBefore("};")
        assertEquals(OboeOutputStats.FIELDS, Regex("(?m)^\\s*kStat(?!Count)\\w+").findAll(fields).count())
        val stats = OboeOutputStats(48_000) { into -> values.copyInto(into); into.size }
        assertEquals("还没有读数", stats.describe())
        stats.refresh()
        assertEquals(
            "独占声卡（MMAP 直通） | 声卡每次取 2.0ms、缓冲 4.0ms、断流 0 次 | 抖动缓冲剩 15.0ms、写入早晚差 3.0ms" +
                " | 断声 2 次（淡出淡入） | 停顿里删 5.0ms 补 1.0ms | 独占被收走后改共享 1 次",
            stats.describe(),
        )
        values[0] = OboeOutputStats.SHARED
        values[1] = 0
        stats.refresh()
        assertTrue(stats.describe().startsWith("与其他应用共享 | "))

        val telemetry = AudioTimelineTelemetry()
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(deviceModel = "x"))
        assertFalse("没用 Oboe 就不出现这一行", telemetry.formatMarkdownReport().contains("- Oboe 输出: "))
        telemetry.updateOutputSummary(stats::describe)
        assertTrue(telemetry.formatMarkdownReport().contains("- Oboe 输出: 与其他应用共享 | "))
    }

    @Test fun exclusiveStaysOffUntilADeveloperTurnsItOn() {
        assertFalse(OboeOutputPolicy.EXCLUSIVE_DEFAULT)
        assertFalse(OboeOutputPolicy.DEFAULT_ENABLED)
        val preview = src("java/com/rvc/app/AppAudioPreview.kt")
        val start = preview.substringAfter("candidate.isAvailable() && candidate.start(").substringBefore("val refusal = OboeOutputPolicy.refusalAfter(")
        assertTrue(start.contains("OboeOutputPolicy.EXCLUSIVE_KEY") && start.contains("OboeOutputPolicy.EXCLUSIVE_DEFAULT"))
        val loop = preview.substringAfter("var nextTick = SystemClock.elapsedRealtimeNanos()").substringBefore("}, \"rvc-playback\")")
        assertTrue("实况每半秒抄一次，循环里不拼字符串", loop.contains("if (oboeOutputActive && pbTickCount % 25L == 0L) oboeStats?.refresh()"))
        assertFalse(loop.contains("oboeStats?.describe()"))
        val debug = src("java/com/rvc/app/DebugScreen.kt")
        val row = debug.substringAfter("if (oboeOutputEnabled) {\n").substringBefore("item(key = \"dpdf-experiment\")")
        assertTrue("Oboe 开着才有意义，没开就不摆出来", row.contains("item(key = \"oboe-exclusive-experiment\")"))
        assertTrue(row.contains("putBoolean(OboeOutputPolicy.EXCLUSIVE_KEY, oboeExclusiveEnabled)"))
    }
}
