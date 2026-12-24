/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-130 主机单测专用，不进 APK：像 ORT 那样在当前线程上起一条原生线程，供测试查看它继承到了什么。
#include <jni.h>

#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdint>
#include <thread>

namespace {

struct Probe {
    std::atomic<int> id{0};
    std::atomic<bool> stop{false};
    std::thread thread;
};

Probe* fromHandle(jlong handle) { return reinterpret_cast<Probe*>(static_cast<std::intptr_t>(handle)); }

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_nativeengine_NativeWorkerProbe_nativeStart(JNIEnv*, jobject) {
    auto* const probe = new Probe;
    probe->thread = std::thread([probe] {
        probe->id = static_cast<int>(syscall(SYS_gettid));
        while (!probe->stop) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    });
    while (probe->id == 0) std::this_thread::yield();
    return static_cast<jlong>(reinterpret_cast<std::intptr_t>(probe));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_nativeengine_NativeWorkerProbe_nativeThreadId(JNIEnv*, jobject, jlong handle) {
    return fromHandle(handle)->id;
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_nativeengine_NativeWorkerProbe_nativeStop(JNIEnv*, jobject, jlong handle) {
    Probe* const probe = fromHandle(handle);
    probe->stop = true;
    probe->thread.join();
    delete probe;
}
