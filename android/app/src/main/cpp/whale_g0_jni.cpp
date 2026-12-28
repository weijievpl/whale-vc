/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0：com.rvc.app.nativeengine.G0Native 的 JNI 桥，签名须与 G0Native.kt 同步。
// 句柄由 Kotlin 那边一个线程用、用完就关，不跨线程共享。
#include <jni.h>

#include <chrono>
#include <cstddef>
#include <new>
#include <vector>

#include "whale_g0_stage.hpp"

namespace {

using whale_g0::Engine;

constexpr int kFloatKind = 0;
constexpr int kHalfKind = 1;
constexpr int kMaxWorkers = 8;
constexpr int kMaxRounds = 32;
constexpr int kMaxPositions = 20'000;
constexpr jint kOk = 0;
constexpr jint kUnsupported = -1;
constexpr jint kBadInput = -2;
constexpr jint kNoMemory = -3;

const Engine* engineOf(jint kind) noexcept {
    if (kind == kFloatKind) return &whale_g0::floatEngine();
    if (kind == kHalfKind && (whale_g0::features() & 1) != 0) return whale_g0::halfEngine();
    return nullptr;
}

struct Bench {
    whale_g0::StageSpec spec{};
    std::vector<float> weight;
    std::vector<float> bias;
    whale_g0::Compiled* made[2][2] = {};
};

Bench* benchOf(jlong handle) noexcept { return reinterpret_cast<Bench*>(handle); }

long long nowNs() noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeFeatures(JNIEnv*, jobject) {
    return whale_g0::features();
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeOpen(
    JNIEnv* env, jobject, jint channels, jintArray taps, jintArray dilations, jfloatArray weight, jfloatArray bias) {
    if (channels < whale_g0::kChannelStep || channels > 512 || channels % whale_g0::kChannelStep != 0 || taps == nullptr || dilations == nullptr ||
        weight == nullptr || bias == nullptr || env->GetArrayLength(taps) != whale_g0::kConvs ||
        env->GetArrayLength(dilations) != whale_g0::kConvs || env->GetArrayLength(bias) != whale_g0::kConvs * channels) {
        return 0;
    }
    jint k[whale_g0::kConvs];
    jint d[whale_g0::kConvs];
    env->GetIntArrayRegion(taps, 0, whale_g0::kConvs, k);
    env->GetIntArrayRegion(dilations, 0, whale_g0::kConvs, d);
    long long want = 0;
    for (int i = 0; i < whale_g0::kConvs; ++i) {
        if ((k[i] != 3 && k[i] != 7 && k[i] != 11) || d[i] < 1 || d[i] > 5) return 0;
        want += static_cast<long long>(k[i]) * channels * channels;
    }
    if (env->GetArrayLength(weight) != want) return 0;
    auto* bench = new (std::nothrow) Bench();
    if (bench == nullptr) return 0;
    try {
        bench->weight.resize(static_cast<std::size_t>(want));
        bench->bias.resize(static_cast<std::size_t>(whale_g0::kConvs) * static_cast<std::size_t>(channels));
    } catch (const std::bad_alloc&) {
        delete bench;
        return 0;
    }
    env->GetFloatArrayRegion(weight, 0, static_cast<jsize>(want), bench->weight.data());
    env->GetFloatArrayRegion(bias, 0, whale_g0::kConvs * channels, bench->bias.data());
    bench->spec.channels = channels;
    const float* at = bench->weight.data();
    for (int i = 0; i < whale_g0::kConvs; ++i) {
        bench->spec.conv[i] = {k[i], d[i], at, bench->bias.data() + static_cast<std::ptrdiff_t>(i) * channels};
        at += static_cast<std::ptrdiff_t>(k[i]) * channels * channels;
    }
    return reinterpret_cast<jlong>(bench);
}

/** 把权重换成内核要的摆法，返回用了多少纳秒；芯片不支持返回 -1，内存不够返回 -3。 */
extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeCompile(JNIEnv*, jobject, jlong handle, jint kind, jint method) {
    Bench* bench = benchOf(handle);
    if (bench == nullptr || method < 0 || method > 1) return kBadInput;
    const Engine* engine = engineOf(kind);
    if (engine == nullptr) return kUnsupported;
    whale_g0::Compiled*& slot = bench->made[kind][method];
    if (slot != nullptr) return 0;
    const long long from = nowNs();
    slot = engine->compile(bench->spec, static_cast<whale_g0::Method>(method));
    return slot == nullptr ? kNoMemory : nowNs() - from;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeWeightBytes(JNIEnv*, jobject, jlong handle, jint kind, jint method) {
    const Bench* bench = benchOf(handle);
    const Engine* engine = engineOf(kind);
    if (bench == nullptr || engine == nullptr || method < 0 || method > 1 || bench->made[kind][method] == nullptr) return 0;
    return engine->bytes(bench->made[kind][method]);
}

/**
 * 整级从头到尾算 times.length 遍，每遍的用时写进 times。[cores] 一个线程一个核，小核排在最后 smalls 个；核号是负数就不绑。
 * 所有线程都是新开的，调用方自己的绑核不受影响。
 */
extern "C" JNIEXPORT jint JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeRun(
    JNIEnv* env, jobject, jlong handle, jint kind, jint method, jfloatArray input, jint positions, jintArray cores, jint smalls,
    jint budgetBytes, jlongArray times, jfloatArray output) {
    Bench* bench = benchOf(handle);
    if (bench == nullptr || method < 0 || method > 1 || input == nullptr || cores == nullptr || times == nullptr || output == nullptr) return kBadInput;
    const Engine* engine = engineOf(kind);
    if (engine == nullptr) return kUnsupported;
    const jsize workers = env->GetArrayLength(cores);
    const jsize rounds = env->GetArrayLength(times);
    if (bench->made[kind][method] == nullptr || positions < 1 || positions > kMaxPositions || workers < 1 || workers > kMaxWorkers ||
        smalls < 0 || smalls > workers || rounds < 1 || rounds > kMaxRounds || budgetBytes < 1 || budgetBytes > (16 << 20)) {
        return kBadInput;
    }
    const jsize count = static_cast<jsize>(positions) * bench->spec.channels;
    if (env->GetArrayLength(input) != count || env->GetArrayLength(output) != count) return kBadInput;

    whale_g0::Work* work = engine->open(bench->made[kind][method], positions, workers, budgetBytes);
    if (work == nullptr) return kNoMemory;
    jint pins[kMaxWorkers] = {};
    env->GetIntArrayRegion(cores, 0, workers, pins);
    long long spent[kMaxRounds] = {};
    try {
        std::vector<float> samples(static_cast<std::size_t>(count));
        env->GetFloatArrayRegion(input, 0, count, samples.data());
        engine->load(work, samples.data());

        whale_g0::runCrew(*engine, work, pins, workers, smalls, spent, rounds);
        engine->store(work, samples.data());
        env->SetFloatArrayRegion(output, 0, count, samples.data());
        for (jsize i = 0; i < rounds; ++i) {
            const jlong each = spent[i];
            env->SetLongArrayRegion(times, i, 1, &each);
        }
    } catch (const std::bad_alloc&) {
        engine->close(work);
        return kNoMemory;
    }
    engine->close(work);
    return kOk;
}

extern "C" JNIEXPORT void JNICALL Java_com_rvc_app_nativeengine_G0Native_nativeClose(JNIEnv*, jobject, jlong handle) {
    Bench* bench = benchOf(handle);
    if (bench == nullptr) return;
    for (jint kind = 0; kind < 2; ++kind) {
        const Engine* engine = engineOf(kind);
        for (int method = 0; engine != nullptr && method < 2; ++method) engine->release(bench->made[kind][method]);
    }
    delete bench;
}
