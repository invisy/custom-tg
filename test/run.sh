#!/bin/bash
# test/run.sh <whisper.cpp dir> <model file>: the app's engine, on this computer, with a real model and recording
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WHISPER=$(realpath "$1") MODEL=$(realpath "$2")
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
cp "$ROOT"/overlay/TMessagesProj_Modules/whisper/src/main/cpp/* "$WORK"
ln -s "$WHISPER" "$WORK/whisper.cpp"
FLAGS=""
[ "$(uname -m)" = x86_64 ] && FLAGS="-mavx2 -mfma -mf16c"
cmake -S "$WORK" -B "$WORK/build" -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS="$FLAGS" -DCMAKE_CXX_FLAGS="$FLAGS" >/dev/null
cmake --build "$WORK/build" --target tgwhisper_test -j "$(nproc)" >"$WORK/log" 2>&1 || { tail -40 "$WORK/log"; exit 1; }
T="$WORK/build/tgwhisper_test" WAV="$WHISPER/samples/jfk.wav"
"$T" "$MODEL" "$WAV" en "${EXPECT-country}"
"$T" "$MODEL" "$WAV" auto "${EXPECT-country}"
"$T" "$MODEL" "$WAV" --captions
"$T" "$MODEL" "$WAV" --cancel
