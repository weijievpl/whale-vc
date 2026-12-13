#include <jni.h>

#include <cstdint>
#include <memory>
#include <new>

#include "whale_dsp_rack.hpp"

namespace {

using whale_dsp::RackConfig;
using whale_dsp::RackEngine;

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

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeProcess(JNIEnv* env, jobject,
                                            jlong handle, jfloatArray input,
                                            jfloatArray output, jint frames) {
    if (handle == 0 || input == nullptr || output == nullptr || frames <= 0)
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    RackEngine* engine = fromHandle(handle);
    const std::size_t frameCount = static_cast<std::size_t>(frames);
    if (frameCount > engine->maxFrames())
        return static_cast<jint>(whale_dsp::kStatusFrameLimit);
    const std::size_t sampleCount = frameCount * engine->channels();
    if (sampleCount > static_cast<std::size_t>(env->GetArrayLength(input)) ||
        sampleCount > static_cast<std::size_t>(env->GetArrayLength(output)))
        return static_cast<jint>(whale_dsp::kStatusInvalidArgument);

    float* in = engine->inputScratch();
    float* out = engine->outputScratch();
    env->GetFloatArrayRegion(input, 0, static_cast<jsize>(sampleCount), in);
    if (env->ExceptionCheck()) return static_cast<jint>(whale_dsp::kStatusInvalidArgument);
    const int status = engine->process(in, out, frameCount);
    if (status != whale_dsp::kStatusOk) return static_cast<jint>(status);
    env->SetFloatArrayRegion(output, 0, static_cast<jsize>(sampleCount), out);
    if (env->ExceptionCheck()) return static_cast<jint>(whale_dsp::kStatusInvalidArgument);
    return static_cast<jint>(status);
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
