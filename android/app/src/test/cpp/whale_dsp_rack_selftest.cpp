/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-130 主机自测（只在单测里编译，不进 APK）：机架改成「逐级整块、原地」之后，必须与改写前逐样本的实现逐位一致。
//
//   不带参数   对照 + 边界检查，由 AddressSanitizer / UBSan / LeakSanitizer 盯着；
//   bench      打印改写前后的单块耗时，供审查对照（不做快慢断言）。
#include "whale_dsp_rack.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <string>
#include <vector>

namespace {

using whale_dsp::RackConfig;
using whale_dsp::RackEngine;
namespace detail = whale_dsp::detail;
using Samples = std::vector<float>;

constexpr std::uint32_t kRate = 48000;

int checks = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

std::uint64_t randomState = 0x9E3779B97F4A7C15ULL;

/** [-1, 1) 均匀分布。 */
float uniform() {
    randomState ^= randomState << 13;
    randomState ^= randomState >> 7;
    randomState ^= randomState << 17;
    return static_cast<float>(static_cast<double>(randomState >> 40) / 8388608.0 - 1.0);
}

/**
 * 改写前的实现：main 11c058b 的 RackEngine::process 逐样本循环，原文冻结在这里作对照，不随出货代码改动。
 * 系数公式两边共用出货的 detail 命名空间：这份对照只管「处理结构改了，声音没变」。
 */
class ReferenceRack {
public:
    ReferenceRack(std::uint32_t sampleRate, std::uint32_t channels, const RackConfig& config)
        : sampleRate_(static_cast<float>(sampleRate)), channels_(channels), state_(channels) {
        constexpr std::array<float, whale_dsp::kReverbLines> seconds{{
            0.0171f, 0.0183f, 0.0197f, 0.0211f, 0.0227f, 0.0241f, 0.0257f, 0.0271f,
            0.0293f, 0.0307f, 0.0323f, 0.0337f, 0.0353f, 0.0367f, 0.0383f, 0.0397f,
        }};
        for (std::size_t line = 0; line < whale_dsp::kReverbLines; ++line) {
            const std::size_t requested = static_cast<std::size_t>(sampleRate_ * seconds[line]);
            reverbDelays_[line] = std::max<std::size_t>(1, std::min(whale_dsp::kReverbCapacity - 1, requested));
        }
        gateEnvelopeRelease_ = detail::smoothingCoefficient(40.0f, sampleRate_);
        gateAttack_ = detail::smoothingCoefficient(5.0f, sampleRate_);
        compressorAttack_ = detail::smoothingCoefficient(5.0f, sampleRate_);
        compressorRelease_ = detail::smoothingCoefficient(100.0f, sampleRate_);
        deesserAttack_ = detail::smoothingCoefficient(1.0f, sampleRate_);
        deesserRelease_ = detail::smoothingCoefficient(60.0f, sampleRate_);
        configure(config);
    }

    void configure(const RackConfig& config) {
        config_ = config;
        highpass_ = detail::makeHighpass(config_.highpassHz, sampleRate_);
        gateThreshold_ = detail::dbToLinear(config_.gateThresholdDb);
        gateRelease_ = detail::smoothingCoefficient(config_.gateReleaseMs, sampleRate_);
        for (std::size_t i = 0; i < whale_dsp::kEqBands; ++i)
            equalizers_[i] = detail::makePeaking(config_.eqFrequencyHz[i], config_.eqGainDb[i], config_.eqQ[i], sampleRate_);
        deesserBand_ = detail::makeHighpass(config_.deesserFrequencyHz, sampleRate_);
        deesserApplyBand_ = detail::makeFirstOrderHighpass(config_.deesserFrequencyHz, sampleRate_);
    }

    void process(const float* input, float* output, std::size_t frames) {
        const std::size_t samples = frames * channels_;
        if (!config_.enabled) {
            std::copy(input, input + samples, output);
            return;
        }
        for (std::size_t i = 0; i < samples; ++i) {
            const std::size_t channel = i % channels_;
            ChannelState& state = state_[channel];
            float sample = std::isfinite(input[i]) ? input[i] : 0.0f;
            if (config_.highpassEnabled)
                sample = detail::runBiquad(sample, highpass_, state.highpass);
            if (config_.eqEnabled) {
                for (std::size_t band = 0; band < whale_dsp::kEqBands; ++band)
                    sample = detail::runBiquad(sample, equalizers_[band], state.eq[band]);
            }
            if (config_.gateEnabled) {
                const float magnitude = std::fabs(sample);
                state.gateEnvelope = magnitude >= state.gateEnvelope ? magnitude :
                    magnitude + gateEnvelopeRelease_ * (state.gateEnvelope - magnitude);
                // 6 dB hysteresis: opening uses the configured threshold; closing uses half.
                if (state.gateOpen) {
                    if (state.gateEnvelope < gateThreshold_ * 0.5011872f) state.gateOpen = false;
                } else if (state.gateEnvelope >= gateThreshold_) {
                    state.gateOpen = true;
                }
                const float target = state.gateOpen ? 1.0f : 0.0f;
                const float coefficient = target > state.gateGain ? gateAttack_ : gateRelease_;
                state.gateGain = target + coefficient * (state.gateGain - target);
                sample *= state.gateGain;
            }
            if (config_.deesserEnabled) {
                // Detection: 2nd-order high-pass sidechain (selective). Application: a 1st-order
                // split, so sample - (1 - g) * applyBand never exceeds unity gain at any frequency
                // (audit E01: subtracting a 2nd-order band lifted ~1 dB below/around the cutoff).
                // g == 1 still reconstructs the input exactly.
                const float band = detail::runBiquad(sample, deesserBand_, state.deesser);
                const float applyBand = detail::runBiquad(sample, deesserApplyBand_, state.deesserApply);
                const float bandMagnitude = std::fabs(band);
                state.deesserEnvelope = bandMagnitude >= state.deesserEnvelope ? bandMagnitude :
                    bandMagnitude + deesserRelease_ * (state.deesserEnvelope - bandMagnitude);
                const float bandDb = 20.0f * std::log10(std::max(state.deesserEnvelope, 1.0e-8f));
                const float overDb = bandDb - config_.deesserThresholdDb;
                const float cutDb = overDb > 0.0f ? std::min(config_.deesserMaxCutDb, overDb * 0.75f) : 0.0f;
                const float targetGain = cutDb > 0.0f ? detail::dbToLinear(-cutDb) : 1.0f;
                const float coefficient = targetGain < state.deesserGain ? deesserAttack_ : deesserRelease_;
                state.deesserGain = targetGain + coefficient * (state.deesserGain - targetGain);
                sample = (sample - applyBand) + applyBand * state.deesserGain;
            }
            if (config_.compressorEnabled) {
                const float magnitude = std::fabs(sample);
                state.compressorEnvelope = magnitude >= state.compressorEnvelope ? magnitude :
                    magnitude + compressorRelease_ * (state.compressorEnvelope - magnitude);
                const float levelDb = 20.0f * std::log10(std::max(state.compressorEnvelope, 1.0e-8f));
                constexpr float kneeDb = 6.0f;
                const float over = levelDb - config_.compressorThresholdDb;
                float reductionDb = 0.0f;
                if (over <= -0.5f * kneeDb) {
                    reductionDb = 0.0f;
                } else if (over >= 0.5f * kneeDb) {
                    reductionDb = over * (1.0f / config_.compressorRatio - 1.0f);
                } else {
                    const float kneePosition = over + 0.5f * kneeDb;
                    reductionDb = (1.0f / config_.compressorRatio - 1.0f) *
                        kneePosition * kneePosition / (2.0f * kneeDb);
                }
                const float targetGain = detail::dbToLinear(config_.compressorMakeupDb + reductionDb);
                const float coefficient = targetGain < state.compressorGain ? compressorAttack_ : compressorRelease_;
                state.compressorGain = targetGain + coefficient * (state.compressorGain - targetGain);
                sample *= state.compressorGain;
            }
            if (config_.reverbEnabled) {
                std::array<float, whale_dsp::kReverbLines> taps{};
                for (std::size_t line = 0; line < whale_dsp::kReverbLines; ++line)
                    taps[line] = state.reverb[line][state.reverbIndex[line]];
                // Independent 16-line feedback-delay network, using a normalized
                // Walsh-Hadamard diffuser rather than copied Airwindows source.
                std::array<float, whale_dsp::kReverbLines> feedback = taps;
                for (std::size_t span = 1; span < whale_dsp::kReverbLines; span *= 2) {
                    for (std::size_t base = 0; base < whale_dsp::kReverbLines; base += 2 * span) {
                        for (std::size_t offset = 0; offset < span; ++offset) {
                            const float a = feedback[base + offset];
                            const float b = feedback[base + span + offset];
                            feedback[base + offset] = a + b;
                            feedback[base + span + offset] = a - b;
                        }
                    }
                }
                float wet = 0.0f;
                for (std::size_t line = 0; line < whale_dsp::kReverbLines; ++line) {
                    const std::size_t delay = reverbDelays_[line];
                    const float diffused = feedback[line] * 0.25f;
                    state.reverbDamped[line] = diffused * 0.2f + state.reverbDamped[line] * 0.8f;
                    const float nonlinearFeedback = state.reverbDamped[line] /
                        (1.0f + std::fabs(state.reverbDamped[line]));
                    state.reverb[line][state.reverbIndex[line]] =
                        sample * 0.25f + nonlinearFeedback * 0.72f;
                    state.reverbIndex[line] = (state.reverbIndex[line] + 1) % delay;
                    wet += taps[line] * 0.25f;
                }
                sample = sample * (1.0f - config_.reverbWet) + wet * config_.reverbWet;
            }
            output[i] = detail::softLimit(sample);
        }
    }

private:
    struct ChannelState {
        detail::BiquadState highpass{};
        std::array<detail::BiquadState, whale_dsp::kEqBands> eq{};
        bool gateOpen = false;
        float gateEnvelope = 0.0f;
        float gateGain = 1.0f;
        float compressorEnvelope = 0.0f;
        float compressorGain = 1.0f;
        detail::BiquadState deesser{};
        detail::BiquadState deesserApply{};
        float deesserEnvelope = 0.0f;
        float deesserGain = 1.0f;
        std::array<std::array<float, whale_dsp::kReverbCapacity>, whale_dsp::kReverbLines> reverb{};
        std::array<std::size_t, whale_dsp::kReverbLines> reverbIndex{};
        std::array<float, whale_dsp::kReverbLines> reverbDamped{};
    };

    float sampleRate_;
    std::size_t channels_;
    RackConfig config_{};
    std::vector<ChannelState> state_;
    detail::BiquadCoefficients highpass_{};
    std::array<detail::BiquadCoefficients, whale_dsp::kEqBands> equalizers_{};
    detail::BiquadCoefficients deesserBand_{};
    detail::BiquadCoefficients deesserApplyBand_{};
    std::array<std::size_t, whale_dsp::kReverbLines> reverbDelays_{};
    float gateThreshold_ = 0.0f;
    float gateRelease_ = 0.0f;
    float gateEnvelopeRelease_ = 0.0f;
    float gateAttack_ = 0.0f;
    float compressorAttack_ = 0.0f;
    float compressorRelease_ = 0.0f;
    float deesserAttack_ = 0.0f;
    float deesserRelease_ = 0.0f;
};

// ---------------------------------------------------------------- 信号与配置

enum class Kind { kSpeech, kNoise, kSilence, kLoud, kTiny, kBroken };
constexpr Kind kKinds[] = {Kind::kSpeech, Kind::kNoise, Kind::kSilence, Kind::kLoud, Kind::kTiny, Kind::kBroken};

/** kSpeech：-70 dB 到 0 dB 之间来回走的「元音 + 齿音」，各级门限都会被反复跨过；kBroken 掺进 NaN 与无穷大。 */
Samples make(std::size_t count, Kind kind) {
    Samples v(count);
    const float phase = uniform() * 3.0f;
    for (std::size_t i = 0; i < count; ++i) {
        const float t = static_cast<float>(i);
        float x = 0.0f;
        switch (kind) {
            case Kind::kSpeech: {
                const float level = std::pow(10.0f, -1.75f + 1.75f * std::sin(t * 0.0021f + phase));
                x = level * (0.7f * std::sin(t * 0.021f) + 0.3f * uniform());
                break;
            }
            case Kind::kNoise: x = 0.3f * uniform(); break;
            case Kind::kSilence: x = 0.0f; break;
            case Kind::kLoud: x = 1.6f * uniform(); break;
            case Kind::kTiny: x = 1.0e-39f * uniform(); break;
            case Kind::kBroken:
                x = i % 97 == 13 ? std::numeric_limits<float>::quiet_NaN()
                    : i % 89 == 7 ? std::numeric_limits<float>::infinity() : 0.4f * uniform();
                break;
        }
        v[i] = x;
    }
    return v;
}

enum Module : unsigned { kHighpass = 1, kEq = 2, kGate = 4, kDeesser = 8, kCompressor = 16, kReverb = 32 };

RackConfig configOf(unsigned modules) {
    RackConfig c;
    c.highpassEnabled = (modules & kHighpass) != 0;
    c.eqEnabled = (modules & kEq) != 0;
    c.gateEnabled = (modules & kGate) != 0;
    c.deesserEnabled = (modules & kDeesser) != 0;
    c.compressorEnabled = (modules & kCompressor) != 0;
    c.reverbEnabled = (modules & kReverb) != 0;
    c.eqGainDb = {{3.0f, -2.0f, 0.0f, 2.5f, 4.0f}};
    c.gateThresholdDb = -38.0f;
    c.deesserThresholdDb = -34.0f;
    c.deesserFrequencyHz = 6500.0f;
    c.compressorMakeupDb = 3.0f;
    return c;
}

/** 数值相等；两边都是 NaN 也算相等。 */
bool same(float a, float b) { return a == b || (std::isnan(a) && std::isnan(b)); }

bool same(const Samples& a, const Samples& b) {
    return a.size() == b.size() &&
        std::equal(a.begin(), a.end(), b.begin(), [](float x, float y) { return same(x, y); });
}

// ---------------------------------------------------------------- 对照

/** 同一条流切成长短不一的块，中途换一次参数：原地、分开两块内存、改写前的实现，三者逐点相同。 */
void checkStream(unsigned modules, Kind kind, std::uint32_t channels) {
    const RackConfig first = configOf(modules);
    RackConfig second = configOf(modules ^ kEq);
    second.compressorRatio = 8.0f;
    second.gateReleaseMs = 20.0f;
    const auto separate = std::make_unique<RackEngine>(kRate, channels, std::size_t{960}, first);
    const auto inPlace = std::make_unique<RackEngine>(kRate, channels, std::size_t{960}, first);
    ReferenceRack reference(kRate, channels, first);
    std::size_t block = 0;
    for (const std::size_t frames : {std::size_t{1}, std::size_t{7}, std::size_t{480}, std::size_t{960}, std::size_t{960}, std::size_t{33}}) {
        if (block++ == 4) {
            separate->updateConfiguration(second);
            inPlace->updateConfiguration(second);
            reference.configure(second);
        }
        const Samples input = make(frames * channels, kind);
        Samples expected(input.size());
        Samples output(input.size(), 9.0f);
        Samples buffer = input;
        reference.process(input.data(), expected.data(), frames);
        require(separate->process(input.data(), output.data(), frames) == whale_dsp::kStatusOk, "block accepted");
        require(inPlace->process(buffer.data(), buffer.data(), frames) == whale_dsp::kStatusOk, "in-place block accepted");
        require(same(output, expected), "same sound as the per-sample rack");
        require(same(buffer, expected), "in-place sounds the same");
        for (const float v : output) require(std::isfinite(v) && std::fabs(v) <= 1.0f, "finite and limited");
    }
}

/** 电平紧贴门限上下（每步约百万分之一）：免算对数的捷径不得改变「过没过门限」的结论。 */
void checkThresholdEdges() {
    for (const float thresholdDb : {-60.0f, -34.0f, -24.0f, -3.1f, 0.0f}) {
        RackConfig config = configOf(kCompressor);
        config.compressorThresholdDb = thresholdDb;
        RackConfig sibilant = configOf(kDeesser);
        sibilant.deesserThresholdDb = thresholdDb;
        for (int step = -140; step <= 140; step += 4) {
            const float nudge = 1.0f + 1.0e-6f * static_cast<float>(step);
            for (const bool deesser : {false, true}) {
                const float edgeDb = deesser ? thresholdDb : thresholdDb - 3.0f;
                const float level = std::min(4.0f, detail::dbToLinear(edgeDb) * nudge);
                const auto rack = std::make_unique<RackEngine>(kRate, 1u, std::size_t{64}, deesser ? sibilant : config);
                ReferenceRack reference(kRate, 1, deesser ? sibilant : config);
                // 去齿音看的是高频带：奈奎斯特频率上高通增益为 1，正负交替就是它的稳态电平。
                Samples input(64, level);
                if (deesser)
                    for (std::size_t i = 1; i < input.size(); i += 2) input[i] = -level;
                Samples expected(input.size());
                reference.process(input.data(), expected.data(), input.size());
                rack->process(input.data(), input.data(), input.size());
                require(same(input, expected), "threshold decision unchanged");
            }
        }
    }
}

void checkRejections() {
    const auto rack = std::make_unique<RackEngine>(kRate, 1u, std::size_t{16}, configOf(kEq));
    Samples v(17, 0.5f);
    require(rack->process(nullptr, v.data(), 4) == whale_dsp::kStatusInvalidArgument, "null input rejected");
    require(rack->process(v.data(), nullptr, 4) == whale_dsp::kStatusInvalidArgument, "null output rejected");
    require(rack->process(v.data(), v.data(), 0) == whale_dsp::kStatusInvalidArgument, "empty block rejected");
    require(rack->process(v.data(), v.data(), 17) == whale_dsp::kStatusFrameLimit, "oversized block rejected");
    for (const float x : v) require(x == 0.5f, "rejected calls never write");
    RackConfig off = configOf(kEq | kReverb);
    off.enabled = false;
    const auto bypass = std::make_unique<RackEngine>(kRate, 1u, std::size_t{16}, off);
    const Samples input = make(16, Kind::kNoise);
    Samples output(16);
    bypass->process(input.data(), output.data(), 16);
    require(same(output, input), "disabled rack passes the input through");
    Samples buffer = input;
    bypass->process(buffer.data(), buffer.data(), 16);
    require(same(buffer, input), "disabled rack leaves the buffer alone");
    const Samples peaks = {0.25f, -0.75f, std::numeric_limits<float>::quiet_NaN(), 0.5f};
    require(detail::peakMagnitude(peaks.data(), peaks.size()) == 0.75f, "peak ignores NaN and keeps the sign out");
    require(detail::peakMagnitude(peaks.data(), 0) == 0.0f, "empty peak");
}

// ---------------------------------------------------------------- T-236：配置里多出来的那一节

RackConfig parsed(const char* json) {
    RackConfig config;
    require(detail::parseConfig(json, std::strlen(json), &config), "the settings parse");
    return config;
}

void checkProSettings() {
    const RackConfig old = parsed(R"({"master_enabled":true,"eq":{"enabled":true,"bands":[{"freq_hz":100,"gain_db":2,"q":1}]}})");
    require(old.proCount == 0 && !old.airEnabled && old.compressorKneeDb == 6.0f, "older settings keep the old rack");

    const RackConfig full = parsed(R"({"master_enabled":true,"eq":{"enabled":true,"bands":[{"freq_hz":100,"gain_db":2,"q":1}]},
        "compressor":{"enabled":true,"threshold_db":-20},
        "pro":{"bands":[{"freq_hz":90,"gain_db":-3.5,"q":0.7,"type":"lowshelf"},{"freq_hz":2500,"gain_db":4,"q":2.5,"type":"peak"},
                        {"freq_hz":9000,"gain_db":11,"q":0.5,"type":"highshelf"},{"freq_hz":500,"gain_db":1,"q":1}],
               "exciter":{"enabled":true,"freq_hz":5500,"drive":40,"mix":25},"knee_db":9.5}})");
    require(full.proCount == 4 && full.eqFrequencyHz[0] == 100.0f && full.eqFrequencyHz[1] == 400.0f, "the two equalizers do not mix");
    require(full.proBands[0].shape == whale_dsp::BandShape::kLowShelf && full.proBands[0].frequencyHz == 90.0f &&
            full.proBands[0].gainDb == -3.5f && full.proBands[0].q == 0.7f, "first band");
    require(full.proBands[1].shape == whale_dsp::BandShape::kPeak && full.proBands[2].shape == whale_dsp::BandShape::kHighShelf &&
            full.proBands[3].shape == whale_dsp::BandShape::kPeak, "a band without a type is a peak");
    require(full.airEnabled && full.airFrequencyHz == 5500.0f && std::fabs(full.airDrive - 0.4f) < 1.0e-6f &&
            std::fabs(full.airMix - 0.25f) < 1.0e-6f && full.compressorKneeDb == 9.5f && full.compressorThresholdDb == -20.0f, "exciter and knee");

    std::string crowded = R"({"pro":{"bands":[)";
    for (int i = 0; i < 14; ++i) crowded += std::string(i == 0 ? "" : ",") + R"({"freq_hz":1000,"gain_db":1,"q":1})";
    require(parsed((crowded + "]}}").c_str()).proCount == whale_dsp::kMaxProBands, "ten bands at most");
    for (const char* const broken : {R"({"pro":{"bands":[{"freq_hz":)", R"({"pro":{"bands":[{"type":"lowsh)", R"({"pro":{"exciter":{"mix":)", R"({"pro":)"})
        parsed(broken);

    // 五段、十段、有没有空气感来回换：一直有声音，也一直收得住；离谱的数收回范围里。
    RackConfig wild = full;
    wild.proBands[0] = {std::numeric_limits<float>::quiet_NaN(), 900.0f, 0.0f, whale_dsp::BandShape::kPeak};
    wild.proCount = 99;
    wild.airDrive = wild.airMix = 50.0f;
    wild.compressorKneeDb = -3.0f;
    for (const std::uint32_t channels : {1u, 2u}) {
        const auto rack = std::make_unique<RackEngine>(kRate, channels, std::size_t{960}, full);
        for (int turn = 0; turn < 40; ++turn) {
            rack->updateConfiguration(turn % 4 == 0 ? configOf(63) : turn % 4 == 1 ? full : turn % 4 == 2 ? wild : configOf(kHighpass));
            Samples audio = make(960 * channels, turn % 2 == 0 ? Kind::kSpeech : Kind::kBroken);
            require(rack->process(audio.data(), audio.data(), 960) == whale_dsp::kStatusOk, "block accepted");
            for (const float v : audio) require(std::isfinite(v) && std::fabs(v) <= 1.0f, "finite and limited");
        }
    }

    // 空气感关了再开，从安静里开始：上一次留在滤波器里的那一点不会冒出来。
    RackConfig air;
    air.airEnabled = true;
    const auto rack = std::make_unique<RackEngine>(kRate, 1u, std::size_t{960}, air);
    Samples noise = make(960, Kind::kNoise);
    const Samples before = noise;
    rack->process(noise.data(), noise.data(), 960);
    require(!same(noise, before), "the exciter does something");
    rack->updateConfiguration(RackConfig{});
    rack->updateConfiguration(air);
    Samples silence(960, 0.0f);
    rack->process(silence.data(), silence.data(), 960);
    require(same(silence, Samples(960, 0.0f)), "nothing is left from before");
}

// ---------------------------------------------------------------- 耗时

template <typename Rack>
double medianMicros(Rack& rack, const std::vector<Samples>& blocks) {
    std::vector<double> micros;
    Samples output(blocks[0].size());
    for (int round = 0; round < 40; ++round) {
        const Samples& input = blocks[static_cast<std::size_t>(round) % blocks.size()];
        const auto start = std::chrono::steady_clock::now();
        rack.process(input.data(), output.data(), input.size());
        micros.push_back(std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - start).count());
    }
    std::sort(micros.begin() + 10, micros.end());
    return micros[25];
}

int bench() {
    struct Scenario { const char* name; unsigned modules; std::size_t frames; };
    const Scenario scenarios[] = {
        {"capture 960 (highpass+gate)", kHighpass | kGate, 960},
        {"output 14400 (highpass+eq)", kHighpass | kEq, 14400},
        {"output 14400 (highpass+eq+deesser+compressor)", kHighpass | kEq | kDeesser | kCompressor, 14400},
        {"output 14400 (all+reverb)", kHighpass | kEq | kDeesser | kCompressor | kReverb, 14400},
    };
    for (const Scenario& s : scenarios) {
        std::vector<Samples> blocks;
        for (int i = 0; i < 6; ++i) blocks.push_back(make(s.frames, Kind::kSpeech));
        ReferenceRack before(kRate, 1, configOf(s.modules));
        const auto after = std::make_unique<RackEngine>(kRate, 1u, s.frames, configOf(s.modules));
        const double old = medianMicros(before, blocks);
        const double now = medianMicros(*after, blocks);
        std::printf("bench %s: per-sample %.1f us -> staged %.1f us\n", s.name, old, now);
    }
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc > 1 && std::strcmp(argv[1], "bench") == 0) return bench();
    for (unsigned modules = 0; modules < 64; ++modules)
        for (const Kind kind : kKinds) checkStream(modules, kind, 1);
    for (const unsigned modules : {0u, 1u, 6u, 24u, 63u})
        for (const Kind kind : kKinds) checkStream(modules, kind, 2);
    checkThresholdEdges();
    checkRejections();
    checkProSettings();
    std::printf("rack selftest OK: %d checks\n", checks);
    return 0;
}
