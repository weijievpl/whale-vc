#pragma once

// Self-contained real-time DSP engine for WhaleVC. Configuration is parsed once
// at creation; process() uses fixed state and performs no heap allocation.

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace whale_dsp {

inline constexpr int kVersion = 0x00010200; // Preserve the former 1.2.0 ABI version value.
inline constexpr int kStatusOk = 0;
inline constexpr int kStatusInvalidArgument = 1;
inline constexpr int kStatusCreateFailed = 2;
inline constexpr int kStatusFrameLimit = 3;
inline constexpr std::size_t kEqBands = 5;       // 机架页上的五段
inline constexpr std::size_t kMaxProBands = 10;  // T-236：专业均衡最多十段
inline constexpr std::size_t kReverbLines = 16;
inline constexpr std::size_t kReverbCapacity = 8192;

/** T-236：一段均衡的样子。数值与 Kotlin 的 BandShape 次序一致。 */
enum class BandShape : std::uint8_t { kPeak = 0, kLowShelf = 1, kHighShelf = 2 };

struct ProBand {
    float frequencyHz = 1000.0f;
    float gainDb = 0.0f;
    float q = 1.0f;
    BandShape shape = BandShape::kPeak;
};

// Stable configuration data passed into the engine. Defaults are transparent.
struct RackConfig {
    bool enabled = true;
    bool gateEnabled = false;
    float gateThresholdDb = -50.0f;
    float gateReleaseMs = 120.0f;

    bool eqEnabled = false;
    std::array<float, kEqBands> eqFrequencyHz{{120.0f, 400.0f, 1000.0f, 3000.0f, 8000.0f}};
    std::array<float, kEqBands> eqGainDb{{0.0f, 0.0f, 0.0f, 0.0f, 0.0f}};
    std::array<float, kEqBands> eqQ{{0.9f, 0.9f, 0.9f, 0.9f, 0.9f}};

    bool highpassEnabled = false;
    float highpassHz = 80.0f;

    bool compressorEnabled = false;
    float compressorThresholdDb = -24.0f;
    float compressorRatio = 3.0f;
    float compressorMakeupDb = 0.0f;
    // T-205: attack / release used to be fixed; these defaults are the old values.
    float compressorAttackMs = 5.0f;
    float compressorReleaseMs = 100.0f;
    // T-236: the knee used to be fixed at 6 dB.
    float compressorKneeDb = 6.0f;

    // T-236: when proCount is not 0 these bands replace the five above (eqEnabled still decides).
    std::array<ProBand, kMaxProBands> proBands{};
    std::size_t proCount = 0;

    // T-236: the exciter adds harmonics of the top band. drive 0..1, mix 0..0.5.
    bool airEnabled = false;
    float airFrequencyHz = 6000.0f;
    float airDrive = 0.3f;
    float airMix = 0.2f;

    // Reverb is opt-in; a fixed 16-line orthogonal FDN avoids RT allocations.
    bool reverbEnabled = false;
    float reverbWet = 0.12f;

    // De-esser (WhaleVC acoustic B2): split-band dynamic high shelf. Only the band above
    // deesserFrequencyHz is attenuated (4:1 above the threshold, at most deesserMaxCutDb);
    // the rest of the signal passes untouched, so it is transparent while not triggered.
    bool deesserEnabled = false;
    float deesserThresholdDb = -30.0f;
    float deesserFrequencyHz = 5500.0f;
    float deesserMaxCutDb = 10.0f;
};

namespace detail {

struct Range {
    const char* begin = nullptr;
    const char* end = nullptr; // one past the closing token
};

inline void skipSpace(const char*& p, const char* end) {
    while (p < end && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) ++p;
}

inline const char* findValue(const char* begin, const char* end, const char* key) {
    if (begin == nullptr || end == nullptr || begin >= end) return nullptr;
    const std::size_t keyLength = std::strlen(key);
    const char* p = begin;
    while (p < end) {
        if (*p != '"') { ++p; continue; }
        const char* token = p + 1;
        const char* close = token;
        bool escaped = false;
        while (close < end) {
            if (!escaped && *close == '"') break;
            if (!escaped && *close == '\\') escaped = true;
            else escaped = false;
            ++close;
        }
        if (close >= end) return nullptr;
        if (static_cast<std::size_t>(close - token) == keyLength &&
            std::memcmp(token, key, keyLength) == 0) {
            const char* value = close + 1;
            skipSpace(value, end);
            if (value < end && *value == ':') {
                ++value;
                skipSpace(value, end);
                return value;
            }
        }
        p = close + 1;
    }
    return nullptr;
}

inline bool matchingRange(const char* start, const char* end, char opening,
                          char closing, Range* result) {
    if (start == nullptr || result == nullptr || start >= end || *start != opening) return false;
    unsigned depth = 0;
    bool inString = false;
    bool escaped = false;
    for (const char* p = start; p < end; ++p) {
        const char c = *p;
        if (inString) {
            if (!escaped && c == '"') inString = false;
            if (!escaped && c == '\\') escaped = true;
            else escaped = false;
            continue;
        }
        if (c == '"') { inString = true; continue; }
        if (c == opening) ++depth;
        else if (c == closing && --depth == 0) {
            result->begin = start;
            result->end = p + 1;
            return true;
        }
    }
    return false;
}

inline bool findObject(const char* begin, const char* end, const char* key, Range* result) {
    const char* value = findValue(begin, end, key);
    return value != nullptr && matchingRange(value, end, '{', '}', result);
}

inline bool findArray(const char* begin, const char* end, const char* key, Range* result) {
    const char* value = findValue(begin, end, key);
    return value != nullptr && matchingRange(value, end, '[', ']', result);
}

inline bool parseNumber(const char* p, const char* end, float* output) {
    if (p == nullptr || output == nullptr || p >= end) return false;
    bool negative = false;
    if (*p == '-' || *p == '+') { negative = *p == '-'; ++p; }
    double value = 0.0;
    bool haveDigit = false;
    while (p < end && *p >= '0' && *p <= '9') {
        value = value * 10.0 + static_cast<double>(*p - '0');
        haveDigit = true;
        ++p;
    }
    if (p < end && *p == '.') {
        ++p;
        double place = 0.1;
        while (p < end && *p >= '0' && *p <= '9') {
            value += static_cast<double>(*p - '0') * place;
            place *= 0.1;
            haveDigit = true;
            ++p;
        }
    }
    if (!haveDigit) return false;
    int exponent = 0;
    bool exponentNegative = false;
    if (p < end && (*p == 'e' || *p == 'E')) {
        ++p;
        if (p < end && (*p == '-' || *p == '+')) { exponentNegative = *p == '-'; ++p; }
        bool exponentDigit = false;
        while (p < end && *p >= '0' && *p <= '9') {
            exponent = std::min(1000, exponent * 10 + (*p - '0'));
            exponentDigit = true;
            ++p;
        }
        if (!exponentDigit) return false;
    }
    if (exponent != 0) value *= std::pow(10.0, exponentNegative ? -exponent : exponent);
    if (negative) value = -value;
    if (!std::isfinite(value)) return false;
    *output = static_cast<float>(value);
    return std::isfinite(*output);
}

inline bool readFloat(const Range& object, const char* key, float* output) {
    return parseNumber(findValue(object.begin, object.end, key), object.end, output);
}

inline bool readBool(const Range& object, const char* key, bool* output) {
    const char* p = findValue(object.begin, object.end, key);
    if (p == nullptr || p >= object.end) return false;
    if (object.end - p >= 4 && std::memcmp(p, "true", 4) == 0) { *output = true; return true; }
    if (object.end - p >= 5 && std::memcmp(p, "false", 5) == 0) { *output = false; return true; }
    return false;
}

inline float clampFinite(float value, float low, float high, float fallback) {
    if (!std::isfinite(value)) return fallback;
    return std::max(low, std::min(high, value));
}

inline float dbToLinear(float db) {
    return std::pow(10.0f, db * (1.0f / 20.0f));
}

inline float smoothingCoefficient(float milliseconds, float sampleRate) {
    const float seconds = std::max(0.001f, milliseconds * 0.001f);
    return std::exp(-1.0f / (seconds * sampleRate));
}

struct BiquadCoefficients {
    float b0 = 1.0f;
    float b1 = 0.0f;
    float b2 = 0.0f;
    float a1 = 0.0f;
    float a2 = 0.0f;
};

struct BiquadState { float z1 = 0.0f; float z2 = 0.0f; };

inline BiquadCoefficients makeHighpass(float frequency, float sampleRate) {
    const float pi = 3.14159265358979323846f;
    const float hz = clampFinite(frequency, 10.0f, sampleRate * 0.45f, 80.0f);
    const float w = 2.0f * pi * hz / sampleRate;
    const float cosine = std::cos(w);
    const float alpha = std::sin(w) / (2.0f * 0.70710678f);
    const float a0 = 1.0f + alpha;
    return {(1.0f + cosine) * 0.5f / a0, -(1.0f + cosine) / a0,
            (1.0f + cosine) * 0.5f / a0, -2.0f * cosine / a0,
            (1.0f - alpha) / a0};
}

// First-order (bilinear) high-pass in biquad form (b2 = a2 = 0). For this filter |H|^2 == Re(H)
// at every frequency, so y = x - a * H(x) with 0 <= a <= 1 satisfies |1 - a H| <= 1: applying a
// gain reduction through it can never lift any frequency (audit E01).
inline BiquadCoefficients makeFirstOrderHighpass(float frequency, float sampleRate) {
    const float pi = 3.14159265358979323846f;
    const float hz = clampFinite(frequency, 10.0f, sampleRate * 0.45f, 80.0f);
    const float k = std::tan(pi * hz / sampleRate);
    const float norm = 1.0f / (1.0f + k);
    return {norm, -norm, 0.0f, (k - 1.0f) * norm, 0.0f};
}

inline BiquadCoefficients makePeaking(float frequency, float gainDb, float q,
                                      float sampleRate) {
    const float pi = 3.14159265358979323846f;
    const float hz = clampFinite(frequency, 10.0f, sampleRate * 0.45f, 1000.0f);
    const float g = clampFinite(gainDb, -24.0f, 24.0f, 0.0f);
    const float quality = clampFinite(q, 0.1f, 10.0f, 0.9f);
    const float amplitude = std::pow(10.0f, g / 40.0f);
    const float w = 2.0f * pi * hz / sampleRate;
    const float cosine = std::cos(w);
    const float alpha = std::sin(w) / (2.0f * quality);
    const float a0 = 1.0f + alpha / amplitude;
    return {(1.0f + alpha * amplitude) / a0, (-2.0f * cosine) / a0,
            (1.0f - alpha * amplitude) / a0, (-2.0f * cosine) / a0,
            (1.0f - alpha / amplitude) / a0};
}

inline float runBiquad(float input, const BiquadCoefficients& c, BiquadState& s) {
    const float output = c.b0 * input + s.z1;
    s.z1 = c.b1 * input - c.a1 * output + s.z2;
    s.z2 = c.b2 * input - c.a2 * output;
    return output;
}

// ---- 双精度的系数设计。算好再收成单精度：低频、窄带的系数最怕舍入。

inline constexpr double kPi = 3.14159265358979323846;

inline BiquadCoefficients narrow(double b0, double b1, double b2, double a1, double a2) {
    return {static_cast<float>(b0), static_cast<float>(b1), static_cast<float>(b2),
            static_cast<float>(a1), static_cast<float>(a2)};
}

inline BiquadCoefficients designHighpass(double hz, double rate) {
    const double w = 2.0 * kPi * hz / rate;
    const double cosine = std::cos(w);
    const double alpha = std::sin(w) / std::sqrt(2.0);
    const double a0 = 1.0 + alpha;
    return narrow((1.0 + cosine) * 0.5 / a0, -(1.0 + cosine) / a0, (1.0 + cosine) * 0.5 / a0,
                  -2.0 * cosine / a0, (1.0 - alpha) / a0);
}

/** 峰、低搁架、高搁架（RBJ 的公式；搁架的 Q 大于 0.71 时拐弯处会鼓起来）。 */
inline BiquadCoefficients designBand(BandShape shape, double hz, double gainDb, double q, double rate) {
    const double w = 2.0 * kPi * hz / rate;
    const double cosine = std::cos(w);
    const double alpha = std::sin(w) / (2.0 * q);
    const double amplitude = std::pow(10.0, gainDb / 40.0);
    if (shape == BandShape::kPeak) {
        const double a0 = 1.0 + alpha / amplitude;
        return narrow((1.0 + alpha * amplitude) / a0, -2.0 * cosine / a0, (1.0 - alpha * amplitude) / a0,
                      -2.0 * cosine / a0, (1.0 - alpha / amplitude) / a0);
    }
    // 高搁架就是把低搁架的频率轴倒过来：余弦变号，奇数项也变号。
    const double side = shape == BandShape::kLowShelf ? 1.0 : -1.0;
    const double turned = side * cosine;
    const double up = amplitude + 1.0;
    const double down = amplitude - 1.0;
    const double slope = 2.0 * std::sqrt(amplitude) * alpha;
    const double a0 = up + down * turned + slope;
    return narrow(amplitude * (up - down * turned + slope) / a0, side * 2.0 * amplitude * (down - up * turned) / a0,
                  amplitude * (up - down * turned - slope) / a0, -side * 2.0 * (down + up * turned) / a0,
                  (up + down * turned - slope) / a0);
}

/** 正增益加补偿超过这么多，先把多出来的让掉。 */
inline constexpr double kHeadroomDb = 6.0;

/** 合起来抬高 [boostDb] 时，开头要先乘的数；不用让就是 1。 */
inline double headroomTrim(double boostDb) {
    return boostDb > kHeadroomDb ? std::pow(10.0, (kHeadroomDb - boostDb) / 20.0) : 1.0;
}

/** 一串滤波器合起来，在角频率 [w] 处把功率抬高多少倍。 */
inline double powerAt(const BiquadCoefficients* sections, std::size_t count, double w) {
    const double c1 = std::cos(w);
    const double s1 = std::sin(w);
    const double c2 = std::cos(2.0 * w);
    const double s2 = std::sin(2.0 * w);
    double power = 1.0;
    for (std::size_t k = 0; k < count; ++k) {
        const double b0 = static_cast<double>(sections[k].b0);
        const double b1 = static_cast<double>(sections[k].b1);
        const double b2 = static_cast<double>(sections[k].b2);
        const double a1 = static_cast<double>(sections[k].a1);
        const double a2 = static_cast<double>(sections[k].a2);
        const double topReal = b0 + b1 * c1 + b2 * c2;
        const double topImaginary = b1 * s1 + b2 * s2;
        const double bottomReal = 1.0 + a1 * c1 + a2 * c2;
        const double bottomImaginary = a1 * s1 + a2 * s2;
        power *= (topReal * topReal + topImaginary * topImaginary) /
                 (bottomReal * bottomReal + bottomImaginary * bottomImaginary);
    }
    return power;
}

/**
 * 一串滤波器合起来最多把哪里抬高多少 dB，一处也没抬就是 0。控制线程用。
 * 20 Hz 到 20 kHz 对数取 256 点，鼓起来的地方再往两点之间细找；每一节自己最响的频率（极点的角度）另外看一眼，
 * 窄的不会从两点之间漏过去。搁架 Q 大的时候，最响的地方并不在它标的频率上。
 */
inline double highestBoostDb(const BiquadCoefficients* sections, std::size_t count, double rate) {
    constexpr std::size_t kGrid = 256;
    const auto angle = [rate](std::size_t i) {
        const double hz = 20.0 * std::pow(1000.0, static_cast<double>(i) / static_cast<double>(kGrid - 1));
        return 2.0 * kPi * std::min(hz, 0.49 * rate) / rate;
    };
    double highest = 1.0;
    for (std::size_t k = 0; k < count; ++k) {
        const double a1 = static_cast<double>(sections[k].a1);
        const double a2 = static_cast<double>(sections[k].a2);
        if (!(a2 > 0.0)) continue;
        const double cosine = -a1 / (2.0 * std::sqrt(a2));
        if (std::fabs(cosine) < 1.0) highest = std::max(highest, powerAt(sections, count, std::acos(cosine)));
    }
    double before = 0.0;
    double middle = 0.0;
    for (std::size_t i = 0; i < kGrid; ++i) {
        const double now = powerAt(sections, count, angle(i));
        highest = std::max(highest, now);
        if (i >= 2 && middle >= before && middle >= now) {
            double low = angle(i - 2);
            double high = angle(i);
            for (int step = 0; step < 24; ++step) {
                const double third = (high - low) / 3.0;
                if (powerAt(sections, count, low + third) < powerAt(sections, count, high - third)) low += third;
                else high -= third;
            }
            highest = std::max(highest, powerAt(sections, count, 0.5 * (low + high)));
        }
        before = middle;
        middle = now;
    }
    return 10.0 * std::log10(highest);
}

// ---- T-236 空气感：取出高处那一段，在两倍采样率里弯一下长出谐波，滤干净再按比例加回去。
// 原声那一路一个样本都不晚。

/** 半带滤波，两路各三节全通：20 kHz 以内平直，27.8 kHz 以上低 74 dB。 */
inline constexpr std::array<float, 3> kHalfBandEven{{0.0682040760f, 0.4486762359f, 0.7999975637f}};
inline constexpr std::array<float, 3> kHalfBandOdd{{0.2402703580f, 0.6411223671f, 0.9344822355f}};

struct AllpassState {
    std::array<float, 3> in{};
    std::array<float, 3> out{};
};

inline float runAllpass(float value, const std::array<float, 3>& c, AllpassState& s) {
    for (std::size_t i = 0; i < c.size(); ++i) {
        const float next = c[i] * (value - s.out[i]) + s.in[i];
        s.in[i] = value;
        s.out[i] = next;
        value = next;
    }
    return value;
}

/** 空气感怎么调；mix 是 0 就等于没开。 */
struct AirKnobs {
    BiquadCoefficients band{};
    float push = 0.0f;
    float mix = 0.0f;
};

inline AirKnobs designAir(bool on, double hz, float drive, float mix, double rate) {
    AirKnobs k;
    if (!on || !(mix > 0.0f)) return k;
    k.band = designHighpass(std::min(hz, 0.45 * rate), rate);
    k.push = 30.0f * drive;
    k.mix = mix;
    return k;
}

inline bool sameAir(const AirKnobs& a, const AirKnobs& b) {
    return a.push == b.push && a.mix == b.mix && a.band.b0 == b.band.b0 && a.band.a1 == b.band.a1 && a.band.a2 == b.band.a2;
}

struct AirState {
    BiquadState split{};
    BiquadState clean{};
    AllpassState upEven{};
    AllpassState upOdd{};
    AllpassState downEven{};
    AllpassState downOdd{};
};

/** 弯出来的那部分：平方项是偶次谐波，立方项是奇次。推得再猛也不超过 0.15。 */
inline float bend(float band, float push) {
    const float pushed = band * push;
    const float s = pushed / std::sqrt(1.0f + pushed * pushed);
    return 0.1f * s * s * (1.0f + 0.5f * s);
}

/** 要加到这个样本上的量，已经乘过比例。弯完再过一次高通：直流和低处的差音不留。 */
inline float runAir(float sample, const AirKnobs& k, AirState& s) {
    const float band = runBiquad(sample, k.band, s.split);
    const float even = bend(runAllpass(band, kHalfBandEven, s.upEven), k.push);
    const float odd = bend(runAllpass(band, kHalfBandOdd, s.upOdd), k.push);
    const float folded = 0.5f * (runAllpass(odd, kHalfBandEven, s.downEven) + runAllpass(even, kHalfBandOdd, s.downOdd));
    return k.mix * (band + runBiquad(folded, k.band, s.clean));
}

/** 交织缓冲里的一个声道：首地址、样本数、步长（单声道步长为 1）。 */
struct Lane {
    float* data;
    std::size_t count;
    std::size_t stride;
    float& operator[](std::size_t index) const { return data[index * stride]; }
};

/** 噪声门的一步。参数与历史放在一起，整块跑的时候可以一直留在寄存器里。 */
struct GateStep {
    float openAt;
    float closeBelow;
    float envelopeRelease;
    float attack;
    float release;
    float envelope;
    float gain;
    bool open;

    float operator()(float sample) {
        const float magnitude = std::fabs(sample);
        envelope = magnitude >= envelope ? magnitude : magnitude + envelopeRelease * (envelope - magnitude);
        if (open) {
            if (envelope < closeBelow) open = false;
        } else if (envelope >= openAt) {
            open = true;
        }
        const float target = open ? 1.0f : 0.0f;
        const float coefficient = target > gain ? attack : release;
        gain = target + coefficient * (gain - target);
        return sample * gain;
    }
};

/** 没开噪声门：原样通过。 */
struct NoGate {
    float operator()(float sample) const { return sample; }
};

/**
 * N 个二阶节串联，末尾再走一步 gate，原地处理整块。
 * 逐样本穿过整串：每一节、噪声门各有各的反馈链，互不等待，乱序核能把它们叠着算；
 * 拆开各扫一遍反而要一段等一段。系数与历史先取到局部变量，编译器才敢把它们留在寄存器里。
 */
template <std::size_t N, typename Gate>
inline void runCascade(const Lane& lane, const BiquadCoefficients* sections, BiquadState* history, Gate& gate) {
    std::array<BiquadCoefficients, N> coefficients{};
    std::array<BiquadState, N> state{};
    std::copy(sections, sections + N, coefficients.begin());
    std::copy(history, history + N, state.begin());
    Gate step = gate;
    for (std::size_t i = 0; i < lane.count; ++i) {
        float sample = lane[i];
        if constexpr (N > 0) {
            for (std::size_t section = 0; section < N; ++section)
                sample = runBiquad(sample, coefficients[section], state[section]);
        }
        lane[i] = step(sample);
    }
    std::copy(state.begin(), state.end(), history);
    gate = step;
}

/** NaN 与无穷大换成 0：它们一旦进了滤波器的历史就再也出不来。 */
inline void dropNonFinite(float* samples, std::size_t count) {
    for (std::size_t i = 0; i < count; ++i) samples[i] = std::isfinite(samples[i]) ? samples[i] : 0.0f;
}

/** 最大绝对值；NaN 不参与比较。 */
inline float peakMagnitude(const float* samples, std::size_t count) {
    float peak = 0.0f;
    for (std::size_t i = 0; i < count; ++i) {
        const float magnitude = std::fabs(samples[i]);
        if (magnitude > peak) peak = magnitude;
    }
    return peak;
}

inline constexpr float kLimitKnee = 0.8912509381f;

inline float softLimit(float sample) {
    // -1 dBFS knee with a smooth tanh asymptote at full scale.
    const float magnitude = std::fabs(sample);
    if (magnitude <= kLimitKnee) return sample;
    const float limited = kLimitKnee + (1.0f - kLimitKnee) *
        std::tanh((magnitude - kLimitKnee) / (1.0f - kLimitKnee));
    return std::copysign(std::min(1.0f, limited), sample);
}

/** 末级软限幅。多数时候整段都在拐点以下、一个样本也不用改：先成片判断，碰到超限的片段才逐样本处理。 */
inline void limitBlock(float* samples, std::size_t count) {
    constexpr std::size_t kSpan = 64;
    for (std::size_t start = 0; start < count; start += kSpan) {
        const std::size_t end = std::min(count, start + kSpan);
        unsigned over = 0;
        for (std::size_t i = start; i < end; ++i) over |= std::fabs(samples[i]) <= kLimitKnee ? 0u : 1u;
        if (over == 0) continue;
        for (std::size_t i = start; i < end; ++i) samples[i] = softLimit(samples[i]);
    }
}

inline BandShape shapeNamed(const Range& band) {
    const char* const value = findValue(band.begin, band.end, "type");
    const auto is = [&band, value](const char* name) {
        const std::size_t length = std::strlen(name);
        return value != nullptr && static_cast<std::size_t>(band.end - value) > length && std::memcmp(value, name, length) == 0;
    };
    return is("\"lowshelf\"") ? BandShape::kLowShelf : is("\"highshelf\"") ? BandShape::kHighShelf : BandShape::kPeak;
}

/** T-236：机架页上没有的那几样。老配置里没有这一节，全都停在默认。 */
inline void parsePro(const Range& pro, RackConfig* config) {
    readFloat(pro, "knee_db", &config->compressorKneeDb);
    Range part;
    if (findArray(pro.begin, pro.end, "bands", &part)) {
        const char* p = part.begin + 1;
        while (p < part.end - 1 && config->proCount < kMaxProBands) {
            if (*p != '{') { ++p; continue; }
            Range band;
            if (!matchingRange(p, part.end, '{', '}', &band)) break;
            ProBand& to = config->proBands[config->proCount++];
            readFloat(band, "freq_hz", &to.frequencyHz);
            readFloat(band, "gain_db", &to.gainDb);
            readFloat(band, "q", &to.q);
            to.shape = shapeNamed(band);
            p = band.end;
        }
    }
    if (findObject(pro.begin, pro.end, "exciter", &part)) {
        readBool(part, "enabled", &config->airEnabled);
        readFloat(part, "freq_hz", &config->airFrequencyHz);
        float percent = config->airDrive * 100.0f;
        if (readFloat(part, "drive", &percent)) config->airDrive = percent * 0.01f;
        percent = config->airMix * 100.0f;
        if (readFloat(part, "mix", &percent)) config->airMix = percent * 0.01f;
    }
}

inline bool parseConfig(const char* json, std::size_t length, RackConfig* config) {
    if (config == nullptr) return false;
    *config = RackConfig{};
    if (json == nullptr || length == 0) return true;
    const char* const end = json + length;
    readBool(Range{json, end}, "master_enabled", &config->enabled);
    Range object;
    if (findObject(json, end, "gate", &object)) {
        readBool(object, "enabled", &config->gateEnabled);
        readFloat(object, "threshold_db", &config->gateThresholdDb);
        readFloat(object, "release_ms", &config->gateReleaseMs);
    }
    if (findObject(json, end, "eq", &object)) {
        readBool(object, "enabled", &config->eqEnabled);
        Range bands;
        if (findArray(object.begin, object.end, "bands", &bands)) {
            std::size_t index = 0;
            const char* p = bands.begin + 1;
            while (p < bands.end - 1 && index < kEqBands) {
                if (*p != '{') { ++p; continue; }
                Range band;
                if (!matchingRange(p, bands.end, '{', '}', &band)) break;
                readFloat(band, "freq_hz", &config->eqFrequencyHz[index]);
                readFloat(band, "gain_db", &config->eqGainDb[index]);
                readFloat(band, "q", &config->eqQ[index]);
                ++index;
                p = band.end;
            }
        }
    }
    if (findObject(json, end, "highpass", &object)) {
        readBool(object, "enabled", &config->highpassEnabled);
        readFloat(object, "frequency_hz", &config->highpassHz);
    }
    // Accept the stable top-level key too, so callers can bypass nested UI JSON schemas.
    readFloat(Range{json, end}, "highpass_hz", &config->highpassHz);
    if (findObject(json, end, "compressor", &object)) {
        readBool(object, "enabled", &config->compressorEnabled);
        readFloat(object, "threshold_db", &config->compressorThresholdDb);
        readFloat(object, "ratio", &config->compressorRatio);
        readFloat(object, "makeup_gain_db", &config->compressorMakeupDb);
        readFloat(object, "attack_ms", &config->compressorAttackMs);
        readFloat(object, "release_ms", &config->compressorReleaseMs);
    }
    if (findObject(json, end, "reverb", &object)) {
        readBool(object, "enabled", &config->reverbEnabled);
        float wetPercent = config->reverbWet * 100.0f;
        if (readFloat(object, "wet_percent", &wetPercent)) config->reverbWet = wetPercent * 0.01f;
    }
    // Stable machine-facing key is normalized to 0..1, while nested JSON remains UI-compatible.
    readFloat(Range{json, end}, "reverb_wet", &config->reverbWet);
    if (findObject(json, end, "deesser", &object)) {
        readBool(object, "enabled", &config->deesserEnabled);
        readFloat(object, "threshold_db", &config->deesserThresholdDb);
        readFloat(object, "frequency_hz", &config->deesserFrequencyHz);
        readFloat(object, "max_cut_db", &config->deesserMaxCutDb);
    }
    if (findObject(json, end, "pro", &object)) parsePro(object, config);
    config->deesserThresholdDb = clampFinite(config->deesserThresholdDb, -60.0f, 0.0f, -30.0f);
    config->deesserFrequencyHz = clampFinite(config->deesserFrequencyHz, 2000.0f, 12000.0f, 5500.0f);
    config->deesserMaxCutDb = clampFinite(config->deesserMaxCutDb, 0.0f, 24.0f, 10.0f);
    config->gateThresholdDb = clampFinite(config->gateThresholdDb, -90.0f, 0.0f, -50.0f);
    config->gateReleaseMs = clampFinite(config->gateReleaseMs, 5.0f, 2000.0f, 120.0f);
    config->highpassHz = clampFinite(config->highpassHz, 10.0f, 80000.0f, 80.0f);
    config->compressorThresholdDb = clampFinite(config->compressorThresholdDb, -60.0f, 0.0f, -24.0f);
    config->compressorRatio = clampFinite(config->compressorRatio, 1.0f, 20.0f, 3.0f);
    config->compressorMakeupDb = clampFinite(config->compressorMakeupDb, -24.0f, 24.0f, 0.0f);
    config->compressorAttackMs = clampFinite(config->compressorAttackMs, 1.0f, 500.0f, 5.0f);
    config->compressorReleaseMs = clampFinite(config->compressorReleaseMs, 1.0f, 5000.0f, 100.0f);
    config->reverbWet = clampFinite(config->reverbWet, 0.0f, 0.5f, 0.12f);
    for (std::size_t i = 0; i < kEqBands; ++i) {
        config->eqFrequencyHz[i] = clampFinite(config->eqFrequencyHz[i], 10.0f, 80000.0f, 1000.0f);
        config->eqGainDb[i] = clampFinite(config->eqGainDb[i], -24.0f, 24.0f, 0.0f);
        config->eqQ[i] = clampFinite(config->eqQ[i], 0.1f, 10.0f, 0.9f);
    }
    return true;
}

} // namespace detail

class RackEngine final {
public:
    RackEngine(uint32_t sampleRate, uint32_t channels, std::size_t maxFrames,
               const RackConfig& config)
        : sampleRate_(static_cast<float>(sampleRate)),
          channels_(channels), maxFrames_(maxFrames), config_(config),
          gateThreshold_(detail::dbToLinear(config.gateThresholdDb)),
          gateRelease_(detail::smoothingCoefficient(config.gateReleaseMs, sampleRate_)),
          gateEnvelopeRelease_(detail::smoothingCoefficient(40.0f, sampleRate_)),
          gateAttack_(detail::smoothingCoefficient(5.0f, sampleRate_)),
          compressorAttack_(detail::smoothingCoefficient(config.compressorAttackMs, sampleRate_)),
          compressorRelease_(detail::smoothingCoefficient(config.compressorReleaseMs, sampleRate_)),
          deesserAttack_(detail::smoothingCoefficient(1.0f, sampleRate_)),
          deesserRelease_(detail::smoothingCoefficient(60.0f, sampleRate_)),
          reverbDelays_(makeReverbDelays(sampleRate)) {
        refreshCoefficients();
        config_.reverbWet = detail::clampFinite(config_.reverbWet, 0.0f, 0.5f, 0.12f);
    }

    // Called by the capture-thread owner between blocks. It preserves filter, gate,
    // compressor and reverb histories while replacing only sanitized coefficients.
    void updateConfiguration(const RackConfig& config) {
        const std::size_t bandsBefore = eqSections_;
        const bool airBefore = air_.mix > 0.0f;
        config_ = config;
        config_.gateThresholdDb = detail::clampFinite(config_.gateThresholdDb, -90.0f, 0.0f, -50.0f);
        config_.gateReleaseMs = detail::clampFinite(config_.gateReleaseMs, 5.0f, 2000.0f, 120.0f);
        config_.highpassHz = detail::clampFinite(config_.highpassHz, 10.0f, 80000.0f, 80.0f);
        config_.compressorThresholdDb = detail::clampFinite(config_.compressorThresholdDb, -60.0f, 0.0f, -24.0f);
        config_.compressorRatio = detail::clampFinite(config_.compressorRatio, 1.0f, 20.0f, 3.0f);
        config_.compressorMakeupDb = detail::clampFinite(config_.compressorMakeupDb, -24.0f, 24.0f, 0.0f);
        config_.compressorAttackMs = detail::clampFinite(config_.compressorAttackMs, 1.0f, 500.0f, 5.0f);
        config_.compressorReleaseMs = detail::clampFinite(config_.compressorReleaseMs, 1.0f, 5000.0f, 100.0f);
        compressorAttack_ = detail::smoothingCoefficient(config_.compressorAttackMs, sampleRate_);
        compressorRelease_ = detail::smoothingCoefficient(config_.compressorReleaseMs, sampleRate_);
        config_.reverbWet = detail::clampFinite(config_.reverbWet, 0.0f, 0.5f, 0.12f);
        config_.deesserThresholdDb = detail::clampFinite(config_.deesserThresholdDb, -60.0f, 0.0f, -30.0f);
        config_.deesserFrequencyHz = detail::clampFinite(config_.deesserFrequencyHz, 2000.0f, 12000.0f, 5500.0f);
        config_.deesserMaxCutDb = detail::clampFinite(config_.deesserMaxCutDb, 0.0f, 24.0f, 10.0f);
        refreshCoefficients();
        // 新添的几段、刚打开的空气感从安静里开始，不接很久以前留下的历史。
        for (ChannelState& state : state_) {
            for (std::size_t i = bandsBefore; i < eqSections_; ++i) state.filters[1 + i] = detail::BiquadState{};
            if (!airBefore) state.air = detail::AirState{};
        }
    }

    /**
     * T-130：逐级整块处理。每一级只依赖自己的历史、没有跨级反馈，所以整块跑完一级再跑下一级，
     * 与原来逐样本穿过整条链逐位一致（主机自测拿改写前的实现逐点对照）。
     * output 可以就是 input（原地处理，不需要中转缓冲）；不支持部分重叠。
     */
    int process(const float* input, float* output, std::size_t frames) {
        if (input == nullptr || output == nullptr || frames == 0) return kStatusInvalidArgument;
        if (frames > maxFrames_) return kStatusFrameLimit;
        const std::size_t samples = frames * channels_;
        if (input != output) std::copy(input, input + samples, output);
        if (!config_.enabled) return kStatusOk;
        detail::dropNonFinite(output, samples);
        for (std::size_t channel = 0; channel < channels_; ++channel) {
            ChannelState& state = state_[channel];
            const detail::Lane lane{output + channel, frames, channels_};
            if (config_.highpassEnabled || config_.eqEnabled || config_.gateEnabled) runFront(lane, state);
            if (config_.deesserEnabled) runDeesser(lane, state);
            if (config_.compressorEnabled) runCompressor(lane, state);
            if (air_.mix > 0.0f) runExciter(lane, state);
            if (config_.reverbEnabled) runReverb(lane, state);
        }
        detail::limitBlock(output, samples);
        return kStatusOk;
    }

    uint32_t channels() const { return channels_; }
    std::size_t maxFrames() const { return maxFrames_; }

private:
    void refreshCoefficients() {
        filters_[0] = detail::makeHighpass(config_.highpassHz, sampleRate_);
        gateThreshold_ = detail::dbToLinear(config_.gateThresholdDb);
        gateRelease_ = detail::smoothingCoefficient(config_.gateReleaseMs, sampleRate_);
        const double rate = static_cast<double>(sampleRate_);
        if (config_.proCount > 0) {
            designPro(rate);
        } else {
            eqSections_ = kEqBands;
            for (std::size_t i = 0; i < kEqBands; ++i) {
                filters_[1 + i] = detail::makePeaking(config_.eqFrequencyHz[i], config_.eqGainDb[i],
                                                      config_.eqQ[i], sampleRate_);
            }
        }
        kneeDb_ = detail::clampFinite(config_.compressorKneeDb, 0.0f, 24.0f, 6.0f);
        air_ = detail::designAir(config_.airEnabled, static_cast<double>(detail::clampFinite(config_.airFrequencyHz, 1000.0f, 16000.0f, 6000.0f)),
                                 detail::clampFinite(config_.airDrive, 0.0f, 1.0f, 0.0f), detail::clampFinite(config_.airMix, 0.0f, 0.5f, 0.0f), rate);
        deesserBand_ = detail::makeHighpass(config_.deesserFrequencyHz, sampleRate_);
        deesserApplyBand_ = detail::makeFirstOrderHighpass(config_.deesserFrequencyHz, sampleRate_);
        // 低于这两个线性电平时，逐样本的 log10 必然判为「没过门限」，可以免算；
        // 门限下方留万分之一（约 0.0009 dB，远大于 float 对数的误差）照旧算，结论才不会变。
        deesserIdleBelow_ = detail::dbToLinear(config_.deesserThresholdDb) * kIdleMargin;
        compressorIdleBelow_ = detail::dbToLinear(config_.compressorThresholdDb - 0.5f * kneeDb_) * kIdleMargin;
    }

    /** 十段均衡：系数和「让出多少余量」都与播放线程上的那一级（whale_rack_pro.hpp）同一种算法，文件里听到的就是实时听到的。 */
    void designPro(double rate) {
        const std::size_t count = std::min(config_.proCount, kMaxProBands);
        eqSections_ = kMaxProBands;
        for (std::size_t i = 0; i < kMaxProBands; ++i) {
            filters_[1 + i] = detail::BiquadCoefficients{};
            if (i >= count) continue;
            const ProBand& band = config_.proBands[i];
            const float gain = detail::clampFinite(band.gainDb, -24.0f, 24.0f, 0.0f);
            if (gain == 0.0f) continue;
            const double hz = static_cast<double>(detail::clampFinite(band.frequencyHz, 10.0f, 0.45f * sampleRate_, 1000.0f));
            filters_[1 + i] = detail::designBand(band.shape, hz, static_cast<double>(gain),
                                                 static_cast<double>(detail::clampFinite(band.q, 0.1f, 10.0f, 1.0f)), rate);
        }
        const double makeup = config_.compressorEnabled ? std::max(0.0, static_cast<double>(config_.compressorMakeupDb)) : 0.0;
        const float trim = static_cast<float>(detail::headroomTrim(detail::highestBoostDb(&filters_[1], count, rate) + makeup));
        filters_[1].b0 *= trim;
        filters_[1].b1 *= trim;
        filters_[1].b2 *= trim;
    }

    static std::array<std::size_t, kReverbLines> makeReverbDelays(uint32_t sampleRate) {
        constexpr std::array<float, kReverbLines> seconds{{
            0.0171f, 0.0183f, 0.0197f, 0.0211f, 0.0227f, 0.0241f, 0.0257f, 0.0271f,
            0.0293f, 0.0307f, 0.0323f, 0.0337f, 0.0353f, 0.0367f, 0.0383f, 0.0397f,
        }};
        std::array<std::size_t, kReverbLines> delays{};
        for (std::size_t line = 0; line < kReverbLines; ++line) {
            const std::size_t requested = static_cast<std::size_t>(
                static_cast<float>(sampleRate) * seconds[line]);
            delays[line] = std::max<std::size_t>(1, std::min(kReverbCapacity - 1, requested));
        }
        return delays;
    }

    /** 高通 1 节 + 均衡最多 kMaxProBands 节，按处理次序连续存放：0 号是高通。 */
    static constexpr std::size_t kFilters = 1 + kMaxProBands;
    static constexpr float kIdleMargin = 0.9999f;

    struct ChannelState {
        std::array<detail::BiquadState, kFilters> filters{};
        bool gateOpen = false;
        float gateEnvelope = 0.0f;
        float gateGain = 1.0f;
        float compressorEnvelope = 0.0f;
        float compressorGain = 1.0f;
        detail::BiquadState deesser{};
        detail::BiquadState deesserApply{};
        float deesserEnvelope = 0.0f;
        float deesserGain = 1.0f;
        detail::AirState air{};
        std::array<std::array<float, kReverbCapacity>, kReverbLines> reverb{};
        std::array<std::size_t, kReverbLines> reverbIndex{};
        std::array<float, kReverbLines> reverbDamped{};
    };

    // 以下各级都把历史先取到局部变量、整块跑完再写回：样本与历史同为 float，
    // 直接读写成员的话，编译器每个样本都得回写内存。

    /** 高通 → 均衡 → 噪声门，合在一个循环里（理由见 detail::runCascade）。 */
    void runFront(const detail::Lane& lane, ChannelState& state) const {
        if (!config_.gateEnabled) {
            detail::NoGate none;
            runFilters(lane, state, none);
            return;
        }
        // 6 dB hysteresis: opening uses the configured threshold; closing uses half.
        detail::GateStep gate{gateThreshold_, gateThreshold_ * 0.5011872f,
                              gateEnvelopeRelease_, gateAttack_, gateRelease_,
                              state.gateEnvelope, state.gateGain, state.gateOpen};
        runFilters(lane, state, gate);
        state.gateEnvelope = gate.envelope;
        state.gateGain = gate.gain;
        state.gateOpen = gate.open;
    }

    template <typename Gate>
    void runFilters(const detail::Lane& lane, ChannelState& state, Gate& gate) const {
        const std::size_t first = config_.highpassEnabled ? 0 : 1;
        const std::size_t end = config_.eqEnabled ? 1 + eqSections_ : 1;
        const detail::BiquadCoefficients* const sections = filters_.data() + first;
        detail::BiquadState* const history = state.filters.data() + first;
        switch (end - first) {
            case 0: detail::runCascade<0>(lane, sections, history, gate); break;
            case 1: detail::runCascade<1>(lane, sections, history, gate); break;
            case kEqBands: detail::runCascade<kEqBands>(lane, sections, history, gate); break;
            case 1 + kEqBands: detail::runCascade<1 + kEqBands>(lane, sections, history, gate); break;
            case kMaxProBands: detail::runCascade<kMaxProBands>(lane, sections, history, gate); break;
            default: detail::runCascade<kFilters>(lane, sections, history, gate); break;
        }
    }

    void runDeesser(const detail::Lane& lane, ChannelState& state) const {
        const detail::BiquadCoefficients detect = deesserBand_;
        const detail::BiquadCoefficients split = deesserApplyBand_;
        const float idleBelow = deesserIdleBelow_;
        const float thresholdDb = config_.deesserThresholdDb;
        const float maxCutDb = config_.deesserMaxCutDb;
        const float attack = deesserAttack_;
        const float release = deesserRelease_;
        detail::BiquadState detectState = state.deesser;
        detail::BiquadState splitState = state.deesserApply;
        float envelope = state.deesserEnvelope;
        float gain = state.deesserGain;
        for (std::size_t i = 0; i < lane.count; ++i) {
            // Detection: 2nd-order high-pass sidechain (selective). Application: a 1st-order
            // split, so sample - (1 - g) * applyBand never exceeds unity gain at any frequency
            // (audit E01: subtracting a 2nd-order band lifted ~1 dB below/around the cutoff).
            // g == 1 still reconstructs the input exactly.
            const float sample = lane[i];
            const float band = detail::runBiquad(sample, detect, detectState);
            const float applyBand = detail::runBiquad(sample, split, splitState);
            const float bandMagnitude = std::fabs(band);
            envelope = bandMagnitude >= envelope ? bandMagnitude :
                bandMagnitude + release * (envelope - bandMagnitude);
            float targetGain = 1.0f;
            if (!(envelope < idleBelow)) {
                const float bandDb = 20.0f * std::log10(std::max(envelope, 1.0e-8f));
                const float overDb = bandDb - thresholdDb;
                const float cutDb = overDb > 0.0f ? std::min(maxCutDb, overDb * 0.75f) : 0.0f;
                if (cutDb > 0.0f) targetGain = detail::dbToLinear(-cutDb);
            }
            const float coefficient = targetGain < gain ? attack : release;
            gain = targetGain + coefficient * (gain - targetGain);
            lane[i] = (sample - applyBand) + applyBand * gain;
        }
        state.deesser = detectState;
        state.deesserApply = splitState;
        state.deesserEnvelope = envelope;
        state.deesserGain = gain;
    }

    void runCompressor(const detail::Lane& lane, ChannelState& state) const {
        const float idleBelow = compressorIdleBelow_;
        const float idleGain = detail::dbToLinear(config_.compressorMakeupDb);
        const float thresholdDb = config_.compressorThresholdDb;
        const float makeupDb = config_.compressorMakeupDb;
        const float kneeDb = kneeDb_;
        const float slope = 1.0f / config_.compressorRatio - 1.0f;
        const float attack = compressorAttack_;
        const float release = compressorRelease_;
        float envelope = state.compressorEnvelope;
        float gain = state.compressorGain;
        for (std::size_t i = 0; i < lane.count; ++i) {
            const float sample = lane[i];
            const float magnitude = std::fabs(sample);
            envelope = magnitude >= envelope ? magnitude : magnitude + release * (envelope - magnitude);
            float targetGain = idleGain;
            if (!(envelope < idleBelow)) {
                const float levelDb = 20.0f * std::log10(std::max(envelope, 1.0e-8f));
                const float over = levelDb - thresholdDb;
                float reductionDb = 0.0f;
                if (over <= -0.5f * kneeDb) {
                    reductionDb = 0.0f;
                } else if (over >= 0.5f * kneeDb) {
                    reductionDb = over * slope;
                } else {
                    const float kneePosition = over + 0.5f * kneeDb;
                    reductionDb = slope * kneePosition * kneePosition / (2.0f * kneeDb);
                }
                targetGain = detail::dbToLinear(makeupDb + reductionDb);
            }
            const float coefficient = targetGain < gain ? attack : release;
            gain = targetGain + coefficient * (gain - targetGain);
            lane[i] = sample * gain;
        }
        state.compressorEnvelope = envelope;
        state.compressorGain = gain;
    }

    void runExciter(const detail::Lane& lane, ChannelState& state) const {
        const detail::AirKnobs knobs = air_;
        detail::AirState history = state.air;
        for (std::size_t i = 0; i < lane.count; ++i) lane[i] += detail::runAir(lane[i], knobs, history);
        state.air = history;
    }

    // Independent 16-line feedback-delay network, using a normalized
    // Walsh-Hadamard diffuser rather than copied Airwindows source.
    void runReverb(const detail::Lane& lane, ChannelState& state) const {
        const float wetMix = config_.reverbWet;
        const std::array<std::size_t, kReverbLines> delays = reverbDelays_;
        std::array<std::size_t, kReverbLines> index = state.reverbIndex;
        std::array<float, kReverbLines> damped = state.reverbDamped;
        for (std::size_t i = 0; i < lane.count; ++i) {
            const float sample = lane[i];
            std::array<float, kReverbLines> taps{};
            for (std::size_t line = 0; line < kReverbLines; ++line) taps[line] = state.reverb[line][index[line]];
            std::array<float, kReverbLines> feedback = taps;
            for (std::size_t span = 1; span < kReverbLines; span *= 2) {
                for (std::size_t base = 0; base < kReverbLines; base += 2 * span) {
                    for (std::size_t offset = 0; offset < span; ++offset) {
                        const float a = feedback[base + offset];
                        const float b = feedback[base + span + offset];
                        feedback[base + offset] = a + b;
                        feedback[base + span + offset] = a - b;
                    }
                }
            }
            for (std::size_t line = 0; line < kReverbLines; ++line) {
                const float diffused = feedback[line] * 0.25f;
                damped[line] = diffused * 0.2f + damped[line] * 0.8f;
                const float nonlinearFeedback = damped[line] / (1.0f + std::fabs(damped[line]));
                feedback[line] = sample * 0.25f + nonlinearFeedback * 0.72f;
            }
            float wet = 0.0f;
            for (std::size_t line = 0; line < kReverbLines; ++line) {
                state.reverb[line][index[line]] = feedback[line];
                index[line] = index[line] + 1 == delays[line] ? 0 : index[line] + 1;
                wet += taps[line] * 0.25f;
            }
            lane[i] = sample * (1.0f - wetMix) + wet * wetMix;
        }
        state.reverbIndex = index;
        state.reverbDamped = damped;
    }

    float sampleRate_;
    uint32_t channels_;
    std::size_t maxFrames_;
    RackConfig config_;
    std::array<detail::BiquadCoefficients, kFilters> filters_{};
    std::array<ChannelState, 2> state_{};
    float gateThreshold_;
    float gateRelease_;
    float gateEnvelopeRelease_;
    float gateAttack_;
    float compressorAttack_;
    float compressorRelease_;
    float deesserAttack_;
    float deesserRelease_;
    float deesserIdleBelow_ = 0.0f;
    float compressorIdleBelow_ = 0.0f;
    float kneeDb_ = 6.0f;
    std::size_t eqSections_ = kEqBands;
    detail::AirKnobs air_{};
    detail::BiquadCoefficients deesserBand_{};
    detail::BiquadCoefficients deesserApplyBand_{};
    std::array<std::size_t, kReverbLines> reverbDelays_;
};

} // namespace whale_dsp
