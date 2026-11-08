#include <jni.h>
#include <cstring>
#include <cstdlib>

#include "echidna/dsp/api.h"

/**
 * Echidna DSP (libech_dsp.so) 的 JNI 桥。
 *
 * 把 echidna 的 C ABI 包装成 JNI，Kotlin 侧 EchidnaRack.kt 调用。
 * 生命周期：nativeCreate → n×nativeProcess → nativeDestroy。
 */

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeVersion(JNIEnv *, jobject) {
    return (jint)ech_dsp_api_get_version();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_EchidnaRack_nativeCreate(JNIEnv *env, jobject,
                                          jint sampleRate, jint channels,
                                          jint quality, jint maxFrames,
                                          jstring json) {
    const char *cfg = nullptr;
    jsize len = 0;
    if (json != nullptr) {
        cfg = env->GetStringUTFChars(json, nullptr);
        len = env->GetStringUTFLength(json);
    }
    ech_dsp_engine_t *engine = nullptr;
    ech_dsp_status_t st = ech_dsp_engine_create(
        (uint32_t)sampleRate, (uint32_t)channels,
        (ech_dsp_quality_mode_t)quality, (size_t)maxFrames,
        cfg, (size_t)(cfg ? len : 0), &engine);
    if (cfg != nullptr) env->ReleaseStringUTFChars(json, cfg);
    if (st != ECH_DSP_STATUS_OK || engine == nullptr) return 0;
    return (jlong)(intptr_t)engine;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_EchidnaRack_nativeProcess(JNIEnv *env, jobject,
                                           jlong handle, jfloatArray input,
                                           jfloatArray output, jint frames) {
    if (handle == 0 || input == nullptr || output == nullptr || frames <= 0)
        return (jint)ECH_DSP_STATUS_INVALID_ARGUMENT;
    auto *inPtr = env->GetFloatArrayElements(input, nullptr);
    auto *outPtr = env->GetFloatArrayElements(output, nullptr);
    ech_dsp_status_t st = ech_dsp_engine_process(
        (ech_dsp_engine_t *)(intptr_t)handle, inPtr, outPtr, (size_t)frames);
    env->ReleaseFloatArrayElements(input, inPtr, JNI_ABORT);
    env->ReleaseFloatArrayElements(output, outPtr, 0);
    return (jint)st;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_EchidnaRack_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    if (handle != 0) {
        ech_dsp_engine_destroy((ech_dsp_engine_t *)(intptr_t)handle);
    }
}
