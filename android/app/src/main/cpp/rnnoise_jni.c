#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include "rnnoise.h"

#define FRAME 480  /* RNNoise v0.2: 480 samples @ 48kHz (10ms) */

/*
 * RNNoise JNI bridge (v1, mono, 48kHz in/out).
 * 链路位置: 麦克风输入 → RNNoise(轻降噪) → RVC → 机架。
 * 采样率不匹配时由 Kotlin 侧重采样; 这里固定 48k。
 */
typedef struct {
    DenoiseState *st;
    float      inbuf[FRAME];
    int        inlen;
} RnnCtx;

static inline jlong ctx_ptr(JNIEnv *env, jobject thiz) {
    jclass cls = (*env)->GetObjectClass(env, thiz);
    jfieldID fid = (*env)->GetFieldID(env, cls, "nativePtr", "J");
    return (*env)->GetLongField(env, thiz, fid);
}

JNIEXPORT jlong JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeCreate(JNIEnv *env, jobject thiz) {
    RnnCtx *c = (RnnCtx*)calloc(1, sizeof(RnnCtx));
    if (!c) return 0;
    c->st = rnnoise_create(NULL);
    if (!c->st) { free(c); return 0; }
    return (jlong)(intptr_t)c;
}

JNIEXPORT void JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeDestroy(JNIEnv *env, jobject thiz) {
    RnnCtx *c = (RnnCtx*)(intptr_t)ctx_ptr(env, thiz);
    if (!c) return;
    if (c->st) rnnoise_destroy(c->st);
    free(c);
}

JNIEXPORT void JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeReset(JNIEnv *env, jobject thiz) {
    RnnCtx *c = (RnnCtx*)(intptr_t)ctx_ptr(env, thiz);
    if (!c || !c->st) return;
    rnnoise_destroy(c->st);
    c->st = rnnoise_create(NULL);
    c->inlen = 0;
}

/* in48/out48: mono float PCM @48kHz, len 任意; 内部按 480 帧批处理 */
JNIEXPORT jint JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeProcess(JNIEnv *env, jobject thiz,
        jfloatArray jin, jint len, jfloatArray jout) {
    RnnCtx *c = (RnnCtx*)(intptr_t)ctx_ptr(env, thiz);
    if (!c || !c->st) return -1;
    jfloat *in  = (*env)->GetFloatArrayElements(env, jin, NULL);
    jfloat *out = (*env)->GetFloatArrayElements(env, jout, NULL);
    int produced = 0;
    for (int i = 0; i < len; i++) {
        /* 【v0.3.3 关键修复：RNNoise 的量程契约是 int16（±32768），不是 float -1~1】
         * 官方 rnnoise_process_frame 的注释明确写：
         *   "The input and output MUST be in the 16-bit range"
         * 如果直接喂 -1~1 的归一化 float，RNNoise 内部的
         * pitch/VAD 网络会把它们当成"几乎静音的极小信号"，
         * 然后按 int16 量程去重建输出 —— 结果被放大几百倍。
         * 真机实测 pk 恰好收敛到 128.0，正是这类量程错配的典型特征。
         * 修法：进来先 ×32768，出去再 ÷32768，与官方约定一致。 */
        c->inbuf[c->inlen++] = in[i] * 32768.0f;
        if (c->inlen == FRAME) {
            rnnoise_process_frame(c->st, c->inbuf, c->inbuf);
            for (int k = 0; k < FRAME; k++) out[produced + k] = c->inbuf[k] / 32768.0f;
            produced += FRAME;
            c->inlen = 0;
        }
    }
    (*env)->ReleaseFloatArrayElements(env, jin, in, JNI_ABORT);
    (*env)->ReleaseFloatArrayElements(env, jout, out, 0);
    return produced;
}

JNIEXPORT jint JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeFrameSize(JNIEnv *env, jobject thiz) {
    return (jint)FRAME;
}
