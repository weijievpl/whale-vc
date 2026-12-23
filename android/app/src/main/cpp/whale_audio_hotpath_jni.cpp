/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// com.rvc.app.nativeengine.WhaleHotPath 的 JNI 桥：每个内核每块只跨一次 JNI，
// 数组零拷贝借用，不分配堆内存、不持有任何句柄。函数签名须与 WhaleHotPath.kt 同步。
#include <jni.h>

#include <cstdint>

#include "whale_audio_hotpath.hpp"

namespace {

using whale_hotpath::kMaxSamples;
using whale_hotpath::kRejected;

constexpr jint kDone = 0;

/**
 * 借出 Java 数组的直接指针，析构时归还。持有期间不得再调其他 JNI 函数、不得阻塞，
 * 所以全部长度校验都在借用之前做完。只读数组用 JNI_ABORT 归还（不写回）。
 */
class BorrowedFloats {
public:
    BorrowedFloats(JNIEnv* env, jfloatArray array, jint releaseMode) noexcept
        : env_(env), array_(array), releaseMode_(releaseMode),
          data_(array == nullptr ? nullptr
                                 : static_cast<float*>(env->GetPrimitiveArrayCritical(array, nullptr))) {}
    ~BorrowedFloats() {
        if (data_ != nullptr) env_->ReleasePrimitiveArrayCritical(array_, data_, releaseMode_);
    }
    BorrowedFloats(const BorrowedFloats&) = delete;
    BorrowedFloats& operator=(const BorrowedFloats&) = delete;

    float* get() const noexcept { return data_; }

private:
    JNIEnv* env_;
    jfloatArray array_;
    jint releaseMode_;
    float* data_;
};

/** 空引用按 −1 处理，后面的长度校验自然不通过。 */
inline jsize lengthOf(JNIEnv* env, jarray array) noexcept {
    return array == nullptr ? -1 : env->GetArrayLength(array);
}

inline bool inRange(jint value, jint low, jint high) noexcept { return value >= low && value <= high; }

/** 按 frame 分帧的帧数，末帧可不满。 */
inline std::int64_t framesOf(jint length, jint frame) noexcept {
    return (static_cast<std::int64_t>(length) + frame - 1) / frame;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeResample(
    JNIEnv* env, jobject, jfloatArray source, jint sourceLength, jfloatArray history, jdouble ratio,
    jdoubleArray position, jlong base, jboolean cubic, jfloatArray out) {
    const jsize capacity = lengthOf(env, out);
    if (capacity <= 0 || !inRange(sourceLength, 1, kMaxSamples) || sourceLength > lengthOf(env, source) ||
        lengthOf(env, history) != whale_hotpath::kHistory || lengthOf(env, position) != 1) {
        return kRejected;
    }
    float previous[whale_hotpath::kHistory] = {};
    double start = 0.0;
    env->GetFloatArrayRegion(history, 0, whale_hotpath::kHistory, previous);
    env->GetDoubleArrayRegion(position, 0, 1, &start);

    whale_hotpath::ResampleResult result{kRejected, start};
    {
        const BorrowedFloats from(env, source, JNI_ABORT);
        const BorrowedFloats to(env, out, 0);
        if (from.get() != nullptr && to.get() != nullptr && from.get() != to.get()) {
            result = whale_hotpath::resample(from.get(), sourceLength, previous, ratio, start, base,
                                             cubic != JNI_FALSE, to.get(), capacity);
        }
    }
    if (result.count != kRejected) env->SetDoubleArrayRegion(position, 0, 1, &result.position);
    return result.count;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeSolaSplice(
    JNIEnv* env, jobject, jfloatArray previous, jint referenceStart, jfloatArray tail, jfloatArray current,
    jfloatArray out, jfloatArray gainIn, jfloatArray powerIn, jfloatArray powerOut, jint block, jint overlap,
    jint searchHalf, jboolean adaptive) {
    const jsize fade = lengthOf(env, gainIn);
    if (fade <= 0 || lengthOf(env, powerIn) != fade || lengthOf(env, powerOut) != fade ||
        !inRange(block, 1, kMaxSamples) || !inRange(overlap, 1, kMaxSamples) || !inRange(searchHalf, 0, overlap) ||
        static_cast<std::int64_t>(fade) + 2 * static_cast<std::int64_t>(searchHalf) > overlap) {
        return kRejected;
    }
    if (referenceStart < 0 || static_cast<std::int64_t>(referenceStart) + fade > lengthOf(env, previous) ||
        lengthOf(env, current) < block + overlap || lengthOf(env, out) < block ||
        (tail != nullptr && lengthOf(env, tail) != overlap)) {
        return kRejected;
    }
    const BorrowedFloats prior(env, previous, JNI_ABORT);
    const BorrowedFloats ahead(env, tail, JNI_ABORT);
    const BorrowedFloats now(env, current, JNI_ABORT);
    const BorrowedFloats equalGain(env, gainIn, JNI_ABORT);
    const BorrowedFloats rise(env, powerIn, JNI_ABORT);
    const BorrowedFloats fall(env, powerOut, JNI_ABORT);
    const BorrowedFloats to(env, out, 0);
    if (prior.get() == nullptr || (tail != nullptr && ahead.get() == nullptr) || now.get() == nullptr ||
        equalGain.get() == nullptr || rise.get() == nullptr || fall.get() == nullptr || to.get() == nullptr ||
        to.get() == prior.get() || to.get() == ahead.get() || to.get() == now.get()) {
        return kRejected;
    }
    whale_hotpath::SolaBlock in{};
    in.reference = prior.get() + referenceStart;
    in.tail = ahead.get();
    in.current = now.get();
    in.gainIn = equalGain.get();
    in.powerIn = rise.get();
    in.powerOut = fall.get();
    in.block = block;
    in.fade = fade;
    in.searchHalf = searchHalf;
    in.overlap = overlap;
    in.adaptive = adaptive != JNI_FALSE;
    return whale_hotpath::solaSplice(in, to.get());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeFixedFade(
    JNIEnv* env, jobject, jfloatArray tail, jfloatArray current, jfloatArray out, jfloatArray gainIn,
    jfloatArray powerIn, jfloatArray powerOut, jint block, jboolean adaptive) {
    const jsize overlap = lengthOf(env, tail);
    if (!inRange(overlap, 1, kMaxSamples) || !inRange(block, 1, kMaxSamples) || lengthOf(env, gainIn) != overlap ||
        lengthOf(env, powerIn) != overlap || lengthOf(env, powerOut) != overlap ||
        lengthOf(env, current) < block + overlap || lengthOf(env, out) < block) {
        return kRejected;
    }
    const BorrowedFloats previous(env, tail, JNI_ABORT);
    const BorrowedFloats now(env, current, JNI_ABORT);
    const BorrowedFloats equalGain(env, gainIn, JNI_ABORT);
    const BorrowedFloats rise(env, powerIn, JNI_ABORT);
    const BorrowedFloats fall(env, powerOut, JNI_ABORT);
    const BorrowedFloats to(env, out, 0);
    if (previous.get() == nullptr || now.get() == nullptr || equalGain.get() == nullptr || rise.get() == nullptr ||
        fall.get() == nullptr || to.get() == nullptr || to.get() == previous.get() || to.get() == now.get()) {
        return kRejected;
    }
    whale_hotpath::fixedFade(previous.get(), now.get(), equalGain.get(), rise.get(), fall.get(), block, overlap,
                             adaptive != JNI_FALSE, to.get());
    return kDone;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeFrameRms(
    JNIEnv* env, jobject, jfloatArray samples, jint offset, jint length, jint frame, jfloatArray envelope) {
    if (offset < 0 || !inRange(length, 1, kMaxSamples) || !inRange(frame, 1, kMaxSamples) ||
        static_cast<std::int64_t>(offset) + length > lengthOf(env, samples) ||
        lengthOf(env, envelope) != framesOf(length, frame)) {
        return kRejected;
    }
    const BorrowedFloats from(env, samples, JNI_ABORT);
    const BorrowedFloats to(env, envelope, 0);
    if (from.get() == nullptr || to.get() == nullptr || from.get() == to.get()) return kRejected;
    whale_hotpath::frameRms(from.get() + offset, length, frame, to.get());
    return kDone;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeFrameGains(
    JNIEnv* env, jobject, jfloatArray samples, jfloatArray gains, jint count, jint frame) {
    const jsize length = lengthOf(env, samples);
    if (!inRange(length, 1, kMaxSamples) || !inRange(frame, 1, kMaxSamples) || count < 1 ||
        count > lengthOf(env, gains)) {
        return kRejected;
    }
    const BorrowedFloats to(env, samples, 0);
    const BorrowedFloats table(env, gains, JNI_ABORT);
    if (to.get() == nullptr || table.get() == nullptr || to.get() == table.get()) return kRejected;
    whale_hotpath::applyFrameGains(to.get(), length, table.get(), count, frame);
    return kDone;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_WhaleHotPath_nativeDecibelRamp(
    JNIEnv* env, jobject, jfloatArray samples, jfloatArray frameDb, jint count, jint frame, jfloat previousDb) {
    const jsize length = lengthOf(env, samples);
    if (!inRange(length, 1, kMaxSamples) || !inRange(frame, 1, kMaxSamples) || count > lengthOf(env, frameDb) ||
        framesOf(length, frame) != count) {
        return kRejected;
    }
    const BorrowedFloats to(env, samples, 0);
    const BorrowedFloats ramp(env, frameDb, JNI_ABORT);
    if (to.get() == nullptr || ramp.get() == nullptr || to.get() == ramp.get()) return kRejected;
    whale_hotpath::applyDecibelRamp(to.get(), length, ramp.get(), frame, previousDb);
    return kDone;
}
