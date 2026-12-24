package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR-D3D：RNNoise v0.2 官方源码可复现构建、单层量程缩放与 JNI 零分配守卫。 */
class RnnoiseSourceBuildGuardTest {
    /** 以 android/app 为工作目录（Gradle 单测默认），兼容从仓库根运行。 */
    private fun appFile(rel: String): File =
        File(rel).takeIf { it.exists() } ?: File("android/app/$rel")

    private fun text(rel: String) = appFile(rel).readText()

    private val cpp = "src/main/cpp"
    private val jni by lazy { text("$cpp/rnnoise_jni.c") }
    private val cmake by lazy { text("$cpp/CMakeLists.txt") }
    private val kotlin by lazy { text("src/main/java/com/rvc/app/RNNoiseDenoiser.kt") }

    /** 上游 Makefile.am 的 RNNOISE_SOURCES（arm64 不含 x86 RTCD）。 */
    private val upstreamSources = listOf(
        "denoise.c", "rnn.c", "pitch.c", "kiss_fft.c", "celt_lpc.c",
        "nnet.c", "nnet_default.c", "parse_lpcnet_weights.c", "rnnoise_data.c", "rnnoise_tables.c",
    )

    @Test fun prebuiltBinaryIsGoneAndOfficialSourcesAreVendored() {
        assertFalse("来源不可追溯的预编译库必须删除", appFile("src/main/jniLibs/arm64-v8a/librnnoise.so").exists())
        val third = "$cpp/third_party/rnnoise"
        for (f in listOf("COPYING", "AUTHORS", "README", "include/rnnoise.h") + upstreamSources.map { "src/$it" }) {
            assertTrue("missing $f", appFile("$third/$f").exists())
        }
        assertTrue(text("$third/COPYING").contains("Redistribution and use in source and binary forms"))
        val readme = text("$third/README.whalevc.md")
        assertTrue(readme.contains("904a876dce1f9ab8860c0a5000ed151f9f6eef58"))
        assertTrue(readme.contains("90fce4b00b9ff24c08dbfe31b82ffd43bae383d85c5535676d28b0a2b11c0d37"))
        // v0.2 的 NEON 路径缺 os_support.h：必须带上游修复 372f7b4b（vec_neon.h 改 include common.h）。
        assertTrue(readme.contains("372f7b4b76cde4ca1ec4605353dd17898a99de38"))
        val neon = text("$third/src/vec_neon.h")
        assertFalse(neon.contains("os_support.h"))
        assertTrue(neon.contains("#include \"common.h\""))
        assertTrue(appFile("$third/src/x86/x86_arch_macros.h").exists())
    }

    @Test fun cmakeBuildsRnnoiseFromSourceWith16kbPagesAndNoUndefined() {
        assertTrue(cmake.contains("project(whale_dsp_rack LANGUAGES C CXX)"))
        val target = cmake.substringAfter("add_library(rnnoise SHARED").substringBefore(")")
        assertTrue(target.contains("rnnoise_jni.c"))
        val listed = Regex("\\\$\\{RNNOISE_DIR\\}/src/([A-Za-z0-9_]+\\.c)").findAll(target).map { it.groupValues[1] }.toList()
        assertEquals("源文件列表必须与上游 RNNOISE_SOURCES 一致", upstreamSources.sorted(), listed.sorted())
        val rnnoiseBlock = cmake.substringAfter("add_library(rnnoise SHARED")
        assertTrue(rnnoiseBlock.contains("-march=armv8-a"))
        assertTrue(rnnoiseBlock.contains("-Wl,-z,max-page-size=16384"))
        assertTrue(rnnoiseBlock.contains("-Wl,--no-undefined"))
        assertTrue(rnnoiseBlock.contains("target_compile_definitions(rnnoise PRIVATE RNNOISE_BUILD DISABLE_DEBUG_FLOAT)"))
    }

    @Test fun int16ScalingHappensExactlyOnceInC() {
        assertTrue(jni.contains("#define RNN_SCALE 32768.0f"))
        val process = jni.substringAfter("Java_com_rvc_app_RNNoiseDenoiser_nativeProcess").substringBefore("Java_com_rvc_app_RNNoiseDenoiser_nativeFrameSize")
        assertEquals(1, Regex("\\* RNN_SCALE\\b").findAll(process).count())
        assertEquals(1, Regex("\\* RNN_INV_SCALE\\b").findAll(process).count())
        assertFalse("Kotlin 层不得再做量程换算（双重缩放会爆音）", kotlin.contains("32768"))
        assertFalse("不得原地改写调用方输入", Regex("input\\[[^]]+\\]\\s*=").containsMatchIn(kotlin))
    }

    @Test fun jniHotPathDoesNotAllocateOrCopyWholeArrays() {
        val process = jni.substringAfter("Java_com_rvc_app_RNNoiseDenoiser_nativeProcess").substringBefore("Java_com_rvc_app_RNNoiseDenoiser_nativeFrameSize")
        for (banned in listOf("GetFloatArrayElements", "malloc", "calloc", "GetFieldID", "GetObjectClass")) {
            assertFalse("nativeProcess 不得调用 $banned", process.contains(banned))
        }
        assertTrue(process.contains("GetFloatArrayRegion"))
        assertTrue(process.contains("SetFloatArrayRegion"))
        assertTrue("输出必须做容量检查", process.contains("produced + FRAME <= outCap"))
        val reset = jni.substringAfter("Java_com_rvc_app_RNNoiseDenoiser_nativeReset").substringBefore("Java_com_rvc_app_RNNoiseDenoiser_nativeProcess")
        assertTrue("reset 原地重置，零分配", reset.contains("rnnoise_init(c->st, NULL)"))
        assertFalse(reset.contains("rnnoise_create"))
    }

    @Test fun everyKotlinExternalHasAMatchingJniSymbol() {
        val externals = Regex("private external fun (\\w+)\\(").findAll(kotlin).map { it.groupValues[1] }.toList()
        assertEquals(listOf("nativeCreate", "nativeDestroy", "nativeReset", "nativeProcess"), externals)
        for (name in externals) assertTrue("missing JNI symbol for $name", jni.contains("Java_com_rvc_app_RNNoiseDenoiser_$name("))
        // 句柄以 jlong 直接传入（Kotlin 侧 ptr: Long），不再在 native 侧反射读字段。
        for (name in listOf("nativeDestroy", "nativeReset", "nativeProcess")) {
            assertTrue(kotlin.contains("private external fun $name(ptr: Long"))
            assertTrue(jni.contains("Java_com_rvc_app_RNNoiseDenoiser_$name(JNIEnv *env, jobject thiz, jlong ptr"))
        }
        assertEquals(480, RNNoiseDenoiser.FRAME_SIZE)
    }

    /**
     * T-130：环境音要按降噪延迟对齐，这个延迟由随包的 C 源码决定。
     * 分析窗 = 上一帧 + 这一帧（晚一帧）；合成用的是上一次的频谱 delayed_X（再晚一帧）。升级 RNNoise 时在这里先红。
     */
    @Test
    fun theOutputIsExactlyTwoFramesLate() {
        val denoise = text("src/main/cpp/third_party/rnnoise/src/denoise.c")
        assertTrue(denoise.contains("RNN_COPY(x, st->analysis_mem, FRAME_SIZE);"))
        assertTrue(denoise.contains("for (i=0;i<FRAME_SIZE;i++) x[FRAME_SIZE + i] = in[i];"))
        assertTrue(denoise.contains("for (i=0;i<FRAME_SIZE;i++) out[i] = x[i] + st->synthesis_mem[i];"))
        val process = denoise.substringAfter("float rnnoise_process_frame(")
        val synthesis = process.indexOf("frame_synthesis(st, out, st->delayed_X);")
        val remember = process.indexOf("RNN_COPY(st->delayed_X, X, FREQ_SIZE);")
        assertTrue("先用上一次的频谱合成，再记住这一次的", synthesis in 0 until remember)
        assertEquals(2 * 480, RNNoiseDenoiser.LATENCY_SAMPLES)
        assertTrue(jni.contains("#define FRAME 480"))
    }

    @Test fun captureFeedsOnlyTheSamplesActuallyRead() {
        val preview = text("src/main/java/com/rvc/app/AppAudioPreview.kt")
        assertTrue(preview.contains("rnn.process(captureBuf, n, rnnOut)"))
        assertFalse(preview.contains("rnn.process(captureBuf, rnnOut)"))
    }

    @Test fun thirdPartyNoticeRecordsSourceCommitAndLicense() {
        val notices = File("../../THIRD_PARTY_NOTICES.md").takeIf { it.exists() } ?: File("THIRD_PARTY_NOTICES.md")
        val t = notices.readText()
        assertTrue(t.contains("RNNoise v0.2"))
        assertTrue(t.contains("904a876dce1f9ab8860c0a5000ed151f9f6eef58"))
        assertTrue(t.contains("BSD-3-Clause"))
    }
}
