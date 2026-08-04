/*
 * Hand-written replacement for libsamplerate's CMake-generated config.h.
 * Every value below is fixed and known for the Android ABIs we build
 * (arm64-v8a, armeabi-v7a, x86, x86_64) -- all little-endian, all with a
 * C99 libm and ELF visibility attributes.
 */
#ifndef AIRTONE_LIBSAMPLERATE_CONFIG_H
#define AIRTONE_LIBSAMPLERATE_CONFIG_H

#define PACKAGE "libsamplerate"
#define VERSION "0.2.2"

/* Rely on explicit clamping in the conversion helpers rather than assuming
 * saturating float->int behaviour. Correct on every ABI, marginally slower. */
#define CPU_CLIPS_NEGATIVE 0
#define CPU_CLIPS_POSITIVE 0

#define CPU_IS_BIG_ENDIAN 0
#define CPU_IS_LITTLE_ENDIAN 1

#define HAVE_ALARM 1
#define HAVE_ALSA 0
#define HAVE_FFTW3 0
#define HAVE_LRINT 1
#define HAVE_LRINTF 1
#define HAVE_SIGALRM 1
#define HAVE_SIGNAL 1
#define HAVE_SNDFILE 0
#define HAVE_STDBOOL_H 1
#define HAVE_STDINT_H 1
#define HAVE_SYS_TIMES_H 1
#define HAVE_UNISTD_H 1
#define HAVE_VISIBILITY 1

/* SRC_SINC_BEST_QUALITY is the converter this project actually uses; the
 * other two are kept for A/B testing and for a low-power fallback. */
#define ENABLE_SINC_BEST_CONVERTER 1
#define ENABLE_SINC_MEDIUM_CONVERTER 1
#define ENABLE_SINC_FAST_CONVERTER 1

#define SIZEOF_INT 4
#ifdef __LP64__
#define SIZEOF_LONG 8
#else
#define SIZEOF_LONG 4
#endif

#endif /* AIRTONE_LIBSAMPLERATE_CONFIG_H */
