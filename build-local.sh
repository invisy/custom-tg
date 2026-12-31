#!/usr/bin/env bash
# Збирає TG Voice на цьому комп'ютері: Linux x86_64, Windows через WSL2 (Ubuntu) або macOS.
#   ./build-local.sh             зібрати out/TG-Voice.apk
#   ./build-local.sh --install   зібрати й установити на телефон, підключений через USB (adb)
# Перший раз завантажує код Telegram, Android SDK і NDK; далі перезбирає лише змінене.
# Ключі: local.env (створиться при першому запуску) і google-services.json поруч із цим файлом. Обидва не потрапляють у git.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
ROOT=$PWD
INSTALL=0
for a in "$@"; do
  case "$a" in
    --install) INSTALL=1 ;;
    *) sed -n '2,6s/^# \{0,1\}//p' "$0"; exit 1 ;;
  esac
done
say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
die() { printf '\n\033[31mПомилка: %s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- комп'ютер
WSL=0
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)
    HOST=linux; SDK_SHA=04453066b540409d975c676d781da1477479dde3761310f1a7eb92a1dfb15af7
    CORES=$(nproc); MEM=$(awk '/^MemTotal/ {print int($2 / 1048576)}' /proc/meminfo)
    DEFAULT_SDK=$HOME/Android/Sdk
    if grep -qi microsoft /proc/version 2>/dev/null; then WSL=1; fi ;;
  Darwin-*)
    HOST=mac; SDK_SHA=ed304c5ede3718541e4f978e4ae870a4d853db74af6c16d920588d48523b9dee
    CORES=$(sysctl -n hw.ncpu); MEM=$(($(sysctl -n hw.memsize) / 1073741824))
    DEFAULT_SDK=$HOME/Library/Android/sdk ;;
  *) die "потрібен Linux x86_64, WSL2 або macOS. У Windows запускайте в Ubuntu (WSL2), а не в Git Bash" ;;
esac
case "$ROOT" in
  /mnt/[a-z]/*) [ "$WSL" = 0 ] || die "папка лежить на диску Windows, збірка там дуже повільна. Склонуйте репозиторій у домашню папку Ubuntu: cd ~" ;;
  *" "*) die "у шляху до папки є пробіл, NDK такого не любить: $ROOT" ;;
esac
[ "$MEM" -ge 7 ] || die "замало пам'яті: $MEM ГБ. Для WSL2 її можна збільшити у файлі .wslconfig (memory=12GB)"
FREE=$(($(df -Pk . | awk 'NR==2 {print $4}') / 1048576))
[ -d telegram/TMessagesProj_App/build ] || [ "$FREE" -ge 30 ] || die "потрібно близько 30 ГБ вільного місця, є $FREE"

# ---------------------------------------------------------------- програми
java_ok() { local v; v=$("$1" -version 2>&1) && [[ "$v" =~ version\ \"(17)[.\"] ]]; }
find_java() {
  local j
  for j in "${JAVA_HOME:-}" /usr/lib/jvm/java-17-openjdk-amd64 \
    /opt/homebrew/opt/openjdk@17 /usr/local/opt/openjdk@17 "$([ $HOST = mac ] && /usr/libexec/java_home -v 17 2>/dev/null || true)"; do
    if [ -n "$j" ] && [ -x "$j/bin/javac" ] && java_ok "$j/bin/java"; then export JAVA_HOME=$j; return 0; fi
  done
  return 1
}
MISSING=()
for t in git python3 curl unzip; do command -v $t >/dev/null || MISSING+=("$t"); done
find_java || MISSING+=(java)
if [ ${#MISSING[@]} -gt 0 ]; then
  if [ $HOST = linux ] && command -v apt-get >/dev/null; then
    say "Встановлюю: ${MISSING[*]} (попросить пароль Ubuntu)"
    sudo apt-get update -q
    sudo apt-get install -y -q "${MISSING[@]/#java/openjdk-17-jdk-headless}"
  else
    die "встановіть: ${MISSING[*]} (Java 17 JDK; у macOS: brew install openjdk@17)"
  fi
  find_java || die "Java 17 не знайдено"
fi

# ---------------------------------------------------------------- ключі
if [ ! -f local.env ]; then
  [ -t 0 ] || die "немає local.env: запустіть скрипт у терміналі, він запитає ключі"
  say "Ключі з my.telegram.org → API development tools (збережуться лише тут, у local.env)"
  read -r -p "api_id: " id
  read -r -s -p "api_hash (не показується): " hash; echo
  [[ "$id" =~ ^[0-9]{2,12}$ ]] || die "api_id має бути числом"
  [[ "$hash" =~ ^[0-9a-fA-F]{32}$ ]] || die "api_hash має складатися з 32 символів 0-9 a-f"
  (umask 077; printf 'TELEGRAM_API_ID=%s\nTELEGRAM_API_HASH=%s\n' "$id" "$hash" > local.env)
fi
load() { # KEY=value рядки, без виконання
  local k v
  while IFS='=' read -r k v || [ -n "$k" ]; do
    [[ "$k" =~ ^[A-Z_]+$ ]] && export "$k=${v%$'\r'}"
  done < "$1"
  return 0
}
load versions.env
load local.env
unset GOOGLE_SERVICES_JSON
if [ -f google-services.json ]; then
  GOOGLE_SERVICES_JSON=$(cat google-services.json); export GOOGLE_SERVICES_JSON
else
  printf '\n\033[33mУвага: поруч немає google-services.json, тож push-сповіщення в цій збірці не працюватимуть.\033[0m\n'
fi

# ---------------------------------------------------------------- Android SDK
export ANDROID_HOME=${ANDROID_HOME:-$DEFAULT_SDK}
SDKM=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
if [ ! -d "$ANDROID_HOME/platforms/android-36" ] || [ ! -d "$ANDROID_HOME/build-tools/36.0.0" ] ||
  [ ! -d "$ANDROID_HOME/ndk/27.2.12479018" ] || [ ! -d "$ANDROID_HOME/cmake/3.22.1" ] || [ ! -d "$ANDROID_HOME/platform-tools" ]; then
  if [ ! -x "$SDKM" ]; then
    say "Завантажую інструменти Android у $ANDROID_HOME"
    TMP=$(mktemp -d)
    curl -fL --retry 3 -o "$TMP/tools.zip" "https://dl.google.com/android/repository/commandlinetools-$HOST-14742923_latest.zip"
    python3 - "$TMP/tools.zip" "$SDK_SHA" <<'P' || die "архів інструментів Android пошкоджено"
import hashlib, sys
sys.exit(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest() != sys.argv[2])
P
    unzip -q "$TMP/tools.zip" -d "$TMP"
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    rm -rf "$ANDROID_HOME/cmdline-tools/latest"
    mv "$TMP/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm -rf "$TMP"
  fi
  say "Android SDK і NDK (кілька ГБ). Google попросить прийняти ліцензії: y"
  "$SDKM" --licenses
  "$SDKM" "platforms;android-36" "build-tools;36.0.0" "platform-tools" "ndk;27.2.12479018" "cmake;3.22.1"
fi

# ---------------------------------------------------------------- код і моделі
checkout() { # папка, адреса, коміт: чистий код цієї версії; те, що вже зібрано, лишається
  [ -d "$1/.git" ] || git init -q "$1"
  if [ "$(git -C "$1" rev-parse -q --verify HEAD || true)" != "$3" ]; then
    say "Завантажую $1"
    git -C "$1" fetch --depth 1 "$2" "$3"
    git -C "$1" reset -q --hard
    git -C "$1" checkout -q --force FETCH_HEAD
  else
    git -C "$1" reset -q --hard
  fi
  git -C "$1" clean -fdq -e .cxx
}
checkout whisper.cpp https://github.com/ggml-org/whisper.cpp.git "$WHISPER_CPP_COMMIT"
git -C whisper.cpp apply "$ROOT/patches/whisper.cpp.patch"

mkdir -p tinyasr
if [ "$(cat tinyasr/version 2>/dev/null || true)" != "$TINYASR_COMMIT" ]; then
  say "Завантажую моделі tinyasr"
  for f in en-ru-uk.tzf silero_vad.onnx tinylid.bin tinypar.tpar; do
    curl -fL --retry 5 -o "tinyasr/$f.gz" "https://raw.githubusercontent.com/dkaraush/tinyasr/$TINYASR_COMMIT/models/$f.gz"
    gzip -t "tinyasr/$f.gz"
  done
  echo "$TINYASR_COMMIT" > tinyasr/version
fi

checkout telegram https://github.com/DrKLO/Telegram.git "$TELEGRAM_COMMIT"
if [ "$(cat telegram/.git/tgv-submodules 2>/dev/null || true)" != "$TELEGRAM_COMMIT" ]; then
  say "Завантажую бібліотеки Telegram"
  for i in 1 2 3; do
    git -C telegram submodule update --init --recursive --force --depth 1 --jobs 8 && break
    [ "$i" -lt 3 ] || die "не вдалося завантажити бібліотеки; запустіть скрипт ще раз"
    sleep 10
  done
  echo "$TELEGRAM_COMMIT" > telegram/.git/tgv-submodules
fi
python3 scripts/prepare.py telegram whisper.cpp tinyasr

# ---------------------------------------------------------------- збірка
if [ "$MEM" -ge 14 ]; then HEAP=8g; elif [ "$MEM" -ge 10 ]; then HEAP=6g; else HEAP=5g; fi
say "Збираю: $CORES ядер, $MEM ГБ пам'яті, для Gradle $HEAP"
START=$SECONDS
(cd telegram && chmod +x gradlew && ./gradlew :TMessagesProj_App:assembleAfatRelease --build-cache --max-workers="$CORES" \
  "-Dorg.gradle.jvmargs=-Xmx$HEAP -XX:MaxMetaspaceSize=1g")
bash scripts/check_apk.sh telegram out/TG-Voice.apk
say "Готово за $(((SECONDS - START) / 60)) хв: $ROOT/out/TG-Voice.apk"
if [ "$WSL" = 1 ]; then echo "У Провіднику Windows: $(wslpath -w "$ROOT/out")"; fi

if [ "$INSTALL" = 1 ]; then
  say "Встановлюю на телефон"
  "$ANDROID_HOME/platform-tools/adb" install -r out/TG-Voice.apk ||
    die "не встановлено. Перевірте USB-налагодження. З WSL2 телефон через USB зазвичай не видно: скопіюйте APK на телефон"
fi
