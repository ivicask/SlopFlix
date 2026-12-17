# FFmpeg in SlopFlix

The FFmpeg libraries in `../src/main/jniLibs` (`libnvcodec`, `libnvformat`, `libnvfilter`, `libnvutil`, `libnwscale`,
`libnwresample`) are FFmpeg **9.1** (tag `n9.1`, LGPL-2.1-or-later), built by `build-trim.sh`:

- the same configuration as Nova Video Player's "full" build
  ([ffmpeg-android-builder](https://github.com/nova-video-player/ffmpeg-android-builder-nobin), branch `v9_0`,
  `config_full.sh`), with Nova's patches in `patches/` (`atempo.patch`, `tls_verify_default.patch`);
- **minus** libopus (FFmpeg's own Opus decoder is used), libmysofa and every filter the Nova engine doesn't use
  (kept: abuffer, abuffersink, aformat, atempo, aresample, anull, buffer, buffersink, format, null, scale);
- linked with dav1d 1.5.5 (`libdav1d.so`, as shipped by Nova) and OpenSSL 3.5.10 (static, built from source);
- renamed as Nova does (`libav*` → `libnv*`, `libsw*` → `libnw*`, same length) by `rename.py`.

To rebuild: Android NDK 30, MSYS2 (or Linux) with make, pkg-config, perl and a host C compiler; FFmpeg `n9.1` with the
patches applied in `ffbuild/ffmpeg`, dav1d's headers in `ffbuild/dav1d`, then `build-trim.sh arm64` and
`build-trim.sh arm`, then `rename.py`. The paths at the top of `build-trim.sh` point at this machine's layout.
