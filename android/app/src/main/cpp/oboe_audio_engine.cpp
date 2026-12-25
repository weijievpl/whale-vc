#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <utility>

#include "whale_output_cushion.hpp"

#if defined(__has_include)
#  if __has_include(<oboe/Oboe.h>)
#    include <oboe/Oboe.h>
#    define WHALEVC_HAS_OBOE 1
#  endif
#endif
#ifndef WHALEVC_HAS_OBOE
#  define WHALEVC_HAS_OBOE 0
#endif

namespace {
#if WHALEVC_HAS_OBOE
using whale::output::kMaxChannels;
using whale::output::OutputCushion;
using whale::output::SpscPcmRing;

constexpr size_t kJniCopyChunkFrames = 1024;

/** 交给 Kotlin 的输出实况，顺序与 OboeOutputStats.kt 一致。 */
enum StatField : size_t {
    kStatMode = 0,     // 0 没有输出流，1 共享，2 独占
    kStatMmap,         // 1 = 直通声卡缓冲（MMAP），0 = 不是
    kStatBurst,        // 声卡一次取多少帧
    kStatDevice,       // 声卡那头的缓冲，帧
    kStatXruns,        // 声卡报告的断流次数（这条流开始以来）
    kStatWater,        // 我们这头还剩多少没播，帧
    kStatJitter,       // 写入早晚差多少，帧
    kStatDryRuns,      // 断过几次（淡出、淡入）
    kStatCut,          // 趁安静删掉的延迟，帧
    kStatAdded,        // 趁安静补上的余量，帧
    kStatReopens,      // 独占被收走、改成共享接着放的次数
    kStatCount
};

/**
 * 线程分工：
 *   - 音频回调：只碰环形缓冲、抖动缓冲和原子量，不拿锁、不分配；
 *   - 播放线程：[writeOutput] 只写环形缓冲；[readStats] 拿不到锁就跳过，不等；
 *   - 控制线程和 Oboe 的错误线程：开流、关流、换流，互相用 [control_] 排队。
 * 流通过 shared_ptr 拿着引擎：错误线程还没跑完时引擎不会先没了。
 */
class OboeAudioEngine final : public oboe::AudioStreamDataCallback,
                              public oboe::AudioStreamErrorCallback,
                              public std::enable_shared_from_this<OboeAudioEngine> {
public:
    OboeAudioEngine(int32_t sampleRate, int32_t channels, bool inputEnabled) noexcept
        : sampleRate_(sampleRate), channels_(channels), inputEnabled_(inputEnabled),
          inputRing_(static_cast<uint32_t>(channels)),
          outputRing_(static_cast<uint32_t>(channels)),
          cushion_(sampleRate, static_cast<uint32_t>(channels)) {}

    ~OboeAudioEngine() override {
        running_.store(false, std::memory_order_release);
        closeStreams();
    }

    /** [exclusive]：先试独占声卡；系统不给就用共享，系统中途收走也换成共享接着放。 */
    bool start(bool exclusive) {
        if (isRunning()) return true;
        const std::lock_guard<std::mutex> lock(control_);
        running_.store(false, std::memory_order_release);
        closeStreams();
        inputRing_.reset();
        outputRing_.reset();
        cushion_.restart();
        reopens_.store(0, std::memory_order_relaxed);
        replacing_.store(false, std::memory_order_release);
        failed_.store(false, std::memory_order_release);

        if (inputEnabled_ && !openStream(oboe::Direction::Input, oboe::SharingMode::Shared, inputStream_)) {
            closeStreams();
            return false;
        }
        running_.store(true, std::memory_order_release);
        const bool opened = (exclusive && startOutput(oboe::SharingMode::Exclusive)) ||
                            startOutput(oboe::SharingMode::Shared);
        if (!opened ||
            (inputStream_ && inputStream_->requestStart() != oboe::Result::OK) ||
            failed_.load(std::memory_order_acquire)) {
            running_.store(false, std::memory_order_release);
            closeStreams();
            return false;
        }
        return true;
    }

    bool stop() {
        const bool hadError = failed_.load(std::memory_order_acquire);
        running_.store(false, std::memory_order_release);
        const std::lock_guard<std::mutex> lock(control_);
        closeStreams();
        replacing_.store(false, std::memory_order_release);
        return !hadError;
    }

    bool isRunning() const noexcept {
        return running_.load(std::memory_order_acquire) &&
               !failed_.load(std::memory_order_acquire);
    }

    void setOutputMuted(bool muted) noexcept {
        outputMuted_.store(muted, std::memory_order_release);
    }

    int32_t channels() const noexcept { return channels_; }

    size_t writeOutput(const float* source, size_t frames) noexcept {
        if (!isRunning() || source == nullptr) return 0;
        // 正在换流：没人取，写进去也只会过时。当作收下，免得播放线程以为坏了、改走 AudioTrack。
        if (replacing_.load(std::memory_order_acquire)) return frames;
        return outputRing_.write(source, frames);
    }

    size_t readInput(float* destination, size_t frames) noexcept {
        if (!isRunning() || destination == nullptr) return 0;
        return inputRing_.read(destination, frames);
    }

    /** 播放线程大约每半秒来一次：声卡那头断过就多要一份缓冲，顺便抄一份实况。换流时拿不到锁，就只抄自己的计数。 */
    void readStats(std::array<int32_t, kStatCount>& out) noexcept {
        out.fill(0);
        const OutputCushion::Stats cushion = cushion_.stats();
        out[kStatWater] = cushion.waterFrames;
        out[kStatJitter] = cushion.jitterFrames;
        out[kStatDryRuns] = cushion.dryRuns;
        out[kStatCut] = cushion.cutFrames;
        out[kStatAdded] = cushion.addedFrames;
        out[kStatReopens] = reopens_.load(std::memory_order_relaxed);
        const std::unique_lock<std::mutex> lock(control_, std::try_to_lock);
        if (!lock.owns_lock() || !outputStream_) return;
        const auto counted = outputStream_->getXRunCount();
        const int32_t xruns = counted ? counted.value() : 0;
        const int32_t burst = outputStream_->getFramesPerBurst();
        if (xruns > seenXruns_ && burst > 0) {
            const int32_t larger = outputStream_->getBufferSizeInFrames() + burst;
            if (larger <= std::min(outputStream_->getBufferCapacityInFrames(), burst * kMostBursts)) {
                outputStream_->setBufferSizeInFrames(larger);
            }
        }
        seenXruns_ = std::max(seenXruns_, xruns);
        out[kStatMode] = outputStream_->getSharingMode() == oboe::SharingMode::Exclusive ? 2 : 1;
        out[kStatMmap] = mmap_ ? 1 : 0;
        out[kStatBurst] = burst;
        out[kStatDevice] = outputStream_->getBufferSizeInFrames();
        out[kStatXruns] = xruns;
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream,
                                           void* audioData,
                                           int32_t numFrames) override {
        if (audioData == nullptr || numFrames <= 0) return oboe::DataCallbackResult::Continue;
        const size_t frames = static_cast<size_t>(numFrames);
        if (stream->getDirection() == oboe::Direction::Input) {
            if (isRunning()) {
                inputRing_.write(static_cast<const float*>(audioData), frames);
            }
        } else {
            cushion_.render(outputRing_, static_cast<float*>(audioData), frames,
                            !isRunning() || outputMuted_.load(std::memory_order_acquire));
        }
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorBeforeClose(oboe::AudioStream* stream, oboe::Result) override {
        if (stream->getDirection() == oboe::Direction::Input) {
            fail();
        } else if (stream == current_.load(std::memory_order_acquire)) {
            // 独占是随时会被系统收走的（来电话、别的应用要用、插拔耳机）：换成共享接着放，不算坏。
            if (stream->getSharingMode() == oboe::SharingMode::Exclusive) {
                replacing_.store(true, std::memory_order_release);
            } else {
                fail();
            }
        }
    }

    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result) override {
        if (stream->getDirection() == oboe::Direction::Input) return;
        const std::lock_guard<std::mutex> lock(control_);
        // 停止或重新开始已经先一步换掉了这条流：迟到的通知什么都不碰。
        if (stream != current_.load(std::memory_order_acquire) || !isRunning()) {
            replacing_.store(false, std::memory_order_release);
            return;
        }
        closeOutput();
        cushion_.restart();
        if (startOutput(oboe::SharingMode::Shared)) {
            reopens_.fetch_add(1, std::memory_order_relaxed);
            replacing_.store(false, std::memory_order_release);
        } else {
            fail();
        }
    }

private:
    /** 声卡那头从两份缓冲起步，断一次加一份，最多八份。 */
    static constexpr int32_t kFirstBursts = 2;
    static constexpr int32_t kMostBursts = 8;

    void fail() noexcept {
        failed_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
    }

    /** 持有 [control_] 时调用。 */
    bool startOutput(oboe::SharingMode wanted) {
        if (!openStream(oboe::Direction::Output, wanted, outputStream_)) return false;
        mmap_ = oboe::OboeExtensions::isMMapUsed(outputStream_.get());
        seenXruns_ = 0;
        if (const int32_t burst = outputStream_->getFramesPerBurst(); burst > 0) {
            outputStream_->setBufferSizeInFrames(burst * kFirstBursts);
        }
        current_.store(outputStream_.get(), std::memory_order_release);
        if (outputStream_->requestStart() == oboe::Result::OK) return true;
        closeOutput();
        return false;
    }

    bool openStream(oboe::Direction direction, oboe::SharingMode sharing,
                    std::shared_ptr<oboe::AudioStream>& stream) {
        oboe::AudioStreamBuilder builder;
        builder.setAudioApi(oboe::AudioApi::AAudio)
            ->setDirection(direction)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(channels_)
            ->setSampleRate(sampleRate_)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(sharing)
            ->setDataCallback(std::shared_ptr<oboe::AudioStreamDataCallback>(shared_from_this()))
            ->setErrorCallback(std::shared_ptr<oboe::AudioStreamErrorCallback>(shared_from_this()));
        const oboe::Result result = builder.openStream(stream);
        if (result != oboe::Result::OK || !stream) {
            stream.reset();
            return false;
        }
        // Do not accept an Oboe backend or stream configuration other than requested.
        // 独占例外：系统可以只给共享，照收。
        if (stream->getAudioApi() != oboe::AudioApi::AAudio ||
            stream->getFormat() != oboe::AudioFormat::Float ||
            stream->getSampleRate() != sampleRate_ ||
            stream->getChannelCount() != channels_) {
            stream->close();
            stream.reset();
            return false;
        }
        return true;
    }

    void closeOutput() {
        current_.store(nullptr, std::memory_order_release);
        if (outputStream_) {
            outputStream_->requestStop();
            outputStream_->close();
            outputStream_.reset();
        }
    }

    void closeStreams() {
        if (inputStream_) {
            inputStream_->requestStop();
            inputStream_->close();
            inputStream_.reset();
        }
        closeOutput();
    }

    const int32_t sampleRate_;
    const int32_t channels_;
    const bool inputEnabled_;
    SpscPcmRing inputRing_;
    SpscPcmRing outputRing_;
    OutputCushion cushion_;
    std::atomic<bool> running_{false};
    std::atomic<bool> failed_{false};
    std::atomic<bool> outputMuted_{false};
    std::atomic<bool> replacing_{false};
    std::atomic<int32_t> reopens_{0};
    /** 现在这条输出流，只用来比对是不是同一条，不解引用。 */
    std::atomic<oboe::AudioStream*> current_{nullptr};
    /** 开流、关流、换流排队用；音频回调从不碰它。 */
    std::mutex control_;
    std::shared_ptr<oboe::AudioStream> inputStream_;
    std::shared_ptr<oboe::AudioStream> outputStream_;
    int32_t seenXruns_ = 0;
    bool mmap_ = false;
};
#endif  // WHALEVC_HAS_OBOE

#if WHALEVC_HAS_OBOE
jlong toHandle(void* pointer) noexcept {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(pointer));
}

/** 句柄里装的是 shared_ptr：销毁句柄时，还在收尾的错误线程手里仍有一份。 */
using EngineHolder = std::shared_ptr<OboeAudioEngine>;

OboeAudioEngine* engineOf(jlong handle) noexcept {
    auto* holder = reinterpret_cast<EngineHolder*>(static_cast<intptr_t>(handle));
    return holder == nullptr ? nullptr : holder->get();
}
#endif  // WHALEVC_HAS_OBOE

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeCreate(JNIEnv*, jobject, jint sampleRate, jint channels,
                                               jboolean inputEnabled) {
    if (sampleRate < 8000 || sampleRate > 192000 || channels < 1 || channels > 2) return 0;
#if WHALEVC_HAS_OBOE
    try {
        auto engine = std::make_shared<OboeAudioEngine>(sampleRate, channels, inputEnabled == JNI_TRUE);
        auto* holder = new (std::nothrow) EngineHolder(std::move(engine));
        return holder == nullptr ? 0 : toHandle(holder);
    } catch (const std::bad_alloc&) {
        return 0;
    }
#else
    (void)sampleRate;
    (void)channels;
    (void)inputEnabled;
    return 0;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeBackendAvailable(JNIEnv*, jobject) {
#if WHALEVC_HAS_OBOE
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeStart(JNIEnv*, jobject, jlong handle, jboolean exclusive) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    return engine != nullptr && engine->start(exclusive == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
#else
    (void)handle; (void)exclusive;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeStop(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    return engine != nullptr && engine->stop() ? JNI_TRUE : JNI_FALSE;
#else
    (void)handle;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeIsRunning(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    return engine != nullptr && engine->isRunning() ? JNI_TRUE : JNI_FALSE;
#else
    (void)handle;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeSetOutputMuted(JNIEnv*, jobject, jlong handle,
                                                       jboolean muted) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    if (engine != nullptr) engine->setOutputMuted(muted == JNI_TRUE);
#else
    (void)handle; (void)muted;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeWriteOutput(JNIEnv* env, jobject, jlong handle,
                                                    jfloatArray samples, jint offset,
                                                    jint sampleCount) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    if (engine == nullptr || samples == nullptr || offset < 0 || sampleCount < 0 ||
        offset > env->GetArrayLength(samples) ||
        sampleCount > env->GetArrayLength(samples) - offset) return 0;
    // Use JNI region copies, never pin/hold a Java array while waiting on audio.
    const jint channels = engine->channels();
    if (channels <= 0 || sampleCount % channels != 0 || sampleCount == 0) return 0;
    std::array<jfloat, kJniCopyChunkFrames * kMaxChannels> copy;
    jint totalAccepted = 0;
    while (totalAccepted < sampleCount) {
        const jint remaining = sampleCount - totalAccepted;
        const jint chunkSamples = std::min(
            remaining, static_cast<jint>(kJniCopyChunkFrames * static_cast<size_t>(channels)));
        env->GetFloatArrayRegion(samples, offset + totalAccepted, chunkSamples, copy.data());
        if (env->ExceptionCheck()) return totalAccepted;
        const size_t frames = engine->writeOutput(
            copy.data(), static_cast<size_t>(chunkSamples / channels));
        const jint acceptedSamples = static_cast<jint>(frames * static_cast<size_t>(channels));
        totalAccepted += acceptedSamples;
        if (acceptedSamples < chunkSamples) break;
    }
    return totalAccepted;
#else
    (void)env; (void)handle; (void)samples; (void)offset; (void)sampleCount;
    return 0;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeReadInput(JNIEnv* env, jobject, jlong handle,
                                                   jfloatArray destination, jint offset,
                                                   jint sampleCount) {
#if WHALEVC_HAS_OBOE
    auto* engine = engineOf(handle);
    if (engine == nullptr || destination == nullptr || offset < 0 || sampleCount < 0 ||
        offset > env->GetArrayLength(destination) ||
        sampleCount > env->GetArrayLength(destination) - offset) return 0;
    const jint channels = engine->channels();
    if (channels <= 0 || sampleCount % channels != 0 || sampleCount == 0) return 0;
    std::array<jfloat, kJniCopyChunkFrames * kMaxChannels> copy;
    jint totalCopied = 0;
    while (totalCopied < sampleCount) {
        const jint remaining = sampleCount - totalCopied;
        const jint chunkSamples = std::min(
            remaining, static_cast<jint>(kJniCopyChunkFrames * static_cast<size_t>(channels)));
        const size_t frames = engine->readInput(
            copy.data(), static_cast<size_t>(chunkSamples / channels));
        const jint copiedSamples = static_cast<jint>(frames * static_cast<size_t>(channels));
        if (copiedSamples == 0) break;
        env->SetFloatArrayRegion(destination, offset + totalCopied, copiedSamples, copy.data());
        if (env->ExceptionCheck()) return totalCopied;
        totalCopied += copiedSamples;
        if (copiedSamples < chunkSamples) break;
    }
    return totalCopied;
#else
    (void)env; (void)handle; (void)destination; (void)offset; (void)sampleCount;
    return 0;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeDestroy(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* holder = reinterpret_cast<EngineHolder*>(static_cast<intptr_t>(handle));
    if (holder == nullptr) return;
    // 先关流再放手：流也拿着引擎，不关就谁也走不了。
    (*holder)->stop();
    delete holder;
#else
    (void)handle;
#endif
}

/** 返回写进 [into] 的个数；放不下或引擎不在时返回 0。 */
extern "C" JNIEXPORT jint JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeReadStats(JNIEnv* env, jobject, jlong handle, jintArray into) {
#if WHALEVC_HAS_OBOE
    static_assert(sizeof(jint) == sizeof(int32_t));
    auto* engine = engineOf(handle);
    if (engine == nullptr || into == nullptr || env->GetArrayLength(into) < static_cast<jsize>(kStatCount)) return 0;
    std::array<int32_t, kStatCount> stats{};
    engine->readStats(stats);
    env->SetIntArrayRegion(into, 0, static_cast<jsize>(kStatCount), stats.data());
    return static_cast<jint>(kStatCount);
#else
    (void)env; (void)handle; (void)into;
    return 0;
#endif
}
