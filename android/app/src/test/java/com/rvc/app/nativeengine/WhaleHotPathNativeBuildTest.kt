/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-122：热路径的内存安全自测，以及「不新增 .so、逐位一致、零分配、只批量跨 JNI」的源码守卫。 */
class WhaleHotPathNativeBuildTest {
    private fun text(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")

    /** 去掉注释，避免守卫被说明文字误伤。 */
    private fun code(rel: String) = text(rel).replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    private val kernel by lazy { code("src/main/cpp/whale_audio_hotpath.cpp") }
    private val bridge by lazy { code("src/main/cpp/whale_audio_hotpath_jni.cpp") }

    @Test fun sanitizersFindNoOutOfBoundsAccessLeakOrUndefinedBehaviour() {
        val (exit, log) = HostNativeBuild.runSanitizedSelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("hotpath selftest OK"))
        HostNativeBuild.note("[T-122] ${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }

    @Test fun hotPathShipsInsideTheExistingLibraryWithExactMathFlags() {
        val cmake = text("src/main/cpp/CMakeLists.txt")
        val target = cmake.substringAfter("add_library(whale_dsp SHARED").substringBefore(")")
        for (source in listOf("whale_dsp_jni.cpp", "cpu_pin.cpp", "whale_audio_hotpath.cpp", "whale_audio_hotpath_jni.cpp")) {
            assertTrue("$source 编进 libwhale_dsp.so", target.contains(source))
        }
        assertEquals("不新增 .so", 3, Regex("add_library\\(").findAll(cmake).count())
        val flags = HostNativeBuild.shippedFlags
        assertTrue("debug 变体也要开优化", flags.contains("-O3"))
        assertTrue("禁止 FMA 合并，保证逐位一致", flags.contains("-ffp-contract=off"))
        val options = cmake.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        for (unsafe in listOf("-ffast-math", "-Ofast", "-funsafe-math", "-ffp-contract=fast")) assertFalse(unsafe, options.contains(unsafe))
        assertTrue(options.contains("-march=armv8-a"))
        assertTrue(options.contains("-Wl,-z,max-page-size=16384"))
    }

    @Test fun kernelsNeverAllocateAndTheBridgeOnlyBorrowsArrays() {
        for (banned in listOf("malloc", "calloc", "std::vector", "std::string", "std::unique_ptr", "std::function", "std::mutex", "throw ")) {
            assertFalse("内核不得使用 $banned", kernel.contains(banned))
            assertFalse("JNI 桥不得使用 $banned", bridge.contains(banned))
        }
        val allocation = Regex("\\bnew\\b")
        assertFalse(allocation.containsMatchIn(kernel))
        assertFalse(allocation.containsMatchIn(bridge))
        for (copying in listOf("GetFloatArrayElements", "NewFloatArray", "NewGlobalRef", "FindClass", "GetMethodID", "FastNative", "CriticalNative")) {
            assertFalse("JNI 桥不得使用 $copying", bridge.contains(copying))
        }
        // T-130：借用类搬到共用头文件，机架桥也用它；两座桥自己都不碰 Critical。
        val borrow = code("src/main/cpp/whale_jni_arrays.hpp")
        assertEquals("借用只有一个入口", 1, Regex("GetPrimitiveArrayCritical\\(").findAll(borrow).count())
        assertEquals("归还只有一个出口（析构）", 1, Regex("ReleasePrimitiveArrayCritical\\(").findAll(borrow).count())
        for (user in listOf(bridge, code("src/main/cpp/whale_dsp_jni.cpp"))) {
            assertTrue(user.contains("using whale_jni::BorrowedFloats;"))
            assertFalse("只能经借用类拿指针", user.contains("PrimitiveArrayCritical("))
        }
        assertFalse("内核不依赖 JNI", kernel.contains("jni.h") || code("src/main/cpp/whale_audio_hotpath.hpp").contains("jni.h"))
    }

    @Test fun everyKotlinExternalHasExactlyOneMatchingJniSymbol() {
        val kotlin = code("src/main/java/com/rvc/app/nativeengine/WhaleHotPath.kt")
        val externals = Regex("external fun (\\w+)\\(").findAll(kotlin).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("nativeResample", "nativeSolaSplice", "nativeFixedFade", "nativeFrameRms", "nativeFrameGains", "nativeDecibelRamp"),
            externals,
        )
        val exported = Regex("Java_com_rvc_app_nativeengine_WhaleHotPath_(\\w+)\\(").findAll(bridge).map { it.groupValues[1] }.toList()
        assertEquals(externals, exported)
        assertTrue("拒绝码两边一致", kotlin.contains("const val REJECTED = Int.MIN_VALUE"))
        assertTrue(code("src/main/cpp/whale_audio_hotpath.hpp").contains("kRejected = std::numeric_limits<std::int32_t>::min()"))
    }
}
