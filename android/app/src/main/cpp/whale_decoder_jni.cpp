/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189：com.rvc.app.nativeengine.DecoderNative 的 JNI 桥，签名须与 DecoderNative.kt 同步。
// 句柄同时只能有一条线程用；关闭之后不许再碰，由 Kotlin 那边保证。
#include <jni.h>

#include <cstddef>
#include <cstdint>

#include "whale_decoder.hpp"

namespace {

using whale_decoder::kBadInput;
using whale_decoder::kMaxFrames;
using whale_decoder::kMaxStages;
using whale_decoder::Shape;

constexpr jsize kShapeHead = 5;  // 采样率、特征通道、第一层通道、一次最多几帧、几级

whale_decoder::Decoder* decoderOf(jlong handle) noexcept { return reinterpret_cast<whale_decoder::Decoder*>(handle); }

bool readShape(JNIEnv* env, jintArray from, Shape* shape) {
    jint v[kShapeHead + 3 * kMaxStages] = {};
    if (from == nullptr) return false;
    const jsize count = env->GetArrayLength(from);
    if (count < kShapeHead || count > kShapeHead + 3 * kMaxStages || (count - kShapeHead) % 3 != 0) return false;
    env->GetIntArrayRegion(from, 0, count, v);
    if (v[4] != (count - kShapeHead) / 3) return false;
    *shape = Shape{};
    shape->rate = v[0];
    shape->features = v[1];
    shape->first = v[2];
    shape->frames = v[3];
    shape->stages = v[4];
    for (int i = 0; i < shape->stages; ++i) shape->stage[i] = {v[kShapeHead + 3 * i], v[kShapeHead + 3 * i + 1], v[kShapeHead + 3 * i + 2]};
    return true;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeHalfReady(JNIEnv*, jobject) {
    return whale_decoder::halfReady() ? JNI_TRUE : JNI_FALSE;
}

/** 这种结构要多少个单精度数、多少个半精度数；结构不认识返回 false。 */
extern "C" JNIEXPORT jboolean JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeMeasure(JNIEnv* env, jobject, jintArray shape, jlongArray counts) {
    Shape s{};
    long long floats = 0;
    long long halves = 0;
    if (counts == nullptr || env->GetArrayLength(counts) != 2 || !readShape(env, shape, &s) || !whale_decoder::measure(s, &floats, &halves)) return JNI_FALSE;
    const jlong out[2] = {floats, halves};
    env->SetLongArrayRegion(counts, 0, 2, out);
    return JNI_TRUE;
}

/** 权重只在这里读，返回之后 data 就可以丢。失败返回 0，原因写进 code[0]。 */
extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeOpen(
    JNIEnv* env, jobject, jint kind, jintArray shape, jobject data, jint floatsAt, jint halvesAt, jint workers, jint budgetBytes, jintArray code) {
    if (code == nullptr || env->GetArrayLength(code) != 1) return 0;
    jint result = kBadInput;
    whale_decoder::Decoder* decoder = nullptr;
    Shape s{};
    long long floats = 0;
    long long halves = 0;
    const auto* bytes = data == nullptr ? nullptr : static_cast<const unsigned char*>(env->GetDirectBufferAddress(data));
    const jlong size = data == nullptr ? 0 : env->GetDirectBufferCapacity(data);
    if (bytes != nullptr && (kind == whale_decoder::kFloat || kind == whale_decoder::kHalf) && readShape(env, shape, &s) &&
        whale_decoder::measure(s, &floats, &halves) && floatsAt >= 0 && halvesAt >= 0 && floatsAt + 4 * floats <= size && halvesAt + 2 * halves <= size &&
        reinterpret_cast<std::uintptr_t>(bytes + floatsAt) % 4 == 0 && reinterpret_cast<std::uintptr_t>(bytes + halvesAt) % 2 == 0) {
        const whale_decoder::Weights weights{
            reinterpret_cast<const float*>(bytes + floatsAt), floats, reinterpret_cast<const unsigned short*>(bytes + halvesAt), halves};
        int why = 0;
        decoder = whale_decoder::open(static_cast<whale_decoder::Kind>(kind), s, weights, workers, budgetBytes, &why);
        result = why;
    }
    env->SetIntArrayRegion(code, 0, 1, &result);
    return reinterpret_cast<jlong>(decoder);
}

/**
 * features 是直接内存，[通道][stride] 个 float；pitch 从 pitchAt 起取 frames 个。
 * 成功时把 (frames − skip) × 480 个样本写到 out 的 outAt 起，返回 0（从头算的）或 1（接着上一块算的）；失败返回负数，out 不动。
 */
extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeDecode(
    JNIEnv* env, jobject, jlong handle, jobject features, jint channels, jint stride, jint from, jint frames, jint keep, jfloatArray pitch, jint pitchAt,
    jfloat phase, jlong start, jlong lineage, jfloat noise, jint skip, jfloatArray out, jint outAt) {
    whale_decoder::Decoder* decoder = decoderOf(handle);
    if (decoder == nullptr) return kBadInput;
    float hz[kMaxFrames];
    const auto* z = features == nullptr ? nullptr : static_cast<const float*>(env->GetDirectBufferAddress(features));
    if (z == nullptr || pitch == nullptr || out == nullptr || channels < 1 || stride < 1 || frames < 1 || frames > kMaxFrames || pitchAt < 0 || skip < 0 ||
        skip >= frames || outAt < 0 || env->GetDirectBufferCapacity(features) < 4LL * channels * stride || pitchAt > env->GetArrayLength(pitch) - frames ||
        outAt > env->GetArrayLength(out) - (frames - skip) * whale_decoder::kOutputPerFrame) {
        whale_decoder::forget(*decoder);
        return kBadInput;
    }
    env->GetFloatArrayRegion(pitch, pitchAt, frames, hz);
    const float* audio = nullptr;
    const int code = whale_decoder::decode(*decoder, {z, stride, from, frames, keep, hz, phase, start, noise, false}, lineage, &audio);
    if (code >= 0) {
        env->SetFloatArrayRegion(out, outAt, (frames - skip) * whale_decoder::kOutputPerFrame, audio + static_cast<std::ptrdiff_t>(skip) * whale_decoder::kOutputPerFrame);
    }
    return code;
}

extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeForget(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) whale_decoder::forget(*decoderOf(handle));
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeBytes(JNIEnv*, jobject, jlong handle) {
    return handle == 0 ? 0 : whale_decoder::bytes(*decoderOf(handle));
}

extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeSpent(JNIEnv* env, jobject, jlong handle, jlongArray nanos) {
    if (handle == 0 || nanos == nullptr || env->GetArrayLength(nanos) != whale_decoder::kMaxGroups) return;
    long long all[whale_decoder::kMaxGroups] = {};
    whale_decoder::spent(*decoderOf(handle), all, whale_decoder::kMaxGroups);
    jlong out[whale_decoder::kMaxGroups] = {};
    for (int i = 0; i < whale_decoder::kMaxGroups; ++i) out[i] = all[i];
    env->SetLongArrayRegion(nanos, 0, whale_decoder::kMaxGroups, out);
}

extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_DecoderNative_nativeClose(JNIEnv*, jobject, jlong handle) {
    whale_decoder::close(decoderOf(handle));
}
