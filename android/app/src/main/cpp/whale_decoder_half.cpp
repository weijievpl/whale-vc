/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 声码器的半精度内核。只有这个文件带半精度指令编译（见 CMakeLists.txt），进来之前必须先问 halfReady。
// 这里不放任何会和别的文件同名的内联函数。
#include "whale_decoder.hpp"

#if defined(__aarch64__) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)

#include "whale_decoder_kernels.hpp"

namespace {

const whale_decoder::Engine kHalfEngine = decoder::Doors<decoder::HalfLanes>::engine();

}  // namespace

const whale_decoder::Engine* whale_decoder::halfEngine() noexcept { return &kHalfEngine; }

#elif defined(__ANDROID__) && defined(__aarch64__)
#error "这个文件没有按半精度编译，手机上会一直用不上新声码器：检查 CMakeLists.txt 里它的编译选项"
#else

const whale_decoder::Engine* whale_decoder::halfEngine() noexcept { return nullptr; }

#endif
