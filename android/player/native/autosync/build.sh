#!/bin/bash
# Builds libslopsync.so (subtitle auto-sync's speech reader) for both ABIs against SlopFlix's own FFmpeg (the libnv*
# libraries in jniLibs, headers from the FFmpeg build: android/player/ffmpeg). Run from MSYS2 or Git Bash.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
NDK=${NDK:-/o/ANDROID/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64}
JNI=$HERE/../../src/main/jniLibs
FFINC=${FFINC:-/o/ANDROID/ffbuild}
for ABI in arm64-v8a armeabi-v7a; do
  case $ABI in
    arm64-v8a)   T=aarch64-linux-android21; F='' ;;
    armeabi-v7a) T=armv7a-linux-androideabi21; F='-march=armv7-a -mfpu=neon -mfloat-abi=softfp -mthumb' ;;
  esac
  "$NDK/bin/clang.exe" --target=$T $F -O2 -fPIC -shared -Wall -Wno-unused-parameter \
    -I"$FFINC/out-$ABI/include" "$HERE/speech_reader.c" -o "$JNI/$ABI/libslopsync.so" \
    -L"$JNI/$ABI" -lnvformat -lnvcodec -lnvutil -lnwresample -llog -lm \
    -Wl,-z,max-page-size=16384 -Wl,--no-undefined -Wl,-soname,libslopsync.so
  "$NDK/bin/llvm-strip.exe" --strip-unneeded "$JNI/$ABI/libslopsync.so"
  ls -la "$JNI/$ABI/libslopsync.so"
done
