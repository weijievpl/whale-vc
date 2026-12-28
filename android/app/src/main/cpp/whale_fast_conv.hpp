/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// 声码器的几个小零件：乘法内核、32 点实数变换、Winograd F(4,3)，按「一条向量装 8 个数」写成模板，每种精度的 .cpp 各包含一次。
// 全部放在匿名命名空间里：每个 .cpp 各有各的一份，不会被链接器并成一份——并成带半精度指令的那份，老芯片上就崩了。
// 也因此不用标准库的容器和原子量。
#pragma once

#include <cmath>
#include <cstddef>
#include <cstdlib>
#include <cstring>

#if defined(__aarch64__) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)
#include <arm_neon.h>
#endif

#define WHALE_FAST_INLINE __attribute__((always_inline)) inline
/** 次数在编译时就定死的小循环，整个摊开。 */
#if defined(__clang__)
#define WHALE_FAST_UNROLL _Pragma("clang loop unroll(full)")
#else
#define WHALE_FAST_UNROLL _Pragma("GCC unroll 32")
// 只在电脑上跑单测时用到：提醒 32 字节向量按值传的约定变过，这里全部内联，不受影响。
#pragma GCC diagnostic ignored "-Wpsabi"
#endif

namespace {
namespace fast {

constexpr int kLanes = 8;
constexpr int kPanel = 2 * kLanes;  // 一次算 16 个输出通道
constexpr int kTile = 8;            // 一次算 8 行
constexpr int kPoints = 32;         // 变换长度
constexpr int kSpectrum = 2 + 3 * (kPoints / 2 - 1);  // 两头是实数，中间每个频率用三次乘法
constexpr int kWinoIn = 6;
constexpr int kWinoOut = 4;

template <class T>
struct Buffer {
    T* data = nullptr;
    std::size_t size = 0;
    bool allocate(std::size_t count) noexcept {
        void* raw = nullptr;
        if (posix_memalign(&raw, 64, count * sizeof(T) + 64) != 0) return false;
        std::memset(raw, 0, count * sizeof(T) + 64);
        data = static_cast<T*>(raw);
        size = count;
        return true;
    }
    void free() noexcept {
        std::free(data);
        data = nullptr;
        size = 0;
    }
};

// ---- 乘法内核 ----

/** 一层的一行 8 个输入通道：每个通道乘 16 个权重，累加到 R 行上。 */
template <class L, int R, int Lane>
WHALE_FAST_INLINE void column(typename L::Vec (&sum)[R][2], const typename L::Vec (&in)[R], const typename L::Scalar* weight) {
    const typename L::Vec first = L::load(weight + Lane * kPanel);
    const typename L::Vec second = L::load(weight + Lane * kPanel + kLanes);
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) {
        sum[r][0] = L::template fmaLane<Lane>(sum[r][0], first, in[r]);
        sum[r][1] = L::template fmaLane<Lane>(sum[r][1], second, in[r]);
    }
}

/** y[R][16] += x[R][channels] · w[channels][16]。 */
template <class L, int R>
void multiplyRows(const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w, int channels,
                  typename L::Scalar* y, std::ptrdiff_t yRow) {
    typename L::Vec sum[R][2];
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) {
        sum[r][0] = L::load(y + r * yRow);
        sum[r][1] = L::load(y + r * yRow + kLanes);
    }
    for (int c = 0; c < channels; c += kLanes) {
        typename L::Vec in[R];
WHALE_FAST_UNROLL
        for (int r = 0; r < R; ++r) in[r] = L::load(x + r * xRow + c);
        const typename L::Scalar* part = w + static_cast<std::ptrdiff_t>(c) * kPanel;
        column<L, R, 0>(sum, in, part);
        column<L, R, 1>(sum, in, part);
        column<L, R, 2>(sum, in, part);
        column<L, R, 3>(sum, in, part);
        column<L, R, 4>(sum, in, part);
        column<L, R, 5>(sum, in, part);
        column<L, R, 6>(sum, in, part);
        column<L, R, 7>(sum, in, part);
    }
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) {
        L::store(y + r * yRow, sum[r][0]);
        L::store(y + r * yRow + kLanes, sum[r][1]);
    }
}

template <class L>
void multiply(const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w, int channels,
              typename L::Scalar* y, std::ptrdiff_t yRow, int rows) {
    int r = 0;
    for (; r + kTile <= rows; r += kTile) multiplyRows<L, kTile>(x + r * xRow, xRow, w, channels, y + r * yRow, yRow);
    if (r + 4 <= rows) { multiplyRows<L, 4>(x + r * xRow, xRow, w, channels, y + r * yRow, yRow); r += 4; }
    if (r + 2 <= rows) { multiplyRows<L, 2>(x + r * xRow, xRow, w, channels, y + r * yRow, yRow); r += 2; }
    if (r < rows) multiplyRows<L, 1>(x + r * xRow, xRow, w, channels, y + r * yRow, yRow);
}

// ---- 32 点实数变换（按奇偶对半拆，每个数是一条 8 通道的向量） ----

/** cos(2πj/32)，j = 0..8；sin 从另一头取。 */
constexpr float kCos[9] = {1.0F, 0.98078528F, 0.92387953F, 0.83146961F, 0.70710678F, 0.55557023F, 0.38268343F, 0.19509032F, 0.0F};

template <class L, int N>
struct Transform {
    using V = typename L::Vec;

    static WHALE_FAST_INLINE void forward(const V* in, int stride, V* re, V* im) {
        V evenRe[N / 4 + 1], evenIm[N / 4 + 1], oddRe[N / 4 + 1], oddIm[N / 4 + 1];
        Transform<L, N / 2>::forward(in, 2 * stride, evenRe, evenIm);
        Transform<L, N / 2>::forward(in + stride, 2 * stride, oddRe, oddIm);
        re[0] = L::add(evenRe[0], oddRe[0]);
        re[N / 2] = L::sub(evenRe[0], oddRe[0]);
WHALE_FAST_UNROLL
        for (int k = 1; k < N / 4; ++k) {
            const V c = L::splat(kCos[k * (kPoints / N)]);
            const V s = L::splat(kCos[8 - k * (kPoints / N)]);
            const V turnedRe = L::fma(L::mul(oddRe[k], c), oddIm[k], s);
            const V turnedIm = L::fms(L::mul(oddIm[k], c), oddRe[k], s);
            re[k] = L::add(evenRe[k], turnedRe);
            im[k] = L::add(evenIm[k], turnedIm);
            re[N / 2 - k] = L::sub(evenRe[k], turnedRe);
            im[N / 2 - k] = L::sub(turnedIm, evenIm[k]);
        }
        re[N / 4] = evenRe[N / 4];
        im[N / 4] = L::sub(L::splat(0.0F), oddRe[N / 4]);
    }

    /** 逆变换，结果是原来的 N 倍（1/N 已经并进权重里）。 */
    static WHALE_FAST_INLINE void inverse(const V* re, const V* im, V* out, int stride) {
        V evenRe[N / 4 + 1], evenIm[N / 4 + 1], oddRe[N / 4 + 1], oddIm[N / 4 + 1];
        evenRe[0] = L::add(re[0], re[N / 2]);
        oddRe[0] = L::sub(re[0], re[N / 2]);
WHALE_FAST_UNROLL
        for (int k = 1; k < N / 4; ++k) {
            const V c = L::splat(kCos[k * (kPoints / N)]);
            const V s = L::splat(kCos[8 - k * (kPoints / N)]);
            const V apartRe = L::sub(re[k], re[N / 2 - k]);
            const V apartIm = L::add(im[k], im[N / 2 - k]);
            evenRe[k] = L::add(re[k], re[N / 2 - k]);
            evenIm[k] = L::sub(im[k], im[N / 2 - k]);
            oddRe[k] = L::fms(L::mul(apartRe, c), apartIm, s);
            oddIm[k] = L::fma(L::mul(apartRe, s), apartIm, c);
        }
        evenRe[N / 4] = L::add(re[N / 4], re[N / 4]);
        oddRe[N / 4] = L::sub(L::splat(0.0F), L::add(im[N / 4], im[N / 4]));
        Transform<L, N / 2>::inverse(evenRe, evenIm, out, 2 * stride);
        Transform<L, N / 2>::inverse(oddRe, oddIm, out + stride, 2 * stride);
    }
};

template <class L>
struct Transform<L, 2> {
    using V = typename L::Vec;
    static WHALE_FAST_INLINE void forward(const V* in, int stride, V* re, V*) {
        re[0] = L::add(in[0], in[stride]);
        re[1] = L::sub(in[0], in[stride]);
    }
    static WHALE_FAST_INLINE void inverse(const V* re, const V*, V* out, int stride) {
        out[0] = L::add(re[0], re[1]);
        out[stride] = L::sub(re[0], re[1]);
    }
};

/** 中间每个频率存三份：实部加虚部、实部、虚部。 */
constexpr int sumPlane(int k) { return 2 + 3 * (k - 1); }

// ---- Winograd F(4,3)，取点 0、1、−1、1/2、−2、无穷；每行按 2 的幂缩放，最大系数不超过 1 ----

constexpr float kWinoTake[kWinoIn][kWinoIn] = {
    {0.5F, -0.75F, -1.0F, 0.75F, 0.5F, 0.0F},
    {0.0F, -1.0F / 3, 1.0F / 6, 5.0F / 6, 1.0F / 3, 0.0F},
    {0.0F, -1.0F / 3, 5.0F / 6, -1.0F / 6, -1.0F / 3, 0.0F},
    {0.0F, 8.0F / 15, 4.0F / 15, -8.0F / 15, -4.0F / 15, 0.0F},
    {0.0F, 4.0F / 15, -8.0F / 15, -4.0F / 15, 8.0F / 15, 0.0F},
    {0.0F, 0.5F, -0.75F, -1.0F, 0.75F, 0.5F},
};
constexpr double kWinoWeight[kWinoIn][3] = {
    {2.0, 0.0, 0.0}, {1.0, 1.0, 1.0}, {1.0, -1.0, 1.0}, {4.0, 2.0, 1.0}, {0.125, -0.25, 0.5}, {0.0, 0.0, 2.0},
};
constexpr float kWinoGive[kWinoOut][kWinoIn] = {
    {1.0F, 1.0F, 1.0F, 1.0F, 1.0F, 0.0F},
    {0.0F, 1.0F, -1.0F, 0.5F, -2.0F, 0.0F},
    {0.0F, 1.0F, 1.0F, 0.25F, 4.0F, 0.0F},
    {0.0F, 1.0F, -1.0F, 0.125F, -8.0F, 1.0F},
};

/** 系数在编译时就知道，展开以后是 0 的那几项整个省掉。 */
template <class L>
WHALE_FAST_INLINE typename L::Vec combine(const float (&row)[kWinoIn], const typename L::Vec (&in)[kWinoIn]) {
    typename L::Vec sum = L::splat(0.0F);
WHALE_FAST_UNROLL
    for (int i = 0; i < kWinoIn; ++i) {
        if (row[i] != 0.0F) sum = L::fma(sum, in[i], L::splat(row[i]));
    }
    return sum;
}

/** 全精度：用编译器自带的向量类型，手机和电脑上都能跑。 */
struct FloatLanes {
    using Scalar = float;
    typedef float Vec __attribute__((vector_size(32)));
    static WHALE_FAST_INLINE float scalar(float v) { return v; }
    static WHALE_FAST_INLINE Vec load(const float* p) { Vec v; std::memcpy(&v, p, sizeof(v)); return v; }
    static WHALE_FAST_INLINE Vec wide(const float* p) { return load(p); }
    static WHALE_FAST_INLINE void store(float* p, Vec v) { std::memcpy(p, &v, sizeof(v)); }
    static WHALE_FAST_INLINE Vec splat(float v) { return Vec{v, v, v, v, v, v, v, v}; }
    static WHALE_FAST_INLINE Vec add(Vec a, Vec b) { return a + b; }
    static WHALE_FAST_INLINE Vec sub(Vec a, Vec b) { return a - b; }
    static WHALE_FAST_INLINE Vec mul(Vec a, Vec b) { return a * b; }
    static WHALE_FAST_INLINE Vec max(Vec a, Vec b) { return a > b ? a : b; }
    /** sum + a·b；sum − a·b。 */
    static WHALE_FAST_INLINE Vec fma(Vec sum, Vec a, Vec b) { return sum + a * b; }
    static WHALE_FAST_INLINE Vec fms(Vec sum, Vec a, Vec b) { return sum - a * b; }
    template <int Lane>
    static WHALE_FAST_INLINE Vec fmaLane(Vec sum, Vec a, Vec b) { return sum + a * splat(b[Lane]); }
};

#if defined(__aarch64__) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)
/** 半精度：只有带半精度指令编译的文件里才有；进来之前必须先确认芯片支持。 */
struct HalfLanes {
    using Scalar = float16_t;
    using Vec = float16x8_t;
    static WHALE_FAST_INLINE float16_t scalar(float v) { return static_cast<float16_t>(v); }
    static WHALE_FAST_INLINE Vec load(const float16_t* p) { return vld1q_f16(p); }
    /** 展宽成单精度，要把很多个数加到一起时用。 */
    static WHALE_FAST_INLINE FloatLanes::Vec wide(const float16_t* p) {
        const Vec v = vld1q_f16(p);
        const float32x4_t half[2] = {vcvt_f32_f16(vget_low_f16(v)), vcvt_high_f32_f16(v)};
        FloatLanes::Vec out;
        static_assert(sizeof(half) == sizeof(out), "两条四个数的向量正好拼成一条");
        std::memcpy(&out, half, sizeof(out));
        return out;
    }
    static WHALE_FAST_INLINE void store(float16_t* p, Vec v) { vst1q_f16(p, v); }
    static WHALE_FAST_INLINE Vec splat(float v) { return vdupq_n_f16(static_cast<float16_t>(v)); }
    static WHALE_FAST_INLINE Vec add(Vec a, Vec b) { return vaddq_f16(a, b); }
    static WHALE_FAST_INLINE Vec sub(Vec a, Vec b) { return vsubq_f16(a, b); }
    static WHALE_FAST_INLINE Vec mul(Vec a, Vec b) { return vmulq_f16(a, b); }
    static WHALE_FAST_INLINE Vec max(Vec a, Vec b) { return vmaxq_f16(a, b); }
    static WHALE_FAST_INLINE Vec fma(Vec sum, Vec a, Vec b) { return vfmaq_f16(sum, a, b); }
    static WHALE_FAST_INLINE Vec fms(Vec sum, Vec a, Vec b) { return vfmsq_f16(sum, a, b); }
    template <int Lane>
    static WHALE_FAST_INLINE Vec fmaLane(Vec sum, Vec a, Vec b) { return vfmaq_laneq_f16(sum, a, b, Lane); }
};
#endif

}  // namespace fast
}  // namespace
