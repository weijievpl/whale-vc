// com.rvc.app.EchidnaRack 的 JNI 桥。
// T-130：样本数组零拷贝借用，前级、后级都只跨一次 JNI；原地处理时不经过任何中转缓冲。
#include <jni.h>

#include <cstdint>
#include <memory>
#include <new>

#include "whale_audio_hotpath.hpp"
#include "whale_dsp_rack.hpp"
#include "whale_jni_arrays.hpp"

namespace {

using whale_dsp::RackConfig;
using whale_dsp::RackEngine;
using whale_jni::BorrowedFloats;
using whale_jni::lengthOf;

/** nativeProcess 带回的峰值个数：处理前、处理后。 */
constexpr jsize kPeaks = 2;

inline RackEngine* fromHandle(jlong handle) {
    return reinterpret_cast<RackEngine*>(static_cast<intptr_t>(handle));
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeVersion(JNIEnv*, jobject) {
    return static_cast<jint>(whale_dsp::kVersion);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_EchidnaRack_nativeCreate(JNIEnv* env, jobject,
                                           jint sampleRate, jint channels,
                                           jint quality, jint maxFrames,
                                           jstring json) {
    (void)quality; // Reserved for API compatibility; realtime profile is fixed.
    if (sampleRate < 8000 || sampleRate > 192000 ||
        (channels != 1 && channels != 2) || maxFrames <= 0 || maxFrames > 65536) {
        return 0;
    }

    const char* configText = nullptr;
    jsize configLength = 0;
    if (json != nullptr) {
        configText = env->GetStringUTFChars(json, nullptr);
        if (configText == nullptr) return 0; // JVM has raised OutOfMemoryError.
        configLength = env->GetStringUTFLength(json);
    }

    RackConfig config;
    const bool parsed = whale_dsp::detail::parseConfig(
        configText, static_cast<std::size_t>(configLength), &config);
    if (configText != nullptr) env->ReleaseStringUTFChars(json, configText);
    if (!parsed) return 0;

    try {
        std::unique_ptr<RackEngine> engine(new RackEngine(
            static_cast<uint32_t>(sampleRate), static_cast<uint32_t>(channels),
            static_cast<std::size_t>(maxFrames), config));
        return static_cast<jlong>(reinterpret_cast<intptr_t>(engine.release()));
    } catch (const std::bad_alloc&) {
        return 0;
    } catch (...) {
        return 0;
    }
}

/** 处理一块；input 与 output 可以是同一个数组。peaks 非空时带回处理前 / 后的最大绝对值。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeProcess(JNIEnv* env, jobject,
                                            jlong handle, jfloatArray input,
                                            jfloatArray output, jint frames, jfloatArray peaks) {
    if (handle == 0 || input == nullptr || output == nullptr || frames <= 0)
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    RackEngine* engine = fromHandle(handle);
    const std::size_t frameCount = static_cast<std::size_t>(frames);
    if (frameCount > engine->maxFrames())
        return static_cast<jint>(whale_dsp::kStatusFrameLimit);
    const std::size_t sampleCount = frameCount * engine->channels();
    if (sampleCount > static_cast<std::size_t>(env->GetArrayLength(input)) ||
        sampleCount > static_cast<std::size_t>(env->GetArrayLength(output)) ||
        (peaks != nullptr && env->GetArrayLength(peaks) < kPeaks))
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    const bool inPlace = env->IsSameObject(input, output) != JNI_FALSE;
    jfloat measured[kPeaks] = {};
    int status = whale_dsp::kStatusInvalidArgument;
    {
        const BorrowedFloats to(env, output, 0);
        const BorrowedFloats from(env, inPlace ? nullptr : input, JNI_ABORT);
        const float* const source = inPlace ? to.get() : from.get();
        if (source != nullptr && to.get() != nullptr) {
            if (peaks != nullptr) measured[0] = whale_dsp::detail::peakMagnitude(source, sampleCount);
            status = engine->process(source, to.get(), frameCount);
            if (peaks != nullptr) measured[1] = whale_dsp::detail::peakMagnitude(to.get(), sampleCount);
        }
    }
    if (peaks != nullptr && status == whale_dsp::kStatusOk) env->SetFloatArrayRegion(peaks, 0, kPeaks, measured);
    return static_cast<jint>(status);
}

/**
 * 变声输出的收尾：先按输入包络匹配音量，再过后级机架，全部原地、只跨一次 JNI。
 * 校验都在动笔之前做完：返回非 0 = 一个样本都没有改过，调用方可以改走分步处理。
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeFinish(JNIEnv* env, jobject,
                                           jlong handle, jfloatArray buffer, jint frames,
                                           jfloatArray inputEnvelope, jfloat rate, jint window) {
    if (handle == 0 || frames <= 0 || window <= 0)
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    RackEngine* engine = fromHandle(handle);
    const std::size_t frameCount = static_cast<std::size_t>(frames);
    if (frameCount > engine->maxFrames())
        return static_cast<jint>(whale_dsp::kStatusFrameLimit);
    const jsize envelopeLength = lengthOf(env, inputEnvelope);
    if (engine->channels() != 1 || frames > lengthOf(env, buffer) || envelopeLength < 1 ||
        whale_hotpath::frameCount(frames, window) > whale_hotpath::kMaxEnvelopeFrames)
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    const BorrowedFloats samples(env, buffer, 0);
    const BorrowedFloats wanted(env, inputEnvelope, JNI_ABORT);
    if (samples.get() == nullptr || wanted.get() == nullptr || samples.get() == wanted.get())
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);
    whale_hotpath::matchEnvelope(samples.get(), frames, wanted.get(), envelopeLength, rate, window);
    return static_cast<jint>(engine->process(samples.get(), samples.get(), frameCount));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_EchidnaRack_nativeConfigure(JNIEnv* env, jobject,
                                              jlong handle, jstring json) {
    if (handle == 0 || json == nullptr) return JNI_FALSE;
    const char* configText = env->GetStringUTFChars(json, nullptr);
    if (configText == nullptr) return JNI_FALSE;
    const jsize configLength = env->GetStringUTFLength(json);
    RackConfig config;
    const bool parsed = whale_dsp::detail::parseConfig(
        configText, static_cast<std::size_t>(configLength), &config);
    env->ReleaseStringUTFChars(json, configText);
    if (!parsed) return JNI_FALSE;
    fromHandle(handle)->updateConfiguration(config);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_EchidnaRack_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete fromHandle(handle);
}
