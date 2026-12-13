#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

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
constexpr uint32_t kRingCapacityFrames = 8192;
constexpr uint32_t kMaxChannels = 2;
constexpr size_t kJniCopyChunkFrames = 1024;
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

class OboeAudioEngine final : public oboe::AudioStreamDataCallback,
                              public oboe::AudioStreamErrorCallback {
public:
    OboeAudioEngine(int32_t sampleRate, int32_t channels, bool inputEnabled) noexcept
        : sampleRate_(sampleRate), channels_(channels), inputEnabled_(inputEnabled),
          inputRing_(static_cast<uint32_t>(channels)),
          outputRing_(static_cast<uint32_t>(channels)) {}

    ~OboeAudioEngine() {
        running_.store(false, std::memory_order_release);
        closeStreams();
    }

    bool start() noexcept {
        if (running_.load(std::memory_order_acquire) && !failed_.load(std::memory_order_acquire)) {
            return true;
        }
        closeStreams();
        inputRing_.reset();
        outputRing_.reset();
        failed_.store(false, std::memory_order_release);

        if ((inputEnabled_ && !openStream(oboe::Direction::Input, inputStream_)) ||
            !openStream(oboe::Direction::Output, outputStream_)) {
            closeStreams();
            return false;
        }

        running_.store(true, std::memory_order_release);
        if (outputStream_->requestStart() != oboe::Result::OK) {
            running_.store(false, std::memory_order_release);
            closeStreams();
            return false;
        }
        if (inputStream_ && inputStream_->requestStart() != oboe::Result::OK) {
            running_.store(false, std::memory_order_release);
            closeStreams();
            return false;
        }
        if (failed_.load(std::memory_order_acquire)) {
            running_.store(false, std::memory_order_release);
            closeStreams();
            return false;
        }
        return true;
    }

    bool stop() noexcept {
        const bool hadError = failed_.load(std::memory_order_acquire);
        running_.store(false, std::memory_order_release);
        closeStreams();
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
        return outputRing_.write(source, frames);
    }

    size_t readInput(float* destination, size_t frames) noexcept {
        if (!isRunning() || destination == nullptr) return 0;
        return inputRing_.read(destination, frames);
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream,
                                           void* audioData,
                                           int32_t numFrames) override {
        if (audioData == nullptr || numFrames <= 0) return oboe::DataCallbackResult::Continue;
        const size_t frames = static_cast<size_t>(numFrames);
        const size_t sampleCount = frames * static_cast<size_t>(channels_);
        if (stream->getDirection() == oboe::Direction::Input) {
            if (isRunning()) {
                inputRing_.write(static_cast<const float*>(audioData), frames);
            }
        } else {
            auto* output = static_cast<float*>(audioData);
            std::memset(output, 0, sampleCount * sizeof(float));
            if (isRunning()) {
                outputRing_.read(output, frames);
                if (outputMuted_.load(std::memory_order_acquire))
                    std::memset(output, 0, sampleCount * sizeof(float));
            }
        }
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorBeforeClose(oboe::AudioStream*, oboe::Result) override {
        failed_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
    }

    void onErrorAfterClose(oboe::AudioStream*, oboe::Result) override {
        failed_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
    }

private:
    bool openStream(oboe::Direction direction,
                    std::shared_ptr<oboe::AudioStream>& stream) noexcept {
        oboe::AudioStreamBuilder builder;
        builder.setAudioApi(oboe::AudioApi::AAudio)
            ->setDirection(direction)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(channels_)
            ->setSampleRate(sampleRate_)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        const oboe::Result result = builder.openStream(stream);
        if (result != oboe::Result::OK || !stream) return false;
        // Do not accept an Oboe backend or stream configuration other than requested.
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

    void closeStreams() noexcept {
        if (inputStream_) {
            inputStream_->requestStop();
            inputStream_->close();
            inputStream_.reset();
        }
        if (outputStream_) {
            outputStream_->requestStop();
            outputStream_->close();
            outputStream_.reset();
        }
    }

    const int32_t sampleRate_;
    const int32_t channels_;
    const bool inputEnabled_;
    SpscPcmRing inputRing_;
    SpscPcmRing outputRing_;
    std::atomic<bool> running_{false};
    std::atomic<bool> failed_{false};
    std::atomic<bool> outputMuted_{false};
    std::shared_ptr<oboe::AudioStream> inputStream_;
    std::shared_ptr<oboe::AudioStream> outputStream_;
};
#endif  // WHALEVC_HAS_OBOE

#if WHALEVC_HAS_OBOE
jlong toHandle(void* pointer) noexcept {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(pointer));
}

template <typename T>
T* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<T*>(static_cast<intptr_t>(handle));
}
#endif  // WHALEVC_HAS_OBOE

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeCreate(JNIEnv*, jobject, jint sampleRate, jint channels,
                                               jboolean inputEnabled) {
    if (sampleRate < 8000 || sampleRate > 192000 || channels < 1 || channels > 2) return 0;
#if WHALEVC_HAS_OBOE
    auto* engine = new (std::nothrow) OboeAudioEngine(sampleRate, channels, inputEnabled == JNI_TRUE);
    return engine == nullptr ? 0 : toHandle(engine);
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
Java_com_rvc_app_OboeAudioBridge_nativeStart(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* engine = fromHandle<OboeAudioEngine>(handle);
    return engine != nullptr && engine->start() ? JNI_TRUE : JNI_FALSE;
#else
    (void)handle;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeStop(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* engine = fromHandle<OboeAudioEngine>(handle);
    return engine != nullptr && engine->stop() ? JNI_TRUE : JNI_FALSE;
#else
    (void)handle;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_OboeAudioBridge_nativeIsRunning(JNIEnv*, jobject, jlong handle) {
#if WHALEVC_HAS_OBOE
    auto* engine = fromHandle<OboeAudioEngine>(handle);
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
    auto* engine = fromHandle<OboeAudioEngine>(handle);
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
    auto* engine = fromHandle<OboeAudioEngine>(handle);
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
    auto* engine = fromHandle<OboeAudioEngine>(handle);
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
    delete fromHandle<OboeAudioEngine>(handle);
#else
    (void)handle;
#endif
}
