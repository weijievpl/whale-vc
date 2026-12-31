/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// 只给主机单测用：whale_f64x2.hpp 里 NEON 那一支用到的指令，照 Arm 手册的定义一条一条写成普通 C++。
// 电脑上没有 NEON，靠它把手机上那一支也真跑一遍；没写进来的指令会编译不过，不会悄悄换成别的。
#pragma once

#include <cmath>
#include <cstdint>
#include <cstring>

struct float64x2_t { double lane[2]; };
struct float32x2_t { float lane[2]; };
struct float64x1_t { double lane[1]; };
struct int64x2_t { std::int64_t lane[2]; };
struct uint64x2_t { std::uint64_t lane[2]; };
struct uint64x1_t { std::uint64_t lane[1]; };

template <typename To, typename From>
inline To softCast(From from) {
    static_assert(sizeof(To) == sizeof(From));
    To to;
    std::memcpy(&to, &from, sizeof to);
    return to;
}

inline float64x2_t vdupq_n_f64(double x) { return {{x, x}}; }
inline float64x2_t vld1q_f64(const double* p) { return {{p[0], p[1]}}; }
inline double vgetq_lane_f64(float64x2_t a, int lane) { return a.lane[lane]; }

inline float64x2_t vaddq_f64(float64x2_t a, float64x2_t b) { return {{a.lane[0] + b.lane[0], a.lane[1] + b.lane[1]}}; }
inline float64x2_t vsubq_f64(float64x2_t a, float64x2_t b) { return {{a.lane[0] - b.lane[0], a.lane[1] - b.lane[1]}}; }
inline float64x2_t vmulq_f64(float64x2_t a, float64x2_t b) { return {{a.lane[0] * b.lane[0], a.lane[1] * b.lane[1]}}; }
inline float64x2_t vdivq_f64(float64x2_t a, float64x2_t b) { return {{a.lane[0] / b.lane[0], a.lane[1] / b.lane[1]}}; }
inline float64x2_t vsqrtq_f64(float64x2_t a) { return {{std::sqrt(a.lane[0]), std::sqrt(a.lane[1])}}; }
inline float64x2_t vmulq_laneq_f64(float64x2_t a, float64x2_t b, int lane) {
    return {{a.lane[0] * b.lane[lane], a.lane[1] * b.lane[lane]}};
}

/** FMAX：有一边不是数，结果就不是数。 */
inline float64x2_t vmaxq_f64(float64x2_t a, float64x2_t b) {
    float64x2_t to;
    for (int i = 0; i < 2; ++i) {
        const double x = a.lane[i], y = b.lane[i];
        to.lane[i] = std::isnan(x) ? x : std::isnan(y) ? y : x > y ? x : y;
    }
    return to;
}

/** EXT：从 a 的第 from 路起，接着 b，取两路。 */
inline float64x2_t vextq_f64(float64x2_t a, float64x2_t b, int from) {
    const double all[4] = {a.lane[0], a.lane[1], b.lane[0], b.lane[1]};
    return {{all[from], all[from + 1]}};
}
inline float64x2_t vzip1q_f64(float64x2_t a, float64x2_t b) { return {{a.lane[0], b.lane[0]}}; }
inline float64x2_t vzip2q_f64(float64x2_t a, float64x2_t b) { return {{a.lane[1], b.lane[1]}}; }

inline float32x2_t vld1_f32(const float* p) { return {{p[0], p[1]}}; }
inline void vst1_f32(float* p, float32x2_t a) {
    p[0] = a.lane[0];
    p[1] = a.lane[1];
}
inline float32x2_t vzip1_f32(float32x2_t a, float32x2_t b) { return {{a.lane[0], b.lane[0]}}; }
inline float32x2_t vzip2_f32(float32x2_t a, float32x2_t b) { return {{a.lane[1], b.lane[1]}}; }
inline float64x2_t vcvt_f64_f32(float32x2_t a) {
    return {{static_cast<double>(a.lane[0]), static_cast<double>(a.lane[1])}};
}
inline float32x2_t vcvt_f32_f64(float64x2_t a) {
    return {{static_cast<float>(a.lane[0]), static_cast<float>(a.lane[1])}};
}

inline uint64x1_t vcreate_u64(std::uint64_t x) { return {{x}}; }
inline uint64x2_t vcombine_u64(uint64x1_t low, uint64x1_t high) { return {{low.lane[0], high.lane[0]}}; }
inline uint64x2_t veorq_u64(uint64x2_t a, uint64x2_t b) { return {{a.lane[0] ^ b.lane[0], a.lane[1] ^ b.lane[1]}}; }
inline uint64x2_t vreinterpretq_u64_f64(float64x2_t a) { return softCast<uint64x2_t>(a); }
inline float64x2_t vreinterpretq_f64_u64(uint64x2_t a) { return softCast<float64x2_t>(a); }

inline int64x2_t vdupq_n_s64(std::int64_t x) { return {{x, x}}; }
inline int64x2_t vsubq_s64(int64x2_t a, int64x2_t b) { return {{a.lane[0] - b.lane[0], a.lane[1] - b.lane[1]}}; }
inline int64x2_t vandq_s64(int64x2_t a, int64x2_t b) { return {{a.lane[0] & b.lane[0], a.lane[1] & b.lane[1]}}; }
inline int64x2_t vshrq_n_s64(int64x2_t a, int by) { return {{a.lane[0] >> by, a.lane[1] >> by}}; }
inline int64x2_t vreinterpretq_s64_f64(float64x2_t a) { return softCast<int64x2_t>(a); }
inline float64x2_t vreinterpretq_f64_s64(int64x2_t a) { return softCast<float64x2_t>(a); }
inline float64x2_t vcvtq_f64_s64(int64x2_t a) {
    return {{static_cast<double>(a.lane[0]), static_cast<double>(a.lane[1])}};
}
