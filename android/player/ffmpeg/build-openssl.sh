#!/bin/bash
# OpenSSL 3.5.10 (LTS), static, for FFmpeg's https (build-trim.sh). Replaces Nova's prebuilt 3.5.5. Run from MSYS2:
#   bash build-openssl.sh arm64   (then arm)
# Source: $TOP/openssl-3.5.10/openssl-3.5.10.tar.gz from github.com/openssl/openssl releases (sha256 809c7302...c456ca03).
# Output: $TOP/openssl-3.5.10/dist-<abi> (lib/libssl.a, lib/libcrypto.a, include).
set -e
ARCH=$1
TOP=/o/ANDROID/ffbuild
export ANDROID_NDK_ROOT=/o/ANDROID/Sdk/ndk/30.0.16248370
export PATH=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/windows-x86_64/bin:$PATH
case $ARCH in
  arm)   ABI=armeabi-v7a; T=android-arm ;;
  arm64) ABI=arm64-v8a; T=android-arm64 ;;
  *) echo "arm or arm64"; exit 1 ;;
esac
W=$TOP/openssl-3.5.10; OUT=$W/dist-$ABI; B=$W/obj-$ABI
rm -rf "$OUT" "$B"; mkdir -p "$B"
tar xzf "$W/openssl-3.5.10.tar.gz" -C "$B" --strip-components=1
cd "$B"
perl ./Configure $T -D__ANDROID_API__=21 no-shared no-tests no-docs no-apps no-module no-engine -fPIC --prefix="$OUT" --libdir=lib \
  > "$W/configure-$ABI.log" 2>&1 || { tail -30 "$W/configure-$ABI.log"; exit 1; }
make -j20 build_libs > "$W/make-$ABI.log" 2>&1 || { tail -40 "$W/make-$ABI.log"; exit 1; }
make install_dev >> "$W/make-$ABI.log" 2>&1
ls -la "$OUT/lib"
