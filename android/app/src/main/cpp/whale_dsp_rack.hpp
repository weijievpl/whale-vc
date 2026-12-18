#pragma once

// Self-contained real-time DSP engine for WhaleVC. Configuration is parsed once
// at creation; process() uses fixed state and performs no heap allocation.

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>

namespace whale_dsp {

inline constexpr int kVersion = 0x00010200; // Preserve the former 1.2.0 ABI version value.
inline constexpr int kStatusOk = 0;
inline constexpr int kStatusInvalidArgument = 1;
inline constexpr int kStatusCreateFailed = 2;
inline constexpr int kStatusFrameLimit = 3;
inline constexpr std::size_t kMaxEqBands = 5;
inline constexpr std::size_t kReverbLines = 16;
inline constexpr std::size_t kReverbCapacity = 8192;

// Stable configuration data passed into the engine. Defaults are transparent.
struct RackConfig {
    bool enabled = true;
    bool gateEnabled = false;
    float gateThresholdDb = -50.0f;
    float gateReleaseMs = 120.0f;

    bool eqEnabled = false;
    std::array<float, kMaxEqBands> eqFrequencyHz{{120.0f, 400.0f, 1000.0f, 3000.0f, 8000.0f}};
    std::array<float, kMaxEqBands> eqGainDb{{0.0f, 0.0f, 0.0f, 0.0f, 0.0f}};
    std::array<float, kMaxEqBands> eqQ{{0.9f, 0.9f, 0.9f, 0.9f, 0.9f}};

    bool highpassEnabled = false;
    float highpassHz = 80.0f;

    bool compressorEnabled = false;
    float compressorThresholdDb = -24.0f;
    float compressorRatio = 3.0f;
    float compressorMakeupDb = 0.0f;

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

inline float softLimit(float sample) {
    // -1 dBFS knee with a smooth tanh asymptote at full scale.
    constexpr float threshold = 0.8912509381f;
    const float magnitude = std::fabs(sample);
    if (magnitude <= threshold) return sample;
    const float limited = threshold + (1.0f - threshold) *
        std::tanh((magnitude - threshold) / (1.0f - threshold));
    return std::copysign(std::min(1.0f, limited), sample);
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
            while (p < bands.end - 1 && index < kMaxEqBands) {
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
    config->deesserThresholdDb = clampFinite(config->deesserThresholdDb, -60.0f, 0.0f, -30.0f);
    config->deesserFrequencyHz = clampFinite(config->deesserFrequencyHz, 2000.0f, 12000.0f, 5500.0f);
    config->deesserMaxCutDb = clampFinite(config->deesserMaxCutDb, 0.0f, 24.0f, 10.0f);
    config->gateThresholdDb = clampFinite(config->gateThresholdDb, -90.0f, 0.0f, -50.0f);
    config->gateReleaseMs = clampFinite(config->gateReleaseMs, 5.0f, 2000.0f, 120.0f);
    config->highpassHz = clampFinite(config->highpassHz, 10.0f, 80000.0f, 80.0f);
    config->compressorThresholdDb = clampFinite(config->compressorThresholdDb, -60.0f, 0.0f, -24.0f);
    config->compressorRatio = clampFinite(config->compressorRatio, 1.0f, 20.0f, 3.0f);
    config->compressorMakeupDb = clampFinite(config->compressorMakeupDb, -24.0f, 24.0f, 0.0f);
    config->reverbWet = clampFinite(config->reverbWet, 0.0f, 0.5f, 0.12f);
    for (std::size_t i = 0; i < kMaxEqBands; ++i) {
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
          highpass_(detail::makeHighpass(config.highpassHz, sampleRate_)),
          gateThreshold_(detail::dbToLinear(config.gateThresholdDb)),
          gateRelease_(detail::smoothingCoefficient(config.gateReleaseMs, sampleRate_)),
          gateEnvelopeRelease_(detail::smoothingCoefficient(40.0f, sampleRate_)),
          gateAttack_(detail::smoothingCoefficient(5.0f, sampleRate_)),
          compressorAttack_(detail::smoothingCoefficient(5.0f, sampleRate_)),
          compressorRelease_(detail::smoothingCoefficient(100.0f, sampleRate_)),
          deesserAttack_(detail::smoothingCoefficient(1.0f, sampleRate_)),
          deesserRelease_(detail::smoothingCoefficient(60.0f, sampleRate_)),
          reverbDelays_(makeReverbDelays(sampleRate)),
          inputScratch_(new float[maxFrames * channels]),
          outputScratch_(new float[maxFrames * channels]) {
        refreshCoefficients();
        config_.reverbWet = detail::clampFinite(config_.reverbWet, 0.0f, 0.5f, 0.12f);
    }

    // Called by the capture-thread owner between blocks. It preserves filter, gate,
    // compressor and reverb histories while replacing only sanitized coefficients.
    void updateConfiguration(const RackConfig& config) {
        config_ = config;
        config_.gateThresholdDb = detail::clampFinite(config_.gateThresholdDb, -90.0f, 0.0f, -50.0f);
        config_.gateReleaseMs = detail::clampFinite(config_.gateReleaseMs, 5.0f, 2000.0f, 120.0f);
        config_.highpassHz = detail::clampFinite(config_.highpassHz, 10.0f, 80000.0f, 80.0f);
        config_.compressorThresholdDb = detail::clampFinite(config_.compressorThresholdDb, -60.0f, 0.0f, -24.0f);
        config_.compressorRatio = detail::clampFinite(config_.compressorRatio, 1.0f, 20.0f, 3.0f);
        config_.compressorMakeupDb = detail::clampFinite(config_.compressorMakeupDb, -24.0f, 24.0f, 0.0f);
        config_.reverbWet = detail::clampFinite(config_.reverbWet, 0.0f, 0.5f, 0.12f);
        config_.deesserThresholdDb = detail::clampFinite(config_.deesserThresholdDb, -60.0f, 0.0f, -30.0f);
        config_.deesserFrequencyHz = detail::clampFinite(config_.deesserFrequencyHz, 2000.0f, 12000.0f, 5500.0f);
        config_.deesserMaxCutDb = detail::clampFinite(config_.deesserMaxCutDb, 0.0f, 24.0f, 10.0f);
        refreshCoefficients();
    }

    int process(const float* input, float* output, std::size_t frames) {
        if (input == nullptr || output == nullptr || frames == 0) return kStatusInvalidArgument;
        if (frames > maxFrames_) return kStatusFrameLimit;
        const std::size_t samples = frames * channels_;
        if (!config_.enabled) {
            std::copy(input, input + samples, output);
            return kStatusOk;
        }
        for (std::size_t i = 0; i < samples; ++i) {
            const std::size_t channel = i % channels_;
            ChannelState& state = state_[channel];
            float sample = std::isfinite(input[i]) ? input[i] : 0.0f;
            if (config_.highpassEnabled)
                sample = detail::runBiquad(sample, highpass_, state.highpass);
            if (config_.eqEnabled) {
                for (std::size_t band = 0; band < kMaxEqBands; ++band)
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
                std::array<float, kReverbLines> taps{};
                for (std::size_t line = 0; line < kReverbLines; ++line)
                    taps[line] = state.reverb[line][state.reverbIndex[line]];
                // Independent 16-line feedback-delay network, using a normalized
                // Walsh-Hadamard diffuser rather than copied Airwindows source.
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
                float wet = 0.0f;
                for (std::size_t line = 0; line < kReverbLines; ++line) {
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
        return kStatusOk;
    }

    uint32_t channels() const { return channels_; }
    std::size_t maxFrames() const { return maxFrames_; }
    float* inputScratch() { return inputScratch_.get(); }
    float* outputScratch() { return outputScratch_.get(); }

private:
    void refreshCoefficients() {
        highpass_ = detail::makeHighpass(config_.highpassHz, sampleRate_);
        gateThreshold_ = detail::dbToLinear(config_.gateThresholdDb);
        gateRelease_ = detail::smoothingCoefficient(config_.gateReleaseMs, sampleRate_);
        for (std::size_t i = 0; i < kMaxEqBands; ++i) {
            equalizers_[i] = detail::makePeaking(config_.eqFrequencyHz[i], config_.eqGainDb[i],
                                                  config_.eqQ[i], sampleRate_);
        }
        deesserBand_ = detail::makeHighpass(config_.deesserFrequencyHz, sampleRate_);
        deesserApplyBand_ = detail::makeFirstOrderHighpass(config_.deesserFrequencyHz, sampleRate_);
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

    struct ChannelState {
        detail::BiquadState highpass{};
        std::array<detail::BiquadState, kMaxEqBands> eq{};
        bool gateOpen = false;
        float gateEnvelope = 0.0f;
        float gateGain = 1.0f;
        float compressorEnvelope = 0.0f;
        float compressorGain = 1.0f;
        detail::BiquadState deesser{};
        detail::BiquadState deesserApply{};
        float deesserEnvelope = 0.0f;
        float deesserGain = 1.0f;
        std::array<std::array<float, kReverbCapacity>, kReverbLines> reverb{};
        std::array<std::size_t, kReverbLines> reverbIndex{};
        std::array<float, kReverbLines> reverbDamped{};
    };

    float sampleRate_;
    uint32_t channels_;
    std::size_t maxFrames_;
    RackConfig config_;
    detail::BiquadCoefficients highpass_;
    std::array<detail::BiquadCoefficients, kMaxEqBands> equalizers_{};
    std::array<ChannelState, 2> state_{};
    float gateThreshold_;
    float gateRelease_;
    float gateEnvelopeRelease_;
    float gateAttack_;
    float compressorAttack_;
    float compressorRelease_;
    float deesserAttack_;
    float deesserRelease_;
    detail::BiquadCoefficients deesserBand_{};
    detail::BiquadCoefficients deesserApplyBand_{};
    std::array<std::size_t, kReverbLines> reverbDelays_;
    std::unique_ptr<float[]> inputScratch_;
    std::unique_ptr<float[]> outputScratch_;
};

} // namespace whale_dsp
