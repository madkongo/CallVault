#!/bin/zsh
# Builds the JVM fixtures for the cut-off repair tests (G02-E, BabApps #432) into app/src/test/resources/repair/.
# Real encoders only: ffmpeg's own AAC encoder and Apple's AudioToolbox AAC encoder (two different encoders), and libopus.
# The "killed" files come from a real `kill -9` of an ffmpeg that is writing the file in real time (-re), so the cut is wherever
# the kill landed: no moov for MP4, a torn last page for Ogg.
set -eu
cd "$(dirname "$0")/../.."
OUT=app/src/test/resources/repair
mkdir -p "$OUT"
# Speech-like test signal: two tones with a slow tremolo over pink noise, seeded.
SRC='anoisesrc=c=pink:a=0.08:seed=7:d=12[n];sine=f=220:d=12,tremolo=f=3:d=0.7[a];sine=f=660:d=12,tremolo=f=5:d=0.5[b];[n][a][b]amix=inputs=3'
adts() { # name rate channels encoder bitrate
  ffmpeg -nostdin -v error -y -filter_complex "$SRC" -t 10 -ar "$2" -ac "$3" -c:a "$4" -b:a "$5" -f adts "$OUT/$1.adts"
}
adts aac_48k_mono_ff 48000 1 aac 32k
adts aac_48k_stereo_ff 48000 2 aac 64k
adts aac_44k_stereo_ff 44100 2 aac 64k
adts aac_16k_mono_ff 16000 1 aac 24k
adts aac_48k_stereo_at 48000 2 aac_at 64k
adts aac_44k_mono_at 44100 1 aac_at 32k
killed() { # name codec ext seconds
  ffmpeg -nostdin -v error -y -re -f lavfi -i "${SRC}[out0]" -t 10 -ar 48000 -ac 1 -c:a "$2" -b:a 32k -flush_packets 1 "$OUT/$1.$3" &
  local pid=$!
  sleep "$4"
  kill -9 $pid || true
  wait $pid 2>/dev/null || true
}
killed killed_ff_48k_mono aac m4a 4.3
killed killed_opus_48k_mono libopus ogg 3.7
# The same signal finished, for the packet sizes the killed file's prefix must equal.
ffmpeg -nostdin -v error -y -filter_complex "$SRC" -t 10 -ar 48000 -ac 1 -c:a aac -b:a 32k "$OUT/full_ff_48k_mono.m4a"
ffprobe -v error -select_streams a:0 -show_entries packet=size -of csv=p=0 "$OUT/full_ff_48k_mono.m4a" > "$OUT/full_ff_48k_mono.sizes"
rm "$OUT/full_ff_48k_mono.m4a"
ls -la "$OUT"
