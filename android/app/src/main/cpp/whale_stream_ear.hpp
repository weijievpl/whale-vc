/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <algorithm>
#include <array>
#include <cctype>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>
#include <string>
#include <utility>
#include <vector>

#include "whale_ort_api.hpp"

/**
 * T-227：流式 ContentVec 的运行时。一次吃 4,880 个 16 kHz 样本（4,800 个新的，加右边借看的 80 个），吐 15 行、每行 768 个数。
 *
 * - 模型要接着用的状态（各层的 K / V、卷积和位置缓存）全放在这里，分 A、B 两份：这一步读 A 写 B，下一步读 B 写 A。
 *   换的只是指针，状态不搬家，也不过 JNI。
 * - 打开时把输入输出的名字、形状、类型逐个核对，状态按名字配对，配不上就不开，不猜。
 * - 打开以后，这一层一次内存都不再分配。
 * - 哪一步出错，或者算出 NaN / 无穷大，状态当场清零，下一步等于从头开始，不会拿坏状态接着算。
 *
 * 同一时间只许一条线程用。
 */
namespace whale_ear {

constexpr int kHop = 4800;
constexpr int kLook = 80;
constexpr int kAudio = kHop + kLook;
constexpr int kRows = 15;
constexpr int kWidth = 768;
constexpr int kFeatures = kRows * kWidth;
constexpr std::size_t kAlign = 64;
/** 一份状态最多这么大。12 层、4 秒历史的 K / V 是 14 MiB；超过这个数的，多半是形状读错了。 */
constexpr std::size_t kMaxBank = std::size_t{64} << 20;

enum class Outcome : int { Ok = 0, Failed = -1, NotFinite = -2 };

inline bool allFinite(const float* from, std::size_t count) {
    std::uint32_t bad = 0;
    for (std::size_t i = 0; i < count; ++i) {
        std::uint32_t bits;
        std::memcpy(&bits, from + i, sizeof bits);
        bad |= static_cast<std::uint32_t>((bits & 0x7FFFFFFFu) > 0x7F7FFFFFu);
    }
    return bad == 0;
}

/**
 * 状态的名字去掉「进 / 出、旧 / 新」这类只表示方向的词以后还剩什么：k_0_in 和 new_k_0 都剩「k 0」。
 * 两边剩下的一样，才算一对。
 */
inline std::string stateKey(const std::string& name) {
    std::string text;
    for (const char c : name) text += static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    for (const char* prefix : {"past_key_values", "present_key_values"}) {
        const auto at = text.find(prefix);
        if (at != std::string::npos) text.replace(at, std::strlen(prefix), " ");
    }
    std::vector<std::string> words;
    char last = ' ';
    for (const char c : text) {
        const bool digit = c >= '0' && c <= '9';
        const bool letter = c >= 'a' && c <= 'z';
        if (digit || letter) {
            const bool lastDigit = last >= '0' && last <= '9';
            const bool lastLetter = last >= 'a' && last <= 'z';
            if (!(digit && lastDigit) && !(letter && lastLetter)) words.emplace_back();
            words.back() += c;
        }
        last = c;
    }
    std::string key;
    for (std::string word : words) {
        static constexpr std::array<const char*, 17> kDirection{"in", "out", "input", "output", "past", "present", "prev", "previous", "old", "new",
                                                                "next", "cur", "current", "updated", "cache", "state", "states"};
        if (std::any_of(kDirection.begin(), kDirection.end(), [&](const char* w) { return word == w; })) continue;
        if (word == "key" || word == "keys") word = "k";
        if (word == "value" || word == "values") word = "v";
        if (!key.empty()) key += ' ';
        key += word;
    }
    return key;
}

struct Node {
    std::string name;
    int type = 0;
    std::vector<std::int64_t> shape;
    std::size_t bytes = 0;

    std::string text() const {
        std::string out = name + (type == whale_ort::kFloat ? " float32 [" : type == whale_ort::kInt64 ? " int64 [" : " 类型 " + std::to_string(type) + " [");
        for (std::size_t i = 0; i < shape.size(); ++i) out += (i == 0 ? "" : ",") + std::to_string(shape[i]);
        return out + "]";
    }
    bool is(std::initializer_list<std::int64_t> wanted) const {
        return type == whale_ort::kFloat && std::equal(shape.begin(), shape.end(), wanted.begin(), wanted.end());
    }
    bool same(const Node& other) const { return type == other.type && shape == other.shape; }
};

class StreamEar {
public:
    /** 打不开返回空，[why] 写明哪里不对。 */
    static std::unique_ptr<StreamEar> open(const whale_ort::Base* base, const char* model, int threads, std::string& why) {
        try {
            std::unique_ptr<StreamEar> ear(new StreamEar());
            if (!ear->api_.load(base)) {
                why = "手机里的 ONNX Runtime 不是这一版";
                return nullptr;
            }
            if (!ear->connect(model, threads, why) || !ear->read(why) || !ear->pair(why) || !ear->prepare(why)) return nullptr;
            return ear;
        } catch (const std::bad_alloc&) {
            why = "内存不够";
            return nullptr;
        }
    }

    StreamEar(const StreamEar&) = delete;
    StreamEar& operator=(const StreamEar&) = delete;

    ~StreamEar() {
        for (whale_ort::Value* value : owned_) api_.releaseValue(value);
        if (session_ != nullptr) api_.releaseSession(session_);
        if (options_ != nullptr) api_.releaseOptions(options_);
        if (memory_ != nullptr) api_.releaseMemory(memory_);
        if (env_ != nullptr) api_.releaseEnv(env_);
        ::operator delete(block_, std::align_val_t{kAlign});
    }

    /** 这一步的 [kAudio] 个样本写到这里。 */
    float* audio() { return audio_; }
    /** 上一步成功以后，[kFeatures] 个数在这里。 */
    const float* features() const { return features_; }

    /** 算一步。不成功的话状态已经清零。 */
    Outcome step() {
        const auto from = Clock::now();
        fresh_ = false;
        const Side& side = sides_[static_cast<std::size_t>(turn_)];
        // ORT 收下的是可以改的指针数组，给它一份抄本，自己那份留着不会被动。
        std::copy(side.outputs.begin(), side.outputs.end(), handed_.begin());
        whale_ort::Status* status = api_.run(session_, nullptr, inputNames_.data(), side.inputs.data(), side.inputs.size(),
                                             outputNames_.data(), outputNames_.size(), handed_.data());
        const auto ran = Clock::now();
        Outcome outcome = Outcome::Ok;
        if (status != nullptr) {
            api_.releaseStatus(status);
            outcome = Outcome::Failed;
        } else if (!std::equal(handed_.begin(), handed_.end(), side.outputs.begin())) {
            outcome = Outcome::Failed;
        } else if (!allFinite(features_, kFeatures) || !bankFinite(1 - turn_)) {
            outcome = Outcome::NotFinite;
        }
        if (outcome == Outcome::Ok) {
            turn_ = 1 - turn_;
        } else {
            reset();
        }
        runUs_ = micros(from, ran);
        checkUs_ = micros(ran, Clock::now());
        return outcome;
    }

    /** 回到刚打开的样子：下一步和冷启动的第一步逐位一样。已经是干净的就什么都不做，返回 false。 */
    bool reset() {
        if (fresh_) return false;
        std::memset(banks_[0], 0, bankBytes_ * 2);
        turn_ = 0;
        fresh_ = true;
        return true;
    }

    std::size_t states() const { return states_.size(); }
    std::size_t bankBytes() const { return bankBytes_; }
    std::int64_t runUs() const { return runUs_; }
    std::int64_t checkUs() const { return checkUs_; }

private:
    using Clock = std::chrono::steady_clock;

    struct State {
        std::size_t input;
        std::size_t output;
        std::size_t at;
    };
    struct Side {
        std::vector<const whale_ort::Value*> inputs;
        std::vector<whale_ort::Value*> outputs;
    };

    StreamEar() = default;

    static std::int64_t micros(Clock::time_point a, Clock::time_point b) { return std::chrono::duration_cast<std::chrono::microseconds>(b - a).count(); }
    static std::size_t padded(std::size_t bytes) { return (bytes + kAlign - 1) / kAlign * kAlign; }

    bool ok(whale_ort::Status* status, const char* doing, std::string& why) {
        if (status == nullptr) return true;
        const std::unique_ptr<whale_ort::Status, void (*)(whale_ort::Status*)> held(status, api_.releaseStatus);
        const char* message = api_.getErrorMessage(status);
        why = std::string(doing) + "：" + (message != nullptr ? message : "没有说原因");
        return false;
    }

    bool connect(const char* model, int threads, std::string& why) {
        return ok(api_.createEnv(whale_ort::kLogError, "whale-ear", &env_), "起不来", why) &&
               ok(api_.createSessionOptions(&options_), "建选项", why) &&
               ok(api_.setLogSeverity(options_, whale_ort::kLogError), "建选项", why) &&
               ok(api_.setOptimization(options_, whale_ort::kOptimizeAll), "建选项", why) &&
               ok(api_.setIntraThreads(options_, threads), "建选项", why) &&
               ok(api_.setInterThreads(options_, 1), "建选项", why) &&
               // 两步之间让工作线程睡着，不空转费电。
               ok(api_.addConfig(options_, "session.intra_op.allow_spinning", "0"), "建选项", why) &&
               ok(api_.createSession(env_, model, options_, &session_), "模型打不开", why) &&
               ok(api_.createCpuMemory(whale_ort::kDeviceAllocator, whale_ort::kDefaultMemory, &memory_), "建内存说明", why);
    }

    bool read(std::string& why) {
        whale_ort::Allocator* allocator = nullptr;
        std::size_t inputs = 0;
        std::size_t outputs = 0;
        if (!ok(api_.defaultAllocator(&allocator), "读模型", why) || !ok(api_.inputCount(session_, &inputs), "读模型", why) ||
            !ok(api_.outputCount(session_, &outputs), "读模型", why)) {
            return false;
        }
        for (std::size_t i = 0; i < inputs; ++i) {
            if (!describe(allocator, i, api_.inputName, api_.inputType, inputs_, why)) return false;
        }
        for (std::size_t i = 0; i < outputs; ++i) {
            if (!describe(allocator, i, api_.outputName, api_.outputType, outputs_, why)) return false;
        }
        return true;
    }

    template <typename NameOf, typename TypeOf>
    bool describe(whale_ort::Allocator* allocator, std::size_t index, NameOf nameOf, TypeOf typeOf, std::vector<Node>& into, std::string& why) {
        Node node;
        char* name = nullptr;
        if (!ok(nameOf(session_, index, allocator, &name), "读模型", why)) return false;
        auto freeName = [&](char* text) {
            if (whale_ort::Status* failed = api_.allocatorFree(allocator, text)) api_.releaseStatus(failed);
        };
        const std::unique_ptr<char, decltype(freeName)> heldName(name, freeName);
        node.name = name;
        whale_ort::TypeInfo* info = nullptr;
        if (!ok(typeOf(session_, index, &info), "读模型", why)) return false;
        const std::unique_ptr<whale_ort::TypeInfo, void (*)(whale_ort::TypeInfo*)> heldInfo(info, api_.releaseType);
        int kind = 0;
        const whale_ort::TensorInfo* tensor = nullptr;
        std::size_t rank = 0;
        if (!ok(api_.typeOf(info, &kind), "读模型", why)) return false;
        if (kind != whale_ort::kTensor) {
            why = node.name + " 不是张量";
            return false;
        }
        if (!ok(api_.asTensor(info, &tensor), "读模型", why) || !ok(api_.elementType(tensor, &node.type), "读模型", why) ||
            !ok(api_.rank(tensor, &rank), "读模型", why)) {
            return false;
        }
        if (rank > 8) {
            why = node.name + " 有 " + std::to_string(rank) + " 维";
            return false;
        }
        node.shape.resize(rank);
        if (!ok(api_.shape(tensor, node.shape.data(), rank), "读模型", why)) return false;
        const std::size_t unit = node.type == whale_ort::kFloat ? sizeof(float) : node.type == whale_ort::kInt64 ? sizeof(std::int64_t) : 0;
        if (unit == 0) {
            why = "不认得的类型：" + node.text();
            return false;
        }
        node.bytes = unit;
        for (const std::int64_t length : node.shape) {
            // 长度写成 -1 或符号的，跑着跑着可能越来越长，这里装不下，也没法提前备好内存。
            if (length <= 0) {
                why = "长度不固定：" + node.text();
                return false;
            }
            if (static_cast<std::uint64_t>(length) > kMaxBank / node.bytes) {
                why = "太大：" + node.text();
                return false;
            }
            node.bytes *= static_cast<std::size_t>(length);
        }
        into.push_back(std::move(node));
        return true;
    }

    /** 声音进、特征出各认一个，剩下的必须两两成对。 */
    bool pair(std::string& why) {
        const auto only = [&](const std::vector<Node>& nodes, std::initializer_list<std::int64_t> shape, std::size_t& at) {
            std::size_t found = 0;
            for (std::size_t i = 0; i < nodes.size(); ++i) {
                if (nodes[i].is(shape)) {
                    at = i;
                    ++found;
                }
            }
            return found == 1;
        };
        const auto list = [](const std::vector<Node>& nodes) {
            std::string out;
            for (std::size_t i = 0; i < std::min<std::size_t>(nodes.size(), 3); ++i) out += (i == 0 ? "" : "，") + nodes[i].text();
            return out + (nodes.size() > 3 ? " 等 " + std::to_string(nodes.size()) + " 个" : "");
        };
        if (!only(inputs_, {1, kAudio}, audioAt_)) {
            why = "要有且只有一个 float32 [1,4880] 的输入，这份是 " + list(inputs_);
            return false;
        }
        if (!only(outputs_, {1, kRows, kWidth}, featuresAt_)) {
            why = "要有且只有一个 float32 [1,15,768] 的输出，这份是 " + list(outputs_);
            return false;
        }
        std::vector<bool> taken(outputs_.size(), false);
        taken[featuresAt_] = true;
        for (std::size_t i = 0; i < inputs_.size(); ++i) {
            if (i == audioAt_) continue;
            const std::string key = stateKey(inputs_[i].name);
            std::size_t match = outputs_.size();
            std::size_t matches = 0;
            for (std::size_t o = 0; o < outputs_.size(); ++o) {
                if (o != featuresAt_ && stateKey(outputs_[o].name) == key) {
                    match = o;
                    ++matches;
                }
            }
            if (matches == 0) {
                why = "状态 " + inputs_[i].name + " 只进不出";
                return false;
            }
            if (matches > 1 || taken[match]) {
                why = "状态 " + inputs_[i].name + " 对得上不止一个";
                return false;
            }
            if (!inputs_[i].same(outputs_[match])) {
                why = "状态进出不一样：" + inputs_[i].text() + " → " + outputs_[match].text();
                return false;
            }
            taken[match] = true;
            states_.push_back({i, match, bankBytes_});
            bankBytes_ += padded(inputs_[i].bytes);
            if (bankBytes_ > kMaxBank) {
                why = "状态加起来太大";
                return false;
            }
        }
        for (std::size_t o = 0; o < outputs_.size(); ++o) {
            if (!taken[o]) {
                why = "输出 " + outputs_[o].name + " 没有对应的输入";
                return false;
            }
        }
        if (states_.empty()) {
            why = "没有要接着用的状态，这不是流式模型";
            return false;
        }
        return true;
    }

    bool prepare(std::string& why) {
        const std::size_t audioBytes = padded(kAudio * sizeof(float));
        const std::size_t featureBytes = padded(kFeatures * sizeof(float));
        const std::size_t total = audioBytes + featureBytes + bankBytes_ * 2;
        block_ = ::operator new(total, std::align_val_t{kAlign});
        std::memset(block_, 0, total);
        auto* at = static_cast<unsigned char*>(block_);
        audio_ = reinterpret_cast<float*>(at);
        features_ = reinterpret_cast<float*>(at + audioBytes);
        banks_[0] = at + audioBytes + featureBytes;
        banks_[1] = banks_[0] + bankBytes_;

        owned_.reserve(2 + states_.size() * 2);
        for (Side& side : sides_) {
            side.inputs.resize(inputs_.size());
            side.outputs.resize(outputs_.size());
        }
        whale_ort::Value* wave = wrap(inputs_[audioAt_], audio_, why);
        whale_ort::Value* rows = wave != nullptr ? wrap(outputs_[featuresAt_], features_, why) : nullptr;
        if (rows == nullptr) return false;
        for (Side& side : sides_) {
            side.inputs[audioAt_] = wave;
            side.outputs[featuresAt_] = rows;
        }
        for (const State& state : states_) {
            for (std::size_t bank = 0; bank < 2; ++bank) {
                whale_ort::Value* value = wrap(inputs_[state.input], banks_[bank] + state.at, why);
                if (value == nullptr) return false;
                sides_[bank].inputs[state.input] = value;
                sides_[1 - bank].outputs[state.output] = value;
            }
        }
        for (const Node& node : inputs_) inputNames_.push_back(node.name.c_str());
        for (const Node& node : outputs_) outputNames_.push_back(node.name.c_str());
        handed_.resize(outputs_.size());
        return true;
    }

    whale_ort::Value* wrap(const Node& node, void* data, std::string& why) {
        whale_ort::Value* value = nullptr;
        if (!ok(api_.createTensor(memory_, data, node.bytes, node.shape.data(), node.shape.size(), node.type, &value), "备内存", why)) return nullptr;
        owned_.push_back(value);
        return value;
    }

    bool bankFinite(int bank) const {
        for (const State& state : states_) {
            const Node& node = inputs_[state.input];
            if (node.type != whale_ort::kFloat) continue;
            if (!allFinite(reinterpret_cast<const float*>(banks_[static_cast<std::size_t>(bank)] + state.at), node.bytes / sizeof(float))) return false;
        }
        return true;
    }

    whale_ort::Api api_;
    whale_ort::Env* env_ = nullptr;
    whale_ort::SessionOptions* options_ = nullptr;
    whale_ort::Session* session_ = nullptr;
    whale_ort::MemoryInfo* memory_ = nullptr;
    std::vector<Node> inputs_;
    std::vector<Node> outputs_;
    std::size_t audioAt_ = 0;
    std::size_t featuresAt_ = 0;
    std::vector<State> states_;
    std::size_t bankBytes_ = 0;

    void* block_ = nullptr;
    float* audio_ = nullptr;
    float* features_ = nullptr;
    std::array<unsigned char*, 2> banks_{};
    std::vector<whale_ort::Value*> owned_;
    /** 读第几份状态，写另一份。 */
    std::array<Side, 2> sides_;
    std::vector<const char*> inputNames_;
    std::vector<const char*> outputNames_;
    std::vector<whale_ort::Value*> handed_;
    int turn_ = 0;
    bool fresh_ = true;
    std::int64_t runUs_ = 0;
    std::int64_t checkUs_ = 0;
};

}  // namespace whale_ear
