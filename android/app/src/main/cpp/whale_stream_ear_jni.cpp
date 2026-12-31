/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// com.rvc.app.nativeengine.StreamEarNative 的 JNI 桥，函数签名须与 StreamEar.kt 同步。
//
// ONNX Runtime 用的就是应用里已经带着的那一份 libonnxruntime.so：按名字打开（Java 那边装过了就是同一份），
// 从它公开的 OrtGetApiBase 取函数表。没有新的库，也没有新的依赖。
// 过 JNI 的只有一段声音和十五行特征，都是区段拷贝；状态一直留在 C++ 这边。
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <limits>
#include <new>
#include <string>

#include "whale_jni_arrays.hpp"
#include "whale_stream_ear.hpp"

namespace {

using whale_ear::Outcome;
using whale_ear::StreamEar;
using whale_jni::lengthOf;

/** 与 Kotlin WhaleHotPath.REJECTED 相同：参数不对，什么都没有动过。 */
constexpr jint kRejected = std::numeric_limits<jint>::min();

std::atomic<jint> alive{0};

StreamEar* at(jlong handle) noexcept { return reinterpret_cast<StreamEar*>(static_cast<std::intptr_t>(handle)); }

/** 取回来的库不关：它和 Java 那边是同一份，整个进程都在用。 */
const whale_ort::Base* baseOf(const char* library, std::string& why) {
    void* const opened = dlopen(library, RTLD_NOW | RTLD_LOCAL);
    if (opened == nullptr) {
        const char* reason = dlerror();
        why = std::string("ONNX Runtime 打不开：") + (reason != nullptr ? reason : library);
        return nullptr;
    }
    void* const symbol = dlsym(opened, "OrtGetApiBase");
    if (symbol == nullptr) {
        why = "ONNX Runtime 里没有 OrtGetApiBase";
        return nullptr;
    }
    const whale_ort::Base* (*get)() = nullptr;
    std::memcpy(&get, &symbol, sizeof get);
    return get();
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeAlive(JNIEnv*, jobject) {
    return alive.load(std::memory_order_relaxed);
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeOpen(
    JNIEnv* env, jobject, jstring library, jstring model, jint threads, jbyteArray why) {
    if (library == nullptr || model == nullptr || threads < 1) return 0;
    const char* const libraryName = env->GetStringUTFChars(library, nullptr);
    const char* const modelPath = libraryName != nullptr ? env->GetStringUTFChars(model, nullptr) : nullptr;
    StreamEar* ear = nullptr;
    if (modelPath != nullptr) {
        try {
            std::string reason;
            if (const whale_ort::Base* const base = baseOf(libraryName, reason)) ear = StreamEar::open(base, modelPath, threads, reason).release();
            // 原因按字节带回去，由 Kotlin 按 UTF-8 读：模型里的名字什么字都可能有，直接建 Java 字符串会被检查器拦下。
            const jsize room = std::min<jsize>(lengthOf(env, why), static_cast<jsize>(std::min<std::size_t>(reason.size(), 4096)));
            if (room > 0) env->SetByteArrayRegion(why, 0, room, reinterpret_cast<const jbyte*>(reason.data()));
        } catch (const std::bad_alloc&) {
            // 连原因都写不下：返回 0，那一头按「内存不够」说。
        }
        env->ReleaseStringUTFChars(model, modelPath);
    }
    if (libraryName != nullptr) env->ReleaseStringUTFChars(library, libraryName);
    if (ear != nullptr) alive.fetch_add(1, std::memory_order_relaxed);
    return static_cast<jlong>(reinterpret_cast<std::intptr_t>(ear));
}

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeStep(
    JNIEnv* env, jobject, jlong handle, jfloatArray pcm, jint from, jfloatArray out, jint to) {
    if (handle == 0 || from < 0 || to < 0 || lengthOf(env, pcm) - from < whale_ear::kAudio || lengthOf(env, out) - to < whale_ear::kFeatures) {
        return kRejected;
    }
    StreamEar* const ear = at(handle);
    env->GetFloatArrayRegion(pcm, from, whale_ear::kAudio, ear->audio());
    const Outcome outcome = ear->step();
    if (outcome != Outcome::Ok) return static_cast<jint>(outcome);
    env->SetFloatArrayRegion(out, to, whale_ear::kFeatures, ear->features());
    return static_cast<jint>(std::min<std::int64_t>(ear->runUs() + ear->checkUs(), std::numeric_limits<jint>::max()));
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeReset(JNIEnv*, jobject, jlong handle) {
    return handle != 0 && at(handle)->reset() ? JNI_TRUE : JNI_FALSE;
}

/** 依次是：几对状态、一份状态多少字节、上一步模型算了多少微秒、检查用了多少微秒。 */
extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeFacts(JNIEnv* env, jobject, jlong handle, jlongArray into) {
    if (handle == 0 || into == nullptr || env->GetArrayLength(into) < 4) return;
    const StreamEar* const ear = at(handle);
    const jlong facts[4] = {static_cast<jlong>(ear->states()), static_cast<jlong>(ear->bankBytes()), static_cast<jlong>(ear->runUs()), static_cast<jlong>(ear->checkUs())};
    env->SetLongArrayRegion(into, 0, 4, facts);
}

extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_StreamEarNative_nativeClose(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return;
    delete at(handle);
    alive.fetch_sub(1, std::memory_order_relaxed);
}
