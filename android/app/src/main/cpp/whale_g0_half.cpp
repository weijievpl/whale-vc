/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0 的半精度内核。只有这个文件带半精度指令编译（见 CMakeLists.txt），进来之前必须先确认芯片支持
// （whale_g0_stage.cpp 的 features）。这里不放任何会和别的文件同名的内联函数。
#include "whale_g0_stage.hpp"

#if defined(__aarch64__) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)

#include "whale_g0_kernels.hpp"

namespace {

const whale_g0::Engine kHalf = g0::Doors<g0::HalfLanes>::engine();

}  // namespace

const whale_g0::Engine* whale_g0::halfEngine() noexcept { return &kHalf; }

#elif defined(__ANDROID__) && defined(__aarch64__)
#error "这个文件没有按半精度编译，手机上会测不出半精度的数：检查 CMakeLists.txt 里它的编译选项"
#else

const whale_g0::Engine* whale_g0::halfEngine() noexcept { return nullptr; }

#endif
