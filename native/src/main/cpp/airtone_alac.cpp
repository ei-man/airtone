// JNI bindings for Apple's reference ALAC encoder.
//
// RAOP requires exactly `frameSize` (352) frames per encoded packet, 16-bit
// signed interleaved stereo at the receiver's advertised rate. Input and
// output both travel through direct ByteBuffers so the audio thread never
// allocates or copies through the JVM heap.

#include <jni.h>
#include <android/log.h>
#include <cstdlib>
#include <cstring>
#include <new>

#include "ALACEncoder.h"
#include "ALACAudioTypes.h"
#include "EndianPortable.h"

#define LOG_TAG "AirTone/alac"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct AlacCtx {
    ALACEncoder *encoder = nullptr;
    AudioFormatDescription inputFormat{};
    AudioFormatDescription outputFormat{};
    int32_t maxInputBytes = 0;
    int32_t maxOutputBytes = 0;
};

// ALAC encodes bit depth in the output format flags: 16->1, 20->2, 24->3, 32->4.
uint32_t formatFlagsForBitDepth(uint32_t bitDepth) {
    switch (bitDepth) {
        case 16: return 1;
        case 20: return 2;
        case 24: return 3;
        case 32: return 4;
        default: return 0;
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_airtone_dsp_AlacEncoder_nativeCreate(
        JNIEnv *, jobject, jint frameSize, jint sampleRate, jint channels, jint bitDepth) {

    const uint32_t flags = formatFlagsForBitDepth(static_cast<uint32_t>(bitDepth));
    if (flags == 0 || channels <= 0 || frameSize <= 0) {
        LOGE("unsupported ALAC params: frameSize=%d rate=%d ch=%d depth=%d",
             frameSize, sampleRate, channels, bitDepth);
        return 0;
    }

    auto *ctx = new(std::nothrow) AlacCtx();
    if (ctx == nullptr) return 0;

    const uint32_t bytesPerFrame =
            static_cast<uint32_t>(channels) * (static_cast<uint32_t>(bitDepth) / 8);

    // Native-endian signed integer PCM in.
    ctx->inputFormat.mSampleRate = static_cast<alac_float64_t>(sampleRate);
    ctx->inputFormat.mFormatID = kALACFormatLinearPCM;
    ctx->inputFormat.mFormatFlags = kALACFormatFlagIsSignedInteger | kALACFormatFlagsNativeEndian;
    ctx->inputFormat.mBytesPerPacket = bytesPerFrame;
    ctx->inputFormat.mFramesPerPacket = 1;
    ctx->inputFormat.mBytesPerFrame = bytesPerFrame;
    ctx->inputFormat.mChannelsPerFrame = static_cast<uint32_t>(channels);
    ctx->inputFormat.mBitsPerChannel = static_cast<uint32_t>(bitDepth);
    ctx->inputFormat.mReserved = 0;

    // ALAC out. Byte/bit counts are zero: they are variable per packet.
    ctx->outputFormat.mSampleRate = static_cast<alac_float64_t>(sampleRate);
    ctx->outputFormat.mFormatID = kALACFormatAppleLossless;
    ctx->outputFormat.mFormatFlags = flags;
    ctx->outputFormat.mBytesPerPacket = 0;
    ctx->outputFormat.mFramesPerPacket = static_cast<uint32_t>(frameSize);
    ctx->outputFormat.mBytesPerFrame = 0;
    ctx->outputFormat.mChannelsPerFrame = static_cast<uint32_t>(channels);
    ctx->outputFormat.mBitsPerChannel = 0;
    ctx->outputFormat.mReserved = 0;

    ctx->encoder = new(std::nothrow) ALACEncoder();
    if (ctx->encoder == nullptr) {
        delete ctx;
        return 0;
    }

    // Must precede InitializeEncoder.
    ctx->encoder->SetFrameSize(static_cast<uint32_t>(frameSize));
    const int32_t status = ctx->encoder->InitializeEncoder(ctx->outputFormat);
    if (status != 0) {
        LOGE("InitializeEncoder failed: %d", status);
        delete ctx->encoder;
        delete ctx;
        return 0;
    }

    ctx->maxInputBytes = static_cast<int32_t>(frameSize * bytesPerFrame);
    // The encoder's own bound (ALACEncoder::InitializeEncoder), not the escape
    // frame's size: it writes the compressed attempt in full before deciding
    // to escape, and its bit writer does no bounds checking.
    ctx->maxOutputBytes = frameSize * channels * ((10 + 32) / 8) + 1;

    return reinterpret_cast<jlong>(ctx);
}

// Returns encoded byte count, or a negative value on failure.
JNIEXPORT jint JNICALL
Java_com_airtone_dsp_AlacEncoder_nativeEncode(
        JNIEnv *env, jobject, jlong handle,
        jobject inBuf, jint inBytes, jobject outBuf) {

    auto *ctx = reinterpret_cast<AlacCtx *>(handle);
    if (ctx == nullptr || ctx->encoder == nullptr) return -1;

    auto *in = static_cast<unsigned char *>(env->GetDirectBufferAddress(inBuf));
    auto *out = static_cast<unsigned char *>(env->GetDirectBufferAddress(outBuf));
    if (in == nullptr || out == nullptr) return -2;

    if (env->GetDirectBufferCapacity(outBuf) < ctx->maxOutputBytes) return -3;
    if (inBytes < 0 || inBytes > ctx->maxInputBytes
        || env->GetDirectBufferCapacity(inBuf) < inBytes) return -5;

    int32_t numBytes = inBytes;
    const int32_t status = ctx->encoder->Encode(
            ctx->inputFormat, ctx->outputFormat, in, out, &numBytes);
    if (status != 0) {
        LOGE("Encode failed: %d", status);
        return -4;
    }
    return numBytes;
}

// ALACSpecificConfig, in the field order RAOP's SDP `a=fmtp:` line expects:
// frameLength, compatibleVersion, bitDepth, pb, mb, kb, numChannels, maxRun,
// maxFrameBytes, avgBitRate, sampleRate.
//
// GetConfig returns the struct in big-endian, because it is designed to be
// written straight into an 'alac' magic cookie. The SDP line needs plain
// decimal host values, so the multi-byte fields are swapped back here. The
// single-byte fields have no byte order and must not be touched.
JNIEXPORT jintArray JNICALL
Java_com_airtone_dsp_AlacEncoder_nativeConfig(JNIEnv *env, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<AlacCtx *>(handle);
    if (ctx == nullptr || ctx->encoder == nullptr) return nullptr;

    ALACSpecificConfig config{};
    ctx->encoder->GetConfig(config);

    jint values[11] = {
            static_cast<jint>(Swap32BtoN(config.frameLength)),
            static_cast<jint>(config.compatibleVersion),
            static_cast<jint>(config.bitDepth),
            static_cast<jint>(config.pb),
            static_cast<jint>(config.mb),
            static_cast<jint>(config.kb),
            static_cast<jint>(config.numChannels),
            static_cast<jint>(Swap16BtoN(config.maxRun)),
            static_cast<jint>(Swap32BtoN(config.maxFrameBytes)),
            static_cast<jint>(Swap32BtoN(config.avgBitRate)),
            static_cast<jint>(Swap32BtoN(config.sampleRate)),
    };

    jintArray result = env->NewIntArray(11);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, 11, values);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_airtone_dsp_AlacEncoder_nativeMaxOutputBytes(JNIEnv *, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<AlacCtx *>(handle);
    return ctx == nullptr ? -1 : ctx->maxOutputBytes;
}

JNIEXPORT void JNICALL
Java_com_airtone_dsp_AlacEncoder_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<AlacCtx *>(handle);
    if (ctx == nullptr) return;
    if (ctx->encoder != nullptr) {
        ctx->encoder->Finish();
        delete ctx->encoder;
    }
    delete ctx;
}

} // extern "C"
