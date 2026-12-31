/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// com.rvc.app.nativeengine.SpectrumNative 的 JNI 桥，函数签名须与 SpectrumKernel.kt 同步。
//
// 每个句柄是一块独立的工作区，两条线程各开各的。数组用区段拷贝进出，不用 GetPrimitiveArrayCritical：
// 一窗要算零点几毫秒，借用数组期间垃圾回收换不了线程，会连累别的线程（包括实时线程）等着进 JNI；拷一遍只要几微秒。
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <limits>
#include <new>

#include "whale_jni_arrays.hpp"
#include "whale_spectrum.hpp"

namespace {

using whale_jni::lengthOf;
using whale_spectrum::AstraMel;
using whale_spectrum::KaldiFbank;

/** 与 Kotlin WhaleHotPath.REJECTED 相同：参数不对，out 没有动过。 */
constexpr jint kRejected = std::numeric_limits<jint>::min();

/** 现在开着几块，单测拿它查有没有漏放的。 */
std::atomic<jint> alive{0};

template <typename T>
jlong opened() noexcept {
    T* const made = new (std::nothrow) T();
    if (made != nullptr) alive.fetch_add(1, std::memory_order_relaxed);
    return static_cast<jlong>(reinterpret_cast<std::intptr_t>(made));
}

template <typename T>
T* at(jlong handle) noexcept {
    return reinterpret_cast<T*>(static_cast<std::intptr_t>(handle));
}

template <typename T>
void closed(jlong handle) noexcept {
    if (handle == 0) return;
    delete at<T>(handle);
    alive.fetch_sub(1, std::memory_order_relaxed);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_SpectrumNative_nativeAlive(JNIEnv*, jobject) {
    return alive.load(std::memory_order_relaxed);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_SpectrumNative_nativeOpenMel(JNIEnv*, jobject) {
    return opened<AstraMel>();
}

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_SpectrumNative_nativeMel(
    JNIEnv* env, jobject, jlong handle, jfloatArray pcm, jfloatArray out, jint stride) {
    const jsize samples = lengthOf(env, pcm);
    if (handle == 0 || samples < 0 || stride < AstraMel::frames(samples) ||
        static_cast<std::int64_t>(stride) * AstraMel::kBands > lengthOf(env, out)) {
        return kRejected;
    }
    return at<AstraMel>(handle)->run(
        samples, [&](int from, int count, float* to) { env->GetFloatArrayRegion(pcm, from, count, to); },
        [&](int first, int count, const float* mel) {
            if (count == stride) {
                env->SetFloatArrayRegion(out, 0, AstraMel::kBands * count, mel);
                return;
            }
            for (int m = 0; m < AstraMel::kBands; ++m) {
                env->SetFloatArrayRegion(out, m * stride + first, count, mel + m * count);
            }
        });
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_nativeengine_SpectrumNative_nativeCloseMel(JNIEnv*, jobject, jlong handle) {
    closed<AstraMel>(handle);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_SpectrumNative_nativeOpenFbank(JNIEnv*, jobject) {
    return opened<KaldiFbank>();
}

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_SpectrumNative_nativeFbank(
    JNIEnv* env, jobject, jlong handle, jfloatArray pcm, jint from, jfloatArray out) {
    constexpr jsize kValues = KaldiFbank::kFrames * KaldiFbank::kBands;
    if (handle == 0 || from < 0 || lengthOf(env, pcm) - from < KaldiFbank::kSamples || lengthOf(env, out) < kValues) {
        return kRejected;
    }
    KaldiFbank* const front = at<KaldiFbank>(handle);
    env->GetFloatArrayRegion(pcm, from, KaldiFbank::kSamples, front->samples());
    front->run();
    env->SetFloatArrayRegion(out, 0, kValues, front->features());
    return KaldiFbank::kFrames;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_nativeengine_SpectrumNative_nativeCloseFbank(JNIEnv*, jobject, jlong handle) {
    closed<KaldiFbank>(handle);
}
