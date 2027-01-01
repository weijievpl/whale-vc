/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * T-227 测试用：一份假的 ONNX Runtime。只实现流式耳朵用得到的那几格，别的格子是空的，用错位置当场就崩。
 *
 * 「模型」是一份文本，一行一个：
 *   in  名字 float|int64 长度,长度,…
 *   out 名字 float|int64 长度,长度,… [它是哪个输入的下一步]
 *   nan 第几次      这一次的特征里有一个 NaN
 *   rot 第几次      这一次的每个小数状态里都有一个无穷大
 *   err 第几次      这一次直接报错
 *   nap 毫秒        每次都睡这么久
 * 次数从 1 数起，按整个会话累计。声音那个输入叫 source，或者名字里带 audio。
 * 前面可以套一层真 .onnx 的外壳（第一个字节是 8），那一行跳过不看；装之前的检查要认得出它是模型文件。
 *
 * 算法是一条带记忆的递推，每个状态都参与、每个状态都会变，配错一对、少换一次、多吃一个样本，结果都不一样。
 */
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "mock_onnxruntime.hpp"

using namespace whale_ort;

namespace {

std::atomic<long> alive{0};
std::atomic<long> calls{0};
std::atomic<long> failAt{0};

/** 建出来的每一样东西都数着，放掉再减。 */
struct Counted {
    Counted() { ++alive; }
    ~Counted() { --alive; }
    Counted(const Counted&) = delete;
    Counted& operator=(const Counted&) = delete;
};

struct Port {
    std::string name;
    int type = kFloat;
    std::vector<std::int64_t> shape;
    std::string from;
    std::size_t source = 0;
};

}  // namespace

namespace whale_ort {
struct Status : Counted { std::string text; };
struct Env : Counted {};
struct SessionOptions : Counted {};
struct MemoryInfo : Counted {};
struct TensorInfo { const Port* port = nullptr; };
struct TypeInfo : Counted { TensorInfo tensor; };
struct Allocator {};
struct Value : Counted {
    void* data = nullptr;
    std::size_t bytes = 0;
    int type = 0;
    std::vector<std::int64_t> shape;
};
struct Session : Counted {
    std::vector<Port> inputs;
    std::vector<Port> outputs;
    long runs = 0;
    long nanAt = 0;
    long rotAt = 0;
    long errAt = 0;
    long nap = 0;
};
}  // namespace whale_ort

namespace {

Allocator defaultOne;

Status* fail(const std::string& text) {
    auto* status = new Status();
    status->text = text;
    return status;
}

/** 每个会返回状态的调用都从这里过，轮到第几次就让它失败。 */
Status* gate() { return ++calls == failAt.load() ? fail("故意失败") : nullptr; }

std::size_t elements(const std::vector<std::int64_t>& shape) {
    std::size_t n = 1;
    for (const std::int64_t length : shape) n *= static_cast<std::size_t>(length);
    return n;
}

const char* errorMessage(const Status* status) { return status->text.c_str(); }

Status* createEnv(int, const char*, Env** out) {
    if (Status* s = gate()) return s;
    *out = new Env();
    return nullptr;
}

Status* createSession(const Env*, const char* path, const SessionOptions*, Session** out) {
    if (Status* s = gate()) return s;
    std::ifstream file(path);
    if (!file) return fail("没有这个文件");
    auto* session = new Session();
    std::string line;
    while (std::getline(file, line)) {
        if (!line.empty() && line[0] == 8) continue;
        std::istringstream words(line);
        std::string what;
        words >> what;
        if (what == "in" || what == "out") {
            Port port;
            std::string type;
            std::string shape;
            words >> port.name >> type >> shape >> port.from;
            port.type = type == "float" ? kFloat : type == "int64" ? kInt64 : 10;
            std::istringstream lengths(shape);
            std::string length;
            while (std::getline(lengths, length, ',')) port.shape.push_back(std::stoll(length));
            (what == "in" ? session->inputs : session->outputs).push_back(port);
        } else if (what == "nan") {
            words >> session->nanAt;
        } else if (what == "rot") {
            words >> session->rotAt;
        } else if (what == "err") {
            words >> session->errAt;
        } else if (what == "nap") {
            words >> session->nap;
        } else if (!what.empty()) {
            delete session;
            return fail("INVALID_PROTOBUF");
        }
    }
    for (Port& port : session->outputs) {
        while (port.source < session->inputs.size() && session->inputs[port.source].name != port.from) ++port.source;
    }
    *out = session;
    return nullptr;
}

template <typename Thing>
Status* make(Thing** out) {
    if (Status* s = gate()) return s;
    *out = new Thing();
    return nullptr;
}
Status* setOption(SessionOptions*, int) { return gate(); }
Status* addConfig(SessionOptions*, const char* key, const char* value) {
    if (Status* s = gate()) return s;
    return std::strcmp(key, "session.intra_op.allow_spinning") == 0 && std::strcmp(value, "0") == 0 ? nullptr : fail("不认得的配置");
}
Status* inputCount(const Session* session, std::size_t* out) {
    *out = session->inputs.size();
    return gate();
}
Status* outputCount(const Session* session, std::size_t* out) {
    *out = session->outputs.size();
    return gate();
}
Status* describe(const std::vector<Port>& ports, std::size_t index, TypeInfo** out) {
    if (Status* s = gate()) return s;
    *out = new TypeInfo();
    (*out)->tensor.port = &ports.at(index);
    return nullptr;
}
Status* inputType(const Session* session, std::size_t index, TypeInfo** out) { return describe(session->inputs, index, out); }
Status* outputType(const Session* session, std::size_t index, TypeInfo** out) { return describe(session->outputs, index, out); }
Status* nameOf(const std::vector<Port>& ports, std::size_t index, char** out) {
    if (Status* s = gate()) return s;
    const std::string& name = ports.at(index).name;
    *out = static_cast<char*>(std::malloc(name.size() + 1));
    std::memcpy(*out, name.c_str(), name.size() + 1);
    ++alive;
    return nullptr;
}
Status* inputName(const Session* session, std::size_t index, Allocator*, char** out) { return nameOf(session->inputs, index, out); }
Status* outputName(const Session* session, std::size_t index, Allocator*, char** out) { return nameOf(session->outputs, index, out); }
Status* allocatorFree(Allocator*, void* text) {
    std::free(text);
    --alive;
    return nullptr;
}
Status* createTensor(const MemoryInfo*, void* data, std::size_t bytes, const std::int64_t* shape, std::size_t rank, int type, Value** out) {
    if (Status* s = gate()) return s;
    const std::vector<std::int64_t> lengths(shape, shape + rank);
    if (bytes != elements(lengths) * (type == kFloat ? 4 : 8)) return fail("字节数对不上形状");
    if (reinterpret_cast<std::uintptr_t>(data) % 64 != 0) return fail("没有按 64 字节对齐");
    auto* value = new Value();
    value->data = data;
    value->bytes = bytes;
    value->type = type;
    value->shape = lengths;
    *out = value;
    return nullptr;
}
Status* asTensor(const TypeInfo* info, const TensorInfo** out) {
    *out = &info->tensor;
    return gate();
}
Status* typeOf(const TypeInfo*, int* out) {
    *out = kTensor;
    return gate();
}
Status* elementType(const TensorInfo* info, int* out) {
    *out = info->port->type;
    return gate();
}
Status* rankOf(const TensorInfo* info, std::size_t* out) {
    *out = info->port->shape.size();
    return gate();
}
Status* shapeOf(const TensorInfo* info, std::int64_t* out, std::size_t rank) {
    for (std::size_t i = 0; i < rank; ++i) out[i] = info->port->shape[i];
    return gate();
}
Status* createCpuMemory(int, int, MemoryInfo** out) { return make(out); }
Status* defaultAllocator(Allocator** out) {
    *out = &defaultOne;
    return gate();
}

double read(const Value& value, std::size_t at) {
    return value.type == kFloat ? static_cast<double>(static_cast<const float*>(value.data)[at]) : static_cast<double>(static_cast<const std::int64_t*>(value.data)[at]);
}

/** 这里不分配内存，好让测试数得清外面那一层分配了几次。 */
Status* run(Session* session, const RunOptions*, const char* const* inputNames, const Value* const* inputs, std::size_t inputCount,
            const char* const* outputNames, std::size_t outputCount, Value** outputs) {
    if (Status* s = gate()) return s;
    const long turn = ++session->runs;
    if (session->nap > 0) std::this_thread::sleep_for(std::chrono::milliseconds(session->nap));
    if (turn == session->errAt) return fail("这一次就是不行");
    if (inputCount != session->inputs.size() || outputCount != session->outputs.size()) return fail("个数不对");
    const Value* audio = nullptr;
    for (std::size_t i = 0; i < inputCount; ++i) {
        const Port& port = session->inputs[i];
        if (port.name != inputNames[i] || port.shape != inputs[i]->shape || port.type != inputs[i]->type) return fail("输入对不上");
        if (audio == nullptr && (port.name == "source" || port.name.find("audio") != std::string::npos)) audio = inputs[i];
        for (std::size_t o = 0; o < outputCount; ++o) {
            const auto* a = static_cast<const char*>(inputs[i]->data);
            const auto* b = static_cast<const char*>(outputs[o]->data);
            if (a < b + outputs[o]->bytes && b < a + inputs[i]->bytes) return fail("输入输出占了同一块内存");
        }
    }
    if (audio == nullptr) return fail("没有声音");
    const auto* wave = static_cast<const float*>(audio->data);
    // 每个状态出一份力，权重各不相同。
    double memory = 0.0;
    for (std::size_t i = 0; i < inputCount; ++i) {
        if (inputs[i] == audio) continue;
        const std::size_t n = elements(inputs[i]->shape);
        memory += static_cast<double>(i + 1) * (read(*inputs[i], 0) + read(*inputs[i], n - 1));
    }
    for (std::size_t o = 0; o < outputCount; ++o) {
        const Port& port = session->outputs[o];
        if (port.name != outputNames[o] || port.shape != outputs[o]->shape || port.type != outputs[o]->type) return fail("输出对不上");
        const std::size_t n = elements(port.shape);
        if (port.name.find("feat") != std::string::npos) {
            auto* rows = static_cast<float*>(outputs[o]->data);
            for (std::size_t i = 0; i < n; ++i) {
                // 每一行听的是它自己那 400 个样本：最后一行正好用到借看的 80 个。
                const std::size_t row = i / 768;
                const std::size_t column = i % 768;
                rows[i] = static_cast<float>(static_cast<double>(wave[row * 320 + column % 400]) + 0.001 * memory + 0.0001 * static_cast<double>(column));
            }
            if (turn == session->nanAt) rows[n / 2] = std::numeric_limits<float>::quiet_NaN();
            continue;
        }
        if (port.source >= inputCount) return fail("不知道这个状态从哪来");
        const Value* old = inputs[port.source];
        for (std::size_t i = 0; i < n; ++i) {
            if (port.type == kInt64) {
                static_cast<std::int64_t*>(outputs[o]->data)[i] = static_cast<const std::int64_t*>(old->data)[i] + 15;
            } else {
                const double heard = static_cast<double>(wave[(i * 7 + port.source) % 4800]);
                static_cast<float*>(outputs[o]->data)[i] = static_cast<float>(0.5 * read(*old, i) + 0.25 * heard + 0.01 * static_cast<double>(port.source + 1));
            }
        }
        if (turn == session->rotAt && port.type == kFloat) static_cast<float*>(outputs[o]->data)[n - 1] = std::numeric_limits<float>::infinity();
    }
    return nullptr;
}

template <typename Thing>
void release(Thing* thing) { delete thing; }

/** 和真的一样是一张指针表；没用到的格子留空。 */
struct Table {
    std::array<void*, 318> slots{};
    Table() {
        const auto put = [&](std::size_t slot, auto* function) { std::memcpy(&slots[slot], &function, sizeof(void*)); };
        put(2, &errorMessage);
        put(3, &createEnv);
        put(7, &createSession);
        put(9, &run);
        put(10, &make<SessionOptions>);
        put(22, &setOption);
        put(23, &setOption);
        put(24, &setOption);
        put(25, &setOption);
        put(30, &inputCount);
        put(31, &outputCount);
        put(33, &inputType);
        put(34, &outputType);
        put(36, &inputName);
        put(37, &outputName);
        put(49, &createTensor);
        put(55, &asTensor);
        put(56, &typeOf);
        put(60, &elementType);
        put(61, &rankOf);
        put(62, &shapeOf);
        put(69, &createCpuMemory);
        put(76, &allocatorFree);
        put(78, &defaultAllocator);
        put(92, &release<Env>);
        put(93, &release<Status>);
        put(94, &release<MemoryInfo>);
        put(95, &release<Session>);
        put(96, &release<Value>);
        put(98, &release<TypeInfo>);
        put(100, &release<SessionOptions>);
        put(130, &addConfig);
    }
};

const void* getApi(std::uint32_t version) {
    static const Table table;
    return version == kApiVersion ? table.slots.data() : nullptr;
}
const char* versionString() { return "1.22.0"; }

const Base kBase{&getApi, &versionString};

}  // namespace

long mockAlive() { return alive.load(); }
long mockCalls() { return calls.load(); }
void mockFailAt(long call) {
    calls = 0;
    failAt = call;
}

extern "C" __attribute__((visibility("default"))) const whale_ort::Base* OrtGetApiBase() { return &kBase; }
