/* 极小的 JNI 包装：直接调用系统/内置 libopus.so（ARMv7），替代 Concentus 纯 Java 编码器。
 * 背景：CC10 的 Android 8.1 ART JIT 会把 Concentus 的定点运算编译错（断言崩溃 / 输出错误），
 * 解释执行又慢 20 倍，所以编解码都改走原生 libopus。 */
#include "jni.h"
#include <stdint.h>
#include <stddef.h>

typedef struct OpusEncoder OpusEncoder;
typedef struct OpusDecoder OpusDecoder;

extern OpusEncoder *opus_encoder_create(int32_t Fs, int channels, int application, int *error);
extern int opus_encoder_ctl(OpusEncoder *st, int request, ...);
extern int32_t opus_encode(OpusEncoder *st, const int16_t *pcm, int frame_size, unsigned char *data, int32_t max_data_bytes);
extern void opus_encoder_destroy(OpusEncoder *st);
extern OpusDecoder *opus_decoder_create(int32_t Fs, int channels, int *error);
extern int opus_decoder_ctl(OpusDecoder *st, int request, ...);
extern int opus_decode(OpusDecoder *st, const unsigned char *data, int32_t len, int16_t *pcm, int frame_size, int decode_fec);
extern void opus_decoder_destroy(OpusDecoder *st);
extern const char *opus_get_version_string(void);

JNIEXPORT jstring JNICALL Java_com_cc10_assistant_OpusCodec_nativeVersion(JNIEnv *env, jclass cls) {
    const char *v = opus_get_version_string();
    return (*env)->NewStringUTF(env, v ? v : "?");
}

JNIEXPORT jlong JNICALL Java_com_cc10_assistant_OpusCodec_nativeCreateEncoder(JNIEnv *env, jclass cls, jint fs, jint ch, jint app) {
    int err = -1;
    OpusEncoder *st = opus_encoder_create((int32_t) fs, (int) ch, (int) app, &err);
    if (st == 0 || err != 0) return 0;
    return (jlong) (intptr_t) st;
}

JNIEXPORT jint JNICALL Java_com_cc10_assistant_OpusCodec_nativeCtl(JNIEnv *env, jclass cls, jlong h, jint req, jint val) {
    OpusEncoder *st = (OpusEncoder *) (intptr_t) h;
    if (st == 0) return -1;
    return (jint) opus_encoder_ctl(st, (int) req, (int) val);
}

JNIEXPORT jint JNICALL Java_com_cc10_assistant_OpusCodec_nativeEncode(JNIEnv *env, jclass cls, jlong h, jshortArray pcmArr, jint frame, jbyteArray outArr, jint maxOut) {
    OpusEncoder *st = (OpusEncoder *) (intptr_t) h;
    if (st == 0) return -100;
    jshort *pcm = (*env)->GetShortArrayElements(env, pcmArr, 0);
    if (pcm == 0) return -101;
    jbyte *out = (*env)->GetByteArrayElements(env, outArr, 0);
    if (out == 0) { (*env)->ReleaseShortArrayElements(env, pcmArr, pcm, JNI_ABORT); return -102; }
    int32_t n = opus_encode(st, (const int16_t *) pcm, (int) frame, (unsigned char *) out, (int32_t) maxOut);
    (*env)->ReleaseByteArrayElements(env, outArr, out, 0);
    (*env)->ReleaseShortArrayElements(env, pcmArr, pcm, JNI_ABORT);
    return (jint) n;
}

JNIEXPORT void JNICALL Java_com_cc10_assistant_OpusCodec_nativeDestroyEncoder(JNIEnv *env, jclass cls, jlong h) {
    OpusEncoder *st = (OpusEncoder *) (intptr_t) h;
    if (st != 0) opus_encoder_destroy(st);
}

JNIEXPORT jlong JNICALL Java_com_cc10_assistant_OpusCodec_nativeCreateDecoder(JNIEnv *env, jclass cls, jint fs, jint ch) {
    int err = -1;
    OpusDecoder *st = opus_decoder_create((int32_t) fs, (int) ch, &err);
    if (st == 0 || err != 0) return 0;
    return (jlong) (intptr_t) st;
}

JNIEXPORT jint JNICALL Java_com_cc10_assistant_OpusCodec_nativeDecode(JNIEnv *env, jclass cls, jlong h, jbyteArray pktArr, jint pktLen, jshortArray pcmArr, jint frame) {
    OpusDecoder *st = (OpusDecoder *) (intptr_t) h;
    if (st == 0) return -100;
    jbyte *pkt = (*env)->GetByteArrayElements(env, pktArr, 0);
    if (pkt == 0) return -101;
    jshort *pcm = (*env)->GetShortArrayElements(env, pcmArr, 0);
    if (pcm == 0) { (*env)->ReleaseByteArrayElements(env, pktArr, pkt, JNI_ABORT); return -102; }
    int n = opus_decode(st, (const unsigned char *) pkt, (int32_t) pktLen, (int16_t *) pcm, (int) frame, 0);
    (*env)->ReleaseShortArrayElements(env, pcmArr, pcm, 0);
    (*env)->ReleaseByteArrayElements(env, pktArr, pkt, JNI_ABORT);
    return (jint) n;
}

JNIEXPORT void JNICALL Java_com_cc10_assistant_OpusCodec_nativeDestroyDecoder(JNIEnv *env, jclass cls, jlong h) {
    OpusDecoder *st = (OpusDecoder *) (intptr_t) h;
    if (st != 0) opus_decoder_destroy(st);
}
