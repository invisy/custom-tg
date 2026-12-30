#!/bin/bash
# test/run.sh <whisper.cpp dir> <Parakeet model>: the app's Parakeet engine, on this computer, with a real recording
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WHISPER=$(realpath "$1") MODEL=$(realpath "$2")
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
cp "$ROOT"/overlay/TMessagesProj_Modules/parakeet/src/main/cpp/* "$WORK"
ln -s "$WHISPER" "$WORK/whisper.cpp"
FLAGS=""
[ "$(uname -m)" = x86_64 ] && FLAGS="-mavx2 -mfma -mf16c"
cmake -S "$WORK" -B "$WORK/build" -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS="$FLAGS" -DCMAKE_CXX_FLAGS="$FLAGS" >/dev/null
cmake --build "$WORK/build" --target tgparakeet_test -j "$(nproc)" >"$WORK/log" 2>&1 || { tail -40 "$WORK/log"; exit 1; }
T="$WORK/build/tgparakeet_test" WAV="$WHISPER/samples/jfk.wav"
"$T" "$MODEL" "$WAV" "${EXPECT-country}"
[ -n "${SKIP_CANCEL:-}" ] || "$T" "$MODEL" "$WAV" --cancel
