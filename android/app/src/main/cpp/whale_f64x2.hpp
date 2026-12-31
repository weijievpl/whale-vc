/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <cstdint>

#if defined(__aarch64__) || defined(WHALE_SOFT_NEON)
#include <arm_neon.h>
#define WHALE_F64X2_NEON 1
#endif

/**
 * T-226：两路双精度向量。arm64 走 NEON 指令，别的机器走编译器自带的向量类型；
 * 上层的算式只写一份，两边每一步都是同样的 IEEE 加减乘除和开方，次序也一样，所以结果逐位相同。
 * 主机单测另用一份 arm_neon.h 的替身（WHALE_SOFT_NEON）把 NEON 这一支也真跑一遍，和便携的那一支逐位对照。
 */
namespace whale_simd {

struct F64x2 {
#ifdef WHALE_F64X2_NEON
    float64x2_t v;
#else
    typedef double Lanes __attribute__((vector_size(16)));
    typedef std::int64_t Bits __attribute__((vector_size(16)));
    Lanes v;
#endif
};

#ifdef WHALE_F64X2_NEON

inline F64x2 splat(double x) noexcept { return {vdupq_n_f64(x)}; }
inline F64x2 load(const double* p) noexcept { return {vld1q_f64(p)}; }
inline double low(F64x2 a) noexcept { return vgetq_lane_f64(a.v, 0); }
inline double high(F64x2 a) noexcept { return vgetq_lane_f64(a.v, 1); }

inline F64x2 operator+(F64x2 a, F64x2 b) noexcept { return {vaddq_f64(a.v, b.v)}; }
inline F64x2 operator-(F64x2 a, F64x2 b) noexcept { return {vsubq_f64(a.v, b.v)}; }
inline F64x2 operator*(F64x2 a, F64x2 b) noexcept { return {vmulq_f64(a.v, b.v)}; }
inline F64x2 operator/(F64x2 a, F64x2 b) noexcept { return {vdivq_f64(a.v, b.v)}; }
inline F64x2 squareRoot(F64x2 a) noexcept { return {vsqrtq_f64(a.v)}; }

/** a 的两路都乘 b 的低位 / 高位那一路。 */
inline F64x2 timesLow(F64x2 a, F64x2 b) noexcept { return {vmulq_laneq_f64(a.v, b.v, 0)}; }
inline F64x2 timesHigh(F64x2 a, F64x2 b) noexcept { return {vmulq_laneq_f64(a.v, b.v, 1)}; }

inline F64x2 swapped(F64x2 a) noexcept { return {vextq_f64(a.v, a.v, 1)}; }
inline F64x2 zipLow(F64x2 a, F64x2 b) noexcept { return {vzip1q_f64(a.v, b.v)}; }
inline F64x2 zipHigh(F64x2 a, F64x2 b) noexcept { return {vzip2q_f64(a.v, b.v)}; }

/** 只把低位那一路变号。 */
inline F64x2 negateLow(F64x2 a) noexcept {
    const uint64x2_t sign = vcombine_u64(vcreate_u64(0x8000000000000000ULL), vcreate_u64(0));
    return {vreinterpretq_f64_u64(veorq_u64(vreinterpretq_u64_f64(a.v), sign))};
}

/** 不低于 least；不是数的照样传下去，不拿下限盖住。 */
inline F64x2 atLeast(F64x2 a, double least) noexcept { return {vmaxq_f64(a.v, vdupq_n_f64(least))}; }

/** 两串单精度各取相邻两个，拼成 {a[0], b[0]} 和 {a[1], b[1]}。 */
inline void widen(const float* a, const float* b, F64x2& first, F64x2& second) noexcept {
    const float32x2_t x = vld1_f32(a);
    const float32x2_t y = vld1_f32(b);
    first.v = vcvt_f64_f32(vzip1_f32(x, y));
    second.v = vcvt_f64_f32(vzip2_f32(x, y));
}

inline F64x2 widen(const float* a) noexcept { return {vcvt_f64_f32(vld1_f32(a))}; }
inline void narrow(F64x2 a, float* to) noexcept { vst1_f32(to, vcvt_f32_f64(a.v)); }

/** a = 尾数 × 2^exponent，尾数落在 [√½, √2)。只收正的规格化数。 */
inline F64x2 mantissa(F64x2 a, F64x2& exponent) noexcept {
    const int64x2_t bits = vreinterpretq_s64_f64(a.v);
    const int64x2_t above = vsubq_s64(bits, vdupq_n_s64(0x3FE6A09E667F3BCDLL));
    exponent.v = vcvtq_f64_s64(vshrq_n_s64(above, 52));
    return {vreinterpretq_f64_s64(vsubq_s64(bits, vandq_s64(above, vdupq_n_s64(~0xFFFFFFFFFFFFFLL))))};
}

#else

inline F64x2 splat(double x) noexcept { return {F64x2::Lanes{x, x}}; }
inline F64x2 load(const double* p) noexcept { return {F64x2::Lanes{p[0], p[1]}}; }
inline double low(F64x2 a) noexcept { return a.v[0]; }
inline double high(F64x2 a) noexcept { return a.v[1]; }

inline F64x2 operator+(F64x2 a, F64x2 b) noexcept { return {a.v + b.v}; }
inline F64x2 operator-(F64x2 a, F64x2 b) noexcept { return {a.v - b.v}; }
inline F64x2 operator*(F64x2 a, F64x2 b) noexcept { return {a.v * b.v}; }
inline F64x2 operator/(F64x2 a, F64x2 b) noexcept { return {a.v / b.v}; }
inline F64x2 squareRoot(F64x2 a) noexcept { return {F64x2::Lanes{__builtin_sqrt(a.v[0]), __builtin_sqrt(a.v[1])}}; }

inline F64x2 timesLow(F64x2 a, F64x2 b) noexcept { return a * splat(b.v[0]); }
inline F64x2 timesHigh(F64x2 a, F64x2 b) noexcept { return a * splat(b.v[1]); }

inline F64x2 swapped(F64x2 a) noexcept { return {F64x2::Lanes{a.v[1], a.v[0]}}; }
inline F64x2 zipLow(F64x2 a, F64x2 b) noexcept { return {F64x2::Lanes{a.v[0], b.v[0]}}; }
inline F64x2 zipHigh(F64x2 a, F64x2 b) noexcept { return {F64x2::Lanes{a.v[1], b.v[1]}}; }
inline F64x2 negateLow(F64x2 a) noexcept { return {F64x2::Lanes{-a.v[0], a.v[1]}}; }

inline F64x2 atLeast(F64x2 a, double least) noexcept {
    return {F64x2::Lanes{a.v[0] < least ? least : a.v[0], a.v[1] < least ? least : a.v[1]}};
}

inline void widen(const float* a, const float* b, F64x2& first, F64x2& second) noexcept {
    first.v = F64x2::Lanes{static_cast<double>(a[0]), static_cast<double>(b[0])};
    second.v = F64x2::Lanes{static_cast<double>(a[1]), static_cast<double>(b[1])};
}

inline F64x2 widen(const float* a) noexcept {
    return {F64x2::Lanes{static_cast<double>(a[0]), static_cast<double>(a[1])}};
}

inline void narrow(F64x2 a, float* to) noexcept {
    to[0] = static_cast<float>(a.v[0]);
    to[1] = static_cast<float>(a.v[1]);
}

inline F64x2 mantissa(F64x2 a, F64x2& exponent) noexcept {
    const F64x2::Bits bits = reinterpret_cast<F64x2::Bits>(a.v);
    const F64x2::Bits above = bits - F64x2::Bits{0x3FE6A09E667F3BCDLL, 0x3FE6A09E667F3BCDLL};
    const F64x2::Bits power = above >> 52;
    exponent.v = F64x2::Lanes{static_cast<double>(power[0]), static_cast<double>(power[1])};
    const F64x2::Bits keep{~0xFFFFFFFFFFFFFLL, ~0xFFFFFFFFFFFFFLL};
    return {reinterpret_cast<F64x2::Lanes>(bits - (above & keep))};
}

#endif

/**
 * 自然对数，两路一起。只收正的规格化数；和 std::log 的相对误差在 2e-15 以内（自测里逐段量过）。
 * 不调系统的 log：各家手机的数学库末位不一样，自己算才能让主机测的和手机跑的是同一个数。
 */
inline F64x2 naturalLog(F64x2 a) noexcept {
    F64x2 exponent;
    const F64x2 f = mantissa(a, exponent) - splat(1.0);
    // ln m = 2(s + s³/3 + s⁵/5 + …)，s = (m − 1) / (m + 1)，|s| ≤ 0.1716。
    const F64x2 s = f / (splat(2.0) + f);
    const F64x2 z = s * s;
    F64x2 tail = splat(1.0 / 17.0) * z + splat(1.0 / 15.0);
    tail = tail * z + splat(1.0 / 13.0);
    tail = tail * z + splat(1.0 / 11.0);
    tail = tail * z + splat(1.0 / 9.0);
    tail = tail * z + splat(1.0 / 7.0);
    tail = tail * z + splat(1.0 / 5.0);
    tail = tail * z + splat(1.0 / 3.0);
    const F64x2 twice = s + s;
    return exponent * splat(0.69314718055994530942) + (twice + twice * (tail * z));
}

}  // namespace whale_simd
