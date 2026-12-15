#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "rnnoise.h"

/*
 * RNNoise JNI 桥（v2，mono 48 kHz in/out），与官方 Xiph RNNoise v0.2 源码编进同一个 librnnoise.so。
 * 链路位置：麦克风输入 → RNNoise（轻降噪）→ RVC → 机架。
 *
 * 【量程：单层缩放，只在这里做】
 * 官方 rnnoise_process_frame 要求输入 / 输出都在 int16 量程（±32768）。Kotlin 侧传入 / 取回的是 -1~1 float，
 * 因此进入时 ×RNN_SCALE、输出时 ×(1/RNN_SCALE)，**只在 C 层做一次**；Kotlin 层（RNNoiseDenoiser.kt）不得再缩放，
 * 否则会双重缩放（±32768² → 爆音）。
 *
 * 【实时线程零分配】
 * - 句柄直接以 jlong 传入，不再每次 GetObjectClass / GetFieldID；
 * - 输入用 GetFloatArrayRegion 分段拷进上下文里预分配的 scratch，输出逐帧 SetFloatArrayRegion 写回，
 *   不调用可能整段复制 Java 数组的 Get/ReleaseFloatArrayElements；
 * - reset 用 rnnoise_init(st, NULL) 原地重置，不 free / malloc。
 */

#define FRAME 480          /* RNNoise v0.2: 480 samples @ 48 kHz (10 ms) */
#define IN_CHUNK 1024      /* 每次从 Java 拷入的输入分段大小 */
#define RNN_SCALE 32768.0f
#define RNN_INV_SCALE (1.0f / 32768.0f)

typedef struct {
    DenoiseState *st;
    float frame[FRAME];    /* 累积到一帧的 int16 量程输入，处理后原地成为输出 */
    float out[FRAME];      /* 还原为 -1~1 float 后写回 Java 的输出帧 */
    float in[IN_CHUNK];    /* 输入分段 scratch */
    int fill;
} RnnCtx;

JNIEXPORT jlong JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeCreate(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (rnnoise_get_frame_size() != FRAME) return 0;
    RnnCtx *c = (RnnCtx *)calloc(1, sizeof(RnnCtx));
    if (!c) return 0;
    c->st = rnnoise_create(NULL);
    if (!c->st) { free(c); return 0; }
    return (jlong)(intptr_t)c;
}

JNIEXPORT void JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeDestroy(JNIEnv *env, jobject thiz, jlong ptr) {
    (void)env; (void)thiz;
    RnnCtx *c = (RnnCtx *)(intptr_t)ptr;
    if (!c) return;
    if (c->st) rnnoise_destroy(c->st);
    free(c);
}

JNIEXPORT void JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeReset(JNIEnv *env, jobject thiz, jlong ptr) {
    (void)env; (void)thiz;
    RnnCtx *c = (RnnCtx *)(intptr_t)ptr;
    if (!c || !c->st) return;
    rnnoise_init(c->st, NULL); /* 原地重置为内置模型初始状态，零分配 */
    c->fill = 0;
}

/*
 * jin / jout：mono float PCM @48 kHz（-1~1 量程），len 任意；内部按 480 帧批处理，
 * 不足一帧的尾巴留在上下文里等下一次。返回本次写入 jout 的样本数（480 的整数倍），
 * jout 容量不足时停止输出并返回已写入数（剩余输入仍被消费，保持流连续）。
 */
JNIEXPORT jint JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeProcess(JNIEnv *env, jobject thiz, jlong ptr,
        jfloatArray jin, jint len, jfloatArray jout) {
    (void)thiz;
    RnnCtx *c = (RnnCtx *)(intptr_t)ptr;
    if (!c || !c->st || jin == NULL || jout == NULL || len < 0) return -1;
    const jsize inCap = (*env)->GetArrayLength(env, jin);
    const jsize outCap = (*env)->GetArrayLength(env, jout);
    if (len > inCap) len = inCap;
    jint produced = 0;
    jint offset = 0;
    while (offset < len) {
        jint chunk = len - offset;
        if (chunk > IN_CHUNK) chunk = IN_CHUNK;
        (*env)->GetFloatArrayRegion(env, jin, offset, chunk, c->in);
        for (jint i = 0; i < chunk; i++) {
            c->frame[c->fill++] = c->in[i] * RNN_SCALE;
            if (c->fill == FRAME) {
                rnnoise_process_frame(c->st, c->frame, c->frame);
                c->fill = 0;
                if (produced + FRAME <= outCap) {
                    for (int k = 0; k < FRAME; k++) c->out[k] = c->frame[k] * RNN_INV_SCALE;
                    (*env)->SetFloatArrayRegion(env, jout, produced, FRAME, c->out);
                    produced += FRAME;
                }
            }
        }
        offset += chunk;
    }
    return produced;
}

JNIEXPORT jint JNICALL
Java_com_rvc_app_RNNoiseDenoiser_nativeFrameSize(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)FRAME;
}
