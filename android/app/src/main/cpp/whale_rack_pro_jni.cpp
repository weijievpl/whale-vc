/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// com.rvc.app.rack.RackStage 的 JNI 桥。
//
// 样本走建的时候就定下来的一块直接缓冲区：播放线程只把长度和两个数字传过来，不借 Java 数组、不建任何对象。
// 参数、对比、读数走控制线程的另外几个入口，由 Kotlin 一侧排队，和销毁不会撞在一起。
#include <jni.h>

#include <array>
#include <cstdint>
#include <new>

#include "whale_rack_pro.hpp"

namespace {

using namespace whale_dsp::pro;

struct Stage {
    explicit Stage(std::size_t maxFrames) : rack(maxFrames) {}
    RackPro rack;
    float* samples = nullptr;
    /** 缓冲区的强引用跟着这个对象走，地址在销毁之前一直有效。 */
    jobject buffer = nullptr;
};

inline Stage* fromHandle(jlong handle) {
    return reinterpret_cast<Stage*>(static_cast<std::intptr_t>(handle));
}

}  // namespace

/** 返回 0 = 建不起来：采样率不对、不是直接缓冲区、没对齐、放不下，或者内存不够。 */
extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_rack_RackStage_nativeOpen(JNIEnv* env, jobject, jobject buffer, jint sampleRate, jint maxFrames) {
    if (buffer == nullptr || sampleRate != static_cast<jint>(kSampleRate) || maxFrames <= 0 ||
        maxFrames > static_cast<jint>(kMaxFrames))
        return 0;
    void* const address = env->GetDirectBufferAddress(buffer);
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (address == nullptr || capacity < static_cast<jlong>(maxFrames) * static_cast<jlong>(sizeof(float)) ||
        reinterpret_cast<std::uintptr_t>(address) % alignof(float) != 0)
        return 0;
    Stage* const stage = new (std::nothrow) Stage(static_cast<std::size_t>(maxFrames));
    if (stage == nullptr) return 0;
    stage->buffer = env->NewGlobalRef(buffer);
    if (stage->buffer == nullptr) {
        delete stage;
        return 0;
    }
    stage->samples = static_cast<float*>(address);
    return static_cast<jlong>(reinterpret_cast<std::intptr_t>(stage));
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_rack_RackStage_nativeClose(JNIEnv* env, jobject, jlong handle) {
    Stage* const stage = fromHandle(handle);
    if (stage == nullptr) return;
    env->DeleteGlobalRef(stage->buffer);
    delete stage;
}

/** 控制线程：整份参数。有一个数不对就整份不收，继续用原来的。 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_rack_RackStage_nativePublish(JNIEnv* env, jobject, jlong handle, jfloatArray values,
                                              jint revision, jlong applyAt) {
    if (handle == 0 || values == nullptr || env->GetArrayLength(values) != static_cast<jsize>(kValueCount)) return JNI_FALSE;
    std::array<jfloat, kValueCount> numbers{};
    env->GetFloatArrayRegion(values, 0, static_cast<jsize>(kValueCount), numbers.data());
    Program program;
    if (!design(numbers.data(), numbers.size(), &program)) return JNI_FALSE;
    program.revision = revision;
    program.applyAt = applyAt;
    fromHandle(handle)->rack.publish(program);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_rack_RackStage_nativeCompare(JNIEnv*, jobject, jlong handle, jint epoch, jint side, jboolean match) {
    if (handle == 0 || side < static_cast<jint>(kCommitted) || side > static_cast<jint>(kPolished)) return;
    fromHandle(handle)->rack.compare(static_cast<std::uint32_t>(epoch), static_cast<Side>(side), match != JNI_FALSE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_rack_RackStage_nativeShed(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) fromHandle(handle)->rack.shed();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_rack_RackStage_nativeStatus(JNIEnv* env, jobject, jlong handle, jintArray out) {
    if (handle == 0 || out == nullptr || env->GetArrayLength(out) != static_cast<jsize>(kReadingCount)) return JNI_FALSE;
    std::array<jint, kReadingCount> readings{};
    fromHandle(handle)->rack.status(readings.data());
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(kReadingCount), readings.data());
    return JNI_TRUE;
}

/** 播放线程：缓冲区里的前 frames 个样本原地处理。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_rack_RackStage_nativeRun(JNIEnv*, jobject, jlong handle, jint frames, jint generation, jlong position) {
    if (handle == 0 || frames <= 0) return static_cast<jint>(whale_dsp::kStatusInvalidArgument);
    Stage* const stage = fromHandle(handle);
    return static_cast<jint>(stage->rack.process(stage->samples, static_cast<std::size_t>(frames), generation, position));
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_rack_RackStage_nativeHush(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) fromHandle(handle)->rack.hush();
}
