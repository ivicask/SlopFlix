#!/bin/bash
# SlopFlix: Nova's "full" FFmpeg 9.1 build (ffmpeg-android-builder v9_0, config_full.sh) minus libopus, libmysofa and
# the filters Nova never uses. Run from MSYS2: build-trim.sh arm|arm64
set -e
ARCH=$1
TOP=/o/ANDROID/ffbuild
NDK=/o/ANDROID/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64
JNI=/o/ANDROID/plezy/android/player/src/main/jniLibs
SSL=/o/ANDROID/ffbuild/openssl-3.5.10
case $ARCH in
  arm)   ABI=armeabi-v7a; TARGET=armv7a-linux-androideabi21
         ACFLAGS='-march=armv7-a -mfpu=neon -mfloat-abi=softfp -mthumb'
         ALDFLAGS='-march=armv7-a -Wl,--fix-cortex-a8,-z,max-page-size=16384' ;;
  arm64) ABI=arm64-v8a; TARGET=aarch64-linux-android21; ACFLAGS=''; ALDFLAGS='-Wl,-z,max-page-size=16384' ;;
  *) echo "arm or arm64"; exit 1 ;;
esac
OUT=$TOP/out-$ABI
PC=$TOP/pc-$ABI
rm -rf "$OUT" "$TOP/obj-$ABI"; mkdir -p "$OUT" "$PC" "$TOP/obj-$ABI"
# dav1d: the libdav1d.so SlopFlix already ships, with dav1d's headers.
cat > "$PC/dav1d.pc" <<EOF
Name: dav1d
Description: AV1 decoder
Version: 1.5.5
Libs: -L$JNI/$ABI -ldav1d
Cflags: -I$TOP/dav1d/include
EOF
# OpenSSL 3.5.10 (LTS), static, built from source by build-openssl.sh (was Nova's prebuilt 3.5.5).
for n in openssl libssl libcrypto; do
cat > "$PC/$n.pc" <<EOF
Name: $n
Description: OpenSSL
Version: 3.5.10
Libs: -L$SSL/dist-$ABI/lib -lssl -lcrypto
Cflags: -I$SSL/dist-$ABI/include
EOF
done
export PKG_CONFIG_PATH="$PC" PKG_CONFIG_LIBDIR="$PC"
cd "$TOP/obj-$ABI"
"$TOP/ffmpeg/configure" \
  --cc="$NDK/bin/clang.exe --target=$TARGET" --cxx="$NDK/bin/clang++.exe --target=$TARGET" \
  --ld="$NDK/bin/clang.exe --target=$TARGET" \
  --nm="$NDK/bin/llvm-nm.exe" --ar="$NDK/bin/llvm-ar.exe" --ranlib="$NDK/bin/llvm-ranlib.exe" --strip="$NDK/bin/llvm-strip.exe" \
  --pkg-config=pkg-config --pkg-config-flags=--static \
  --sysroot="$NDK/sysroot" --enable-cross-compile --target-os=android --arch=$ARCH \
  --prefix="$OUT" \
  --extra-cflags="$ACFLAGS -fPIC -DPIC" --extra-ldflags="$ALDFLAGS" \
  --enable-shared --disable-static --disable-symver \
  --disable-ffmpeg --disable-ffplay --disable-ffprobe --disable-doc --disable-htmlpages --disable-manpages \
  --disable-podpages --disable-txtpages --disable-programs \
  --enable-swresample --enable-swscale --disable-bzlib --disable-muxers --disable-bsfs --disable-avdevice \
  --disable-devices --enable-demuxers --enable-parsers --enable-muxer=spdif --disable-encoders --enable-encoder=ac3 \
  --enable-decoders --disable-v4l2-m2m --enable-libdav1d --disable-vulkan --enable-openssl \
  --disable-filters \
  --enable-filter=abuffer,abuffersink,aformat,atempo,aresample,anull,buffer,buffersink,format,null,scale \
  > "$TOP/configure-$ABI.log" 2>&1 || { tail -30 "$TOP/configure-$ABI.log"; exit 1; }
make -j20 > "$TOP/make-$ABI.log" 2>&1 || { tail -40 "$TOP/make-$ABI.log"; exit 1; }
make install >> "$TOP/make-$ABI.log" 2>&1
ls -la "$OUT/lib"/*.so
