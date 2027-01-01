/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

/**
 * T-227：只声明用得到的那几个 ONNX Runtime C 接口，不带进整份头文件。
 *
 * ORT 的 OrtApi 是一张只在末尾加、从不改动前面的函数指针表，所以每个函数的位置是固定的。
 * 下面的位置按 v1.22.0 的 onnxruntime_c_api.h 数出来，又拿应用里带着的 arm64 那一份反汇编逐格看过；
 * 库认不认这一版，由它自己的 GetApi(22) 回答，不认就拿不到表。
 */
namespace whale_ort {

struct Status;
struct Env;
struct SessionOptions;
struct Session;
struct RunOptions;
struct Value;
struct MemoryInfo;
struct TypeInfo;
struct TensorInfo;
struct Allocator;

constexpr std::uint32_t kApiVersion = 22;

/** OrtApiBase。 */
struct Base {
    const void* (*getApi)(std::uint32_t version);
    const char* (*getVersionString)();
};

/** ONNXTensorElementDataType 里用到的两种。 */
constexpr int kFloat = 1;
constexpr int kInt64 = 7;
/** ONNX_TYPE_TENSOR。 */
constexpr int kTensor = 1;
constexpr int kLogError = 3;
constexpr int kOptimizeAll = 99;
constexpr int kDeviceAllocator = 0;
constexpr int kDefaultMemory = 0;

struct Api {
    const char* (*getErrorMessage)(const Status*) = nullptr;
    Status* (*createEnv)(int level, const char* id, Env** out) = nullptr;
    Status* (*createSession)(const Env*, const char* path, const SessionOptions*, Session** out) = nullptr;
    Status* (*run)(Session*, const RunOptions*, const char* const* inputNames, const Value* const* inputs, std::size_t inputCount,
                   const char* const* outputNames, std::size_t outputCount, Value** outputs) = nullptr;
    Status* (*createSessionOptions)(SessionOptions** out) = nullptr;
    Status* (*setLogSeverity)(SessionOptions*, int level) = nullptr;
    Status* (*setOptimization)(SessionOptions*, int level) = nullptr;
    Status* (*setIntraThreads)(SessionOptions*, int count) = nullptr;
    Status* (*setInterThreads)(SessionOptions*, int count) = nullptr;
    Status* (*inputCount)(const Session*, std::size_t* out) = nullptr;
    Status* (*outputCount)(const Session*, std::size_t* out) = nullptr;
    Status* (*inputType)(const Session*, std::size_t index, TypeInfo** out) = nullptr;
    Status* (*outputType)(const Session*, std::size_t index, TypeInfo** out) = nullptr;
    Status* (*inputName)(const Session*, std::size_t index, Allocator*, char** out) = nullptr;
    Status* (*outputName)(const Session*, std::size_t index, Allocator*, char** out) = nullptr;
    Status* (*createTensor)(const MemoryInfo*, void* data, std::size_t bytes, const std::int64_t* shape, std::size_t rank, int type, Value** out) = nullptr;
    Status* (*asTensor)(const TypeInfo*, const TensorInfo** out) = nullptr;
    Status* (*typeOf)(const TypeInfo*, int* out) = nullptr;
    Status* (*elementType)(const TensorInfo*, int* out) = nullptr;
    Status* (*rank)(const TensorInfo*, std::size_t* out) = nullptr;
    Status* (*shape)(const TensorInfo*, std::int64_t* out, std::size_t rank) = nullptr;
    Status* (*createCpuMemory)(int allocator, int memory, MemoryInfo** out) = nullptr;
    Status* (*allocatorFree)(Allocator*, void*) = nullptr;
    Status* (*defaultAllocator)(Allocator** out) = nullptr;
    void (*releaseEnv)(Env*) = nullptr;
    void (*releaseStatus)(Status*) = nullptr;
    void (*releaseMemory)(MemoryInfo*) = nullptr;
    void (*releaseSession)(Session*) = nullptr;
    void (*releaseValue)(Value*) = nullptr;
    void (*releaseType)(TypeInfo*) = nullptr;
    void (*releaseOptions)(SessionOptions*) = nullptr;
    Status* (*addConfig)(SessionOptions*, const char* key, const char* value) = nullptr;

    /** 从库给的表里按位置取。库不认这一版，或者哪一格是空的，都返回 false。 */
    bool load(const Base* base) {
        const void* table = base != nullptr && base->getApi != nullptr ? base->getApi(kApiVersion) : nullptr;
        if (table == nullptr) return false;
        bool whole = true;
        // 函数指针按字节抄出来，不拿一种指针类型去读另一种。
        const auto take = [&](auto& into, std::size_t slot) {
            static_assert(sizeof(into) == sizeof(void*), "表里每一格都是一个指针");
            std::memcpy(&into, static_cast<const unsigned char*>(table) + slot * sizeof(void*), sizeof(into));
            whole = whole && into != nullptr;
        };
        take(getErrorMessage, 2);
        take(createEnv, 3);
        take(createSession, 7);
        take(run, 9);
        take(createSessionOptions, 10);
        take(setLogSeverity, 22);
        take(setOptimization, 23);
        take(setIntraThreads, 24);
        take(setInterThreads, 25);
        take(inputCount, 30);
        take(outputCount, 31);
        take(inputType, 33);
        take(outputType, 34);
        take(inputName, 36);
        take(outputName, 37);
        take(createTensor, 49);
        take(asTensor, 55);
        take(typeOf, 56);
        take(elementType, 60);
        take(rank, 61);
        take(shape, 62);
        take(createCpuMemory, 69);
        take(allocatorFree, 76);
        take(defaultAllocator, 78);
        take(releaseEnv, 92);
        take(releaseStatus, 93);
        take(releaseMemory, 94);
        take(releaseSession, 95);
        take(releaseValue, 96);
        take(releaseType, 98);
        take(releaseOptions, 100);
        take(addConfig, 130);
        return whole;
    }
};

}  // namespace whale_ort
