#!/usr/bin/env bash
# scripts/check_apk.sh <telegram dir> <where to put the APK>: finds the built APK, checks it and copies it.
# Needs ANDROID_HOME and APP_ID.
set -euo pipefail
fail() { echo "::error::$1"; exit 1; }
APK=$(find "$1/TMessagesProj_App/build/outputs/apk/afat/release" -name '*.apk' 2>/dev/null | head -1)
[ -n "$APK" ] || fail "APK не знайдено"
LIST=$(unzip -l "$APK")
for f in lib/arm64-v8a/libtgparakeet.so assets/speech/{en-ru-uk.tzf,silero_vad.onnx,tinylid.bin,tinypar.tpar}.packed; do
  case "$LIST" in *"$f"*) ;; *) fail "В APK немає $f" ;; esac
done
BT="$ANDROID_HOME/build-tools/36.0.0"
"$BT/apksigner" verify "$APK" || fail "APK не підписано"
INFO=$("$BT/aapt2" dump badging "$APK")
case "$INFO" in *"package: name='$APP_ID'"*) ;; *) fail "Не та назва пакета" ;; esac
mkdir -p "$(dirname "$2")"
cp "$APK" "$2"
ls -l "$2"
