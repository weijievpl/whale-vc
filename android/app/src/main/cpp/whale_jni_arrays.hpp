/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <jni.h>

/** libwhale_dsp.so 各 JNI 桥共用的数组借用（T-122 起用于热路径，T-130 起机架也用）。 */
namespace whale_jni {

/**
 * 借出 Java 数组的直接指针，析构时归还。持有期间不得再调其他 JNI 函数、不得阻塞，
 * 所以全部长度校验都在借用之前做完。只读数组用 JNI_ABORT 归还（不写回）。
 */
class BorrowedFloats {
public:
    BorrowedFloats(JNIEnv* env, jfloatArray array, jint releaseMode) noexcept
        : env_(env), array_(array), releaseMode_(releaseMode),
          data_(array == nullptr ? nullptr
                                 : static_cast<float*>(env->GetPrimitiveArrayCritical(array, nullptr))) {}
    ~BorrowedFloats() {
        if (data_ != nullptr) env_->ReleasePrimitiveArrayCritical(array_, data_, releaseMode_);
    }
    BorrowedFloats(const BorrowedFloats&) = delete;
    BorrowedFloats& operator=(const BorrowedFloats&) = delete;

    float* get() const noexcept { return data_; }

private:
    JNIEnv* env_;
    jfloatArray array_;
    jint releaseMode_;
    float* data_;
};

/** 空引用按 −1 处理，后面的长度校验自然不通过。 */
inline jsize lengthOf(JNIEnv* env, jarray array) noexcept {
    return array == nullptr ? -1 : env->GetArrayLength(array);
}

}  // namespace whale_jni
