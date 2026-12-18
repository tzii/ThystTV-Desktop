#!/usr/bin/env bash
set -euo pipefail
out="${1:-src/main/resources/fixture}"
mkdir -p "$out"
make() {
  local source=$1 rate=$2 duration=$3 tone=$4 name=$5 segment=$6
  ffmpeg -nostdin -hide_banner -loglevel error -y \
    -f lavfi -i "$source=1920x1080:$rate" \
    -f lavfi -i "sine=frequency=$tone:sample_rate=48000" -t "$duration" \
    -c:v libx264 -threads 4 -preset veryfast -crf 28 -pix_fmt yuv420p \
    -g "$((rate * 2))" -keyint_min "$((rate * 2))" -sc_threshold 0 \
    -af volume=0.07 -c:a aac -b:a 64k \
    -hls_time 2 -hls_playlist_type vod -hls_flags independent_segments \
    -hls_segment_filename "$out/${segment}%02d.ts" "$out/$name.m3u8"
}
make testsrc2 60 18 440 demo segment
make smptehdbars 30 30 330 vod vodsegment
