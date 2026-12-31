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

/** 一行 8 个输入通道里的第 Lane 个：乘 16 个权重，累加到 R 行上。Fresh = 这一组的头一个数，不用加。 */
template <class L, int R, int Lane, bool Fresh>
WHALE_FAST_INLINE void column(typename L::Vec (&sum)[R][2], const typename L::Vec (&in)[R], const typename L::Scalar* weight) {
    const typename L::Vec first = L::load(weight + Lane * kPanel);
    const typename L::Vec second = L::load(weight + Lane * kPanel + kLanes);
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) {
        if constexpr (Fresh) {
            sum[r][0] = L::template mulLane<Lane>(first, in[r]);
            sum[r][1] = L::template mulLane<Lane>(second, in[r]);
        } else {
            sum[r][0] = L::template fmaLane<Lane>(sum[r][0], first, in[r]);
            sum[r][1] = L::template fmaLane<Lane>(sum[r][1], second, in[r]);
        }
    }
}

template <class L, int R, bool Fresh>
WHALE_FAST_INLINE void eightColumns(typename L::Vec (&sum)[R][2], const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w) {
    typename L::Vec in[R];
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) in[r] = L::load(x + r * xRow);
    column<L, R, 0, Fresh>(sum, in, w);
    column<L, R, 1, false>(sum, in, w);
    column<L, R, 2, false>(sum, in, w);
    column<L, R, 3, false>(sum, in, w);
    column<L, R, 4, false>(sum, in, w);
    column<L, R, 5, false>(sum, in, w);
    column<L, R, 6, false>(sum, in, w);
    column<L, R, 7, false>(sum, in, w);
}

/** sum = x[R][from..end] · w[from..end][16]，从零加起。 */
template <class L, int R>
WHALE_FAST_INLINE void addUp(typename L::Vec (&sum)[R][2], const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w, int from, int end) {
    eightColumns<L, R, true>(sum, x + from, xRow, w + static_cast<std::ptrdiff_t>(from) * kPanel);
    for (int c = from + kLanes; c < end; c += kLanes) eightColumns<L, R, false>(sum, x + c, xRow, w + static_cast<std::ptrdiff_t>(c) * kPanel);
}

/** y[R][16] = x[R][channels] · w[channels][16]；Onto = 加在 y 原来的数上。每 group 个通道先加成一个小计，见 groupOf。 */
template <class L, int R, bool Onto>
void multiplyRows(const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w, int channels, int group,
                  typename L::Scalar* y, std::ptrdiff_t yRow) {
    using V = typename L::Vec;
    V sum[R][2];
    if (channels <= group) {
        addUp<L, R>(sum, x, xRow, w, 0, channels);
    } else {
        V total[R][2];
        addUp<L, R>(total, x, xRow, w, 0, group);
        for (int from = group; from < channels; from += group) {
            addUp<L, R>(sum, x, xRow, w, from, channels - from < group ? channels : from + group);
WHALE_FAST_UNROLL
            for (int r = 0; r < R; ++r) {
                total[r][0] = L::add(total[r][0], sum[r][0]);
                total[r][1] = L::add(total[r][1], sum[r][1]);
            }
        }
WHALE_FAST_UNROLL
        for (int r = 0; r < R; ++r) {
            sum[r][0] = total[r][0];
            sum[r][1] = total[r][1];
        }
    }
WHALE_FAST_UNROLL
    for (int r = 0; r < R; ++r) {
        typename L::Scalar* const to = y + r * yRow;
        if constexpr (Onto) {
            sum[r][0] = L::add(L::load(to), sum[r][0]);
            sum[r][1] = L::add(L::load(to + kLanes), sum[r][1]);
        }
        L::store(to, sum[r][0]);
        L::store(to + kLanes, sum[r][1]);
    }
}

template <class L, bool Onto>
void multiply(const typename L::Scalar* x, std::ptrdiff_t xRow, const typename L::Scalar* w, int channels, int group,
              typename L::Scalar* y, std::ptrdiff_t yRow, int rows) {
    int r = 0;
    for (; r + kTile <= rows; r += kTile) multiplyRows<L, kTile, Onto>(x + r * xRow, xRow, w, channels, group, y + r * yRow, yRow);
    if (r + 4 <= rows) { multiplyRows<L, 4, Onto>(x + r * xRow, xRow, w, channels, group, y + r * yRow, yRow); r += 4; }
    if (r + 2 <= rows) { multiplyRows<L, 2, Onto>(x + r * xRow, xRow, w, channels, group, y + r * yRow, yRow); r += 2; }
    if (r < rows) multiplyRows<L, 1, Onto>(x + r * xRow, xRow, w, channels, group, y + r * yRow, yRow);
}

/**
 * T-216：几百个数一口气加成一个，加到后面，每加一次都按已经很大的总和舍入，误差越滚越大。
 * 分组先加成小计再相加，误差和「组的大小 + 组数」成正比，两者相近时最小；凑成 8 的倍数，一样准就取大的，少加几次。
 */
constexpr int groupOf(int count) {
    int group = kLanes;
    while (group * (group + kLanes) <= count) group += kLanes;
    return group;
}

// ---- 32 点实数变换（按奇偶对半拆，每个数是一条 8 通道的向量） ----

/** cos(2πj/32)，j = 0..8；sin 从另一头取。 */
constexpr float kCos[9] = {1.0F, 0.98078528F, 0.92387953F, 0.83146961F, 0.70710678F, 0.55557023F, 0.38268343F, 0.19509032F, 0.0F};
/** tan(2πj/32)，j = 0..4；过了 45° 换成余切，也从这里取。 */
constexpr float kTan[5] = {0.0F, 0.19891237F, 0.41421356F, 0.66817864F, 1.0F};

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
            // 转 angle/32 圈：先提出 cos（过了 45° 就提 sin），实部那次乘法就能并进后面的加减里，少一步，也少舍入一次。
            const int angle = k * (kPoints / N);
            const bool flat = angle <= 4;
            const float size = kCos[flat ? angle : 8 - angle];
            const V lean = L::splat(kTan[flat ? angle : 8 - angle]);
            const V leanRe = flat ? L::fma(oddRe[k], oddIm[k], lean) : L::fma(oddIm[k], oddRe[k], lean);
            const V leanIm = flat ? L::fms(oddIm[k], oddRe[k], lean) : L::fms(oddRe[k], oddIm[k], lean);
            const V turnedIm = L::mul(leanIm, L::splat(flat ? size : -size));
            re[k] = L::fma(evenRe[k], leanRe, L::splat(size));
            im[k] = L::add(evenIm[k], turnedIm);
            re[N / 2 - k] = L::fms(evenRe[k], leanRe, L::splat(size));
            im[N / 2 - k] = L::sub(turnedIm, evenIm[k]);
        }
        re[N / 4] = evenRe[N / 4];
        im[N / 4] = L::sub(L::splat(0.0F), oddRe[N / 4]);
    }

    /** 逆变换，结果是原来的 N 倍（1/N 已经并进权重里）。这一层管第 At、At + Stride……个；第 Need 个往后没人要，不算。 */
    template <int Need, int At = 0, int Stride = 1>
    static WHALE_FAST_INLINE void inverse(const V* re, const V* im, V* out) {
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
        Transform<L, N / 2>::template inverse<Need, At, 2 * Stride>(evenRe, evenIm, out);
        Transform<L, N / 2>::template inverse<Need, At + Stride, 2 * Stride>(oddRe, oddIm, out);
    }
};

template <class L>
struct Transform<L, 2> {
    using V = typename L::Vec;
    static WHALE_FAST_INLINE void forward(const V* in, int stride, V* re, V*) {
        re[0] = L::add(in[0], in[stride]);
        re[1] = L::sub(in[0], in[stride]);
    }
    template <int Need, int At, int Stride>
    static WHALE_FAST_INLINE void inverse(const V* re, const V*, V* out) {
        if constexpr (At < Need) out[At] = L::add(re[0], re[1]);
        if constexpr (At + Stride < Need) out[At + Stride] = L::sub(re[0], re[1]);
    }
};

/** 中间每个频率存三份：实部加虚部、实部、虚部。 */
constexpr int sumPlane(int k) { return 2 + 3 * (k - 1); }

// ---- Winograd F(4,3)，取点 0、1、−1、1/2、−2、无穷 ----
// 每行提一个公因子到权重那边：剩下的系数半精度都能一个不差地存下，而且第一个是 1，省一次乘法。

constexpr float kWinoTake[kWinoIn][kWinoIn] = {
    {1.0F, -1.5F, -2.0F, 1.5F, 1.0F, 0.0F},
    {0.0F, 1.0F, -0.5F, -2.5F, -1.0F, 0.0F},
    {0.0F, 1.0F, -2.5F, 0.5F, 1.0F, 0.0F},
    {0.0F, 1.0F, 0.5F, -1.0F, -0.5F, 0.0F},
    {0.0F, 1.0F, -2.0F, -1.0F, 2.0F, 0.0F},
    {0.0F, 1.0F, -1.5F, -2.0F, 1.5F, 1.0F},
};
constexpr double kWinoWeight[kWinoIn][3] = {
    {1.0, 0.0, 0.0},
    {-1.0 / 3, -1.0 / 3, -1.0 / 3},
    {-1.0 / 3, 1.0 / 3, -1.0 / 3},
    {32.0 / 15, 16.0 / 15, 8.0 / 15},
    {1.0 / 30, -1.0 / 15, 2.0 / 15},
    {0.0, 0.0, 1.0},
};
constexpr float kWinoGive[kWinoOut][kWinoIn] = {
    {1.0F, 1.0F, 1.0F, 1.0F, 1.0F, 0.0F},
    {0.0F, 1.0F, -1.0F, 0.5F, -2.0F, 0.0F},
    {0.0F, 1.0F, 1.0F, 0.25F, 4.0F, 0.0F},
    {0.0F, 1.0F, -1.0F, 0.125F, -8.0F, 1.0F},
};

/** 这一行第一个不是 0 的系数在哪；它一定是 1，直接拿来用。 */
constexpr int leadOf(const float (&row)[kWinoIn]) {
    int at = 0;
    while (!(row[at] > 0.0F || row[at] < 0.0F)) ++at;
    return at;
}

template <class L, const auto& Table, int Row, int From>
WHALE_FAST_INLINE typename L::Vec combineRest(typename L::Vec sum, const typename L::Vec (&in)[kWinoIn]) {
    if constexpr (From == kWinoIn) {
        return sum;
    } else if constexpr (Table[Row][From] > 0.0F || Table[Row][From] < 0.0F) {
        return combineRest<L, Table, Row, From + 1>(L::fma(sum, in[From], L::splat(Table[Row][From])), in);
    } else {
        return combineRest<L, Table, Row, From + 1>(sum, in);
    }
}

/** Σ Table[Row][i] · in[i]。 */
template <class L, const auto& Table, int Row>
WHALE_FAST_INLINE typename L::Vec combine(const typename L::Vec (&in)[kWinoIn]) {
    constexpr int kLead = leadOf(Table[Row]);
    static_assert(Table[Row][kLead] >= 1.0F && Table[Row][kLead] <= 1.0F, "第一个系数是 1");
    return combineRest<L, Table, Row, kLead + 1>(in[kLead], in);
}

// ---- 一块的变换：进去之前、出来之后 ----

/** 从 in 起每隔 step 取一个位置，变换后各张矩阵各写一份，相邻两份隔 apart。 */
template <class L, bool Winograd>
WHALE_FAST_INLINE void takeApart(const typename L::Scalar* in, std::ptrdiff_t step, typename L::Scalar* to, std::ptrdiff_t apart) {
    using V = typename L::Vec;
    if constexpr (Winograd) {
        V x[kWinoIn];
WHALE_FAST_UNROLL
        for (int n = 0; n < kWinoIn; ++n) x[n] = L::load(in + n * step);
        L::store(to, combine<L, kWinoTake, 0>(x));
        L::store(to + apart, combine<L, kWinoTake, 1>(x));
        L::store(to + 2 * apart, combine<L, kWinoTake, 2>(x));
        L::store(to + 3 * apart, combine<L, kWinoTake, 3>(x));
        L::store(to + 4 * apart, combine<L, kWinoTake, 4>(x));
        L::store(to + 5 * apart, combine<L, kWinoTake, 5>(x));
    } else {
        V x[kPoints], re[kPoints / 2 + 1], im[kPoints / 2 + 1];
WHALE_FAST_UNROLL
        for (int n = 0; n < kPoints; ++n) x[n] = L::load(in + n * step);
        Transform<L, kPoints>::forward(x, 1, re, im);
        L::store(to, re[0]);
        L::store(to + apart, re[kPoints / 2]);
WHALE_FAST_UNROLL
        for (int k = 1; k < kPoints / 2; ++k) {
            L::store(to + sumPlane(k) * apart, L::add(re[k], im[k]));
            L::store(to + (sumPlane(k) + 1) * apart, re[k]);
            L::store(to + (sumPlane(k) + 2) * apart, im[k]);
        }
    }
}

/** 各张矩阵乘完以后变回来，得到这一块的 Gives 个位置，偏置已经加上。 */
template <class L, int Gives>
WHALE_FAST_INLINE void putTogether(const typename L::Scalar* from, std::ptrdiff_t apart, typename L::Vec bias, typename L::Vec (&y)[Gives]) {
    using V = typename L::Vec;
    if constexpr (Gives == kWinoOut) {
        V m[kWinoIn];
WHALE_FAST_UNROLL
        for (int p = 0; p < kWinoIn; ++p) m[p] = L::load(from + p * apart);
        y[0] = L::add(combine<L, kWinoGive, 0>(m), bias);
        y[1] = L::add(combine<L, kWinoGive, 1>(m), bias);
        y[2] = L::add(combine<L, kWinoGive, 2>(m), bias);
        y[3] = L::add(combine<L, kWinoGive, 3>(m), bias);
    } else {
        V re[kPoints / 2 + 1], im[kPoints / 2 + 1];
        re[0] = L::add(L::load(from), bias);  // 直流那一格加上偏置，每个位置就都加上了
        re[kPoints / 2] = L::load(from + apart);
WHALE_FAST_UNROLL
        for (int k = 1; k < kPoints / 2; ++k) {
            const V both = L::load(from + sumPlane(k) * apart);
            re[k] = L::sub(both, L::load(from + (sumPlane(k) + 2) * apart));
            im[k] = L::add(both, L::load(from + (sumPlane(k) + 1) * apart));
        }
        Transform<L, kPoints>::template inverse<Gives>(re, im, y);
    }
}

/** 对每一行做一遍；行数正好是 Count 时整个摊开，末尾不满一块的才一行一行来。 */
template <int Count, class Each>
WHALE_FAST_INLINE void forRows(int rows, Each each) {
    if (rows == Count) {
WHALE_FAST_UNROLL
        for (int n = 0; n < Count; ++n) each(n);
    } else {
        for (int n = 0; n < rows; ++n) each(n);
    }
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
    template <int Lane>
    static WHALE_FAST_INLINE Vec mulLane(Vec a, Vec b) { return a * splat(b[Lane]); }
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
    template <int Lane>
    static WHALE_FAST_INLINE Vec mulLane(Vec a, Vec b) { return vmulq_laneq_f16(a, b, Lane); }
};
#endif

}  // namespace fast
}  // namespace
