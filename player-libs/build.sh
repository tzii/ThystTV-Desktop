#!/usr/bin/env bash
# Builds avcodec-62.dll and avfilter-11.dll for the player, in an MSYS2 UCRT64 shell:
#   pacman -S --needed git make diffutils mingw-w64-ucrt-x86_64-{gcc,nasm,meson,ninja,pkgconf}
#   bash player-libs/build.sh build/player-libs
# They replace the ones in mediamp-mpv-runtime-windows-x64 0.6.0. Same sources and settings as there
# (https://github.com/open-ani/mediamp/tree/v0.6.0/mediamp-ffmpeg), plus what EXTRA names.
# The sources stay in a new folder under /tmp.
set -euo pipefail
FFMPEG=449453a9713aa1af31a12e148fb0caba80ed02d7 # release/8.0
DAV1D=54706fc6bc0cdecab7e9593974a4039cc038fca7  # 1.5.4
# Twitch's captions, and evening out the sound.
EXTRA=(--enable-decoder=ccaption --enable-filter=acompressor)

mkdir -p "$1"
out="$(cd "$1" && pwd)"
work="$(mktemp -d)"

# The Git data stays outside the sources. Otherwise FFmpeg takes the commit for its version number.
fetch() { # folder, repository, commit
    mkdir "$work/$1"
    git init -q --bare "$work/$1.git"
    git --git-dir="$work/$1.git" fetch -q --depth 1 "$2" "$3"
    git --git-dir="$work/$1.git" --work-tree="$work/$1" -c core.bare=false -c core.autocrlf=false checkout -q -f FETCH_HEAD
}
fetch dav1d https://github.com/videolan/dav1d.git "$DAV1D"
fetch ffmpeg https://github.com/FFmpeg/FFmpeg.git "$FFMPEG"

meson setup "$work/dav1d/build" "$work/dav1d" --prefix="$work/deps" --libdir=lib --buildtype=release \
    --default-library=static -Denable_tools=false -Denable_tests=false -Denable_examples=false --wrap-mode=nodownload
meson install -C "$work/dav1d/build" --quiet

cd "$work/ffmpeg"
hwaccels=
for codec in h264 hevc vp9 av1 mpeg2 vc1 wmv3; do hwaccels+="${codec}_d3d11va,${codec}_d3d11va2,"; done
PKG_CONFIG_PATH="$work/deps/lib/pkgconfig" ./configure --prefix=/player-libs --arch=x86_64 --target-os=mingw32 \
    --disable-static --enable-shared --disable-programs --disable-doc --disable-debug --disable-autodetect --disable-everything \
    --enable-swresample --enable-swscale --enable-d3d11va --enable-libdav1d \
    --enable-decoder=h264,hevc,av1,vp9,mpeg4,mpeg2video,vc1,wmv1,wmv2,wmv3,msmpeg4v3,rv30,rv40,wrapped_avframe,libdav1d \
    --enable-decoder=aac,aac_latm,opus,mp2,mp3,flac,ac3,eac3,dca,truehd,vorbis,alac,wmav1,wmav2,wmapro,cook,sipr,atrac3 \
    --enable-decoder=pcm_s16le,pcm_s16be,pcm_s24le,pcm_u8,pcm_bluray,adpcm_ms,adpcm_ima_wav \
    --enable-decoder=ass,ssa,srt,subrip,text,webvtt,movtext,pgssub,dvdsub,sami,microdvd \
    --enable-encoder=mpeg4,aac,srt \
    --enable-muxer=mp4,matroska,mpegts \
    --enable-demuxer=mpegts,mov,matroska,flac,mp3,ogg,aac,concat,asf,avi,rm,ass,srt,webvtt,vobsub,sami,microdvd,hls \
    --enable-protocol=file,pipe,concat,crypto,udp,tcp,http,httpproxy \
    --enable-parser=h264,hevc,av1,vp9,aac,aac_latm,ac3,dca,mlp,opus,mpegaudio,mpegvideo,vc1,flac,vorbis \
    --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc \
    --enable-filter=aresample,scale,concat,color,sine,testsrc2,anull,null \
    --enable-indev=lavfi --enable-hwaccel="${hwaccels%,}" "${EXTRA[@]}" || { tail -n 30 ffbuild/config.log; exit 1; }
make -j"$(nproc)"
make install DESTDIR="$work/installed" > /dev/null

for name in avcodec-62 avfilter-11; do
    dll="$(find "$work/installed" -name "$name.dll")"
    # Nothing that Windows or the player doesn't already have.
    foreign="$(objdump -p "$dll" | sed -n 's/.*DLL Name: //p' | tr -d '\r' | grep -viE '^(kernel32|api-ms-win-crt-.*|avutil-60|swresample-6|swscale-9)\.dll$' || true)"
    test -z "$foreign" || { echo "$name.dll needs $foreign"; exit 1; }
    cp "$dll" "$out/"
done
cp COPYING.LGPLv2.1 "$out/FFMPEG-LICENSE.txt"
cp "$work/dav1d/COPYING" "$out/DAV1D-LICENSE.txt"
ls -l "$out"
