// JNI bindings for libsamplerate.
//
// This is the drift-correction mechanism, not just a rate converter. The
// nominal ratio is fixed (e.g. 44100/48000), but the caller nudges it by a few
// parts per million every cycle so the output frame rate tracks the receiver's
// clock exactly. SRC_SINC_* converters interpolate the filter continuously
// across ratio changes, so these adjustments produce no clicks -- which is why
// a variable-ratio converter is used here rather than a fixed polyphase one.

#include <jni.h>
#include <android/log.h>
#include <new>

#include "samplerate.h"

#define LOG_TAG "AirTone/resampler"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {

// quality: 0 = SRC_SINC_BEST_QUALITY, 1 = SRC_SINC_MEDIUM_QUALITY,
//          2 = SRC_SINC_FASTEST. Anything else is rejected -- the lossy
//          converters (linear, zero-order-hold) are deliberately unreachable.
JNIEXPORT jlong JNICALL
Java_com_airtone_dsp_Resampler_nativeCreate(JNIEnv *, jobject, jint channels, jint quality) {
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
    return reinterpret_cast<jlong>(state);
}

// Processes interleaved float frames. Returns input frames consumed in the
// high 32 bits and output frames produced in the low 32 bits, or -1 on error.
JNIEXPORT jlong JNICALL
Java_com_airtone_dsp_Resampler_nativeProcess(
        JNIEnv *env, jobject, jlong handle,
        jobject inBuf, jint inFrames,
        jobject outBuf, jint outFrameCapacity,
        jdouble ratio, jboolean endOfInput) {

    auto *state = reinterpret_cast<SRC_STATE *>(handle);
    if (state == nullptr) return -1;

    auto *in = static_cast<float *>(env->GetDirectBufferAddress(inBuf));
    auto *out = static_cast<float *>(env->GetDirectBufferAddress(outBuf));
    if (in == nullptr || out == nullptr) return -1;

    SRC_DATA data{};
    data.data_in = in;
    data.data_out = out;
    data.input_frames = inFrames;
    data.output_frames = outFrameCapacity;
    data.end_of_input = endOfInput ? 1 : 0;
    data.src_ratio = ratio;

    const int error = src_process(state, &data);
    if (error != 0) {
        LOGE("src_process failed: %s", src_strerror(error));
        return -1;
    }

    return (static_cast<jlong>(data.input_frames_used) << 32) |
           (static_cast<jlong>(data.output_frames_gen) & 0xFFFFFFFFLL);
}

// Steps the ratio immediately instead of interpolating toward it over the next
// block. Used only when re-anchoring after a reconnect, never for drift trim.
JNIEXPORT jint JNICALL
Java_com_airtone_dsp_Resampler_nativeSetRatio(JNIEnv *, jobject, jlong handle, jdouble ratio) {
    auto *state = reinterpret_cast<SRC_STATE *>(handle);
    if (state == nullptr) return -1;
    return src_set_ratio(state, ratio);
}

JNIEXPORT jint JNICALL
Java_com_airtone_dsp_Resampler_nativeReset(JNIEnv *, jobject, jlong handle) {
    auto *state = reinterpret_cast<SRC_STATE *>(handle);
    if (state == nullptr) return -1;
    return src_reset(state);
}

JNIEXPORT void JNICALL
Java_com_airtone_dsp_Resampler_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    auto *state = reinterpret_cast<SRC_STATE *>(handle);
    if (state != nullptr) src_delete(state);
}

JNIEXPORT jstring JNICALL
Java_com_airtone_dsp_Resampler_nativeVersion(JNIEnv *env, jobject) {
    return env->NewStringUTF(src_get_version());
}

} // extern "C"
