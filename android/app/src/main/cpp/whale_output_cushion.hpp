/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * T-141 #15：Oboe 输出端的环形缓冲与自适应抖动缓冲。
 *
 * 写的一方（rvc-playback）每 20 ms 送一块，早晚不一；取的一方（系统的音频回调）按声卡的钟走，一刻不等。
 * 以前两边直接对接：写晚了一点就断一下，断口还是硬切的；攒下的延迟也再下不来。
 *
 * 这里量的是「每一块写得有多晚」：回调自己数着播放钟，看见写指针动了，就知道这一块比最早的那种情况晚了多少。
 * 播放位置跟在「最近一分钟里最晚的那一次」后面，再留一点余量。于是：
 *   - 平稳时只压十几毫秒，不用等断过一次才学会；
 *   - 真断了也是淡出、淡入，没有硬切口；
 *   - 抖动过去以后，趁没人说话把多出来的延迟悄悄删掉；声卡和系统的钟快慢不一也靠这一步对齐。
 *
 * 回调里没有锁、没有分配、没有系统调用；只有原子读写和定长循环。纯 C++，不依赖 Oboe，主机上能直接测。
 */
#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace whale::output {

constexpr uint32_t kRingCapacityFrames = 8192;
constexpr uint32_t kMaxChannels = 2;
static_assert((kRingCapacityFrames & (kRingCapacityFrames - 1)) == 0,
              "The audio ring capacity must remain a power of two.");
static_assert(std::atomic<uint64_t>::is_always_lock_free,
              "Audio callback ring indices must be lock-free.");

/** Fixed-storage single-producer/single-consumer ring measured in PCM frames. */
class SpscPcmRing final {
public:
    explicit SpscPcmRing(uint32_t channels) noexcept : channels_(channels) {}

    size_t write(const float* source, size_t frames) noexcept {
        const uint64_t write = writeIndex_.load(std::memory_order_relaxed);
        const uint64_t read = readIndex_.load(std::memory_order_acquire);
        const uint64_t used = write - read;
        const size_t available = used >= kRingCapacityFrames
                                     ? 0
                                     : static_cast<size_t>(kRingCapacityFrames - used);
        const size_t accepted = std::min(frames, available);
        copyIntoRing(write, source, accepted);
        if (accepted != 0) {
            writeIndex_.store(write + accepted, std::memory_order_release);
        }
        return accepted;
    }

    size_t read(float* destination, size_t requestedFrames) noexcept {
        const uint64_t read = readIndex_.load(std::memory_order_relaxed);
        const uint64_t write = writeIndex_.load(std::memory_order_acquire);
        const uint64_t available = write - read;
        const size_t frames = std::min(
            requestedFrames,
            static_cast<size_t>(std::min<uint64_t>(available, kRingCapacityFrames)));
        copyFromRing(read, destination, frames);
        if (frames != 0) {
            readIndex_.store(read + frames, std::memory_order_release);
        }
        return frames;
    }

    /** 取的一方用：写到哪儿了。 */
    int64_t writtenTo() const noexcept {
        return static_cast<int64_t>(writeIndex_.load(std::memory_order_acquire));
    }

    /** 取的一方用：上次取到哪儿了。 */
    int64_t readTo() const noexcept {
        return static_cast<int64_t>(readIndex_.load(std::memory_order_relaxed));
    }

    /** 取的一方用：看一段但不取走。调用方保证 [start, start+frames) 已经写好、还没有交还。 */
    void peek(int64_t start, float* destination, size_t frames) const noexcept {
        copyFromRing(static_cast<uint64_t>(start), destination, frames);
    }

    /** 取的一方用：到 [position] 为止的都不要了，交还给写的一方。 */
    void releaseTo(int64_t position) noexcept {
        readIndex_.store(static_cast<uint64_t>(position), std::memory_order_release);
    }

    void reset() noexcept {
        // Called only while both streams are stopped and their callbacks have ended.
        readIndex_.store(0, std::memory_order_relaxed);
        writeIndex_.store(0, std::memory_order_relaxed);
    }

private:
    void copyIntoRing(uint64_t startFrame, const float* source, size_t frames) noexcept {
        const size_t first = std::min<size_t>(frames,
            kRingCapacityFrames - static_cast<size_t>(startFrame & (kRingCapacityFrames - 1)));
        const size_t firstSamples = first * channels_;
        const size_t remainingSamples = (frames - first) * channels_;
        const size_t startSample = static_cast<size_t>(startFrame & (kRingCapacityFrames - 1)) * channels_;
        if (firstSamples != 0) {
            std::memcpy(data_.data() + startSample, source, firstSamples * sizeof(float));
        }
        if (remainingSamples != 0) {
            std::memcpy(data_.data(), source + firstSamples, remainingSamples * sizeof(float));
        }
    }

    void copyFromRing(uint64_t startFrame, float* destination, size_t frames) const noexcept {
        const size_t first = std::min<size_t>(frames,
            kRingCapacityFrames - static_cast<size_t>(startFrame & (kRingCapacityFrames - 1)));
        const size_t firstSamples = first * channels_;
        const size_t remainingSamples = (frames - first) * channels_;
        const size_t startSample = static_cast<size_t>(startFrame & (kRingCapacityFrames - 1)) * channels_;
        if (firstSamples != 0) {
            std::memcpy(destination, data_.data() + startSample, firstSamples * sizeof(float));
        }
        if (remainingSamples != 0) {
            std::memcpy(destination + firstSamples, data_.data(), remainingSamples * sizeof(float));
        }
    }

    const uint32_t channels_;
    alignas(64) std::atomic<uint64_t> writeIndex_{0};
    alignas(64) std::atomic<uint64_t> readIndex_{0};
    std::array<float, static_cast<size_t>(kRingCapacityFrames) * kMaxChannels> data_{};
};

/** 自适应抖动缓冲：音频回调是它唯一的使用者；别的线程只能 [restart] 和读 [stats]。 */
class OutputCushion final {
public:
    struct Stats {
        int32_t waterFrames = 0;   // 上一次回调之后还剩多少没播
        int32_t jitterFrames = 0;  // 最近一分钟里，写得最晚与最早差多少
        int32_t dryRuns = 0;       // 断过几次（每次都是淡出、淡入）
        int32_t cutFrames = 0;     // 趁安静删掉的延迟，累计
        int32_t addedFrames = 0;   // 趁安静补上的余量，累计
    };

    OutputCushion(int32_t sampleRate, uint32_t channels) noexcept
        : channels_(channels),
          piece_(std::max(1, sampleRate / 200)),
          margin_(sampleRate * 3 / 1000),
          fade_(std::max(1, sampleRate / 400)),
          slack_(sampleRate / 500),
          most_(std::min<int64_t>(sampleRate * 80 / 1000, kRingCapacityFrames / 2)),
          room_(sampleRate / 25),
          lost_(sampleRate * 80 / 1000),
          hushEnough_(sampleRate / 100),
          bucketFrames_(static_cast<int64_t>(sampleRate) * 10),
          rise_(1.0F / static_cast<float>(std::max(1, sampleRate / 200))) {
        forget();
    }

    /** 换了一条输出流：旧的播放钟作废，攒下的旧声音不要，重新量、重新淡入。任何线程都能调。 */
    void restart() noexcept { restart_.store(true, std::memory_order_release); }

    /** 音频回调：把 [frames] 帧写进 [out]（会先清零）。 */
    void render(SpscPcmRing& ring, float* out, size_t frames, bool muted) noexcept {
        std::memset(out, 0, frames * channels_ * sizeof(float));
        const int64_t written = ring.writtenTo();
        read_ = ring.readTo();
        if (restart_.exchange(false, std::memory_order_acq_rel)) beginAgain();
        if (rebase_) {
            // 攒下的一整批量不出早晚：只记住位置，从下一次写入开始量。
            rebase_ = false;
            again_ = true;
            seen_ = read_ = written;
            lastWrite_ = clock_;
        }
        notice(written);
        if (muted) {
            const int64_t tail = std::min<int64_t>({static_cast<int64_t>(frames), written - read_, piece_});
            if (gain_ > 0.0F && tail > 0) play(ring, out, tail, -gain_ / static_cast<float>(tail));
            clock_ += static_cast<int64_t>(frames);
            read_ = written;
            beginAgain();
        } else {
            for (size_t at = 0; at < frames;) {
                const size_t part = std::min(frames - at, static_cast<size_t>(piece_));
                renderPiece(ring, out + at * channels_, static_cast<int64_t>(part));
                at += part;
            }
        }
        ring.releaseTo(read_);
        water_.store(static_cast<int32_t>(written - read_), std::memory_order_relaxed);
        jitter_.store(static_cast<int32_t>(span()), std::memory_order_relaxed);
    }

    Stats stats() const noexcept {
        Stats s;
        s.waterFrames = water_.load(std::memory_order_relaxed);
        s.jitterFrames = jitter_.load(std::memory_order_relaxed);
        s.dryRuns = dryRuns_.load(std::memory_order_relaxed);
        s.cutFrames = cut_.load(std::memory_order_relaxed);
        s.addedFrames = added_.load(std::memory_order_relaxed);
        return s;
    }

private:
    static constexpr size_t kBuckets = 6;
    static constexpr int64_t kNone = INT64_MIN;
    static constexpr float kQuiet = 0.00316F;  // −50 dB：低于它删一截、补一截都听不出来

    void beginAgain() noexcept {
        waiting_ = true;
        fresh_ = false;
        rebase_ = true;
        gain_ = 0.0F;
        hush_ = 0;
        ease_ = 0;
    }

    void forget() noexcept {
        late_.fill(kNone);
        early_.fill(INT64_MAX);
    }

    int64_t latest() const noexcept { return *std::max_element(late_.begin(), late_.end()); }
    int64_t earliest() const noexcept { return *std::min_element(early_.begin(), early_.end()); }
    int64_t span() const noexcept {
        const int64_t late = latest();
        return late == kNone ? 0 : late - earliest();
    }

    /** 写指针动了：这一块比播放钟晚了多少。只在回调里看，所以最多有一次回调的误差，已经算进余量。 */
    void notice(int64_t written) noexcept {
        if (written == seen_) return;
        const int64_t late = clock_ - seen_;
        if (again_ || clock_ - lastWrite_ > lost_) {
            // 停过一阵再写（静音、换流、长时间卡住）：那不是抖动。旧位置作废，抖动的幅度留着。
            const int64_t kept = std::min(span(), most_);
            forget();
            late_[bucket_] = late + kept;
            early_[bucket_] = late;
            again_ = false;
        } else {
            late_[bucket_] = std::max(late_[bucket_], late);
            early_[bucket_] = std::min(early_[bucket_], late);
        }
        seen_ = written;
        lastWrite_ = clock_;
        fresh_ = true;
    }

    /** 播放位置应当落后播放钟多少：最晚的那次，加四分之一的抖动当余量，再加这一小段、淡出要用的和 3 ms。 */
    int64_t wanted(int64_t frames) const noexcept {
        const int64_t jitter = span();
        return earliest() + std::min(jitter + std::min(jitter / 4, room_), most_) + frames + fade_ + margin_;
    }

    void renderPiece(const SpscPcmRing& ring, float* out, int64_t frames) noexcept {
        clock_ += frames;
        age_ += frames;
        if (age_ >= bucketFrames_) {
            age_ = 0;
            bucket_ = (bucket_ + 1) % kBuckets;
            late_[bucket_] = kNone;
            early_[bucket_] = INT64_MAX;
            ease_ = std::min(ease_ + piece_, 2 * piece_);
        }
        if (latest() == kNone) return;
        const int64_t want = wanted(frames);
        int64_t have = seen_ - read_;
        if (waiting_) {
            const int64_t lag = clock_ - read_;
            if (!fresh_ || lag < want || have < frames + fade_) return;
            const int64_t extra = std::min(std::max<int64_t>(0, lag - want), have - frames - fade_);
            read_ += extra;
            have -= extra;
            waiting_ = false;
            hush_ = 0;
            ease_ = 0;
        } else if (have < frames + fade_) {
            // 眼看就要断：把手里剩的用来淡出，等写的一方回来。
            const int64_t tail = std::min(frames, have);
            if (tail > 0) play(ring, out, tail, -gain_ / static_cast<float>(tail));
            gain_ = 0.0F;
            waiting_ = true;
            fresh_ = false;
            tally(dryRuns_, 1);
            return;
        }
        ring.peek(read_, out, static_cast<size_t>(frames));
        hush_ = peak(out, frames) < kQuiet ? hush_ + frames : 0;
        if (hush_ >= hushEnough_) {
            const int64_t over = clock_ - read_ - want;
            if (over > slack_ && ease_ >= frames && have >= 2 * frames + fade_) {
                read_ += frames;
                ease_ -= frames;
                tally(cut_, frames);
            } else if (over < -slack_) {
                std::memset(out, 0, static_cast<size_t>(frames) * channels_ * sizeof(float));
                tally(added_, frames);
                return;
            }
        }
        play(ring, out, frames, rise_);
    }

    /** 播 [frames] 帧，音量每帧走 [slope]，停在 0 或 1。 */
    void play(const SpscPcmRing& ring, float* out, int64_t frames, float slope) noexcept {
        ring.peek(read_, out, static_cast<size_t>(frames));
        read_ += frames;
        if (slope > 0.0F && gain_ >= 1.0F) return;
        const float from = gain_;
        for (int64_t i = 0; i < frames; ++i) {
            const float gain = std::clamp(from + slope * static_cast<float>(i + 1), 0.0F, 1.0F);
            for (size_t c = 0; c < channels_; ++c) out[static_cast<size_t>(i) * channels_ + c] *= gain;
            gain_ = gain;
        }
    }

    float peak(const float* samples, int64_t frames) const noexcept {
        float most = 0.0F;
        const size_t total = static_cast<size_t>(frames) * channels_;
        for (size_t i = 0; i < total; ++i) most = std::max(most, std::fabs(samples[i]));
        return most;
    }

    /** 只有回调会写；别的线程只读。 */
    static void tally(std::atomic<int32_t>& counter, int64_t more) noexcept {
        counter.store(static_cast<int32_t>(
            std::min<int64_t>(INT32_MAX, counter.load(std::memory_order_relaxed) + more)), std::memory_order_relaxed);
    }

    const size_t channels_;
    const int64_t piece_;        // 5 ms：一次最多处理这么多，也是一次删 / 补的量
    const int64_t margin_;       // 3 ms
    const int64_t fade_;         // 2.5 ms：永远留在手里，断的时候用来淡出
    const int64_t slack_;        // 2 ms 以内的偏差不管
    const int64_t most_;         // 抖动最多照顾到 80 ms，再大就宁可断一下
    const int64_t room_;         // 余量最多 40 ms
    const int64_t lost_;         // 80 ms 没有写就算停过
    const int64_t hushEnough_;   // 连着安静 10 ms 才动手
    const int64_t bucketFrames_; // 10 秒一格，共一分钟
    const float rise_;

    std::atomic<bool> restart_{false};
    std::atomic<int32_t> water_{0};
    std::atomic<int32_t> jitter_{0};
    std::atomic<int32_t> dryRuns_{0};
    std::atomic<int32_t> cut_{0};
    std::atomic<int32_t> added_{0};

    // 以下只有回调线程碰。
    std::array<int64_t, kBuckets> late_{};
    std::array<int64_t, kBuckets> early_{};
    size_t bucket_ = 0;
    int64_t age_ = 0;
    int64_t clock_ = 0;      // 播放钟：回调一共要过多少帧
    int64_t seen_ = 0;       // 上次看到的写指针
    int64_t lastWrite_ = 0;  // 上次看到写指针动时的播放钟
    int64_t read_ = 0;
    int64_t hush_ = 0;
    int64_t ease_ = 0;       // 还能删多少：每 10 秒给 5 ms，免得忽长忽短
    float gain_ = 0.0F;
    bool waiting_ = true;
    bool fresh_ = false;
    bool rebase_ = false;
    bool again_ = true;
};

}  // namespace whale::output
