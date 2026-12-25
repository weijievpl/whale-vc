/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// com.rvc.app.nativeengine.WhaleHotPath、UvbKernel 与 VoiceIndexKernel 的 JNI 桥：每个内核每块只跨一次 JNI，
// 数组零拷贝借用，不分配堆内存、不持有任何句柄。函数签名须与 WhaleHotPath.kt、UvbBlend.kt、VoiceIndexKernel.kt 同步。
#include <jni.h>

#include <cstdint>

#include "whale_audio_hotpath.hpp"
#include "whale_jni_arrays.hpp"
#include "whale_loopback_meter.hpp"
#include "whale_uvb_blend.hpp"
#include "whale_voice_index.hpp"

namespace {

using whale_hotpath::frameCount;
using whale_hotpath::kMaxSamples;
using whale_hotpath::kRejected;
using whale_jni::BorrowedFloats;
using whale_jni::lengthOf;

constexpr jint kDone = 0;

inline bool inRange(jint value, jint low, jint high) noexcept { return value >= low && value <= high; }

/** UVB 混合一块的跳数；长度不是整跳或太长时为 0。 */
inline int uvbHops(jint count) noexcept {
    return inRange(count, whale_uvb::kHop, whale_uvb::kHop * whale_uvb::kMaxHops) && count % whale_uvb::kHop == 0
               ? count / whale_uvb::kHop
               : 0;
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
    JNIEnv* env, jobject, jfloatArray previous, jint referenceStart, jfloatArray current, jfloatArray out,
    jfloatArray gainIn, jfloatArray powerIn, jfloatArray powerOut, jint block, jint searchHalf, jboolean adaptive) {
    const jsize fade = lengthOf(env, gainIn);
    if (fade <= 0 || lengthOf(env, powerIn) != fade || lengthOf(env, powerOut) != fade ||
        !inRange(block, 1, kMaxSamples) || !inRange(searchHalf, 0, kMaxSamples) || referenceStart < 0) {
        return kRejected;
    }
    const std::int64_t reach = static_cast<std::int64_t>(fade) + searchHalf;
    if (referenceStart + reach > lengthOf(env, previous) || reach > lengthOf(env, current) ||
        static_cast<std::int64_t>(block) + searchHalf > lengthOf(env, current) || lengthOf(env, out) < block) {
        return kRejected;
    }
    const BorrowedFloats prior(env, previous, JNI_ABORT);
    const BorrowedFloats now(env, current, JNI_ABORT);
    const BorrowedFloats equalGain(env, gainIn, JNI_ABORT);
    const BorrowedFloats rise(env, powerIn, JNI_ABORT);
    const BorrowedFloats fall(env, powerOut, JNI_ABORT);
    const BorrowedFloats to(env, out, 0);
    if (prior.get() == nullptr || now.get() == nullptr || equalGain.get() == nullptr || rise.get() == nullptr ||
        fall.get() == nullptr || to.get() == nullptr || to.get() == prior.get() || to.get() == now.get()) {
        return kRejected;
    }
    whale_hotpath::SolaBlock in{};
    in.reference = prior.get() + referenceStart;
    in.current = now.get();
    in.gainIn = equalGain.get();
    in.powerIn = rise.get();
    in.powerOut = fall.get();
    in.block = block;
    in.fade = fade;
    in.searchHalf = searchHalf;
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
        lengthOf(env, envelope) != frameCount(length, frame)) {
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
        frameCount(length, frame) != count) {
        return kRejected;
    }
    const BorrowedFloats to(env, samples, 0);
    const BorrowedFloats ramp(env, frameDb, JNI_ABORT);
    if (to.get() == nullptr || ramp.get() == nullptr || to.get() == ramp.get()) return kRejected;
    whale_hotpath::applyDecibelRamp(to.get(), length, ramp.get(), frame, previousDb);
    return kDone;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_UvbKernel_nativeMemoryFloats(JNIEnv*, jobject, jint blockSamples) {
    const int hops = uvbHops(blockSamples);
    return hops == 0 ? kRejected : whale_uvb::memoryFloats(hops);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_UvbKernel_nativeBlend(
    JNIEnv* env, jobject, jfloatArray samples, jfloatArray following, jint followingStart, jfloatArray voice,
    jfloatArray memory, jboolean fresh, jboolean open) {
    const jsize count = lengthOf(env, samples);
    const int hops = uvbHops(count);
    if (hops == 0 || followingStart < 0 ||
        static_cast<std::int64_t>(followingStart) + whale_uvb::kHalf > lengthOf(env, following) ||
        lengthOf(env, voice) != count + 2 * whale_uvb::kMargin ||
        lengthOf(env, memory) < whale_uvb::memoryFloats(hops)) {
        return kRejected;
    }
    const BorrowedFloats block(env, samples, 0);
    const BorrowedFloats next(env, following, JNI_ABORT);
    const BorrowedFloats real(env, voice, JNI_ABORT);
    const BorrowedFloats state(env, memory, 0);
    if (block.get() == nullptr || next.get() == nullptr || real.get() == nullptr || state.get() == nullptr ||
        block.get() == next.get() || block.get() == real.get() || block.get() == state.get() ||
        state.get() == next.get() || state.get() == real.get()) {
        return kRejected;
    }
    whale_uvb::Block in{};
    in.samples = block.get();
    in.next = next.get() + followingStart;
    in.voice = real.get();
    in.hops = hops;
    in.fresh = fresh != JNI_FALSE;
    in.open = open != JNI_FALSE;
    const whale_uvb::Report report = whale_uvb::blend(in, state.get());
    if (!report.accepted) return kRejected;
    return report.consonants | (report.breaths << 8) | (report.limited ? 1 << 16 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_VoiceIndexKernel_nativeMix(
    JNIEnv* env, jobject, jobject file, jfloatArray rows, jint first, jint count, jfloatArray rates) {
    if (file == nullptr || first < 0 || !inRange(count, 1, whale_index::kMaxRows) || lengthOf(env, rates) < count) {
        return kRejected;
    }
    // 映射由 file 这个引用保着：它是本次调用的参数，调用期间不会被回收。
    const auto* bytes = static_cast<const unsigned char*>(env->GetDirectBufferAddress(file));
    whale_index::Index index;
    if (!whale_index::open(bytes, env->GetDirectBufferCapacity(file), index) ||
        (static_cast<std::int64_t>(first) + count) * index.dim > lengthOf(env, rows)) {
        return kRejected;
    }
    float share[whale_index::kMaxRows] = {};
    env->GetFloatArrayRegion(rates, 0, count, share);
    const BorrowedFloats to(env, rows, 0);
    if (to.get() == nullptr) return kRejected;
    for (int i = 0; i < count; ++i) {
        whale_index::mixRow(index, to.get() + (static_cast<std::int64_t>(first) + i) * index.dim, share[i]);
    }
    return kDone;
}

// T-142：声学回环。不在实时线程上用，工作区由 Kotlin 给一块直接缓冲区。
extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_LoopbackKernel_nativeTone(JNIEnv* env, jobject, jfloatArray out, jfloat level) {
    const jsize samples = lengthOf(env, out);
    if (samples != whale_loopback::kToneSamples) return kRejected;
    const BorrowedFloats to(env, out, 0);
    return whale_loopback::tone(to.get(), samples, level) ? kDone : kRejected;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_LoopbackKernel_nativeFind(
    JNIEnv* env, jobject, jfloatArray recording, jint count, jobject scratch, jfloatArray heard) {
    constexpr jlong kScratchBytes = static_cast<jlong>(whale_loopback::kScratch) * static_cast<jlong>(sizeof(float));
    if (scratch == nullptr || count < 0 || count > lengthOf(env, recording) || lengthOf(env, heard) != 4 ||
        env->GetDirectBufferCapacity(scratch) < kScratchBytes) {
        return kRejected;
    }
    auto* work = static_cast<float*>(env->GetDirectBufferAddress(scratch));
    {
        const BorrowedFloats from(env, recording, JNI_ABORT);
        if (!whale_loopback::load(from.get(), count, work)) return kRejected;
    }
    whale_loopback::Heard found;
    if (!whale_loopback::search(work, count, found)) return kRejected;
    const jfloat values[4] = {found.at, found.likeness, found.lead, static_cast<float>(found.spread)};
    env->SetFloatArrayRegion(heard, 0, 4, values);
    return kDone;
}
