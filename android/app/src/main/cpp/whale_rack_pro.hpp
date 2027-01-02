/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

// T-205：人声后级，跑在播放线程上。处理的是已经变完声的那一路，伴奏、音效、环境音都不进来。
//
// 链路：余量 → 高通 → 均衡（机架页五段；T-236 专业十段）→ 去齿音 → 压缩 → 空气感 → 空间 → 与干声混合
//       → 共同保护（不超过 -1 dBFS）。
//
// 三条线程各管各的：
//   控制线程  design() 算好整套系数，publish() 交进三槽池；compare() / shed() 各写一个原子数；
//   播放线程  process() / hush()：开头取走最新的一份，之后只碰自己的东西。不分配、不取锁、不调系统；
//   谁都行    status()：只读原子数。
//
// 所有平滑都按样本数，与一次送来多少样本无关：同一段声音怎么切块，结果都一样。

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>

#include "whale_dsp_rack.hpp"

namespace whale_dsp::pro {

inline constexpr float kSampleRate = 48000.0f;
/** 一次最多送进来这么多；实时一次 960（20 毫秒）。 */
inline constexpr std::size_t kMaxFrames = 24000;
/** 内部一次最多算这么多，也是换参数时用来预热新滤波器的那一小段历史。 */
inline constexpr std::size_t kSpan = 480;
/** 换参数：10 毫秒。 */
inline constexpr std::size_t kParameterFade = 480;
/** 对比：5 毫秒。 */
inline constexpr std::size_t kCompareFade = 240;
/** 空间的送入与返回、盲听的音量配平：20 毫秒。 */
inline constexpr std::size_t kSlowRamp = 960;

/** 保护从这里开始弯，最多到 -1 dBFS。 */
inline constexpr float kProtectKnee = 0.80f;
inline constexpr float kCeiling = 0.89125094f;

/** 配平只看有人说话的时候：10 毫秒一段，两边都响过 -50 dBFS 才算，攒够 40 段（400 毫秒）。 */
inline constexpr std::size_t kMatchHop = 480;
inline constexpr int kMatchHops = 40;
inline constexpr double kMatchFloorPower = 1.0e-5;
inline constexpr float kMatchMaxCutDb = 6.0f;
inline constexpr float kMatchToleranceDb = 1.0f;

// ---------------------------------------------------------------- 参数

/** 控制线程送来的一串数，次序与 Kotlin 的 RackStage 一致。开关写 0 / 1。 */
enum Value : std::size_t {
    kEnabled = 0,
    kHighpassOn,
    kEqualizerOn,
    kDeesserOn,
    kCompressorOn,
    kSpaceOn,
    kHighpassHz,
    kBands,  // 五段，每段：频率、增益、Q
    kDeesserHz = kBands + 3 * kEqBands,
    kDeesserThresholdDb,
    kDeesserMaxCutDb,
    kCompressorThresholdDb,
    kCompressorRatio,
    kCompressorAttackMs,
    kCompressorReleaseMs,
    kCompressorMakeupDb,
    kSpaceWet,  // 0..0.5
    // T-236：机架页上没有的那几样，接在后面。
    kCompressorKneeDb,
    kAirOn,
    kAirHz,
    kAirDrive,  // 0..1
    kAirMix,    // 0..0.5
    kProCount,  // 0 = 用上面那五段
    kProBands,  // 十段，每段：频率、增益、Q、样子；没用到的也要是合法的数
    kValueCount = kProBands + 4 * kMaxProBands,
};

/** 高通 1 节 + 均衡最多 10 节 + 去齿音的检测与分频各 1 节。多数人只有五段，那时后五节不跑。 */
inline constexpr std::size_t kOrdinarySections = 1 + kEqBands;
inline constexpr std::size_t kEqualizerSections = 1 + kMaxProBands;
inline constexpr std::size_t kDetect = kEqualizerSections;
inline constexpr std::size_t kSplit = kDetect + 1;
inline constexpr std::size_t kSections = kSplit + 1;
using Sections = std::array<detail::BiquadCoefficients, kSections>;

/** 动态部分的旋钮；开关也是一个 0..1 的量，开和关都是平滑走过去的。 */
struct Knobs {
    float deesserAmount = 0.0f;
    float deesserThresholdDb = -30.0f;
    float deesserMaxCutDb = 0.0f;
    float compressorAmount = 0.0f;
    float compressorThresholdDb = -24.0f;
    float compressorSlope = 0.0f;
    float compressorMakeupDb = 0.0f;
    float compressorKneeDb = 6.0f;
};

/** 一份算好的参数，固定大小，按值拷贝。 */
struct Program {
    bool enabled = false;
    Sections sections{};
    /** 均衡用到了第五段以后。 */
    bool wide = false;
    Knobs knobs{};
    detail::AirKnobs air{};
    float compressorAttack = 0.0f;
    float compressorRelease = 0.0f;
    float wet = 0.0f;
    std::int32_t revision = 0;
    /** 从播放环的这个位置起生效（换音色时用，旧的空间尾巴一并收掉）；负数 = 马上。 */
    std::int64_t applyAt = -1;
};

namespace design_math {

using detail::kPi;

inline detail::BiquadCoefficients highpass(double hz) { return detail::designHighpass(hz, static_cast<double>(kSampleRate)); }

inline detail::BiquadCoefficients firstOrderHighpass(double hz) {
    const double k = std::tan(kPi * hz / static_cast<double>(kSampleRate));
    const double norm = 1.0 / (1.0 + k);
    return detail::narrow(norm, -norm, 0.0, (k - 1.0) * norm, 0.0);
}

inline detail::BiquadCoefficients equalizer(BandShape shape, float hz, float gainDb, float q) {
    return detail::designBand(shape, static_cast<double>(hz), static_cast<double>(gainDb), static_cast<double>(q),
                              static_cast<double>(kSampleRate));
}

inline float smoothing(double milliseconds) {
    return static_cast<float>(std::exp(-1.0 / (static_cast<double>(kSampleRate) * milliseconds / 1000.0)));
}

/** NaN 不在任何范围里。 */
inline bool within(float value, float low, float high) { return value >= low && value <= high; }

}  // namespace design_math

/**
 * 控制线程：把一串数变成系数。有一个不对，整份都不要，out 不动。
 * 范围放到旧版机架允许的全部取值：旧的自定义参数照原样播，新界面自己收得更窄。
 */
inline bool design(const float* v, std::size_t count, Program* out) {
    using namespace design_math;
    if (v == nullptr || out == nullptr || count != kValueCount) return false;
    for (const Value flag : {kEnabled, kHighpassOn, kEqualizerOn, kDeesserOn, kCompressorOn, kSpaceOn, kAirOn})
        if (v[flag] != 0.0f && v[flag] != 1.0f) return false;
    constexpr float kTopHz = 0.45f * kSampleRate;
    if (!within(v[kHighpassHz], 10.0f, 2000.0f)) return false;
    for (std::size_t band = 0; band < kEqBands + kMaxProBands; ++band) {
        const bool pro = band >= kEqBands;
        const float* const b = pro ? v + kProBands + 4 * (band - kEqBands) : v + kBands + 3 * band;
        if (!within(b[0], 10.0f, kTopHz) || !within(b[1], -24.0f, 24.0f) || !within(b[2], 0.1f, 10.0f)) return false;
        if (pro && b[3] != 0.0f && b[3] != 1.0f && b[3] != 2.0f) return false;
    }
    if (!within(v[kDeesserHz], 2000.0f, 12000.0f) || !within(v[kDeesserThresholdDb], -60.0f, 0.0f) ||
        !within(v[kDeesserMaxCutDb], 0.0f, 24.0f) || !within(v[kCompressorThresholdDb], -60.0f, 0.0f) ||
        !within(v[kCompressorRatio], 1.0f, 20.0f) || !within(v[kCompressorAttackMs], 1.0f, 500.0f) ||
        !within(v[kCompressorReleaseMs], 1.0f, 5000.0f) || !within(v[kCompressorMakeupDb], -24.0f, 24.0f) ||
        !within(v[kSpaceWet], 0.0f, 0.5f) || !within(v[kCompressorKneeDb], 0.0f, 24.0f) ||
        !within(v[kAirHz], 1000.0f, 16000.0f) || !within(v[kAirDrive], 0.0f, 1.0f) || !within(v[kAirMix], 0.0f, 0.5f) ||
        !within(v[kProCount], 0.0f, static_cast<float>(kMaxProBands)) || v[kProCount] != std::floor(v[kProCount]))
        return false;

    Program p;
    p.enabled = v[kEnabled] != 0.0f;
    double boostDb = 0.0;
    if (v[kHighpassOn] != 0.0f) p.sections[0] = highpass(static_cast<double>(v[kHighpassHz]));
    if (v[kEqualizerOn] != 0.0f) {
        const std::size_t pro = static_cast<std::size_t>(v[kProCount]);
        std::array<double, kMaxProBands> spots{};
        for (std::size_t band = 0; band < (pro > 0 ? pro : kEqBands); ++band) {
            const float* const b = pro > 0 ? v + kProBands + 4 * band : v + kBands + 3 * band;
            spots[band] = static_cast<double>(b[0]);
            if (b[1] == 0.0f) continue;
            p.sections[1 + band] = equalizer(pro > 0 ? static_cast<BandShape>(static_cast<std::uint8_t>(b[3])) : BandShape::kPeak, b[0], b[1], b[2]);
            boostDb += std::max(0.0, static_cast<double>(b[1]));
        }
        // 五段照旧把正增益加起来算。十段常常叠在一处，也可能一抬一压抵消掉：看真正抬得最高的地方。
        if (pro > 0) boostDb = detail::highestBoostDb(&p.sections[1], spots.data(), pro, static_cast<double>(kSampleRate));
        p.wide = pro > kEqBands;
    }
    p.sections[kDetect] = highpass(static_cast<double>(v[kDeesserHz]));
    p.sections[kSplit] = firstOrderHighpass(static_cast<double>(v[kDeesserHz]));
    p.knobs.deesserAmount = v[kDeesserOn];
    p.knobs.deesserThresholdDb = v[kDeesserThresholdDb];
    p.knobs.deesserMaxCutDb = v[kDeesserMaxCutDb];
    p.knobs.compressorAmount = v[kCompressorOn];
    p.knobs.compressorThresholdDb = v[kCompressorThresholdDb];
    p.knobs.compressorSlope = 1.0f / v[kCompressorRatio] - 1.0f;
    p.knobs.compressorMakeupDb = v[kCompressorMakeupDb];
    p.knobs.compressorKneeDb = v[kCompressorKneeDb];
    if (v[kCompressorOn] != 0.0f) boostDb += std::max(0.0, static_cast<double>(v[kCompressorMakeupDb]));
    p.compressorAttack = smoothing(static_cast<double>(v[kCompressorAttackMs]));
    p.compressorRelease = smoothing(static_cast<double>(v[kCompressorReleaseMs]));
    p.air = detail::designAir(v[kAirOn] != 0.0f, static_cast<double>(v[kAirHz]), v[kAirDrive], v[kAirMix], static_cast<double>(kSampleRate));
    p.wet = v[kSpaceOn] != 0.0f ? v[kSpaceWet] : 0.0f;
    // 多出来的提升在进第一节滤波器之前就让掉，后面每一级看到的都是让过之后的电平。
    if (boostDb > detail::kHeadroomDb) {
        const float trim = static_cast<float>(detail::headroomTrim(boostDb));
        p.sections[0].b0 *= trim;
        p.sections[0].b1 *= trim;
        p.sections[0].b2 *= trim;
    }
    *out = p;
    return true;
}

// ---------------------------------------------------------------- 线程之间

/**
 * 三个固定槽，一写一读，只留最新的一份。写的人手里、读的人手里、中间各一个，换手只是交换编号：
 * 写的人永远有空槽可写，也永远碰不到读的人正拿着的那个。
 */
template <typename T>
class Latest {
public:
    /** 写的一边（同一时刻只有一个）。 */
    void publish(const T& value) noexcept {
        slots_[writing_] = value;
        writing_ = static_cast<std::uint8_t>(middle_.exchange(static_cast<std::uint8_t>(writing_ | kFresh), std::memory_order_acq_rel) & kIndex);
    }

    /** 读的一边：有新的就拷出来。 */
    bool take(T* out) noexcept {
        if ((middle_.load(std::memory_order_relaxed) & kFresh) == 0) return false;
        reading_ = static_cast<std::uint8_t>(middle_.exchange(reading_, std::memory_order_acq_rel) & kIndex);
        *out = slots_[reading_];
        return true;
    }

private:
    static constexpr std::uint8_t kIndex = 3;
    static constexpr std::uint8_t kFresh = 4;
    std::array<T, 3> slots_{};
    std::uint8_t writing_ = 0;
    std::uint8_t reading_ = 2;
    std::atomic<std::uint8_t> middle_{1};
};

/** 现在放哪一边。 */
enum Side : std::uint32_t { kCommitted = 0, kDry = 1, kPolished = 2 };

enum MatchState : std::int32_t { kMatchOff = 0, kMatchListening = 1, kMatchDone = 2, kMatchUneven = 3 };

/** status() 带出去的一串数，次序与 Kotlin 的 RackStage 一致。 */
enum Reading : std::size_t {
    kRevision = 0,
    kEpoch,
    kMixPermille,
    kMatch,
    kLouderCentiDb,   // 润色比干声响多少
    kDryCutCentiDb,
    kPolishedCutCentiDb,
    kPeakInMillionths,
    kPeakOutMillionths,
    kCompressionCentiDb,
    kSibilanceCentiDb,
    kBadSamples,
    kProtectedSamples,
    kReadingCount,
};

// ---------------------------------------------------------------- 平滑

/** 半个余弦从一个值走到另一个值；中途改主意就从走到的地方接着走。 */
class Glide {
public:
    float now() const { return now_; }
    float target() const { return to_; }
    bool settled() const { return at_ >= length_; }

    void snap(float value) {
        now_ = from_ = to_ = value;
        at_ = length_ = 0;
    }

    void aim(float target, const float* curve, std::size_t length) {
        from_ = now_;
        to_ = target;
        curve_ = curve;
        at_ = 0;
        length_ = length;
    }

    float next() {
        if (at_ < length_) {
            now_ = from_ + (to_ - from_) * curve_[at_];
            if (++at_ == length_) now_ = to_;
        }
        return now_;
    }

private:
    float from_ = 0.0f;
    float to_ = 0.0f;
    float now_ = 0.0f;
    const float* curve_ = nullptr;
    std::size_t at_ = 0;
    std::size_t length_ = 0;
};

/** 直线走过去。 */
class Ramp {
public:
    float now() const { return now_; }
    float target() const { return to_; }
    bool settled() const { return left_ == 0; }

    void snap(float value) {
        now_ = to_ = value;
        left_ = 0;
    }

    void aim(float target, std::size_t length) {
        if (target == to_) return;
        to_ = target;
        step_ = (target - now_) / static_cast<float>(length);
        left_ = length;
    }

    float next() {
        if (left_ > 0) now_ = --left_ == 0 ? to_ : now_ + step_;
        return now_;
    }

private:
    float now_ = 0.0f;
    float to_ = 0.0f;
    float step_ = 0.0f;
    std::size_t left_ = 0;
};

// ---------------------------------------------------------------- 空间

/** 16 路反馈延迟网络，算法与旧机架相同；开关和收尾都有斜坡，清空不用碰那一大片内存。 */
class Space {
public:
    Space() {
        constexpr std::array<double, kReverbLines> seconds{{
            0.0171, 0.0183, 0.0197, 0.0211, 0.0227, 0.0241, 0.0257, 0.0271,
            0.0293, 0.0307, 0.0323, 0.0337, 0.0353, 0.0367, 0.0383, 0.0397,
        }};
        for (std::size_t line = 0; line < kReverbLines; ++line)
            delay_[line] = static_cast<std::size_t>(kSampleRate * static_cast<float>(seconds[line]));
        clear();
    }

    /** 每一路里的旧声音都当作没有：下一圈写到之前，读出来的都是零。 */
    void clear() {
        empty_ = delay_;
        damped_.fill(0.0f);
        tail_.snap(1.0f);
        flushing_ = false;
    }

    /** 从空的开始。[soft] = 声音正响着：送入慢慢推上去，免得第一声反射突然冒出来。 */
    void reset(float wet, bool soft) {
        clear();
        return_.snap(wet);
        send_.snap(wet > 0.0f ? 1.0f : 0.0f);
        if (soft) resend();
    }

    void aim(float wet) {
        send_.aim(wet > 0.0f ? 1.0f : 0.0f, kSlowRamp);
        return_.aim(wet, kSlowRamp);
    }

    /** 换音色：把上一个声音的尾巴收掉，再从空的开始。 */
    void flush() {
        if (idle()) return;
        flushing_ = true;
        tail_.aim(0.0f, kCompareFade);
    }

    bool idle() const { return return_.settled() && return_.now() == 0.0f; }

    void run(float* voice, std::size_t count) {
        for (std::size_t i = 0; i < count; ++i) {
            if (idle()) {
                // 刚走到零：里面剩的清掉，下次开是干净的。
                if (!clean_) {
                    clear();
                    clean_ = true;
                }
                return;
            }
            clean_ = false;
            voice[i] = step(voice[i]);
        }
    }

private:
    /** 48 kHz 下最长的一路是 1,905 个样本。 */
    static constexpr std::size_t kLine = 2048;

    float step(float sample) {
        const float input = sample * send_.next();
        std::array<float, kReverbLines> taps;
        for (std::size_t line = 0; line < kReverbLines; ++line) {
            if (empty_[line] > 0) {
                --empty_[line];
                taps[line] = 0.0f;
            } else {
                taps[line] = lines_[line][index_[line]];
            }
        }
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
        float returned = 0.0f;
        for (std::size_t line = 0; line < kReverbLines; ++line) {
            damped_[line] = feedback[line] * 0.25f * 0.2f + damped_[line] * 0.8f;
            const float bounded = damped_[line] / (1.0f + std::fabs(damped_[line]));
            lines_[line][index_[line]] = input * 0.25f + bounded * 0.72f;
            index_[line] = index_[line] + 1 == delay_[line] ? 0 : index_[line] + 1;
            returned += taps[line] * 0.25f;
        }
        const float tail = tail_.next();
        const float wet = return_.next();
        const float output = sample * (1.0f - wet) + returned * wet * tail;
        if (flushing_ && tail_.settled()) {
            clear();
            resend();
        }
        return output;
    }

    void resend() {
        const float to = send_.target();
        send_.snap(0.0f);
        send_.aim(to, kSlowRamp);
    }

    std::array<std::array<float, kLine>, kReverbLines> lines_{};
    std::array<std::size_t, kReverbLines> delay_{};
    std::array<std::size_t, kReverbLines> index_{};
    std::array<std::size_t, kReverbLines> empty_{};
    std::array<float, kReverbLines> damped_{};
    Ramp send_;
    Ramp return_;
    Ramp tail_;
    bool flushing_ = false;
    bool clean_ = true;
};

// ---------------------------------------------------------------- 保护

/** 0.80 以下一个比特都不改；以上平滑弯下来，永远不超过 -1 dBFS。 */
inline float protect(float sample) {
    const float magnitude = std::fabs(sample);
    if (magnitude <= kProtectKnee) return sample;
    constexpr float room = kCeiling - kProtectKnee;
    const float limited = kProtectKnee + room * std::tanh((magnitude - kProtectKnee) / room);
    return std::copysign(std::min(kCeiling, limited), sample);
}

// ---------------------------------------------------------------- 后级

class RackPro final {
public:
    explicit RackPro(std::size_t maxFrames) : maxFrames_(std::min(maxFrames, kMaxFrames)) {
        fillCurve(parameterCurve_);
        fillCurve(compareCurve_);
        levelDry_.snap(1.0f);
        levelWet_.snap(1.0f);
    }

    std::size_t maxFrames() const { return maxFrames_; }

    // ---- 控制线程（同一时刻只有一个，由调用方排队）

    void publish(const Program& program) noexcept { incoming_.publish(program); }

    /** 对比：[epoch] 是 status() 里读到的那一代。换过引擎、暂停过之后它就过期了，自动回到正常播放。 */
    void compare(std::uint32_t epoch, Side side, bool match) noexcept {
        order_.store((static_cast<std::uint64_t>(epoch) << 32) | (match ? 4u : 0u) | static_cast<std::uint32_t>(side),
                     std::memory_order_release);
    }

    /** 手机跟不上：平滑退回干声，这一次变声里不再加工。 */
    void shed() noexcept { shedOrder_.store(true, std::memory_order_release); }

    /** 任意线程。峰值和压低量是上次读走以后最大的一次。 */
    void status(std::int32_t* out) noexcept {
        for (std::size_t i = 0; i < kReadingCount; ++i) {
            const bool peak = i >= kPeakInMillionths && i <= kSibilanceCentiDb;
            out[i] = peak ? readings_[i].exchange(0, std::memory_order_relaxed) : readings_[i].load(std::memory_order_acquire);
        }
    }

    // ---- 播放线程

    /**
     * 原地处理一块。[generation] 变了 = 换了一台引擎，旧的一切都不带过来；
     * [position] 是这一块的第一个样本在播放环里的位置，换音色按它对齐。
     * 返回非 0 = 一个样本都没碰过。
     */
    int process(float* samples, std::size_t frames, std::int32_t generation, std::int64_t position) noexcept {
        if (samples == nullptr || frames == 0) return kStatusInvalidArgument;
        if (frames > maxFrames_) return kStatusFrameLimit;
        if (generation != generation_) {
            forget();
            generation_ = generation;
        }
        takeOrders();
        for (std::size_t at = 0; at < frames;) {
            std::size_t count = std::min(frames - at, kSpan);
            if (waiting_ && !fading_) {
                const std::int64_t ahead = next_.applyAt < 0 ? 0 : next_.applyAt - (position + static_cast<std::int64_t>(at));
                if (ahead <= 0) {
                    begin();
                } else if (ahead < static_cast<std::int64_t>(count)) {
                    count = static_cast<std::size_t>(ahead);
                }
            }
            if (fading_) count = std::min(count, kParameterFade - fadeAt_);
            run(samples + at, count);
            at += count;
        }
        report();
        return kStatusOk;
    }

    /** 没有引擎在出声（暂停、换引擎）：尾巴、历史、对比全部作废，下一句从干净的开始。 */
    void hush() noexcept {
        if (fresh_) return;
        forget();
        report();
    }

private:
    struct Front {
        std::array<detail::BiquadState, kSections> state{};
    };
    using Span = std::array<float, kSpan>;

    template <std::size_t N>
    static void fillCurve(std::array<float, N>& curve) {
        for (std::size_t i = 0; i < N; ++i)
            curve[i] = static_cast<float>(
                0.5 * (1.0 - std::cos(design_math::kPi * static_cast<double>(i) / static_cast<double>(N - 1))));
    }

    // ---- 每块开头

    void takeOrders() {
        // 正在淡化时新来的先等着：再来更新的会把它顶掉，永远只有新旧两套在跑。
        if (incoming_.take(&latest_)) {
            next_ = latest_;
            waiting_ = true;
        }
        // 从安静里开始：直接用最新的一份，不必先按旧的起头再换过去。
        if (fresh_ && waiting_ && next_.applyAt < 0) begin();
        const std::uint64_t order = order_.load(std::memory_order_acquire);
        const bool current = static_cast<std::uint32_t>(order >> 32) == epoch_;
        const auto side = current ? static_cast<Side>(order & 3u) : kCommitted;
        const bool match = current && (order & 4u) != 0;
        if (match != matching_) {
            matching_ = match;
            if (match) {
                listen();
            } else {
                matchState_ = kMatchOff;
                levelDry_.aim(1.0f, kSlowRamp);
                levelWet_.aim(1.0f, kSlowRamp);
            }
        }
        const bool flipped = side != side_;
        side_ = side;
        const bool shedNow = shedOrder_.load(std::memory_order_acquire);
        const bool tripped = shedNow && !shed_;
        shed_ = shedNow;
        aim(flipped || tripped);
    }

    /** 该听到哪一边。[quick] = 对比（5 毫秒），否则按换参数走（10 毫秒）。 */
    void aim(bool quick) {
        const float want = shed_ || side_ == kDry ? 0.0f : side_ == kPolished || enabled_ ? 1.0f : 0.0f;
        // 听着干声比较时，润色那一路照常跑着，切过去马上就是接着唱的。
        wanted_ = want > 0.0f || (!shed_ && (side_ != kCommitted || matching_));
        if (wanted_ && !active_) activate();
        if (fresh_) {
            mix_.snap(want);
        } else if (want != mix_.target()) {
            if (quick) mix_.aim(want, compareCurve_.data(), kCompareFade);
            else mix_.aim(want, parameterCurve_.data(), kParameterFade);
        }
    }

    void begin() {
        waiting_ = false;
        const bool newVoice = next_.applyAt >= 0;
        enabled_ = next_.enabled;
        readings_[kRevision].store(next_.revision, std::memory_order_release);
        // 还没出过声就换：没有什么可淡的，直接用新的。
        if (fresh_) active_ = false;
        if (active_) {
            target_ = next_;
            fading_ = true;
            fadeAt_ = 0;
            knobsFrom_ = knobs_;
            wakeKnobs(target_.knobs);
            if (sameSections(program_.sections, target_.sections)) {
                incomingFront_ = front_;
            } else {
                // 新的一套先把刚过去的 10 毫秒走一遍，再和旧的那套一起往前走、慢慢换过去。
                incomingFront_ = Front{};
                filter(target_, incomingFront_, history_.data(), voice2_.data(), band2_.data(), high2_.data(), kSpan);
            }
            airKept_ = detail::sameAir(program_.air, target_.air);
            airNext_ = detail::AirState{};
            if (newVoice) space_.flush();
            space_.aim(target_.wet);
        } else {
            program_ = next_;
        }
        aim(false);
    }

    static bool sameSections(const Sections& a, const Sections& b) {
        for (std::size_t i = 0; i < kSections; ++i)
            if (a[i].b0 != b[i].b0 || a[i].b1 != b[i].b1 || a[i].b2 != b[i].b2 || a[i].a1 != b[i].a1 || a[i].a2 != b[i].a2)
                return false;
        return true;
    }

    /** 淡化没走完就要停：直接算换好了。 */
    void settleFade() {
        if (!fading_) return;
        program_ = target_;
        fading_ = false;
    }

    /** 从关到开的那一级，从没压过的状态开始。 */
    void wakeKnobs(const Knobs& to) {
        if (knobs_.deesserAmount == 0.0f) {
            knobsFrom_.deesserThresholdDb = to.deesserThresholdDb;
            knobsFrom_.deesserMaxCutDb = to.deesserMaxCutDb;
            deesserEnvelope_ = 0.0f;
            deesserGain_ = 1.0f;
        }
        if (knobs_.compressorAmount == 0.0f) {
            knobsFrom_.compressorThresholdDb = to.compressorThresholdDb;
            knobsFrom_.compressorSlope = to.compressorSlope;
            knobsFrom_.compressorMakeupDb = to.compressorMakeupDb;
            knobsFrom_.compressorKneeDb = to.compressorKneeDb;
            compressorEnvelope_ = 0.0f;
            compressorGain_ = 1.0f;
        }
    }

    /**
     * 润色这一路从没在跑到开始跑：拿刚过去的 10 毫秒先走一遍，滤波器和压缩都到位了再淡进来。
     * 从安静里起头就没有刚过去的声音，不走：空走一遍会让补偿白白早动 10 毫秒。
     */
    void activate() {
        active_ = true;
        fading_ = false;
        front_ = Front{};
        knobs_ = program_.knobs;
        deesserEnvelope_ = 0.0f;
        deesserGain_ = 1.0f;
        compressorEnvelope_ = 0.0f;
        compressorGain_ = 1.0f;
        air_ = detail::AirState{};
        space_.reset(program_.wet, !fresh_);
        if (fresh_) return;
        filter(program_, front_, history_.data(), voice_.data(), band_.data(), high_.data(), kSpan);
        shape(kSpan);
        brighten(kSpan);
    }

    void forget() {
        settleFade();
        active_ = false;
        history_.fill(0.0f);
        side_ = kCommitted;
        matching_ = false;
        matchState_ = kMatchOff;
        levelDry_.snap(1.0f);
        levelWet_.snap(1.0f);
        fresh_ = true;
        ++epoch_;
    }

    // ---- 一段（不超过 kSpan）

    void run(float* samples, std::size_t count) {
        fresh_ = false;
        for (std::size_t i = 0; i < count; ++i) {
            const bool good = std::isfinite(samples[i]);
            dry_[i] = good ? samples[i] : 0.0f;
            if (!good) ++bad_;
        }
        peakIn_ = std::max(peakIn_, detail::peakMagnitude(dry_.data(), count));
        if (active_) polish(count);
        remember(count);
        if (active_ || !levelDry_.settled() || levelDry_.now() != 1.0f || !mix_.settled()) {
            for (std::size_t i = 0; i < count; ++i) {
                if (active_ && matchState_ == kMatchListening) weigh(dry_[i], voice_[i]);
                const float weight = mix_.next();
                const float dry = dry_[i] * levelDry_.next();
                const float wet = active_ ? voice_[i] * levelWet_.next() : 0.0f;
                samples[i] = dry * (1.0f - weight) + wet * weight;
            }
        } else {
            std::copy(dry_.data(), dry_.data() + count, samples);
        }
        finish(samples, count);
        if (active_ && !wanted_ && mix_.settled()) {
            settleFade();
            active_ = false;
            levelWet_.snap(1.0f);
        }
    }

    void finish(float* samples, std::size_t count) {
        bool broken = false;
        for (std::size_t i = 0; i < count; ++i) {
            const float x = samples[i];
            if (std::fabs(x) <= kProtectKnee) continue;
            if (std::isfinite(x)) {
                samples[i] = protect(x);
                ++protected_;
            } else {
                samples[i] = 0.0f;
                ++bad_;
                broken = true;
            }
        }
        // 进来的都是好数，算出坏数说明历史已经坏了：整条链从头来。
        if (broken) forget();
        peakOut_ = std::max(peakOut_, detail::peakMagnitude(samples, count));
    }

    void remember(std::size_t count) {
        if (count < kSpan) std::copy(history_.data() + count, history_.data() + kSpan, history_.data());
        std::copy(dry_.data(), dry_.data() + count, history_.data() + (kSpan - count));
    }

    /** dry_ → voice_。 */
    void polish(std::size_t count) {
        filter(program_, front_, dry_.data(), voice_.data(), band_.data(), high_.data(), count);
        if (fading_) {
            filter(target_, incomingFront_, dry_.data(), voice2_.data(), band2_.data(), high2_.data(), count);
            for (std::size_t i = 0; i < count; ++i) {
                const float w = parameterCurve_[fadeAt_ + i];
                voice_[i] = (1.0f - w) * voice_[i] + w * voice2_[i];
                band_[i] = (1.0f - w) * band_[i] + w * band2_[i];
                high_[i] = (1.0f - w) * high_[i] + w * high2_[i];
            }
        }
        shape(count);
        brighten(count);
        space_.run(voice_.data(), count);
        if (fading_) {
            fadeAt_ += count;
            if (fadeAt_ == kParameterFade) {
                program_ = target_;
                front_ = incomingFront_;
                if (!airKept_) air_ = airNext_;
                knobs_ = program_.knobs;
                fading_ = false;
            }
        }
    }

    /** 高通、均衡、去齿音的检测与分频，一个循环走完；系数与历史先取到局部，编译器才敢留在寄存器里。 */
    static void filter(const Program& program, Front& front, const float* in,
                       float* voice, float* band, float* high, std::size_t count) {
        if (program.wide) filterThrough<kEqualizerSections>(program.sections, front, in, voice, band, high, count);
        else filterThrough<kOrdinarySections>(program.sections, front, in, voice, band, high, count);
    }

    template <std::size_t N>
    static void filterThrough(const Sections& sections, Front& front, const float* in,
                              float* voice, float* band, float* high, std::size_t count) {
        const Sections c = sections;
        std::array<detail::BiquadState, kSections> s = front.state;
        for (std::size_t i = 0; i < count; ++i) {
            float sample = in[i];
            for (std::size_t k = 0; k < N; ++k) sample = detail::runBiquad(sample, c[k], s[k]);
            voice[i] = sample;
            band[i] = detail::runBiquad(sample, c[kDetect], s[kDetect]);
            high[i] = detail::runBiquad(sample, c[kSplit], s[kSplit]);
        }
        front.state = s;
    }

    /** 去齿音和压缩。淡化时旋钮逐个样本走，平时是常数。 */
    void shape(std::size_t count) {
        if (fading_) {
            const Knobs from = knobsFrom_;
            const Knobs to = target_.knobs;
            const std::size_t start = fadeAt_;
            const auto moving = [&](std::size_t i) {
                const float t = static_cast<float>(start + i + 1) / static_cast<float>(kParameterFade);
                const auto between = [t](float a, float b) { return a + (b - a) * t; };
                Knobs k;
                k.deesserAmount = between(from.deesserAmount, to.deesserAmount);
                k.deesserThresholdDb = between(from.deesserThresholdDb, to.deesserThresholdDb);
                k.deesserMaxCutDb = between(from.deesserMaxCutDb, to.deesserMaxCutDb);
                k.compressorAmount = between(from.compressorAmount, to.compressorAmount);
                k.compressorThresholdDb = between(from.compressorThresholdDb, to.compressorThresholdDb);
                k.compressorSlope = between(from.compressorSlope, to.compressorSlope);
                k.compressorMakeupDb = between(from.compressorMakeupDb, to.compressorMakeupDb);
                k.compressorKneeDb = between(from.compressorKneeDb, to.compressorKneeDb);
                return k;
            };
            if (from.deesserAmount > 0.0f || to.deesserAmount > 0.0f) softenSibilance(count, moving, 0.0f);
            if (from.compressorAmount > 0.0f || to.compressorAmount > 0.0f) compress(count, moving, target_, 0.0f, 1.0f);
        } else {
            const Knobs still = knobs_;
            const auto constant = [&still](std::size_t) -> const Knobs& { return still; };
            // 门限以下一定不压：这么轻的样本不用算对数。留万分之一的边，结论不会变。
            constexpr float kMargin = 0.9999f;
            if (still.deesserAmount > 0.0f)
                softenSibilance(count, constant, detail::dbToLinear(still.deesserThresholdDb) * kMargin);
            if (still.compressorAmount > 0.0f)
                compress(count, constant, program_, detail::dbToLinear(still.compressorThresholdDb - 0.5f * still.compressorKneeDb) * kMargin,
                         detail::dbToLinear(still.compressorMakeupDb));
        }
    }

    static float decibels(float level) { return 20.0f * std::log10(std::max(level, 1.0e-8f)); }

    /** 开关的量是 1 时直接用增益，不多一次加减。 */
    static float blend(float amount, float gain) { return amount == 1.0f ? gain : 1.0f + amount * (gain - 1.0f); }

    /** 检测带低于 [quiet] 时一定不压。 */
    template <typename At>
    void softenSibilance(std::size_t count, const At& at, float quiet) {
        const float attack = deesserAttack_;
        const float release = deesserRelease_;
        float envelope = deesserEnvelope_;
        float gain = deesserGain_;
        float lowest = 1.0f;
        for (std::size_t i = 0; i < count; ++i) {
            const Knobs& k = at(i);
            const float magnitude = std::fabs(band_[i]);
            envelope = magnitude >= envelope ? magnitude : magnitude + release * (envelope - magnitude);
            float target = 1.0f;
            if (envelope >= quiet) {
                const float over = decibels(envelope) - k.deesserThresholdDb;
                if (over > 0.0f) target = detail::dbToLinear(-std::min(k.deesserMaxCutDb, over * 0.75f));
            }
            gain = target + (target < gain ? attack : release) * (gain - target);
            const float applied = blend(k.deesserAmount, gain);
            lowest = std::min(lowest, applied);
            voice_[i] = (voice_[i] - high_[i]) + high_[i] * applied;
        }
        deesserEnvelope_ = envelope;
        deesserGain_ = gain;
        sibilance_ = std::min(sibilance_, lowest);
    }

    /** 电平低于 [quiet] 时一定不压，目标就是 [rest]。 */
    template <typename At>
    void compress(std::size_t count, const At& at, const Program& timing, float quiet, float rest) {
        const float attack = timing.compressorAttack;
        const float release = timing.compressorRelease;
        float envelope = compressorEnvelope_;
        float gain = compressorGain_;
        float deepest = 0.0f;
        for (std::size_t i = 0; i < count; ++i) {
            const Knobs& k = at(i);
            const float magnitude = std::fabs(voice_[i]);
            envelope = magnitude >= envelope ? magnitude : magnitude + release * (envelope - magnitude);
            float target = rest;
            if (envelope >= quiet) {
                const float over = decibels(envelope) - k.compressorThresholdDb;
                const float half = 0.5f * k.compressorKneeDb;
                float reduction = 0.0f;
                if (over >= half) {
                    reduction = over * k.compressorSlope;
                } else if (over > -half) {
                    const float knee = over + half;
                    reduction = k.compressorSlope * knee * knee / (2.0f * k.compressorKneeDb);
                }
                deepest = std::min(deepest, reduction);
                target = detail::dbToLinear(k.compressorMakeupDb + reduction);
            }
            gain = target + (target < gain ? attack : release) * (gain - target);
            voice_[i] *= blend(k.compressorAmount, gain);
        }
        compressorEnvelope_ = envelope;
        compressorGain_ = gain;
        compression_ = std::min(compression_, deepest);
    }

    /** 空气感。换参数时新旧两套都听同一路声音，按同一条曲线换过去；没开就一个样本也不碰。 */
    void brighten(std::size_t count) {
        const detail::AirKnobs now = program_.air;
        detail::AirState state = air_;
        if (!fading_ || airKept_) {
            if (!(now.mix > 0.0f)) return;
            for (std::size_t i = 0; i < count; ++i) voice_[i] += detail::runAir(voice_[i], now, state);
            air_ = state;
            return;
        }
        const detail::AirKnobs next = target_.air;
        detail::AirState fresh = airNext_;
        for (std::size_t i = 0; i < count; ++i) {
            const float w = parameterCurve_[fadeAt_ + i];
            const float sample = voice_[i];
            const float leaving = now.mix > 0.0f ? detail::runAir(sample, now, state) : 0.0f;
            const float coming = next.mix > 0.0f ? detail::runAir(sample, next, fresh) : 0.0f;
            voice_[i] = sample + (1.0f - w) * leaving + w * coming;
        }
        air_ = state;
        airNext_ = fresh;
    }

    // ---- 盲听配平

    void listen() {
        matchState_ = kMatchListening;
        hopAt_ = 0;
        hops_ = 0;
        powerDry_ = powerWet_ = 0.0;
        hopDry_ = hopWet_ = 0.0;
        levelDry_.aim(1.0f, kSlowRamp);
        levelWet_.aim(1.0f, kSlowRamp);
    }

    void weigh(float dry, float polished) {
        hopDry_ += static_cast<double>(dry) * static_cast<double>(dry);
        hopWet_ += static_cast<double>(polished) * static_cast<double>(polished);
        if (++hopAt_ < kMatchHop) return;
        constexpr double audible = kMatchFloorPower * static_cast<double>(kMatchHop);
        if (hopDry_ > audible && hopWet_ > audible) {
            powerDry_ += hopDry_;
            powerWet_ += hopWet_;
            ++hops_;
        }
        hopAt_ = 0;
        hopDry_ = hopWet_ = 0.0;
        if (hops_ == kMatchHops) balance();
    }

    /** 只把响的一边压下来，最多 6 dB；量完就定住，不跟着说话忽大忽小。 */
    void balance() {
        const float louder = static_cast<float>(10.0 * std::log10(powerWet_ / powerDry_));
        const float cut = std::min(kMatchMaxCutDb, std::fabs(louder));
        const float level = detail::dbToLinear(-cut);
        levelDry_.aim(louder < 0.0f ? level : 1.0f, kSlowRamp);
        levelWet_.aim(louder > 0.0f ? level : 1.0f, kSlowRamp);
        matchState_ = std::fabs(louder) - cut <= kMatchToleranceDb ? kMatchDone : kMatchUneven;
        readings_[kLouderCentiDb].store(centi(louder), std::memory_order_relaxed);
        readings_[kDryCutCentiDb].store(louder < 0.0f ? centi(cut) : 0, std::memory_order_relaxed);
        readings_[kPolishedCutCentiDb].store(louder > 0.0f ? centi(cut) : 0, std::memory_order_relaxed);
    }

    // ---- 读数

    static std::int32_t centi(float value) { return static_cast<std::int32_t>(std::lround(value * 100.0f)); }

    void raise(Reading which, std::int32_t value) {
        if (value > readings_[which].load(std::memory_order_relaxed)) readings_[which].store(value, std::memory_order_relaxed);
    }

    void report() {
        readings_[kMixPermille].store(static_cast<std::int32_t>(std::lround(mix_.now() * 1000.0f)), std::memory_order_relaxed);
        readings_[kMatch].store(matchState_, std::memory_order_release);
        raise(kPeakInMillionths, static_cast<std::int32_t>(std::min(peakIn_, 100.0f) * 1.0e6f));
        raise(kPeakOutMillionths, static_cast<std::int32_t>(std::min(peakOut_, 100.0f) * 1.0e6f));
        raise(kCompressionCentiDb, centi(-compression_));
        raise(kSibilanceCentiDb, centi(-decibels(sibilance_)));
        readings_[kBadSamples].store(bad_, std::memory_order_relaxed);
        readings_[kProtectedSamples].store(protected_, std::memory_order_relaxed);
        readings_[kEpoch].store(static_cast<std::int32_t>(epoch_), std::memory_order_release);
        peakIn_ = peakOut_ = 0.0f;
        compression_ = 0.0f;
        sibilance_ = 1.0f;
    }

    // ---- 线程之间

    Latest<Program> incoming_;
    std::atomic<std::uint64_t> order_{0};
    std::atomic<bool> shedOrder_{false};
    std::array<std::atomic<std::int32_t>, kReadingCount> readings_{};

    // ---- 以下只归播放线程

    const std::size_t maxFrames_;
    std::array<float, kParameterFade> parameterCurve_{};
    std::array<float, kCompareFade> compareCurve_{};
    const float deesserAttack_ = design_math::smoothing(1.0);
    const float deesserRelease_ = design_math::smoothing(60.0);

    /** 正在用的、正换过去的、等着换的；latest_ 是从池里拷出来的那一份。 */
    Program program_{};
    Program target_{};
    Program next_{};
    Program latest_{};
    bool waiting_ = false;
    bool fading_ = false;
    std::size_t fadeAt_ = 0;

    std::int32_t generation_ = -1;
    std::uint32_t epoch_ = 0;
    Side side_ = kCommitted;
    bool enabled_ = false;
    bool matching_ = false;
    bool shed_ = false;
    /** 润色这一路在不在跑、该不该跑、是不是刚从安静里开始。 */
    bool active_ = false;
    bool wanted_ = false;
    bool fresh_ = true;

    Front front_{};
    Front incomingFront_{};
    Knobs knobs_{};
    Knobs knobsFrom_{};
    float deesserEnvelope_ = 0.0f;
    float deesserGain_ = 1.0f;
    float compressorEnvelope_ = 0.0f;
    float compressorGain_ = 1.0f;
    detail::AirState air_{};
    detail::AirState airNext_{};
    bool airKept_ = true;
    Space space_;

    Glide mix_;
    Ramp levelDry_;
    Ramp levelWet_;
    std::int32_t matchState_ = kMatchOff;
    std::size_t hopAt_ = 0;
    int hops_ = 0;
    double hopDry_ = 0.0;
    double hopWet_ = 0.0;
    double powerDry_ = 0.0;
    double powerWet_ = 0.0;

    Span history_{};
    Span dry_{};
    Span voice_{};
    Span band_{};
    Span high_{};
    Span voice2_{};
    Span band2_{};
    Span high2_{};

    float peakIn_ = 0.0f;
    float peakOut_ = 0.0f;
    float compression_ = 0.0f;
    float sibilance_ = 1.0f;
    std::int32_t bad_ = 0;
    std::int32_t protected_ = 0;
};

}  // namespace whale_dsp::pro
