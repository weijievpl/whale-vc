/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0 的内核本体，按「一条向量装 8 个数」写成模板，每种精度的 .cpp 各包含一次。
// 全部放在匿名命名空间里：每个 .cpp 各有各的一份，不会被链接器并成一份（原因见 whale_g0_stage.hpp）。
// 也因此不用标准库的容器和原子量。
//
// 数据按 [位置][通道] 摆。三种卷积最后都落到同一个动作：「若干行 × 一张 通道×通道 的矩阵」，
// 所以直接卷积和快速卷积用的是同一个乘法内核，比出来的只是算法的差别。
#pragma once

#include <initializer_list>

#include "whale_fast_conv.hpp"
#include "whale_g0_stage.hpp"

namespace {
namespace g0 {

using namespace fast;

using whale_g0::Crew;
using whale_g0::kBlocks;
using whale_g0::kConvs;
using whale_g0::kUnits;
using whale_g0::meet;
using whale_g0::StageSpec;
using whale_g0::take;

static_assert(kPanel == whale_g0::kChannelStep, "一次算的输出通道数要和对外说的一致");
constexpr int kDirectRows = 64;
constexpr int kDirectSmallRows = 16;
constexpr int kPassRows = 256;
constexpr int kPassSmallRows = 32;
/** 卷积往前看、往后看，加上最后一块伸出去的，都落在补零的行里。 */
constexpr int kPadBefore = 25;
constexpr int kPadAfter = 5 * kPoints + 25;
constexpr float kSlope = 0.1F;

// ---- 一层卷积 ----

enum class Kind { kTaps, kSpectral, kWinograd };

template <class T>
struct Conv {
    Kind kind = Kind::kTaps;
    int taps = 0;
    int dilation = 0;
    int planes = 0;   // 几张矩阵
    int gives = 0;    // 一块出几个位置
    int reads = 0;    // 一块读几个位置
    Buffer<T> weight;  // [矩阵][16 通道一组][进][16]
    Buffer<T> bias;
};

template <class L>
bool compileConv(const whale_g0::ConvSpec& spec, int channels, whale_g0::Method method, Conv<typename L::Scalar>& conv) {
    conv.taps = spec.taps;
    conv.dilation = spec.dilation;
    if (method == whale_g0::kDirect) {
        conv.kind = Kind::kTaps;
        conv.planes = spec.taps;
        conv.gives = conv.reads = 1;
    } else if (spec.taps == 3) {
        conv.kind = Kind::kWinograd;
        conv.planes = conv.reads = kWinoIn;
        conv.gives = kWinoOut;
    } else {
        conv.kind = Kind::kSpectral;
        conv.planes = kSpectrum;
        conv.reads = kPoints;
        conv.gives = kPoints - spec.taps + 1;
    }
    const std::size_t plane = static_cast<std::size_t>(channels) * static_cast<std::size_t>(channels);
    if (!conv.weight.allocate(plane * static_cast<std::size_t>(conv.planes)) || !conv.bias.allocate(static_cast<std::size_t>(channels))) return false;
    for (int c = 0; c < channels; ++c) conv.bias.data[c] = L::scalar(spec.bias[c]);

    double cosine[kPoints], sine[kPoints];
    for (int j = 0; j < kPoints; ++j) {
        cosine[j] = std::cos(2.0 * 3.14159265358979323846 * j / kPoints);
        sine[j] = std::sin(2.0 * 3.14159265358979323846 * j / kPoints);
    }
    for (int out = 0; out < channels; ++out) {
        for (int in = 0; in < channels; ++in) {
            const float* w = spec.weight + (static_cast<std::ptrdiff_t>(out) * channels + in) * spec.taps;
            const std::ptrdiff_t at = (static_cast<std::ptrdiff_t>(out / kPanel) * channels + in) * kPanel + out % kPanel;
            const auto put = [&](int which, double value) {
                conv.weight.data[static_cast<std::ptrdiff_t>(which) * static_cast<std::ptrdiff_t>(plane) + at] = L::scalar(static_cast<float>(value));
            };
            if (conv.kind == Kind::kTaps) {
                for (int j = 0; j < spec.taps; ++j) put(j, static_cast<double>(w[j]));
            } else if (conv.kind == Kind::kWinograd) {
                for (int p = 0; p < kWinoIn; ++p) {
                    double sum = 0.0;
                    for (int j = 0; j < 3; ++j) sum += kWinoWeight[p][j] * static_cast<double>(w[j]);
                    put(p, sum);
                }
            } else {
                // 卷积层算的是相关，所以取共轭：虚部是 +sin。
                for (int k = 0; k <= kPoints / 2; ++k) {
                    double re = 0.0, im = 0.0;
                    for (int j = 0; j < spec.taps; ++j) {
                        re += static_cast<double>(w[j]) * cosine[(j * k) % kPoints];
                        im += static_cast<double>(w[j]) * sine[(j * k) % kPoints];
                    }
                    re /= kPoints;
                    im /= kPoints;
                    if (k == 0) put(0, re);
                    else if (k == kPoints / 2) put(1, re);
                    else {
                        put(sumPlane(k), re);
                        put(sumPlane(k) + 1, im - re);
                        put(sumPlane(k) + 2, re + im);
                    }
                }
            }
        }
    }
    return true;
}

/** 一个线程自己的中间数据：变换后的输入、相乘后的输出。 */
template <class T>
struct Arena {
    Buffer<T> in;
    Buffer<T> out;
};

/** 每张矩阵之间错开几条缓存行：间隔正好是 2 的幂时，几十路数据会挤进同一组缓存里互相赶。 */
constexpr std::ptrdiff_t kStagger = 3 * 32;

inline int unitRows(int budgetBytes, int planes, int channels, std::size_t scalar) noexcept {
    const long long rows = static_cast<long long>(budgetBytes) / (2LL * planes * channels * static_cast<long long>(scalar));
    return static_cast<int>(rows < kTile ? kTile : (rows > 512 ? 512 : rows / kTile * kTile));
}

inline int smallUnit(int unit) noexcept {
    const int rows = unit / 5 / kTile * kTile;
    return rows < kTile ? kTile : rows;
}

template <class L>
struct Stage {
    using T = typename L::Scalar;
    using V = typename L::Vec;

    int channels;
    int positions;
    int workers;
    int budget;
    const Conv<T>* convs;
    Buffer<T> given, kept, fed, made, total, result;
    Arena<T>* arenas;

    T* row(const Buffer<T>& b, int at) const noexcept { return b.data + static_cast<std::ptrdiff_t>(at + kPadBefore) * channels; }

    /** 逐点直接卷积。 */
    void direct(const Conv<T>& conv, Crew& crew, int worker) {
        const int before = (conv.taps - 1) / 2 * conv.dilation;
        int from = 0, count = 0;
        while (take(crew, worker, positions, kDirectRows, kDirectSmallRows, &from, &count)) {
            T* out = row(made, from);
            for (int r = 0; r < count; ++r) std::memcpy(out + static_cast<std::ptrdiff_t>(r) * channels, conv.bias.data, static_cast<std::size_t>(channels) * sizeof(T));
            for (int panel = 0; panel < channels; panel += kPanel) {
                for (int j = 0; j < conv.taps; ++j) {
                    const T* w = conv.weight.data + static_cast<std::ptrdiff_t>(j) * channels * channels + static_cast<std::ptrdiff_t>(panel) * channels;
                    multiply<L>(row(fed, from - before + j * conv.dilation), channels, w, channels, out + panel, channels, count);
                }
            }
        }
        meet(crew);
    }

    WHALE_FAST_INLINE void spread(const Conv<T>& conv, const T* in, std::ptrdiff_t step, T* planes, std::ptrdiff_t apart) const {
        for (int c = 0; c < channels; c += kLanes) {
            T* to = planes + c;
            if (conv.kind == Kind::kWinograd) {
                V x[kWinoIn];
WHALE_FAST_UNROLL
                for (int n = 0; n < kWinoIn; ++n) x[n] = L::load(in + n * step + c);
                L::store(to, combine<L>(kWinoTake[0], x));
                L::store(to + apart, combine<L>(kWinoTake[1], x));
                L::store(to + 2 * apart, combine<L>(kWinoTake[2], x));
                L::store(to + 3 * apart, combine<L>(kWinoTake[3], x));
                L::store(to + 4 * apart, combine<L>(kWinoTake[4], x));
                L::store(to + 5 * apart, combine<L>(kWinoTake[5], x));
            } else {
                V x[kPoints], re[kPoints / 2 + 1], im[kPoints / 2 + 1];
WHALE_FAST_UNROLL
                for (int n = 0; n < kPoints; ++n) x[n] = L::load(in + n * step + c);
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

    WHALE_FAST_INLINE void gather(const Conv<T>& conv, const T* planes, std::ptrdiff_t apart, T* out, std::ptrdiff_t step, int keep) const {
        for (int c = 0; c < channels; c += kLanes) {
            const T* from = planes + c;
            const V bias = L::load(conv.bias.data + c);
            if (conv.kind == Kind::kWinograd) {
                V s[kWinoIn];
WHALE_FAST_UNROLL
                for (int p = 0; p < kWinoIn; ++p) s[p] = L::load(from + p * apart);
                const V y[kWinoOut] = {combine<L>(kWinoGive[0], s), combine<L>(kWinoGive[1], s), combine<L>(kWinoGive[2], s), combine<L>(kWinoGive[3], s)};
                for (int n = 0; n < keep; ++n) L::store(out + n * step + c, L::add(y[n], bias));
            } else {
                V re[kPoints / 2 + 1], im[kPoints / 2 + 1], y[kPoints];
                re[0] = L::load(from);
                re[kPoints / 2] = L::load(from + apart);
WHALE_FAST_UNROLL
                for (int k = 1; k < kPoints / 2; ++k) {
                    const V both = L::load(from + sumPlane(k) * apart);
                    re[k] = L::sub(both, L::load(from + (sumPlane(k) + 2) * apart));
                    im[k] = L::add(both, L::load(from + (sumPlane(k) + 1) * apart));
                }
                Transform<L, kPoints>::inverse(re, im, y, 1);
                for (int n = 0; n < keep; ++n) L::store(out + n * step + c, L::add(y[n], bias));
            }
        }
    }

    /** 快速卷积：扩张先按间隔拆成几路普通卷积，每路切成块，块与块互不相干，随便哪个线程算哪几块。 */
    void fast(const Conv<T>& conv, Crew& crew, int worker) {
        const int d = conv.dilation;
        int first[6] = {};  // 每一路从第几块开始
        for (int lane = 0; lane < d; ++lane) {
            const int length = (positions - lane + d - 1) / d;
            first[lane + 1] = first[lane] + (length + conv.gives - 1) / conv.gives;
        }
        const int unit = unitRows(budget, conv.planes, channels, sizeof(T));
        const std::ptrdiff_t apart = static_cast<std::ptrdiff_t>(unit) * channels + kStagger;
        const std::ptrdiff_t step = static_cast<std::ptrdiff_t>(d) * channels;
        const int before = (conv.taps - 1) / 2 * d;
        Arena<T>& mine = arenas[worker];
        int from = 0, count = 0;
        while (take(crew, worker, first[d], unit, smallUnit(unit), &from, &count)) {
            int lane = 0;
            for (int r = 0; r < count; ++r) {
                while (from + r >= first[lane + 1]) ++lane;
                const int start = lane + (from + r - first[lane]) * conv.gives * d;
                spread(conv, row(fed, start - before), step, mine.in.data + static_cast<std::ptrdiff_t>(r) * channels, apart);
            }
            for (int p = 0; p < conv.planes; ++p) {
                const T* in = mine.in.data + p * apart;
                T* out = mine.out.data + p * apart;
                std::memset(out, 0, static_cast<std::size_t>(count) * static_cast<std::size_t>(channels) * sizeof(T));
                for (int panel = 0; panel < channels; panel += kPanel) {
                    const T* w = conv.weight.data + static_cast<std::ptrdiff_t>(p) * channels * channels + static_cast<std::ptrdiff_t>(panel) * channels;
                    multiply<L>(in, channels, w, channels, out + panel, channels, count);
                }
            }
            lane = 0;
            for (int r = 0; r < count; ++r) {
                while (from + r >= first[lane + 1]) ++lane;
                const int start = lane + (from + r - first[lane]) * conv.gives * d;
                const int left = (positions - start + d - 1) / d;
                gather(conv, mine.out.data + static_cast<std::ptrdiff_t>(r) * channels, apart, row(made, start), step, left < conv.gives ? left : conv.gives);
            }
        }
        meet(crew);
    }

    /** 逐行走一遍，每行 channels 个数；[each] 收到这一行的起点（相对第 0 个位置）。 */
    template <class Each>
    WHALE_FAST_INLINE void pass(Crew& crew, int worker, Each each) const {
        int from = 0, count = 0;
        while (take(crew, worker, positions, kPassRows, kPassSmallRows, &from, &count)) {
            const std::ptrdiff_t begin = static_cast<std::ptrdiff_t>(from) * channels;
            const std::ptrdiff_t end = begin + static_cast<std::ptrdiff_t>(count) * channels;
            for (std::ptrdiff_t i = begin; i < end; i += kLanes) each(i);
        }
        meet(crew);
    }

    static WHALE_FAST_INLINE V leaky(V v) { return L::max(v, L::mul(v, L::splat(kSlope))); }

    void run(Crew& crew, int worker) {
        const T* x = row(given, 0);
        T* h = row(kept, 0);
        T* a = row(fed, 0);
        T* b = row(made, 0);
        T* sum = row(total, 0);
        T* out = row(result, 0);
        for (int block = 0; block < kBlocks; ++block) {
            pass(crew, worker, [=](std::ptrdiff_t i) {
                const V v = L::load(x + i);
                L::store(h + i, v);
                L::store(a + i, leaky(v));
            });
            for (int unit = 0; unit < kUnits; ++unit) {
                for (int half = 0; half < 2; ++half) {
                    const Conv<T>& conv = convs[(block * kUnits + unit) * 2 + half];
                    if (conv.kind == Kind::kTaps) direct(conv, crew, worker);
                    else fast(conv, crew, worker);
                    if (half == 0) pass(crew, worker, [=](std::ptrdiff_t i) { L::store(a + i, leaky(L::load(b + i))); });
                }
                if (unit + 1 < kUnits) {
                    pass(crew, worker, [=](std::ptrdiff_t i) {
                        const V v = L::add(L::load(h + i), L::load(b + i));
                        L::store(h + i, v);
                        L::store(a + i, leaky(v));
                    });
                } else if (block == 0) {
                    pass(crew, worker, [=](std::ptrdiff_t i) { L::store(sum + i, L::add(L::load(h + i), L::load(b + i))); });
                } else {
                    const V third = L::splat(1.0F / 3);
                    const bool last = block + 1 == kBlocks;
                    pass(crew, worker, [=](std::ptrdiff_t i) {
                        const V v = L::add(L::load(sum + i), L::add(L::load(h + i), L::load(b + i)));
                        if (last) L::store(out + i, L::mul(v, third));
                        else L::store(sum + i, v);
                    });
                }
            }
        }
    }
};

// ---- 对外的一套函数 ----

template <class L>
struct Pack {
    int channels;
    Conv<typename L::Scalar> conv[kConvs];
};

template <class L>
struct Doors {
    using T = typename L::Scalar;

    static void release(whale_g0::Compiled* compiled) {
        auto* pack = reinterpret_cast<Pack<L>*>(compiled);
        if (pack == nullptr) return;
        for (auto& conv : pack->conv) {
            conv.weight.free();
            conv.bias.free();
        }
        delete pack;
    }

    static whale_g0::Compiled* compile(const StageSpec& spec, whale_g0::Method method) {
        auto* pack = new Pack<L>{};
        pack->channels = spec.channels;
        for (int i = 0; i < kConvs; ++i) {
            if (!compileConv<L>(spec.conv[i], spec.channels, method, pack->conv[i])) {
                release(reinterpret_cast<whale_g0::Compiled*>(pack));
                return nullptr;
            }
        }
        return reinterpret_cast<whale_g0::Compiled*>(pack);
    }

    static long long bytes(const whale_g0::Compiled* compiled) {
        long long total = 0;
        for (const auto& conv : reinterpret_cast<const Pack<L>*>(compiled)->conv) total += static_cast<long long>((conv.weight.size + conv.bias.size) * sizeof(T));
        return total;
    }

    static void close(whale_g0::Work* work) {
        auto* stage = reinterpret_cast<Stage<L>*>(work);
        if (stage == nullptr) return;
        for (Buffer<T>* b : {&stage->given, &stage->kept, &stage->fed, &stage->made, &stage->total, &stage->result}) b->free();
        for (int w = 0; stage->arenas != nullptr && w < stage->workers; ++w) {
            stage->arenas[w].in.free();
            stage->arenas[w].out.free();
        }
        delete[] stage->arenas;
        delete stage;
    }

    static whale_g0::Work* open(const whale_g0::Compiled* compiled, int positions, int workers, int budgetBytes) {
        const auto* pack = reinterpret_cast<const Pack<L>*>(compiled);
        auto* stage = new Stage<L>{pack->channels, positions, workers, budgetBytes, pack->conv, {}, {}, {}, {}, {}, {}, new Arena<T>[static_cast<std::size_t>(workers)]};
        const std::size_t rows = static_cast<std::size_t>(positions + kPadBefore + kPadAfter) * static_cast<std::size_t>(pack->channels);
        bool ok = true;
        for (Buffer<T>* b : {&stage->given, &stage->kept, &stage->fed, &stage->made, &stage->total, &stage->result}) ok = ok && b->allocate(rows);
        std::size_t most = 0;
        for (const auto& conv : pack->conv) {
            if (conv.kind == Kind::kTaps) continue;
            const std::size_t unit = static_cast<std::size_t>(unitRows(budgetBytes, conv.planes, pack->channels, sizeof(T)));
            const std::size_t need = (unit * static_cast<std::size_t>(pack->channels) + static_cast<std::size_t>(kStagger)) * static_cast<std::size_t>(conv.planes);
            if (need > most) most = need;
        }
        for (int w = 0; most > 0 && w < workers; ++w) ok = ok && stage->arenas[w].in.allocate(most) && stage->arenas[w].out.allocate(most);
        if (!ok) {
            close(reinterpret_cast<whale_g0::Work*>(stage));
            return nullptr;
        }
        return reinterpret_cast<whale_g0::Work*>(stage);
    }

    static void load(whale_g0::Work* work, const float* input) {
        auto* stage = reinterpret_cast<Stage<L>*>(work);
        T* to = stage->row(stage->given, 0);
        for (int c = 0; c < stage->channels; ++c) {
            for (int t = 0; t < stage->positions; ++t) to[static_cast<std::ptrdiff_t>(t) * stage->channels + c] = L::scalar(input[static_cast<std::ptrdiff_t>(c) * stage->positions + t]);
        }
    }

    static void store(const whale_g0::Work* work, float* output) {
        const auto* stage = reinterpret_cast<const Stage<L>*>(work);
        const T* from = stage->row(stage->result, 0);
        for (int c = 0; c < stage->channels; ++c) {
            for (int t = 0; t < stage->positions; ++t) output[static_cast<std::ptrdiff_t>(c) * stage->positions + t] = static_cast<float>(from[static_cast<std::ptrdiff_t>(t) * stage->channels + c]);
        }
    }

    static void run(whale_g0::Work* work, Crew& crew, int worker) { reinterpret_cast<Stage<L>*>(work)->run(crew, worker); }

    static constexpr whale_g0::Engine engine() { return {compile, bytes, release, open, close, load, store, run}; }
};

}  // namespace g0
}  // namespace
