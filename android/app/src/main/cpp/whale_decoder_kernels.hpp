/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 声码器的内核本体，每种精度的 .cpp 各包含一次；为什么全放在匿名命名空间里见 whale_fast_conv.hpp。
//
// 数据按 [位置][通道] 摆，每个缓冲在第 0 行之前留着「历史」的位置，最后一行之后留着补零的位置，
// 所以每层卷积都不用管边界：该读历史就读到历史，该读零就读到零。
#pragma once

#include <initializer_list>

#include "whale_decoder.hpp"
#include "whale_fast_conv.hpp"

namespace {
namespace decoder {

using namespace fast;

using whale_decoder::kFramesPerSecond;
using whale_decoder::kMaxFrames;
using whale_decoder::kMaxStages;
using whale_decoder::kOutputPerFrame;
using whale_decoder::kResidual;
using whale_decoder::Request;
using whale_decoder::Shape;
using whale_decoder::Weights;

constexpr int kPadBefore = 25;                // 11 抽头、扩张 5 往前看 25 行，是最远的
constexpr int kPadAfter = 5 * kPoints + 25;   // 最后一块变换会伸到末尾之后
constexpr int kSamplePad = 64;                // 音源和波形两头的余量
constexpr int kEndTaps = 7;                   // 第一层和最后一层卷积
constexpr int kToneTaps = 24;                 // 重采样时每个输出用到几个输入
constexpr int kHiss = 8192;                   // 气声表
constexpr int kMaxSteps = 3 + kMaxStages * (kResidual + 1) + 2;
constexpr float kSlope = 0.1F;
constexpr float kLastSlope = 0.01F;

inline float fromHalf(unsigned short bits) noexcept {
#if defined(__aarch64__)
    __fp16 value;
    std::memcpy(&value, &bits, sizeof(value));
    return static_cast<float>(value);
#else
    const unsigned sign = (bits & 0x8000U) << 16U;
    const unsigned exponent = (bits >> 10U) & 31U;
    const unsigned mantissa = bits & 1023U;
    if (exponent == 0) {
        const float small = static_cast<float>(mantissa) / 16777216.0F;
        return sign != 0 ? -small : small;
    }
    const unsigned raw = sign | (exponent == 31 ? 0x7F800000U : (exponent + 112U) << 23U) | (mantissa << 13U);
    float value;
    std::memcpy(&value, &raw, sizeof(value));
    return value;
#endif
}

/** 把一个整数搅匀，气声按样本位置取值就靠它：同一个位置永远取到同一个数。 */
inline unsigned long long stir(unsigned long long v) noexcept {
    v += 0x9E3779B97F4A7C15ULL;
    v = (v ^ (v >> 30U)) * 0xBF58476D1CE4E5B9ULL;
    v = (v ^ (v >> 27U)) * 0x94D049BB133111EBULL;
    return v ^ (v >> 31U);
}

/** 一层残差卷积，权重已经换成快速卷积要的摆法。 */
template <class T>
struct Residual {
    bool winograd = false;
    int taps = 0;
    int dilation = 0;
    int planes = 0;  // 几张矩阵
    int gives = 0;   // 一块出几个位置
    int reads = 0;   // 一块读几个位置
    Buffer<T> weight;  // [矩阵][16 通道一组][进][16]
    Buffer<T> bias;

    int before() const noexcept { return (taps - 1) / 2 * dilation; }
    int after() const noexcept { return (reads - 1) * dilation - before(); }
};

/** 上采样加上音源注入：两样都往同一片输出上累加。 */
template <class T>
struct Rise {
    int up = 0;
    int taps = 0;
    int pad = 0;
    int in = 0;
    int out = 0;
    int stride = 0;  // 这一级的一个位置对应音源的几个样本
    int lead = 0;    // 音源卷积往前看几个样本
    int reach = 0;   // 音源卷积的核长，补零凑成 8 的倍数
    Buffer<T> weight;  // [抽头][16 通道一组][进][16]
    Buffer<T> source;  // [16 通道一组][抽头][16]
    Buffer<T> bias;    // 两层的偏置加在一起

    /** 第一个输出、最后一个输出分别伸到输入的哪里。 */
    int before() const noexcept { return (taps - 1 - pad) / up; }
    int after() const noexcept { return (up - 1 + pad) / up; }
};

/** 权重一张一张往后读。 */
struct Reader {
    const unsigned short* at;
    const unsigned short* take(long long count) noexcept {
        const unsigned short* here = at;
        at += count;
        return here;
    }
};

/** 把 [出][进] 这样一张矩阵摆成 [16 通道一组][进][16]；value(出, 进) 给出每个数。 */
template <class L, class Value>
void lay(typename L::Scalar* to, int out, int in, Value value) {
    for (int panel = 0; panel < out; panel += kPanel) {
        for (int i = 0; i < in; ++i) {
            for (int o = 0; o < kPanel; ++o) *to++ = L::scalar(value(panel + o, i));
        }
    }
}

/** 每张矩阵都是各抽头按一行系数加起来的；先算一小片再写出去，不在几十片内存之间来回跳。 */
template <class L>
bool compile(const unsigned short* weight, const unsigned short* bias, int channels, int taps, int dilation, Residual<typename L::Scalar>& conv) {
    using F = FloatLanes;
    conv.winograd = taps == 3;
    conv.taps = taps;
    conv.dilation = dilation;
    conv.planes = conv.winograd ? kWinoIn : kSpectrum;
    conv.reads = conv.winograd ? kWinoIn : kPoints;
    conv.gives = conv.winograd ? kWinoOut : kPoints - taps + 1;
    float share[kSpectrum][11] = {};
    for (int j = 0; j < taps; ++j) {
        if (conv.winograd) {
            for (int p = 0; p < kWinoIn; ++p) share[p][j] = static_cast<float>(kWinoWeight[p][j]);
            continue;
        }
        // 卷积层算的是相关，所以取共轭：虚部是 +sin。逆变换差的 1/32 也并在这里。
        for (int k = 0; k <= kPoints / 2; ++k) {
            const double angle = 2.0 * 3.14159265358979323846 * ((j * k) % kPoints) / kPoints;
            const double re = std::cos(angle) / kPoints;
            const double im = std::sin(angle) / kPoints;
            if (k == 0) share[0][j] = static_cast<float>(re);
            else if (k == kPoints / 2) share[1][j] = static_cast<float>(re);
            else {
                share[sumPlane(k)][j] = static_cast<float>(re);
                share[sumPlane(k) + 1][j] = static_cast<float>(im - re);
                share[sumPlane(k) + 2][j] = static_cast<float>(re + im);
            }
        }
    }
    const std::ptrdiff_t plane = static_cast<std::ptrdiff_t>(channels) * channels;
    if (!conv.weight.allocate(static_cast<std::size_t>(plane * conv.planes)) || !conv.bias.allocate(static_cast<std::size_t>(channels))) return false;
    for (int c = 0; c < channels; ++c) conv.bias.data[c] = L::scalar(fromHalf(bias[c]));
    constexpr int kSlice = 32;
    float tap[kSlice][11][kPanel];
    for (int panel = 0; panel < channels; panel += kPanel) {
        for (int first = 0; first < channels; first += kSlice) {
            const int count = channels - first < kSlice ? channels - first : kSlice;
            for (int o = 0; o < kPanel; ++o) {
                const unsigned short* row = weight + (static_cast<std::ptrdiff_t>(panel + o) * channels + first) * taps;
                for (int i = 0; i < count; ++i) {
                    for (int j = 0; j < taps; ++j) tap[i][j][o] = fromHalf(*row++);
                }
            }
            for (int p = 0; p < conv.planes; ++p) {
                typename L::Scalar* to = conv.weight.data + p * plane + static_cast<std::ptrdiff_t>(panel) * channels + static_cast<std::ptrdiff_t>(first) * kPanel;
                for (int i = 0; i < count; ++i) {
                    F::Vec low = F::splat(0.0F);
                    F::Vec high = F::splat(0.0F);
                    for (int j = 0; j < taps; ++j) {
                        const F::Vec by = F::splat(share[p][j]);
                        low = F::fma(low, F::load(tap[i][j]), by);
                        high = F::fma(high, F::load(tap[i][j] + kLanes), by);
                    }
                    float made[kPanel];
                    F::store(made, low);
                    F::store(made + kLanes, high);
                    for (int o = 0; o < kPanel; ++o) *to++ = L::scalar(made[o]);
                }
            }
        }
    }
    return true;
}

/** 每张矩阵之间错开几条缓存行：间隔正好是 2 的幂时，几十路数据会挤进同一组缓存里互相赶。 */
constexpr std::ptrdiff_t kStagger = 3 * 32;

/** 一次领多少行，中间数据才吃得进二级缓存；几条线程分的时候再切细一点，免得最后一段落在一个人手里大家等他。 */
inline int sliceRows(long long bytesPerRow, int budgetBytes, int total, int workers) noexcept {
    long long rows = budgetBytes / bytesPerRow;
    if (workers > 1 && rows > total / (4 * workers)) rows = total / (4 * workers);
    return static_cast<int>(rows < kTile ? kTile : (rows > 512 ? 512 : rows / kTile * kTile));
}

template <class L>
struct Machine {
    using T = typename L::Scalar;
    using V = typename L::Vec;
    using F = FloatLanes;

    enum class Job { kSource, kFirst, kRise, kResidual, kLast, kResample };
    /** 残差卷积的结果怎么收：顺手把激活和相加做掉，不为它们再把整片数据读写一遍。 */
    enum class Sink {
        kBend,    // 前一层：激活后给后一层
        kKeep,    // 后一层：加回主干，激活后给下一组
        kStart,   // 第一个残差块收尾
        kGrow,    // 第二个残差块收尾
        kFinish,  // 第三个残差块收尾：取平均，激活后给下一级
    };

    /** 这一步的输入：开工前先接上历史、留下历史、末尾补零。 */
    struct Edge {
        T* origin;
        int channels;
        int perFrame;
        int before;
        int after;
        std::ptrdiff_t at;  // 历史存在 memory 的哪里
    };
    struct Step {
        Job job;
        int stage;
        int perFrame;
        int group;
        int edges;
        Edge edge[2];
        const Residual<T>* conv;
        const T* from;
        const T* base;  // kKeep：加到谁身上
        Sink sink;
    };
    struct Arena {
        Buffer<T> in;
        Buffer<T> out;
    };

    Shape shape{};
    int hop = 0;      // 一帧多少个音源样本
    int workers = 1;
    int budget = 0;
    int last = 0;     // 最后一级几个通道

    Buffer<T> firstWeight, firstBias;
    Rise<T> rise[kMaxStages];
    Residual<T> residual[kMaxStages][kResidual];
    Buffer<float> lastWeight;
    Buffer<float> filter;  // [相位][24]，已经倒过来，从前往后点乘
    int filterUp = 0;
    int filterDown = 0;
    float sourceWeight = 0.0F;
    float sourceBias = 0.0F;
    Buffer<float> hiss;

    // 各缓冲的第 0 行离开头 kPadBefore 行，行宽随这一级的通道数变。
    Buffer<T> features, carry, given, lit, kept, total, odd, even, excite;
    Buffer<float> tone, audio;
    Buffer<T> memory;
    float toneMemory[kToneTaps] = {};
    Arena arenas[whale_decoder::kMaxWorkers];

    Step step[kMaxSteps]{};
    int steps = 0;

    int frames = 0;
    int keep = 0;
    bool warm = false;
    float noise = 1.0F;
    long long sample = 0;
    float cycles[kMaxFrames] = {};
    float turn[kMaxFrames] = {};
    bool voiced[kMaxFrames] = {};

    static T* origin(const Buffer<T>& b, int channels) noexcept { return b.data + static_cast<std::ptrdiff_t>(kPadBefore) * channels; }
    float* toneOrigin() const noexcept { return tone.data + kSamplePad; }

    // ---- 打开 ----

    bool build(const Shape& s, const Weights& w, int crew, int budgetBytes) {
        shape = s;
        workers = crew;
        budget = budgetBytes;
        hop = s.rate / kFramesPerSecond;
        last = s.stage[s.stages - 1].channels;
        sourceWeight = w.floats[0];
        sourceBias = w.floats[1];
        if (!buildWeights(Reader{w.halves}) || !buildFilter(w.floats + 2) || !buildHiss() || !buildBuffers()) return false;
        return buildSteps();
    }

    bool buildWeights(Reader reader) {
        const int in = shape.features;
        const int first = shape.first;
        const std::ptrdiff_t square = static_cast<std::ptrdiff_t>(in) * first;
        if (!firstWeight.allocate(static_cast<std::size_t>(square * kEndTaps)) || !firstBias.allocate(static_cast<std::size_t>(first))) return false;
        const unsigned short* w = reader.take(square * kEndTaps);
        for (int j = 0; j < kEndTaps; ++j) {
            lay<L>(firstWeight.data + j * square, first, in, [&](int o, int i) { return fromHalf(w[(static_cast<std::ptrdiff_t>(o) * in + i) * kEndTaps + j]); });
        }
        const unsigned short* b = reader.take(first);
        for (int c = 0; c < first; ++c) firstBias.data[c] = L::scalar(fromHalf(b[c]));

        int from = first;
        int stride = hop;
        for (int i = 0; i < shape.stages; ++i) {
            const whale_decoder::StageShape& s = shape.stage[i];
            Rise<T>& r = rise[i];
            stride /= s.up;
            r.up = s.up;
            r.taps = s.taps;
            r.pad = (s.taps - s.up) / 2;
            r.in = from;
            r.out = s.channels;
            r.stride = stride;
            r.lead = stride / 2;
            const int core = stride > 1 ? 2 * stride : 1;
            r.reach = (core + kLanes - 1) / kLanes * kLanes;
            const std::ptrdiff_t area = static_cast<std::ptrdiff_t>(r.in) * r.out;
            if (!r.weight.allocate(static_cast<std::size_t>(area * r.taps)) || !r.source.allocate(static_cast<std::size_t>(r.reach * r.out)) ||
                !r.bias.allocate(static_cast<std::size_t>(r.out))) {
                return false;
            }
            const unsigned short* up = reader.take(area * r.taps);
            for (int j = 0; j < r.taps; ++j) {
                lay<L>(r.weight.data + j * area, r.out, r.in, [&](int o, int n) { return fromHalf(up[(static_cast<std::ptrdiff_t>(n) * r.out + o) * r.taps + j]); });
            }
            const unsigned short* upBias = reader.take(r.out);
            const unsigned short* pulse = reader.take(static_cast<long long>(r.out) * core);
            lay<L>(r.source.data, r.out, r.reach, [&](int o, int n) { return n < core ? fromHalf(pulse[static_cast<std::ptrdiff_t>(o) * core + n]) : 0.0F; });
            const unsigned short* pulseBias = reader.take(r.out);
            for (int c = 0; c < r.out; ++c) r.bias.data[c] = L::scalar(fromHalf(upBias[c]) + fromHalf(pulseBias[c]));

            constexpr int kTaps[3] = {3, 7, 11};
            constexpr int kDilations[3] = {1, 3, 5};
            for (int n = 0; n < kResidual; ++n) {
                const int taps = kTaps[n / 6];
                const unsigned short* weight = reader.take(static_cast<long long>(r.out) * r.out * taps);
                if (!compile<L>(weight, reader.take(r.out), r.out, taps, n % 2 == 0 ? kDilations[n / 2 % 3] : 1, residual[i][n])) return false;
            }
            from = r.out;
        }
        if (!lastWeight.allocate(static_cast<std::size_t>(last * kEndTaps))) return false;
        const unsigned short* end = reader.take(static_cast<long long>(last) * kEndTaps);
        for (int c = 0; c < last; ++c) {
            for (int j = 0; j < kEndTaps; ++j) lastWeight.data[j * last + c] = fromHalf(end[c * kEndTaps + j]);
        }
        return true;
    }

    /** 重采样：先插零再滤波再抽取。每个输出只用到 24 个输入，按相位把滤波器拆好。 */
    bool buildFilter(const float* taps) {
        if (shape.rate == 48000) return true;
        filterUp = shape.rate == 40000 ? 6 : 3;
        filterDown = shape.rate == 40000 ? 5 : 2;
        if (!filter.allocate(static_cast<std::size_t>(filterUp * kToneTaps))) return false;
        for (int phase = 0; phase < filterUp; ++phase) {
            for (int k = 0; k < kToneTaps; ++k) filter.data[phase * kToneTaps + kToneTaps - 1 - k] = taps[phase + k * filterUp];
        }
        return true;
    }

    /** 第一个输出落在滤波器正中间，和模板里切掉开头那一段是一回事。 */
    int filterStart() const noexcept { return filterUp * kToneTaps / 2 - 1; }
    int toneBefore() const noexcept { return kToneTaps - 1 - filterStart() / filterUp; }

    bool buildHiss() {
        if (!hiss.allocate(kHiss)) return false;
        for (int i = 0; i < kHiss; i += 2) {
            const double first = static_cast<double>((stir(static_cast<unsigned long long>(i)) >> 11U) + 1U) / 9007199254740993.0;
            const double second = static_cast<double>(stir(static_cast<unsigned long long>(i) + 1U) >> 11U) / 9007199254740992.0;
            const double radius = std::sqrt(-2.0 * std::log(first));
            hiss.data[i] = static_cast<float>(radius * std::cos(2.0 * 3.14159265358979323846 * second));
            hiss.data[i + 1] = static_cast<float>(radius * std::sin(2.0 * 3.14159265358979323846 * second));
        }
        return true;
    }

    bool buildBuffers() {
        const auto need = [this](int perFrame, int channels) {
            return static_cast<std::size_t>(shape.frames * perFrame + kPadBefore + kPadAfter) * static_cast<std::size_t>(channels);
        };
        std::size_t most = 0;
        std::size_t arena = 0;
        int perFrame = 1;
        for (int i = 0; i < shape.stages; ++i) {
            perFrame *= shape.stage[i].up;
            const std::size_t size = need(perFrame, shape.stage[i].channels);
            if (size > most) most = size;
            for (const Residual<T>& conv : residual[i]) {
                const std::size_t rows = static_cast<std::size_t>(sliceRows(rowBytes(conv, shape.stage[i].channels), budget, 1 << 30, 1));
                const std::size_t size2 = (rows * static_cast<std::size_t>(shape.stage[i].channels) + static_cast<std::size_t>(kStagger)) * static_cast<std::size_t>(conv.planes);
                if (size2 > arena) arena = size2;
            }
        }
        const std::size_t head = need(1, shape.first);
        bool ok = features.allocate(need(1, shape.features)) && carry.allocate(head > most ? head : most);
        for (Buffer<T>* b : {&given, &lit, &kept, &total, &odd, &even}) ok = ok && b->allocate(most);
        for (int i = 0; i < workers; ++i) ok = ok && arenas[i].in.allocate(arena) && arenas[i].out.allocate(arena);
        const std::size_t samples = static_cast<std::size_t>(shape.frames * hop + 2 * kSamplePad);
        return ok && excite.allocate(samples) && tone.allocate(samples) && audio.allocate(static_cast<std::size_t>(shape.frames * kOutputPerFrame));
    }

    static long long rowBytes(const Residual<T>& conv, int channels) noexcept { return 2LL * conv.planes * channels * static_cast<long long>(sizeof(T)); }

    bool buildSteps() {
        std::ptrdiff_t kept_ = 0;
        const auto edge = [&](T* at, int channels, int perFrame, int before, int after) {
            const Edge e{at, channels, perFrame, before, after, kept_};
            kept_ += static_cast<std::ptrdiff_t>(before) * channels;
            return e;
        };
        const auto add = [&](Job job, int stage, int perFrame, int group) -> Step& {
            Step& s = step[steps++];
            s.job = job;
            s.stage = stage;
            s.perFrame = perFrame;
            s.group = group;
            return s;
        };
        const auto feed = [](Step& s, const Edge& e) { s.edge[s.edges++] = e; };

        add(Job::kSource, 0, hop, 0);
        feed(add(Job::kFirst, 0, 1, 0), edge(origin(features, shape.features), shape.features, 1, kEndTaps / 2, kEndTaps / 2));
        int perFrame = 1;
        for (int i = 0; i < shape.stages; ++i) {
            const Rise<T>& r = rise[i];
            const int c = r.out;
            Step& up = add(Job::kRise, i, perFrame, 1 + 2 * i);
            feed(up, edge(origin(carry, r.in), r.in, perFrame, r.before(), r.after()));
            // 各级看音源的远近不同，第一级看得最远，一次留够。
            if (i == 0) feed(up, edge(excite.data + kSamplePad, 1, hop, r.lead, r.lead + kLanes));
            perFrame *= r.up;
            T* const g = origin(given, c);
            T* const k = origin(kept, c);
            for (int n = 0; n < kResidual; ++n) {
                const int block = n / 6;
                const int unit = n / 2 % 3;
                const bool second = n % 2 == 1;
                const Residual<T>& conv = residual[i][n];
                Step& s = add(Job::kResidual, i, perFrame, 2 + 2 * i);
                T* const from = origin(second ? even : (unit == 0 ? lit : odd), c);
                // 三个残差块的头一层吃的是同一份输入，历史只存一次，按看得最远的那层留。
                if (second || unit > 0) feed(s, edge(from, c, perFrame, conv.before(), conv.after()));
                else if (block == 0) feed(s, edge(from, c, perFrame, residual[i][12].before(), residual[i][6].after()));
                s.conv = &conv;
                s.from = from;
                s.base = unit == 0 ? g : k;
                if (!second) s.sink = Sink::kBend;
                else if (unit < 2) s.sink = Sink::kKeep;
                else s.sink = block == 0 ? Sink::kStart : (block == 1 ? Sink::kGrow : Sink::kFinish);
            }
        }
        const int close = 1 + 2 * shape.stages;
        feed(add(Job::kLast, 0, hop, close), edge(origin(carry, last), last, hop, kEndTaps / 2, kEndTaps / 2));
        if (filter.size > 0) add(Job::kResample, 0, kOutputPerFrame, close);
        return memory.allocate(static_cast<std::size_t>(kept_));
    }

    void free() noexcept {
        for (Buffer<T>* b : {&firstWeight, &firstBias, &features, &carry, &given, &lit, &kept, &total, &odd, &even, &excite, &memory}) b->free();
        for (Buffer<float>* b : {&lastWeight, &filter, &hiss, &tone, &audio}) b->free();
        for (Rise<T>& r : rise) {
            r.weight.free();
            r.source.free();
            r.bias.free();
        }
        for (auto& stage : residual) {
            for (Residual<T>& conv : stage) {
                conv.weight.free();
                conv.bias.free();
            }
        }
        for (Arena& a : arenas) {
            a.in.free();
            a.out.free();
        }
    }

    long long bytes() const noexcept {
        std::size_t halves = 0;
        for (const Buffer<T>* b : {&firstWeight, &firstBias, &features, &carry, &given, &lit, &kept, &total, &odd, &even, &excite, &memory}) halves += b->size;
        for (const Rise<T>& r : rise) halves += r.weight.size + r.source.size + r.bias.size;
        for (const auto& stage : residual) {
            for (const Residual<T>& conv : stage) halves += conv.weight.size + conv.bias.size;
        }
        for (const Arena& a : arenas) halves += a.in.size + a.out.size;
        const std::size_t floats = lastWeight.size + filter.size + hiss.size + tone.size + audio.size;
        return static_cast<long long>(halves * sizeof(T) + floats * sizeof(float));
    }

    // ---- 每一块 ----

    void begin(const Request& r) noexcept {
        frames = r.frames;
        keep = r.keep;
        warm = r.warm;
        noise = r.noise;
        sample = r.start * hop;
        double at = static_cast<double>(r.phase);
        for (int f = 0; f < frames; ++f) {
            const float hz = r.pitch[f];
            voiced[f] = std::isfinite(hz) && hz > 0.0F;
            const double each = voiced[f] ? static_cast<double>(hz) / shape.rate : 0.0;
            at -= std::floor(at);
            cycles[f] = static_cast<float>(at);
            turn[f] = static_cast<float>(each);
            at += each * hop;
        }
        T* to = origin(features, shape.features);
        for (int f = 0; f < frames; ++f) {
            for (int c = 0; c < shape.features; ++c) *to++ = L::scalar(r.features[static_cast<std::ptrdiff_t>(c) * r.stride + r.from + f]);
        }
    }

    int totalOf(int at) const noexcept {
        const Step& s = step[at];
        const int rows = s.perFrame * frames;
        return s.job == Job::kResidual ? blocksBefore(*s.conv, rows, s.conv->dilation) : rows;
    }

    int unitOf(int at) const noexcept {
        const Step& s = step[at];
        switch (s.job) {
            case Job::kResidual: return sliceRows(rowBytes(*s.conv, shape.stage[s.stage].channels), budget, totalOf(at), workers);
            case Job::kRise: {
                const Rise<T>& r = rise[s.stage];
                return sliceRows(static_cast<long long>(r.up) * r.out * static_cast<long long>(sizeof(T)), 48 << 10, totalOf(at), workers);
            }
            case Job::kFirst: return kTile;
            default: return 512;
        }
    }

    /** 顺序不能反：先把旧历史接到前面，再从（可能就包含那段旧历史的）数据里截新的。 */
    template <class S>
    static void settle(S* at, S* store, int channels, int before, int rows, int after, bool resume, std::ptrdiff_t keepRow) noexcept {
        const std::size_t size = static_cast<std::size_t>(before * channels) * sizeof(S);
        S* const left = at - static_cast<std::ptrdiff_t>(before) * channels;
        if (resume) std::memcpy(left, store, size);
        else std::memset(left, 0, size);
        std::memset(at + static_cast<std::ptrdiff_t>(rows) * channels, 0, static_cast<std::size_t>(after * channels) * sizeof(S));
        if (keepRow > 0) std::memcpy(store, at + (keepRow - before) * channels, size);
    }

    void prepare(int at) noexcept {
        const Step& s = step[at];
        for (int i = 0; i < s.edges; ++i) {
            const Edge& e = s.edge[i];
            settle(e.origin, memory.data + e.at, e.channels, e.before, e.perFrame * frames, e.after, warm, static_cast<std::ptrdiff_t>(keep) * e.perFrame);
        }
        if (s.job == Job::kResample) {
            settle(toneOrigin(), toneMemory, 1, toneBefore(), hop * frames, kToneTaps, warm, static_cast<std::ptrdiff_t>(keep) * hop);
        }
    }

    void work(int at, int from, int count, int worker) noexcept {
        const Step& s = step[at];
        switch (s.job) {
            case Job::kSource: source(from, count); break;
            case Job::kFirst: enter(from, count); break;
            case Job::kRise: climb(rise[s.stage], from, count); break;
            case Job::kResidual: residualRows(s, shape.stage[s.stage].channels, from, count, arenas[worker]); break;
            case Job::kLast: leave(from, count); break;
            case Job::kResample: resample(from, count); break;
        }
    }

    static WHALE_FAST_INLINE V bend(V v, float slope) { return L::max(v, L::mul(v, L::splat(slope))); }

    /** 音源：浊音是正弦加一点气声，清音只有气声；过一层 1×1 的线性和 tanh。 */
    void source(int from, int count) noexcept {
        T* const to = excite.data + kSamplePad;
        for (int n = from; n < from + count; ++n) {
            const int f = n / hop;
            const float breath = noise * hiss.data[stir(static_cast<unsigned long long>(sample + n)) & (kHiss - 1U)];
            float v = 0.1F / 3.0F * breath;
            if (voiced[f]) {
                float cycle = cycles[f] + turn[f] * static_cast<float>(n - f * hop + 1);
                cycle -= std::floor(cycle);
                v = 0.1F * std::sin(6.2831855F * cycle) + 0.003F * breath;
            }
            to[n] = L::scalar(std::tanh(sourceWeight * v + sourceBias));
        }
    }

    void enter(int from, int count) noexcept {
        const int in = shape.features;
        const int out = shape.first;
        const T* x = origin(features, in) + static_cast<std::ptrdiff_t>(from - kEndTaps / 2) * in;
        T* to = origin(carry, out) + static_cast<std::ptrdiff_t>(from) * out;
        fill(to, firstBias, out, count);
        for (int panel = 0; panel < out; panel += kPanel) {
            for (int j = 0; j < kEndTaps; ++j) {
                const T* w = firstWeight.data + (static_cast<std::ptrdiff_t>(j) * out + panel) * in;
                multiply<L>(x + static_cast<std::ptrdiff_t>(j) * in, in, w, in, to + panel, out, count);
            }
        }
        const std::ptrdiff_t end = static_cast<std::ptrdiff_t>(count) * out;
        for (std::ptrdiff_t i = 0; i < end; i += kLanes) L::store(to + i, bend(L::load(to + i), kSlope));
    }

    static void fill(T* to, const Buffer<T>& bias, int channels, int rows) noexcept {
        for (int r = 0; r < rows; ++r) std::memcpy(to + static_cast<std::ptrdiff_t>(r) * channels, bias.data, static_cast<std::size_t>(channels) * sizeof(T));
    }

    /** 转置卷积按抽头拆：每个抽头都是「连续的输入行 × 一张矩阵」，加到间隔 up 行的输出上。 */
    void climb(const Rise<T>& r, int from, int count) noexcept {
        const int start = from * r.up;
        const int rows = count * r.up;
        const T* x = origin(carry, r.in);
        T* to = origin(given, r.out) + static_cast<std::ptrdiff_t>(start) * r.out;
        fill(to, r.bias, r.out, rows);
        const T* pulse = excite.data + kSamplePad + static_cast<std::ptrdiff_t>(start) * r.stride - r.lead;
        for (int panel = 0; panel < r.out; panel += kPanel) {
            for (int j = 0; j < r.taps; ++j) {
                const int reach = start + r.pad - j + r.taps * r.up;  // 多加几个整步，保证是正数
                const int skip = (r.up - reach % r.up) % r.up;
                const int row = (reach + skip) / r.up - r.taps;
                const T* w = r.weight.data + (static_cast<std::ptrdiff_t>(j) * r.out + panel) * r.in;
                multiply<L>(x + static_cast<std::ptrdiff_t>(row) * r.in, r.in, w, r.in, to + static_cast<std::ptrdiff_t>(skip) * r.out + panel, static_cast<std::ptrdiff_t>(r.up) * r.out, count);
            }
            multiply<L>(pulse, r.stride, r.source.data + static_cast<std::ptrdiff_t>(panel) * r.reach, r.reach, to + panel, r.out, rows);
        }
        T* bright = origin(lit, r.out) + static_cast<std::ptrdiff_t>(start) * r.out;
        const std::ptrdiff_t end = static_cast<std::ptrdiff_t>(rows) * r.out;
        for (std::ptrdiff_t i = 0; i < end; i += kLanes) L::store(bright + i, bend(L::load(to + i), kSlope));
    }

    /** 扩张先按间隔拆成几路普通卷积，每路切成块；这里数出第 lane 路之前一共有几块。 */
    static int blocksBefore(const Residual<T>& conv, int rows, int lane) noexcept {
        int blocks = 0;
        for (int i = 0; i < lane; ++i) blocks += ((rows - i + conv.dilation - 1) / conv.dilation + conv.gives - 1) / conv.gives;
        return blocks;
    }

    /** 块与块互不相干，随便哪条线程算哪几块，结果逐比特一样。 */
    void residualRows(const Step& s, int channels, int from, int count, Arena& mine) noexcept {
        const Residual<T>& conv = *s.conv;
        const int d = conv.dilation;
        const int rows = s.perFrame * frames;
        const std::ptrdiff_t step_ = static_cast<std::ptrdiff_t>(d) * channels;
        const std::ptrdiff_t apart = static_cast<std::ptrdiff_t>(count) * channels + kStagger;
        int first[6] = {};
        for (int lane = 0; lane < d; ++lane) first[lane + 1] = blocksBefore(conv, rows, lane + 1);
        int lane = 0;
        for (int r = 0; r < count; ++r) {
            while (from + r >= first[lane + 1]) ++lane;
            const int start = lane + (from + r - first[lane]) * conv.gives * d;
            spread(conv, channels, s.from + static_cast<std::ptrdiff_t>(start - conv.before()) * channels, step_, mine.in.data + static_cast<std::ptrdiff_t>(r) * channels, apart);
        }
        for (int p = 0; p < conv.planes; ++p) {
            const T* in = mine.in.data + p * apart;
            T* out = mine.out.data + p * apart;
            std::memset(out, 0, static_cast<std::size_t>(count) * static_cast<std::size_t>(channels) * sizeof(T));
            for (int panel = 0; panel < channels; panel += kPanel) {
                multiply<L>(in, channels, conv.weight.data + (static_cast<std::ptrdiff_t>(p) * channels + panel) * channels, channels, out + panel, channels, count);
            }
        }
        lane = 0;
        for (int r = 0; r < count; ++r) {
            while (from + r >= first[lane + 1]) ++lane;
            const int start = lane + (from + r - first[lane]) * conv.gives * d;
            const int left = (rows - start + d - 1) / d;
            gather(s, channels, mine.out.data + static_cast<std::ptrdiff_t>(r) * channels, apart, static_cast<std::ptrdiff_t>(start) * channels, step_, left < conv.gives ? left : conv.gives);
        }
    }

    static WHALE_FAST_INLINE void spread(const Residual<T>& conv, int channels, const T* in, std::ptrdiff_t step_, T* planes, std::ptrdiff_t apart) {
        for (int c = 0; c < channels; c += kLanes) {
            T* to = planes + c;
            if (conv.winograd) {
                V x[kWinoIn];
WHALE_FAST_UNROLL
                for (int n = 0; n < kWinoIn; ++n) x[n] = L::load(in + n * step_ + c);
                L::store(to, combine<L>(kWinoTake[0], x));
                L::store(to + apart, combine<L>(kWinoTake[1], x));
                L::store(to + 2 * apart, combine<L>(kWinoTake[2], x));
                L::store(to + 3 * apart, combine<L>(kWinoTake[3], x));
                L::store(to + 4 * apart, combine<L>(kWinoTake[4], x));
                L::store(to + 5 * apart, combine<L>(kWinoTake[5], x));
            } else {
                V x[kPoints], re[kPoints / 2 + 1], im[kPoints / 2 + 1];
WHALE_FAST_UNROLL
                for (int n = 0; n < kPoints; ++n) x[n] = L::load(in + n * step_ + c);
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
    }

    WHALE_FAST_INLINE void gather(const Step& s, int channels, const T* planes, std::ptrdiff_t apart, std::ptrdiff_t at, std::ptrdiff_t step_, int keepRows) const {
        const Residual<T>& conv = *s.conv;
        for (int c = 0; c < channels; c += kLanes) {
            const T* from = planes + c;
            const V bias = L::load(conv.bias.data + c);
            V y[kPoints];
            if (conv.winograd) {
                V m[kWinoIn];
WHALE_FAST_UNROLL
                for (int p = 0; p < kWinoIn; ++p) m[p] = L::load(from + p * apart);
                y[0] = combine<L>(kWinoGive[0], m);
                y[1] = combine<L>(kWinoGive[1], m);
                y[2] = combine<L>(kWinoGive[2], m);
                y[3] = combine<L>(kWinoGive[3], m);
            } else {
                V re[kPoints / 2 + 1], im[kPoints / 2 + 1];
                re[0] = L::load(from);
                re[kPoints / 2] = L::load(from + apart);
WHALE_FAST_UNROLL
                for (int k = 1; k < kPoints / 2; ++k) {
                    const V both = L::load(from + sumPlane(k) * apart);
                    re[k] = L::sub(both, L::load(from + (sumPlane(k) + 2) * apart));
                    im[k] = L::add(both, L::load(from + (sumPlane(k) + 1) * apart));
                }
                Transform<L, kPoints>::inverse(re, im, y, 1);
            }
            land(s, channels, y, bias, at + c, step_, keepRows);
        }
    }

    WHALE_FAST_INLINE void land(const Step& s, int channels, const V* y, V bias, std::ptrdiff_t at, std::ptrdiff_t step_, int rows) const {
        T* const k = origin(kept, channels) + at;
        T* const sum = origin(total, channels) + at;
        switch (s.sink) {
            case Sink::kBend: {
                T* const to = origin(even, channels) + at;
                for (int n = 0; n < rows; ++n) L::store(to + n * step_, bend(L::add(y[n], bias), kSlope));
                break;
            }
            case Sink::kKeep: {
                T* const to = origin(odd, channels) + at;
                const T* const base = s.base + at;
                for (int n = 0; n < rows; ++n) {
                    const V v = L::add(L::load(base + n * step_), L::add(y[n], bias));
                    L::store(k + n * step_, v);
                    L::store(to + n * step_, bend(v, kSlope));
                }
                break;
            }
            case Sink::kStart:
                for (int n = 0; n < rows; ++n) L::store(sum + n * step_, L::add(L::load(k + n * step_), L::add(y[n], bias)));
                break;
            case Sink::kGrow:
                for (int n = 0; n < rows; ++n) {
                    L::store(sum + n * step_, L::add(L::load(sum + n * step_), L::add(L::load(k + n * step_), L::add(y[n], bias))));
                }
                break;
            case Sink::kFinish: {
                T* const to = origin(carry, channels) + at;
                const V third = L::splat(1.0F / 3);
                const float slope = s.stage + 1 == shape.stages ? kLastSlope : kSlope;
                for (int n = 0; n < rows; ++n) {
                    const V v = L::add(L::load(sum + n * step_), L::add(L::load(k + n * step_), L::add(y[n], bias)));
                    L::store(to + n * step_, bend(L::mul(v, third), slope));
                }
                break;
            }
        }
    }

    static WHALE_FAST_INLINE float gatherSum(const F::Vec& v) {
        float lane[kLanes];
        F::store(lane, v);
        return ((lane[0] + lane[1]) + (lane[2] + lane[3])) + ((lane[4] + lane[5]) + (lane[6] + lane[7]));
    }

    /** 最后一层只出一路，两百多个数加成一个，用单精度加。 */
    void leave(int from, int count) noexcept {
        float* const to = filter.size > 0 ? toneOrigin() : audio.data;
        const int reach = kEndTaps * last;
        for (int n = from; n < from + count; ++n) {
            const T* x = origin(carry, last) + static_cast<std::ptrdiff_t>(n - kEndTaps / 2) * last;
            F::Vec sum[2] = {F::splat(0.0F), F::splat(0.0F)};
            for (int i = 0; i < reach; i += kPanel) {
                sum[0] = F::fma(sum[0], L::wide(x + i), F::load(lastWeight.data + i));
                sum[1] = F::fma(sum[1], L::wide(x + i + kLanes), F::load(lastWeight.data + i + kLanes));
            }
            to[n] = std::tanh(gatherSum(F::add(sum[0], sum[1])));
        }
    }

    void resample(int from, int count) noexcept {
        const float* x = toneOrigin();
        for (int n = from; n < from + count; ++n) {
            const int at = filterStart() + n * filterDown;
            const float* w = filter.data + static_cast<std::ptrdiff_t>(at % filterUp) * kToneTaps;
            const float* oldest = x + at / filterUp - (kToneTaps - 1);
            F::Vec sum = F::mul(F::load(oldest), F::load(w));
            sum = F::fma(sum, F::load(oldest + kLanes), F::load(w + kLanes));
            sum = F::fma(sum, F::load(oldest + 2 * kLanes), F::load(w + 2 * kLanes));
            audio.data[n] = gatherSum(sum);
        }
    }
};

/** 对外的一套函数。 */
template <class L>
struct Doors {
    static Machine<L>* of(whale_decoder::Machine* m) noexcept { return reinterpret_cast<Machine<L>*>(m); }
    static const Machine<L>* of(const whale_decoder::Machine* m) noexcept { return reinterpret_cast<const Machine<L>*>(m); }

    static void close(whale_decoder::Machine* m) {
        if (m == nullptr) return;
        of(m)->free();
        delete of(m);
    }
    static whale_decoder::Machine* open(const Shape& shape, const Weights& weights, int workers, int budgetBytes) {
        auto* made = new Machine<L>{};
        auto* m = reinterpret_cast<whale_decoder::Machine*>(made);
        if (made->build(shape, weights, workers, budgetBytes)) return m;
        close(m);
        return nullptr;
    }
    static long long bytes(const whale_decoder::Machine* m) { return of(m)->bytes(); }
    static int steps(const whale_decoder::Machine* m) { return of(m)->steps; }
    static int group(const whale_decoder::Machine* m, int step) { return of(m)->step[step].group; }
    static void begin(whale_decoder::Machine* m, const Request& request) { of(m)->begin(request); }
    static int total(const whale_decoder::Machine* m, int step) { return of(m)->totalOf(step); }
    static int unit(const whale_decoder::Machine* m, int step) { return of(m)->unitOf(step); }
    static void prepare(whale_decoder::Machine* m, int step) { of(m)->prepare(step); }
    static void work(whale_decoder::Machine* m, int step, int from, int count, int worker) { of(m)->work(step, from, count, worker); }
    static const float* audio(const whale_decoder::Machine* m) { return of(m)->audio.data; }

    static constexpr whale_decoder::Engine engine() { return {open, close, bytes, steps, group, begin, total, unit, prepare, work, audio}; }
};

}  // namespace decoder
}  // namespace
