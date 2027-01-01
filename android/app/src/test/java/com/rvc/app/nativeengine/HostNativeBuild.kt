/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

/**
 * T-122：把**真正出货**的 C++ 热路径源码编成主机动态库 / 自测程序，供 JVM 单测经真实 JNI 桥调用。
 *
 * CI 的 ubuntu 自带 g++，JDK 自带 jni.h。找不到编译器或编译失败一律判失败，绝不静默跳过——
 * 否则「C++ 与 Kotlin 一致」就成了没人验证过的口头声明。
 */
internal object HostNativeBuild {
    private val cppDir = appFile("src/main/cpp")
    private val kernel = File(cppDir, "whale_audio_hotpath.cpp")
    private val bridge = File(cppDir, "whale_audio_hotpath_jni.cpp")
    /** T-130：机架桥（机架本体是头文件）。 */
    private val rackBridge = File(cppDir, "whale_dsp_jni.cpp")
    /** T-205：播放线程上的人声后级（内核是头文件）与它的自测。 */
    private val rackProBridge = File(cppDir, "whale_rack_pro_jni.cpp")
    private val rackProSelfTest = appFile("src/test/cpp/whale_rack_pro_selftest.cpp")
    /** T-130：核掩码桥，以及测试用来起原生线程的探针。 */
    private val pinBridge = File(cppDir, "cpu_pin.cpp")
    private val workerProbe = appFile("src/test/cpp/native_worker_probe.cpp")
    private val selfTest = appFile("src/test/cpp/whale_audio_hotpath_selftest.cpp")
    private val rackSelfTest = appFile("src/test/cpp/whale_dsp_rack_selftest.cpp")
    /** T-134：UVB 混合的自测（内核是头文件，经热路径桥编进动态库）。 */
    private val uvbSelfTest = appFile("src/test/cpp/whale_uvb_blend_selftest.cpp")
    /** T-141：音色检索的自测（内核是头文件，经热路径桥编进动态库）。 */
    private val indexSelfTest = appFile("src/test/cpp/whale_voice_index_selftest.cpp")
    /** T-141：输出端抖动缓冲的自测（头文件，随 oboe_audio_engine 出货；Oboe 本身主机上编不了）。 */
    private val cushionSelfTest = appFile("src/test/cpp/whale_output_cushion_selftest.cpp")
    /** T-142：声学回环定位的自测（内核是头文件，经热路径桥编进动态库）。 */
    private val loopbackSelfTest = appFile("src/test/cpp/whale_loopback_meter_selftest.cpp")
    /** T-187：声码器测速桩的内核、线程和 JNI 桥，以及它的自测。 */
    private val g0Sources = listOf("whale_g0_stage.cpp", "whale_g0_half.cpp").map { File(cppDir, it).path }
    private val g0Bridge = File(cppDir, "whale_g0_jni.cpp")
    private val g0SelfTest = appFile("src/test/cpp/whale_g0_selftest.cpp")
    /** T-189：声码器的内核、线程和 JNI 桥。电脑没有半精度指令，半精度那个文件换成逐步舍入的模拟。 */
    private val decoderSources = listOf(File(cppDir, "whale_decoder.cpp"), appFile("src/test/cpp/whale_decoder_soft_half.cpp")).map { it.path }
    private val decoderBridge = File(cppDir, "whale_decoder_jni.cpp")
    private val decoderSelfTest = appFile("src/test/cpp/whale_decoder_selftest.cpp")
    /** T-226：两种频谱前端（内核是头文件）、它的自测，和让 NEON 那一支也能在电脑上跑的替身。 */
    private val spectrumBridge = File(cppDir, "whale_spectrum_jni.cpp")
    private val spectrumSelfTest = appFile("src/test/cpp/whale_spectrum_selftest.cpp")
    private val softNeon = listOf("-DWHALE_SOFT_NEON", "-I${appFile("src/test/cpp/soft_neon")}")
    /** T-227：流式耳朵的 JNI 桥（内核是头文件）、它的自测，和一份假的 ONNX Runtime。 */
    private val earBridge = File(cppDir, "whale_stream_ear_jni.cpp")
    private val earSelfTest = listOf("whale_stream_ear_selftest.cpp", "mock_onnxruntime.cpp").map { appFile("src/test/cpp/$it").path } + "-I$cppDir"
    private val warnings = listOf("-Wall", "-Wextra", "-Wpedantic", "-Wconversion", "-Wshadow")
    private val outDir: File by lazy { createTempDirectory("whale-hotpath").toFile().also { it.deleteOnExit() } }

    fun appFile(rel: String): File = File(rel).takeIf { it.exists() } ?: File("android/app/$rel")

    /** CMake 里热路径与机架源码的真实编译选项；主机用同一组，保证「测的」与「出货的」是同一种浮点语义。 */
    val shippedFlags: List<String> by lazy {
        val cmake = File(cppDir, "CMakeLists.txt").readText().replace("\r\n", "\n")
        val match = Regex(
            "set_source_files_properties\\(whale_dsp_jni\\.cpp whale_audio_hotpath\\.cpp whale_audio_hotpath_jni\\.cpp PROPERTIES\\s+COMPILE_OPTIONS \"([^\"]+)\"\\)",
        ).find(cmake) ?: throw AssertionError("CMakeLists.txt 里找不到热路径的编译选项")
        match.groupValues[1].split(';')
    }

    private val compiler: String by lazy {
        listOfNotNull(System.getenv("CXX"), "g++", "clang++").firstOrNull { name ->
            runCatching { run(listOf(name, "--version"), 30).first == 0 }.getOrDefault(false)
        } ?: throw AssertionError("找不到 C++ 编译器（g++ / clang++）：热路径必须在主机上真编译、真对照，不允许跳过")
    }

    private fun loadLibrary(name: String, sources: List<String>): Boolean {
        val headers = File(System.getProperty("java.home"), "include")
        val platform = headers.listFiles()?.firstOrNull { File(it, "jni_md.h").isFile }
        if (!File(headers, "jni.h").isFile || platform == null) throw AssertionError("JDK 里没有 jni.h：$headers")
        val library = outFile(System.mapLibraryName(name))
        compile(listOf("-shared", "-fPIC", "-pthread") + shippedFlags + listOf("-I$headers", "-I$platform") + sources, library)
        System.load(library.absolutePath)
        return true
    }

    private val loaded: Boolean by lazy {
        loadLibrary("whale_hotpath_host", listOf(kernel, bridge, rackBridge, rackProBridge, pinBridge, workerProbe).map { it.path })
    }

    private val g0Loaded: Boolean by lazy { loadLibrary("whale_g0_host", g0Sources + g0Bridge.path) }

    /** T-187：测速桩单独成库，别的测试不用陪它编译。 */
    fun loadG0() {
        check(g0Loaded)
    }

    private val decoderLoaded: Boolean by lazy { loadLibrary("whale_decoder_host", decoderSources + decoderBridge.path) }

    fun loadDecoder() {
        check(decoderLoaded)
    }

    private val spectrumLoaded: Boolean by lazy { loadLibrary("whale_spectrum_host", listOf(spectrumBridge.path)) }

    fun loadSpectrum() {
        check(spectrumLoaded)
    }

    private val earLoaded: Boolean by lazy { loadLibrary("whale_stream_ear_host", listOf(earBridge.path, "-ldl")) }

    fun loadStreamEar() {
        check(earLoaded)
    }

    /** T-227：假的 ONNX Runtime，编成一份单独的库，由 C++ 那边自己按路径打开，和手机上打开真的那份走同一条路。 */
    val mockRuntime: String by lazy {
        val library = outFile(System.mapLibraryName("mock_onnxruntime"))
        compile(listOf("-shared", "-fPIC", "-pthread", "-O1", "-I$cppDir", appFile("src/test/cpp/mock_onnxruntime.cpp").path), library)
        library.absolutePath
    }

    /** 载入主机动态库；同一个 JVM 里只编译、载入一次。 */
    fun load() {
        check(loaded)
    }

    /** 以地址 / 未定义行为 / 泄漏检查编译并运行 C++ 自测，返回（退出码，输出）。 */
    fun runSanitizedSelfTest(): Pair<Int, String> = runSanitized("whale_hotpath_selftest", listOf(kernel.path, selfTest.path))

    /** T-130：同上，机架与改写前实现的逐点对照。 */
    fun runSanitizedRackSelfTest(): Pair<Int, String> = runSanitized("whale_rack_selftest", listOf(rackSelfTest.path))

    /** T-134：同上，浊音 / 清辅音 / 呼吸三路混合。 */
    fun runSanitizedUvbSelfTest(): Pair<Int, String> = runSanitized("whale_uvb_selftest", listOf(uvbSelfTest.path))

    /** T-141：同上，音色检索。 */
    fun runSanitizedIndexSelfTest(): Pair<Int, String> = runSanitized("whale_voice_index_selftest", listOf(indexSelfTest.path))

    /** T-141：同上，输出端的环形缓冲与自适应抖动缓冲。 */
    fun runSanitizedCushionSelfTest(): Pair<Int, String> = runSanitized("whale_output_cushion_selftest", listOf(cushionSelfTest.path))

    /** T-142：同上，提示音与它在录音里的位置。 */
    fun runSanitizedLoopbackSelfTest(): Pair<Int, String> = runSanitized("whale_loopback_meter_selftest", listOf(loopbackSelfTest.path))

    /** T-187：同上，声码器测速桩的两种算法、分活和模拟半精度。 */
    fun runSanitizedG0SelfTest(): Pair<Int, String> = runSanitized("whale_g0_selftest", listOf("-pthread", g0SelfTest.path) + g0Sources)

    /** T-189：同上，整个声码器：对照定义、线程数、保留历史和作废历史。 */
    fun runSanitizedDecoderSelfTest(): Pair<Int, String> = runSanitized("whale_decoder_selftest", listOf("-pthread", decoderSelfTest.path) + decoderSources)

    /** T-189：几条线程抢活的那部分，由线程检查器盯着数据竞争。 */
    fun runDecoderRaceCheck(): Pair<Int, String> {
        val program = outFile("whale_decoder_race")
        compile(listOf("-O1", "-g", "-ffp-contract=off", "-fsanitize=thread", "-pthread", decoderSelfTest.path) + decoderSources, program)
        return run(fixedLayout() + program.absolutePath + "crew", 180)
    }

    /** T-216：真实通道数下，半精度差多少、几次向量运算、全精度单线程多久。 */
    fun runDecoderBench(): Pair<Int, String> {
        val program = outFile("whale_decoder_bench")
        compile(shippedFlags + listOf("-DWHALE_COUNT_STEPS", "-pthread", decoderSelfTest.path) + decoderSources, program)
        return run(listOf(program.absolutePath, "bench"), 300)
    }

    /** T-227：同上，流式耳朵：核对、换手、清零、拒收，和打开途中每一步都失败一次。 */
    fun runSanitizedStreamEarSelfTest(): Pair<Int, String> = runSanitized("whale_stream_ear_selftest", listOf("-pthread") + earSelfTest)

    fun runStreamEarRaceCheck(): Pair<Int, String> {
        val program = outFile("whale_stream_ear_race")
        compile(listOf("-O1", "-g", "-ffp-contract=off", "-fsanitize=thread", "-pthread") + earSelfTest, program)
        return run(fixedLayout() + program.absolutePath + "race", 180)
    }

    fun runStreamEarAllocationCount(): Pair<Int, String> {
        val program = outFile("whale_stream_ear_alloc")
        compile(shippedFlags + countingHeap + listOf("-pthread") + earSelfTest, program)
        return run(listOf(program.absolutePath, "alloc"), 60)
    }

    fun runStreamEarBench(): Pair<Int, String> {
        val program = outFile("whale_stream_ear_bench")
        compile(shippedFlags + listOf("-pthread") + earSelfTest, program)
        return run(listOf(program.absolutePath, "bench"), 60)
    }

    /** T-226：同上，两种频谱前端。[neon] = 跑手机上用的 NEON 那一支。 */
    fun runSanitizedSpectrumSelfTest(neon: Boolean): Pair<Int, String> =
        runSanitized(if (neon) "whale_spectrum_neon_selftest" else "whale_spectrum_selftest", listOf(spectrumSelfTest.path) + if (neon) softNeon else emptyList())

    /** T-226：两种前端各在一条线程上同时算，由线程检查器盯着。 */
    fun runSpectrumRaceCheck(): Pair<Int, String> {
        val program = outFile("whale_spectrum_race")
        compile(listOf("-O1", "-g", "-ffp-contract=off", "-fsanitize=thread", "-pthread", spectrumSelfTest.path), program)
        return run(fixedLayout() + program.absolutePath + "race", 180)
    }

    /** T-226：建好以后再算，一次内存都不许分配。 */
    fun runSpectrumAllocationCount(): Pair<Int, String> {
        val program = outFile("whale_spectrum_alloc")
        compile(shippedFlags + countingHeap + listOf("-pthread", spectrumSelfTest.path), program)
        return run(listOf(program.absolutePath, "alloc"), 60)
    }

    /** T-226：按出货的编译选项量一窗要算多久。 */
    fun runSpectrumBench(): Pair<Int, String> {
        val program = outFile("whale_spectrum_bench")
        compile(shippedFlags + listOf("-pthread", spectrumSelfTest.path), program)
        return run(listOf(program.absolutePath, "bench"), 60)
    }

    /** T-205：同上，播放线程上的人声后级。 */
    fun runSanitizedRackProSelfTest(): Pair<Int, String> = runSanitized("whale_rack_pro_selftest", listOf(rackProSelfTest.path))

    /** T-205：控制线程和播放线程同时跑，由线程检查器盯着数据竞争。 */
    fun runRackProRaceCheck(): Pair<Int, String> {
        val program = outFile("whale_rack_pro_race")
        compile(listOf("-O1", "-g", "-ffp-contract=off", "-fsanitize=thread", "-pthread", rackProSelfTest.path), program)
        return run(fixedLayout() + program.absolutePath + "race", 180)
    }

    /** T-205：把 malloc / free / new / delete 都数一遍，预热之后一次都不许有。 */
    fun runRackProAllocationCount(): Pair<Int, String> {
        val program = outFile("whale_rack_pro_alloc")
        compile(shippedFlags + countingHeap + listOf("-pthread", rackProSelfTest.path), program)
        return run(listOf(program.absolutePath, "alloc"), 60)
    }

    /** T-205：按出货的编译选项量一块 20 毫秒要算多久。 */
    fun runRackProBench(): Pair<Int, String> {
        val program = outFile("whale_rack_pro_bench")
        compile(shippedFlags + listOf("-pthread", rackProSelfTest.path), program)
        return run(listOf(program.absolutePath, "bench"), 60)
    }

    /** T-130：机架改写前后的单块耗时；[flags] 取 -O0 时等于以前预览包的编译方式。 */
    fun runRackBench(name: String, flags: List<String>): Pair<Int, String> {
        val program = outFile("whale_rack_bench_$name")
        compile(flags + rackSelfTest.path, program)
        return run(listOf(program.absolutePath, "bench"), 120)
    }

    /** 把 malloc / free / new / delete 都换成会计数的。 */
    private val countingHeap =
        listOf("-DCOUNT_ALLOCATIONS", listOf("malloc", "calloc", "realloc", "free").joinToString(",", prefix = "-Wl,") { "--wrap=$it" })

    private fun runSanitized(name: String, sources: List<String>): Pair<Int, String> {
        val program = outFile(name)
        compile(
            listOf(
                "-O1", "-g", "-fno-omit-frame-pointer", "-ffp-contract=off",
                "-fsanitize=address,undefined,float-cast-overflow", "-fno-sanitize-recover=all",
            ) + sources,
            program,
        )
        return run(fixedLayout() + program.absolutePath, 180)
    }

    /** 关掉地址随机化：部分内核的随机化位数会与检查器的影子内存撞车，与被测代码无关。 */
    private fun fixedLayout(): List<String> {
        val arch = if (System.getProperty("os.arch") == "amd64") "x86_64" else System.getProperty("os.arch")
        return if (File("/usr/bin/setarch").canExecute()) listOf("/usr/bin/setarch", arch, "-R") else emptyList()
    }

    /** 绕过 Gradle 对 System.out 的截留，直接写进 CI 日志，方便审查时核对。 */
    fun note(text: String) {
        FileOutputStream(FileDescriptor.out).write("$text\n".toByteArray())
    }

    private fun outFile(name: String) = File(outDir, name).also { it.deleteOnExit() }

    private fun compile(arguments: List<String>, output: File) {
        val command = listOf(compiler, "-std=c++17") + warnings + listOf("-I$cppDir") + arguments + listOf("-o", output.path)
        val (exit, log) = run(command, 180)
        if (exit != 0) throw AssertionError("C++ 编译失败（$exit）：${command.joinToString(" ")}\n$log")
        if (log.isNotBlank()) note("[T-122] 编译告警：\n$log")
    }

    private fun run(command: List<String>, seconds: Long): Pair<Int, String> {
        val log = File.createTempFile("whale-hotpath", ".log")
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw AssertionError("超过 $seconds 秒没有结束：${command.joinToString(" ")}\n${log.readText()}")
            }
            return process.exitValue() to log.readText()
        } finally {
            log.delete()
        }
    }
}
