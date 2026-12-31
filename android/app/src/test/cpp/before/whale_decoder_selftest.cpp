/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 声码器主机自测（只在单测里编译，不进 APK）：直接跑出货的内核，由 AddressSanitizer / UBSan / LeakSanitizer 盯着；
// 带参数 crew 时只跑多线程那部分，由 ThreadSanitizer 盯着。
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <thread>
#include <vector>

#include "whale_decoder.hpp"

#if defined(__SANITIZE_ADDRESS__)
extern "C" int __sanitizer_install_malloc_and_free_hooks(void (*taken)(const volatile void*, std::size_t), void (*freed)(const volatile void*));
#endif

namespace {

using Samples = std::vector<float>;
using Wide = std::vector<double>;
using whale_decoder::Decoder;
using whale_decoder::kFloat;
using whale_decoder::kFresh;
using whale_decoder::kContinued;
using whale_decoder::kHalf;
using whale_decoder::Kind;
using whale_decoder::kOutputPerFrame;
using whale_decoder::Request;
using whale_decoder::Shape;

void require(bool ok, const char* what) {
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

std::uint64_t state = 0x9E3779B97F4A7C15ULL;

double uniform() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<double>(state >> 11) / 9007199254740992.0 * 2.0 - 1.0;
}

double bell() { return uniform() + uniform() + uniform(); }

/** 只处理普通大小的数，测试用的权重都在这个范围里。 */
unsigned short toHalf(double v) {
    if (std::fabs(v) < 6.103515625e-5) return 0;
    int exponent = 0;
    const double part = std::frexp(std::fabs(v), &exponent);
    long mantissa = std::lrint(part * 2048.0);
    if (mantissa == 2048) {
        mantissa = 1024;
        ++exponent;
    }
    return static_cast<unsigned short>((v < 0.0 ? 0x8000L : 0L) | ((exponent + 14L) << 10) | (mantissa - 1024L));
}

double ofHalf(unsigned short h) {
    if ((h & 0x7FFF) == 0) return 0.0;
    const double size = std::ldexp(1024.0 + (h & 1023), ((h >> 10) & 31) - 25);
    return (h & 0x8000) != 0 ? -size : size;
}

/** 一套随机权重，同时留一份双精度的给「照定义算」用。 */
struct Voice {
    Shape shape;
    std::vector<unsigned short> halves;
    Samples floats;

    explicit Voice(const Shape& s) : shape(s) {
        long long floatCount = 0, halfCount = 0;
        require(whale_decoder::measure(s, &floatCount, &halfCount), "认识这种结构");
        floats.push_back(1.7F);
        floats.push_back(-0.02F);
        const int up = s.rate == 40000 ? 6 : 3;
        for (long long i = 2; i < floatCount; ++i) {
            const double x = (static_cast<double>(i - 2) - (static_cast<double>(floatCount - 2) - 1.0) / 2.0) / up;
            const double window = 0.5 + 0.5 * std::cos(3.14159265358979 * x / 12.5);
            floats.push_back(static_cast<float>(window * (std::fabs(x) < 1e-9 ? 0.9 : std::sin(3.14159265358979 * 0.9 * x) / (3.14159265358979 * x))));
        }
        const auto draw = [&](long long count, double size) {
            for (long long i = 0; i < count; ++i) halves.push_back(toHalf(size * bell()));
        };
        draw(7LL * s.features * s.first, 1.0 / std::sqrt(7.0 * s.features));
        draw(s.first, 0.05);
        int in = s.first;
        int stride = s.rate / 100;
        for (int i = 0; i < s.stages; ++i) {
            const int out = s.stage[i].channels;
            stride /= s.stage[i].up;
            const int core = stride > 1 ? 2 * stride : 1;
            draw(static_cast<long long>(in) * out * s.stage[i].taps, 1.2 / std::sqrt(static_cast<double>(in) * s.stage[i].taps / s.stage[i].up));
            draw(out, 0.05);
            draw(static_cast<long long>(out) * core, 3.0 / std::sqrt(static_cast<double>(core)));
            draw(out, 0.05);
            for (int n = 0; n < whale_decoder::kResidual; ++n) {
                const int taps = n < 6 ? 3 : (n < 12 ? 7 : 11);
                draw(static_cast<long long>(out) * out * taps, 0.45 / std::sqrt(static_cast<double>(out) * taps));
                draw(out, 0.05);
            }
            in = out;
        }
        draw(7LL * in, 0.5 / std::sqrt(7.0 * in));
        require(static_cast<long long>(halves.size()) == halfCount, "半精度的个数和声明的一致");
    }

    whale_decoder::Weights weights() const {
        return {floats.data(), static_cast<long long>(floats.size()), halves.data(), static_cast<long long>(halves.size())};
    }

    Decoder* open(Kind kind, int workers = 1, int budget = 256 << 10) const {
        int code = -9;
        Decoder* made = whale_decoder::open(kind, shape, weights(), workers, budget, &code);
        require(made != nullptr && code == kFresh && whale_decoder::bytes(*made) > 0, "打得开");
        return made;
    }
};

/** 一段特征和音高，慢慢变，中间有清音。 */
struct Song {
    int channels;
    int frames;
    Samples features;
    Samples pitch;

    Song(int c, int f) : channels(c), frames(f), features(static_cast<std::size_t>(c * f)), pitch(static_cast<std::size_t>(f)) {
        for (int i = 0; i < c; ++i) {
            double v = bell();
            for (int t = 0; t < f; ++t) {
                v = 0.8 * v + 0.6 * bell();
                features[static_cast<std::size_t>(i * f + t)] = static_cast<float>(v);
            }
        }
        for (int t = 0; t < f; ++t) pitch[static_cast<std::size_t>(t)] = t % 11 > 8 ? 0.0F : static_cast<float>(180.0 + 60.0 * std::sin(0.31 * t));
    }

    /** 从头累到第 from 帧，正弦走到了哪里（周）。 */
    double phase(int from) const {
        double at = 0.0;
        for (int t = 0; t < from; ++t) at += static_cast<double>(pitch[static_cast<std::size_t>(t)]) / 100.0;
        return at - std::floor(at);
    }

    Request request(int from, int count, int keep, float noise) const {
        return {features.data(), frames, from, count, keep, pitch.data() + from, static_cast<float>(phase(from)), from, noise, false};
    }
};

Samples solve(Decoder& d, const Song& song, int from, int count, int keep, float noise, int expect, long long lineage = 7) {
    const float* audio = nullptr;
    const int code = whale_decoder::decode(d, song.request(from, count, keep, noise), lineage, &audio);
    require(code == expect, "接没接上和预期一致");
    return Samples(audio, audio + static_cast<std::ptrdiff_t>(count) * kOutputPerFrame);
}

/** 照定义写的一遍，双精度，没有气声，和内核没有一行共用。 */
Samples byDefinition(const Voice& voice, const Song& song) {
    const Shape& s = voice.shape;
    const unsigned short* at = voice.halves.data();
    const auto take = [&](long long count) {
        Wide out(static_cast<std::size_t>(count));
        for (double& v : out) v = ofHalf(*at++);
        return out;
    };
    const auto conv = [](const Wide& x, int in, int length, const Wide& w, int out, int taps, const Wide& b, int dilation, int stride, int pad, int made) {
        Wide y(static_cast<std::size_t>(out * made));
        for (int o = 0; o < out; ++o) {
            for (int t = 0; t < made; ++t) {
                double sum = b[static_cast<std::size_t>(o)];
                for (int i = 0; i < in; ++i) {
                    for (int j = 0; j < taps; ++j) {
                        const int from = t * stride - pad + j * dilation;
                        if (from >= 0 && from < length) sum += w[static_cast<std::size_t>((o * in + i) * taps + j)] * x[static_cast<std::size_t>(i * length + from)];
                    }
                }
                y[static_cast<std::size_t>(o * made + t)] = sum;
            }
        }
        return y;
    };
    const auto bend = [](Wide v, double slope) {
        for (double& x : v) x = x < 0.0 ? x * slope : x;
        return v;
    };
    const double slope = static_cast<double>(0.1F);
    const int hop = s.rate / 100;
    const int samples = song.frames * hop;
    Wide pulse(static_cast<std::size_t>(samples));
    double turn = 0.0;
    for (int n = 0; n < samples; ++n) {
        const double hz = static_cast<double>(song.pitch[static_cast<std::size_t>(n / hop)]);
        turn += hz / s.rate;
        const double v = hz > 0.0 ? 0.1 * std::sin(2.0 * 3.14159265358979323846 * turn) : 0.0;
        pulse[static_cast<std::size_t>(n)] = std::tanh(static_cast<double>(voice.floats[0]) * v + static_cast<double>(voice.floats[1]));
    }
    Wide x(song.features.begin(), song.features.end());
    int length = song.frames;
    int in = s.first;
    {
        const Wide w = take(7LL * s.features * in);
        x = bend(conv(x, s.features, length, w, in, 7, take(in), 1, 1, 3, length), slope);
    }
    int stride = hop;
    for (int i = 0; i < s.stages; ++i) {
        const int out = s.stage[i].channels;
        const int up = s.stage[i].up;
        const int taps = s.stage[i].taps;
        const int made = length * up;
        stride /= up;
        const int core = stride > 1 ? 2 * stride : 1;
        const Wide w = take(static_cast<long long>(in) * out * taps);
        const Wide b = take(out);
        const Wide pw = take(static_cast<long long>(out) * core);
        Wide y = conv(pulse, 1, samples, pw, out, core, take(out), 1, stride, stride / 2, made);
        for (int o = 0; o < out; ++o) {
            for (int t = 0; t < made; ++t) y[static_cast<std::size_t>(o * made + t)] += b[static_cast<std::size_t>(o)];
            for (int n = 0; n < in; ++n) {
                for (int t = 0; t < length; ++t) {
                    for (int j = 0; j < taps; ++j) {
                        const int to = t * up + j - (taps - up) / 2;
                        if (to >= 0 && to < made) y[static_cast<std::size_t>(o * made + to)] += w[static_cast<std::size_t>((n * out + o) * taps + j)] * x[static_cast<std::size_t>(n * length + t)];
                    }
                }
            }
        }
        Wide total(y.size(), 0.0);
        for (int block = 0; block < 3; ++block) {
            const int k = 3 + 4 * block;
            Wide h = y;
            for (int unit = 0; unit < 3; ++unit) {
                const int d = 1 + 2 * unit;
                const Wide w1 = take(static_cast<long long>(out) * out * k);
                const Wide mid = conv(bend(h, slope), out, made, w1, out, k, take(out), d, 1, (k - 1) / 2 * d, made);
                const Wide w2 = take(static_cast<long long>(out) * out * k);
                const Wide end = conv(bend(mid, slope), out, made, w2, out, k, take(out), 1, 1, (k - 1) / 2, made);
                for (std::size_t n = 0; n < h.size(); ++n) h[n] += end[n];
            }
            for (std::size_t n = 0; n < h.size(); ++n) total[n] += h[n] / 3.0;
        }
        x = bend(total, i + 1 == s.stages ? static_cast<double>(0.01F) : slope);
        length = made;
        in = out;
    }
    Wide tone = conv(x, in, length, take(7LL * in), 1, 7, Wide(1, 0.0), 1, 1, 3, length);
    for (double& v : tone) v = std::tanh(v);
    require(at == voice.halves.data() + voice.halves.size(), "权重正好用完");
    if (s.rate == 48000) return Samples(tone.begin(), tone.end());
    const int up = s.rate == 40000 ? 6 : 3;
    const int down = s.rate == 40000 ? 5 : 2;
    const int size = 24 * up;
    Samples out;
    for (int n = 0; n < song.frames * kOutputPerFrame; ++n) {
        const int where = size / 2 - 1 + n * down;
        double sum = 0.0;
        for (int t = 0; t < length; ++t) {
            const int j = where - t * up;
            if (j >= 0 && j < size) sum += static_cast<double>(voice.floats[static_cast<std::size_t>(2 + j)]) * tone[static_cast<std::size_t>(t)];
        }
        out.push_back(static_cast<float>(sum));
    }
    return out;
}

double snr(const Samples& want, const Samples& got, std::size_t from = 0, std::size_t to = std::numeric_limits<std::size_t>::max()) {
    double signal = 0.0, error = 0.0;
    for (std::size_t i = from; i < std::min(to, want.size()); ++i) {
        const double w = static_cast<double>(want[i]);
        const double e = w - static_cast<double>(got[i]);
        signal += w * w;
        error += e * e;
    }
    return error == 0.0 ? 300.0 : 10.0 * std::log10(signal / error);
}

bool same(const Samples& a, const Samples& b) { return a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0; }

Shape small(int rate, std::initializer_list<whale_decoder::StageShape> stages, int frames) {
    Shape s{rate, 8, 32, 0, {}, frames};
    for (const auto& stage : stages) s.stage[s.stages++] = stage;
    return s;
}

const Shape k40k = small(40000, {{10, 16, 32}, {10, 16, 16}, {2, 4, 16}, {2, 4, 16}}, 48);

void matchesTheDefinition() {
    struct Case { const char* name; Shape shape; };
    const Case cases[] = {
        {"v1 32k", small(32000, {{10, 16, 32}, {4, 16, 16}, {2, 4, 16}, {2, 4, 16}, {2, 4, 16}}, 7)},
        {"v2 32k", small(32000, {{10, 20, 32}, {8, 16, 16}, {2, 4, 16}, {2, 4, 16}}, 7)},
        {"v1 / v2 40k", small(40000, {{10, 16, 32}, {10, 16, 16}, {2, 4, 16}, {2, 4, 16}}, 7)},
        {"v1 48k", small(48000, {{10, 16, 32}, {6, 16, 16}, {2, 4, 16}, {2, 4, 16}, {2, 4, 16}}, 7)},
        {"v2 48k", small(48000, {{12, 24, 32}, {10, 20, 16}, {2, 4, 16}, {2, 4, 16}}, 7)},
    };
    for (const Case& c : cases) {
        const Voice voice(c.shape);
        const Song song(8, 7);
        const Samples want = byDefinition(voice, song);
        Decoder* full = voice.open(kFloat);
        Decoder* half = voice.open(kHalf);
        const double exact = snr(want, solve(*full, song, 0, 7, 0, 0.0F, kFresh));
        const double rough = snr(want, solve(*half, song, 0, 7, 0, 0.0F, kFresh));
        whale_decoder::close(full);
        whale_decoder::close(half);
        std::printf("%s: full %.1f dB, half %.1f dB\n", c.name, exact, rough);
        require(exact > 90.0, "全精度和定义一致");
        require(rough > 40.0, "半精度过 40 dB");
    }
}

/** 线程数、一次处理多少都不改变一个比特；连着解很多块也一样。 */
void anyCrewGivesTheSameBits(int blocks) {
    const Voice voice(k40k);
    const Song song(8, 12 + 10 * blocks);
    std::vector<Samples> alone;
    Decoder* one = voice.open(kFloat, 1);
    for (int i = 0; i < blocks; ++i) alone.push_back(solve(*one, song, 10 * i, 12, 10, 1.0F, i == 0 ? kFresh : kContinued));
    whale_decoder::close(one);
    const int crews[][2] = {{2, 256 << 10}, {4, 8 << 10}, {8, 4 << 20}, {1, 1}};
    for (const auto& crew : crews) {
        Decoder* d = voice.open(kFloat, crew[0], crew[1]);
        for (int i = 0; i < blocks; ++i) {
            require(same(alone[static_cast<std::size_t>(i)], solve(*d, song, 10 * i, 12, 10, 1.0F, i == 0 ? kFresh : kContinued)), "线程数和分段大小不改变结果");
        }
        long long nanos[whale_decoder::kMaxGroups] = {};
        whale_decoder::spent(*d, nanos, whale_decoder::kMaxGroups);
        for (int g = 0; g < 2 * k40k.stages + 2; ++g) require(nanos[g] > 0, "每一类都记了用时");
        whale_decoder::close(d);
    }
}

/** 一块一块接着解，和整段一次解完是同一个声音；不留历史的话，接缝处就不一样了。 */
void chunksContinueTheWholeThing() {
    const Voice voice(k40k);
    const Song song(8, 48);
    Decoder* d = voice.open(kFloat);
    const Samples whole = solve(*d, song, 0, 48, 0, 1.0F, kFresh);
    constexpr int kStep = 8;
    constexpr int kAhead = 16;  // 多看 16 帧，比整张网往后看的还远，剩下的差别就只有接缝
    for (const bool remember : {true, false}) {
        Samples joined;
        for (int from = 0; from + kStep + kAhead <= 48; from += kStep) {
            if (!remember) whale_decoder::forget(*d);
            const Samples part = solve(*d, song, from, kStep + kAhead, kStep, 1.0F, remember && from > 0 ? kContinued : kFresh);
            joined.insert(joined.end(), part.begin(), part.begin() + kStep * kOutputPerFrame);
        }
        whale_decoder::forget(*d);
        const double match = snr(Samples(whole.begin(), whole.begin() + static_cast<std::ptrdiff_t>(joined.size())), joined);
        std::printf("chunks %s: %.1f dB\n", remember ? "with history" : "without history", match);
        require(remember ? match > 90.0 : match < 40.0, "留了历史才接得上");
    }

    // 实时变声的真实窗口：解 35 帧，用 30 帧，只多看 5 帧。接缝后的 10 毫秒，留历史要明显更像整段解出来的。
    const auto seam = [&](bool remember) {
        solve(*d, song, 0, 35, 30, 1.0F, kFresh);
        if (!remember) whale_decoder::forget(*d);
        const Samples next = solve(*d, song, 30, 18, 0, 1.0F, remember ? kContinued : kFresh);
        const Samples want(whole.begin() + 30 * kOutputPerFrame, whole.end());
        return snr(want, next, 0, kOutputPerFrame);
    };
    const double with = seam(true);
    const double without = seam(false);
    std::printf("live window, 10 ms after the seam: %.1f dB with history, %.1f dB without\n", with, without);
    require(with > without + 10.0, "实时窗口的接缝更平滑");
    whale_decoder::close(d);
}

/** 样本时钟对不上，旧历史一点都不能漏进来：结果必须和一个全新的解码器逐比特一样。 */
void anyBreakStartsClean() {
    const Voice voice(k40k);
    const Song song(8, 40);
    Decoder* clean = voice.open(kFloat);
    const Samples fresh = solve(*clean, song, 10, 12, 0, 1.0F, kFresh, 1);
    whale_decoder::close(clean);

    Decoder* d = voice.open(kFloat, 2);
    const auto lead = [&](int from, int count, int keep) { solve(*d, song, from, count, keep, 1.0F, kFresh, 1); };
    const float* audio = nullptr;

    lead(0, 12, 10);
    require(!same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kContinued, 1)), "接上了就该和从头算不一样");
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 1)), "上一块没留历史");
    lead(0, 12, 9);
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 1)), "中间少了一帧（丢块、采样不连续）");
    whale_decoder::forget(*d);
    lead(0, 12, 10);
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 2)), "位置正好对得上，但换了音色、档位，或者中间静音过");
    whale_decoder::forget(*d);
    lead(0, 12, 10);
    whale_decoder::forget(*d);
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 1)), "明说作废");

    lead(0, 12, 10);
    Request bad = song.request(10, 12, 12, 1.0F);
    bad.frames = 49;
    require(whale_decoder::decode(*d, bad, 1, &audio) == whale_decoder::kBadInput, "超过一次最多解的帧数");
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 1)), "失败过一次就不再接");

    // 特征里混进一个非数：这一块不能用，也不能把它留给下一块。
    lead(0, 12, 10);
    Song broken = song;
    broken.features[static_cast<std::size_t>(3 * 40 + 14)] = std::numeric_limits<float>::quiet_NaN();
    require(whale_decoder::decode(*d, broken.request(10, 12, 10, 1.0F), 1, &audio) == whale_decoder::kNotFinite, "算坏了要说出来");
    require(same(fresh, solve(*d, song, 10, 12, 0, 1.0F, kFresh, 1)), "坏掉的一块不留痕迹");
    whale_decoder::close(d);
}

/** 半精度装不下的激活会变成无穷大，必须被认出来，不能当成声音放出去。 */
void overflowIsCaught() {
    const Voice voice(k40k);
    Song song(8, 12);
    for (float& v : song.features) v *= 60000.0F;
    Decoder* half = voice.open(kHalf);
    const float* audio = nullptr;
    require(whale_decoder::decode(*half, song.request(0, 12, 10, 1.0F), 1, &audio) == whale_decoder::kNotFinite, "半精度溢出");
    whale_decoder::close(half);
}

void unknownShapesAreRefused() {
    const Voice voice(k40k);
    const auto refused = [&](const Shape& s, const whale_decoder::Weights& w, int workers = 1) {
        int code = 0;
        return whale_decoder::open(kFloat, s, w, workers, 1 << 20, &code) == nullptr && code == whale_decoder::kBadInput;
    };
    Shape s = k40k;
    s.stage[3].up = 4;
    require(refused(s, voice.weights()), "倍率乘起来对不上采样率");
    s = k40k;
    s.stage[0].taps = 15;
    require(refused(s, voice.weights()), "核长减倍率是奇数");
    s = k40k;
    s.stage[2].channels = 24;
    require(refused(s, voice.weights()), "通道数不是 16 的倍数");
    s = k40k;
    s.stages = 6;
    require(refused(s, voice.weights()), "级数太多");
    whale_decoder::Weights w = voice.weights();
    w.halfCount -= 1;
    require(refused(k40k, w), "权重少一个");
    w = voice.weights();
    w.floatCount += 1;
    require(refused(k40k, w), "权重多一个");
    require(refused(k40k, voice.weights(), 9) && refused(k40k, voice.weights(), 0), "线程数离谱");
}

/** 气声按样本位置取：同一个位置前后两块取到的完全一样，整体是固定的，不随调用次数变。 */
void breathFollowsTheClock() {
    const Voice voice(k40k);
    Song song(8, 40);
    for (float& hz : song.pitch) hz = 0.0F;
    Decoder* d = voice.open(kFloat);
    const Samples a = solve(*d, song, 0, 30, 0, 1.0F, kFresh);
    const Samples b = solve(*d, song, 0, 30, 0, 1.0F, kFresh);
    const Samples quiet = solve(*d, song, 0, 30, 0, 0.0F, kFresh);
    Request later = song.request(0, 30, 0, 1.0F);
    later.start = 1000;
    const float* audio = nullptr;
    require(whale_decoder::decode(*d, later, 7, &audio) == kFresh, "换个时刻");
    require(same(a, b) && !same(a, quiet) && !same(a, Samples(audio, audio + a.size())), "气声只由时刻决定");
    whale_decoder::close(d);
}

#if defined(WHALE_COUNT_STEPS)

}  // namespace
extern long long whaleArithmetic;
extern long long whaleMemory;
namespace {

Shape real(int rate, std::initializer_list<whale_decoder::StageShape> stages) {
    Shape s{rate, 192, 512, 0, {}, 10};
    for (const auto& stage : stages) s.stage[s.stages++] = stage;
    return s;
}

/**
 * T-216：五种结构、真实的通道数，各解 0.1 秒：半精度比全精度差多少、一共几次向量运算、全精度单线程要多久。
 * 通道一多，几百个数连着加的舍入才显出来，上面那些小结构看不到。
 */
void bench(bool timeOnly) {
    struct Case { const char* name; Shape shape; };
    const Case cases[] = {
        {"v1_32k", real(32000, {{10, 16, 256}, {4, 16, 128}, {2, 4, 64}, {2, 4, 32}, {2, 4, 16}})},
        {"v2_32k", real(32000, {{10, 20, 256}, {8, 16, 128}, {2, 4, 64}, {2, 4, 32}})},
        {"40k", real(40000, {{10, 16, 256}, {10, 16, 128}, {2, 4, 64}, {2, 4, 32}})},
        {"v1_48k", real(48000, {{10, 16, 256}, {6, 16, 128}, {2, 4, 64}, {2, 4, 32}, {2, 4, 16}})},
        {"v2_48k", real(48000, {{12, 24, 256}, {10, 20, 128}, {2, 4, 64}, {2, 4, 32}})},
    };
    for (const Case& c : cases) {
        const Voice voice(c.shape);
        const Song song(192, 10);
        Decoder* full = voice.open(kFloat);
        const Samples want = solve(*full, song, 0, 10, 0, 0.0F, kFresh);
        double best = 1e9;
        for (int run = 0; run < 7; ++run) {
            const auto before = std::chrono::steady_clock::now();
            solve(*full, song, 0, 10, 0, 0.0F, kFresh);
            best = std::min(best, std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - before).count());
        }
        whale_decoder::close(full);
        double match = 0.0;
        if (!timeOnly) {
            Decoder* half = voice.open(kHalf);
            whaleArithmetic = whaleMemory = 0;
            match = snr(want, solve(*half, song, 0, 10, 0, 0.0F, kFresh));
            whale_decoder::close(half);
        }
        std::printf("%s half=%.2f arithmetic=%lld memory=%lld ms=%.3f\n", c.name, match, whaleArithmetic, whaleMemory, best);
        std::fflush(stdout);
    }
}

#endif

#if defined(__SANITIZE_ADDRESS__)

/** 谁在什么时候动过内存。解码的线程动一次都不行；帮手的分开记，因为检查器登记新线程时自己也会申请。 */
struct MemoryWatch {
    std::atomic<long> mine{0};
    std::atomic<long> helpers{0};
    std::atomic<std::size_t> largest{0};
    std::thread::id me = std::this_thread::get_id();
};

MemoryWatch watch;

void touched(std::size_t size) {
    if (std::this_thread::get_id() == watch.me) {
        watch.mine.fetch_add(1);
        return;
    }
    watch.helpers.fetch_add(1);
    std::size_t seen = watch.largest.load();
    while (size > seen && !watch.largest.compare_exchange_weak(seen, size)) {
    }
}

/**
 * 打开之后解多少块都不再向系统要内存，也不还。帮手的线程各只启动一次，启动时检查器的登记最多弄脏一轮；
 * 要是解码自己在申请，每一轮都会脏。
 */
void decodingTakesNoMemory() {
    require(__sanitizer_install_malloc_and_free_hooks([](const volatile void*, std::size_t size) { touched(size); }, [](const volatile void*) { touched(0); }) != 0,
            "数得到内存申请");
    const Voice voice(k40k);
    const Song song(8, 40);
    const Request blocks[] = {song.request(0, 18, 8, 1.0F), song.request(8, 18, 8, 1.0F), song.request(16, 18, 8, 1.0F), song.request(20, 18, 0, 1.0F)};
    const int expected[] = {kFresh, kContinued, kContinued, kFresh};
    constexpr int kRounds = 10;
    for (const Kind kind : {kFloat, kHalf}) {
        for (const int workers : {1, 4}) {
            const long closed = watch.mine.load();
            Decoder* d = voice.open(kind, workers);
            const long opened = watch.mine.load();
            require(opened > closed, "内存在打开时备好");
            watch.largest.store(0);
            int dirty = 0;
            for (int round = 0; round < kRounds; ++round) {
                const long before = watch.helpers.load();
                for (int i = 0; i < 4; ++i) {
                    const float* audio = nullptr;
                    require(whale_decoder::decode(*d, blocks[i], 7, &audio) == expected[i], "接没接上和预期一致");
                }
                whale_decoder::forget(*d);
                if (watch.helpers.load() != before) ++dirty;
            }
            const long mine = watch.mine.load() - opened;
            std::printf("decoding with %d threads: %ld memory calls here, %d of %d rounds with calls from helpers, largest %zu bytes\n",
                        workers, mine, dirty, kRounds, watch.largest.load());
            std::fflush(stdout);
            require(mine == 0, "解码时一次内存都不申请");
            require(dirty < workers, "帮手只在启动时被检查器登记过");
            whale_decoder::close(d);
        }
    }
}

#endif

}  // namespace

int main(int argc, char** argv) {
    if (argc > 1 && std::strcmp(argv[1], "crew") == 0) {
        anyCrewGivesTheSameBits(3);
        std::printf("decoder crew ok\n");
        return 0;
    }
#if defined(WHALE_COUNT_STEPS)
    if (argc > 1) {
        bench(std::strcmp(argv[1], "time") == 0);
        return 0;
    }
#endif
    matchesTheDefinition();
    anyCrewGivesTheSameBits(3);
    chunksContinueTheWholeThing();
    anyBreakStartsClean();
    overflowIsCaught();
    unknownShapesAreRefused();
    breathFollowsTheClock();
#if defined(__SANITIZE_ADDRESS__)
    decodingTakesNoMemory();
#else
    require(false, "内存检查要用 AddressSanitizer 编译");
#endif
    std::printf("decoder selftest ok\n");
    return 0;
}
