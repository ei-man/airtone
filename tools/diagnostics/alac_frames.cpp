// Encodes raw PCM into the ALAC frames the phone sends, for LiveReceiverTest's
// AIRTONE_LIVE_ALAC_FRAMES: Apple's reference encoder from native/, configured
// as native/src/main/cpp/airtone_alac.cpp configures it (352 frames, 16-bit
// stereo, 44.1 kHz). Input is 16-bit little-endian stereo; output is each frame
// as a big-endian u16 length followed by the frame.
//
//   C=native/src/main/cpp/third_party/alac/codec
//   g++ -O2 -DTARGET_RT_LITTLE_ENDIAN=1 -Wno-multichar -I$C tools/diagnostics/alac_frames.cpp \
//       $C/ALACEncoder.cpp -x c $C/ALACBitUtilities.c $C/EndianPortable.c \
//       $C/ag_enc.c $C/dp_enc.c $C/matrix_enc.c $C/ag_dec.c -o /tmp/alac_frames
//   ffmpeg -i song.flac -f s16le -ac 2 -ar 44100 /tmp/song.pcm
//   /tmp/alac_frames /tmp/song.pcm /tmp/song.alacframes
#include <cstdio>
#include <cstdint>
#include <vector>
#include "ALACEncoder.h"
#include "ALACAudioTypes.h"
int main(int argc, char** argv) {
    if (argc != 3) { fprintf(stderr, "usage: alac_frames in.pcm out.alacframes\n"); return 2; }
    FILE* in = fopen(argv[1], "rb"); FILE* out = fopen(argv[2], "wb");
    if (!in || !out) { perror("open"); return 1; }
    const uint32_t frameSize = 352, ch = 2, depth = 16, bpf = ch * depth / 8;
    AudioFormatDescription inF{}, outF{};
    inF.mSampleRate = 44100; inF.mFormatID = kALACFormatLinearPCM;
    inF.mFormatFlags = kALACFormatFlagIsSignedInteger | kALACFormatFlagsNativeEndian;
    inF.mBytesPerPacket = bpf; inF.mFramesPerPacket = 1; inF.mBytesPerFrame = bpf;
    inF.mChannelsPerFrame = ch; inF.mBitsPerChannel = depth;
    outF.mSampleRate = 44100; outF.mFormatID = kALACFormatAppleLossless; outF.mFormatFlags = 1;
    outF.mFramesPerPacket = frameSize; outF.mChannelsPerFrame = ch;
    ALACEncoder enc; enc.SetFrameSize(frameSize);
    if (enc.InitializeEncoder(outF) != 0) { fprintf(stderr, "init failed\n"); return 1; }
    std::vector<unsigned char> pcm(frameSize * bpf), buf(frameSize * bpf + 1024);
    long n = 0, bytes = 0;
    while (fread(pcm.data(), 1, pcm.size(), in) == pcm.size()) {
        int32_t sz = (int32_t)pcm.size();
        if (enc.Encode(inF, outF, pcm.data(), buf.data(), &sz) != 0) { fprintf(stderr, "encode failed\n"); return 1; }
        unsigned char len[2] = { (unsigned char)(sz >> 8), (unsigned char)sz };
        fwrite(len, 1, 2, out); fwrite(buf.data(), 1, sz, out); n++; bytes += sz;
    }
    fclose(out); printf("%ld frames, avg %ld bytes\n", n, n ? bytes / n : 0);
}
