/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0 的半精度内核。只有这个文件带半精度指令编译（见 CMakeLists.txt），进来之前必须先确认芯片支持
// （whale_g0_stage.cpp 的 features）。这里不放任何会和别的文件同名的内联函数。
#include "whale_g0_stage.hpp"

#if defined(__aarch64__) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)

#include <arm_neon.h>

#include "whale_g0_kernels.hpp"

namespace {

struct HalfLanes {
    using Scalar = float16_t;
    using Vec = float16x8_t;
    static WHALE_G0_INLINE float16_t scalar(float v) { return static_cast<float16_t>(v); }
    static WHALE_G0_INLINE Vec load(const float16_t* p) { return vld1q_f16(p); }
    static WHALE_G0_INLINE void store(float16_t* p, Vec v) { vst1q_f16(p, v); }
    static WHALE_G0_INLINE Vec splat(float v) { return vdupq_n_f16(static_cast<float16_t>(v)); }
    static WHALE_G0_INLINE Vec add(Vec a, Vec b) { return vaddq_f16(a, b); }
    static WHALE_G0_INLINE Vec sub(Vec a, Vec b) { return vsubq_f16(a, b); }
    static WHALE_G0_INLINE Vec mul(Vec a, Vec b) { return vmulq_f16(a, b); }
    static WHALE_G0_INLINE Vec max(Vec a, Vec b) { return vmaxq_f16(a, b); }
    static WHALE_G0_INLINE Vec fma(Vec sum, Vec a, Vec b) { return vfmaq_f16(sum, a, b); }
    static WHALE_G0_INLINE Vec fms(Vec sum, Vec a, Vec b) { return vfmsq_f16(sum, a, b); }
    template <int Lane>
    static WHALE_G0_INLINE Vec fmaLane(Vec sum, Vec a, Vec b) { return vfmaq_laneq_f16(sum, a, b, Lane); }
};

const whale_g0::Engine kHalf = g0::Doors<HalfLanes>::engine();

}  // namespace

const whale_g0::Engine* whale_g0::halfEngine() noexcept { return &kHalf; }

#elif defined(__ANDROID__) && defined(__aarch64__)
#error "这个文件没有按半精度编译，手机上会测不出半精度的数：检查 CMakeLists.txt 里它的编译选项"
#else

const whale_g0::Engine* whale_g0::halfEngine() noexcept { return nullptr; }

#endif
