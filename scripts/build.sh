#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/build"
CLASSES_DIR="$BUILD_DIR/classes"
APK_DIR="$BUILD_DIR/apk"
KEYSTORE="$BUILD_DIR/debug.keystore"

mkdir -p "$BUILD_DIR"

echo "[1/4] Building host/sender (with libopus)..."
OPUS_CFLAGS="$(pkg-config --cflags opus)"
OPUS_LIBS="$(pkg-config --libs opus)"
# shellcheck disable=SC2086
gcc -O2 -Wall -Wextra -Werror -std=c11 $OPUS_CFLAGS "$ROOT_DIR/host/sender.c" $OPUS_LIBS -o "$BUILD_DIR/sender"

echo "[2/4] Finding Android tools..."
find_sdk_tool() {
    local name="$1"
    if command -v "$name" >/dev/null 2>&1; then
        command -v "$name"
    else
        find /usr/lib/android-sdk/build-tools -maxdepth 2 -name "$name" -type f 2>/dev/null | sort -V | tail -n 1 || true
    fi
}

D8_BIN="$(find_sdk_tool d8)"
AAPT2_BIN="$(find_sdk_tool aapt2)"
ZIPALIGN_BIN="$(find_sdk_tool zipalign)"
APKSIGNER_BIN="$(find_sdk_tool apksigner)"
ANDROID_JAR="$(find /usr/lib/android-sdk/platforms -name android.jar 2>/dev/null | sort -V | tail -n 1 || true)"

for pair in "javac:$(command -v javac || true)" "d8:$D8_BIN" "aapt2:$AAPT2_BIN" "zipalign:$ZIPALIGN_BIN" "apksigner:$APKSIGNER_BIN" "keytool:$(command -v keytool || true)" "android.jar:$ANDROID_JAR"; do
    [[ -n "${pair#*:}" ]] || { echo "error: missing ${pair%%:*}" >&2; exit 1; }
done

echo "[3/4] Building USB Receiver DEX (build/receiver.dex)..."
rm -rf "$CLASSES_DIR"
mkdir -p "$CLASSES_DIR"
mapfile -t USB_SRCS < <(find "$ROOT_DIR/android/stubs" "$ROOT_DIR/android/src" -name '*.java' | sort)
javac --release 8 -Xlint:all,-options -d "$CLASSES_DIR" "${USB_SRCS[@]}"
mapfile -t USB_CLASSES < <(find "$CLASSES_DIR/com/phoneaudio" -name '*.class' | sort)
TMP_DEX_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DEX_DIR"' EXIT
"$D8_BIN" --min-api 23 --output "$TMP_DEX_DIR" "${USB_CLASSES[@]}"
mv "$TMP_DEX_DIR/classes.dex" "$BUILD_DIR/receiver.dex"

echo "[4/4] Building Wireless Android APK (build/phone-audio.apk)..."
rm -rf "$APK_DIR"
mkdir -p "$APK_DIR/gen" "$APK_DIR/classes" "$APK_DIR/dex"

"$AAPT2_BIN" compile --dir "$ROOT_DIR/android-app/res" -o "$APK_DIR/res.zip"
"$AAPT2_BIN" link \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT_DIR/android-app/AndroidManifest.xml" \
    -o "$APK_DIR/unaligned.apk" \
    --java "$APK_DIR/gen" \
    "$APK_DIR/res.zip"

mapfile -t APP_SRCS < <(find "$APK_DIR/gen" "$ROOT_DIR/android-app/src" -name '*.java' | sort)
javac --release 8 -Xlint:all,-options -cp "$ANDROID_JAR" -d "$APK_DIR/classes" "${APP_SRCS[@]}"
mapfile -t APP_CLASSES < <(find "$APK_DIR/classes" -name '*.class' | sort)
"$D8_BIN" --min-api 29 --lib "$ANDROID_JAR" --output "$APK_DIR/dex" "${APP_CLASSES[@]}"

python3 - "$APK_DIR/unaligned.apk" "$APK_DIR/dex/classes.dex" <<'PY'
import sys, zipfile
apk_path, dex_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(dex_path, arcname="classes.dex")
PY

"$ZIPALIGN_BIN" -f 4 "$APK_DIR/unaligned.apk" "$APK_DIR/aligned.apk"

if [[ ! -f "$KEYSTORE" ]]; then
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -alias phoneaudio \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -storepass phoneaudio \
        -keypass phoneaudio \
        -dname "CN=PhoneAudioBridge,OU=Local,O=Dev,C=ID" >/dev/null 2>&1
fi

"$APKSIGNER_BIN" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias phoneaudio \
    --ks-pass pass:phoneaudio \
    --key-pass pass:phoneaudio \
    --out "$BUILD_DIR/phone-audio.apk" \
    "$APK_DIR/aligned.apk"

"$APKSIGNER_BIN" verify "$BUILD_DIR/phone-audio.apk"

ls -lh "$BUILD_DIR/sender" "$BUILD_DIR/receiver.dex" "$BUILD_DIR/phone-audio.apk"
echo "Build complete."
