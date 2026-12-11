// JNI bindings for libsamplerate, which also corrects drift: the caller nudges
// the ratio by a few ppm, and the sinc converters follow without clicks.

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <new>

#include "samplerate.h"

#define LOG_TAG "AirTone/resampler"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct ResamplerCtx {
    SRC_STATE *state = nullptr;
    int channels = 0;
};

} // namespace

extern "C" {

// quality: 0 = SRC_SINC_BEST_QUALITY, 1 = SRC_SINC_MEDIUM_QUALITY,
//          2 = SRC_SINC_FASTEST. Anything else is rejected -- the lossy
//          converters (linear, zero-order-hold) are deliberately unreachable.
JNIEXPORT jlong JNICALL
Java_com_airtone_dsp_Resampler_nativeCreate(JNIEnv *, jobject, jint channels, jint quality) {
    if (channels <= 0) return 0;
    int converter;
    switch (quality) {
        case 0: converter = SRC_SINC_BEST_QUALITY; break;
        case 1: converter = SRC_SINC_MEDIUM_QUALITY; break;
        case 2: converter = SRC_SINC_FASTEST; break;
        default:
            LOGE("unsupported resampler quality: %d", quality);
            return 0;
    }

    int error = 0;
    SRC_STATE *state = src_new(converter, channels, &error);
    if (state == nullptr) {
        LOGE("src_new failed: %s", src_strerror(error));
        return 0;
    }
    auto *ctx = new(std::nothrow) ResamplerCtx{state, channels};
    if (ctx == nullptr) {
        src_delete(state);
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

// Processes interleaved float frames. Returns input frames consumed in the
// high 32 bits and output frames produced in the low 32 bits, or -1 on error.
JNIEXPORT jlong JNICALL
Java_com_airtone_dsp_Resampler_nativeProcess(
        JNIEnv *env, jobject, jlong handle,
        jobject inBuf, jint inFrames,
        jobject outBuf, jint outFrameCapacity,
        jdouble ratio, jboolean endOfInput) {

    auto *ctx = reinterpret_cast<ResamplerCtx *>(handle);
    if (ctx == nullptr || ctx->state == nullptr) return -1;
    if (inFrames < 0 || outFrameCapacity < 0) return -1;

    auto *in = static_cast<float *>(env->GetDirectBufferAddress(inBuf));
    auto *out = static_cast<float *>(env->GetDirectBufferAddress(outBuf));
    if (in == nullptr || out == nullptr) return -1;

    const jlong bytesPerFrame = static_cast<jlong>(ctx->channels) * static_cast<jlong>(sizeof(float));
    if (env->GetDirectBufferCapacity(inBuf) < static_cast<jlong>(inFrames) * bytesPerFrame) return -1;
    if (env->GetDirectBufferCapacity(outBuf) < static_cast<jlong>(outFrameCapacity) * bytesPerFrame) return -1;

    SRC_DATA data{};
    data.data_in = in;
    data.data_out = out;
    data.input_frames = inFrames;
    data.output_frames = outFrameCapacity;
    data.end_of_input = endOfInput ? 1 : 0;
    data.src_ratio = ratio;

    const int error = src_process(ctx->state, &data);
    if (error != 0) {
        LOGE("src_process failed: %s", src_strerror(error));
        return -1;
    }

    return (static_cast<jlong>(data.input_frames_used) << 32) |
           (static_cast<jlong>(data.output_frames_gen) & 0xFFFFFFFFLL);
}

JNIEXPORT void JNICALL
Java_com_airtone_dsp_Resampler_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<ResamplerCtx *>(handle);
    if (ctx == nullptr) return;
    if (ctx->state != nullptr) src_delete(ctx->state);
    delete ctx;
}

} // extern "C"
