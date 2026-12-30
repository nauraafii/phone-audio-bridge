#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/build"
CLASSES_DIR="$BUILD_DIR/classes"

mkdir -p "$BUILD_DIR" "$CLASSES_DIR"

echo "[1/3] Building host/sender..."
gcc -O2 -Wall -Wextra -Werror -std=c11 "$ROOT_DIR/host/sender.c" -o "$BUILD_DIR/sender"

echo "[2/3] Compiling Receiver.java against compile-time stubs..."
command -v javac >/dev/null 2>&1 || { echo "error: javac not found" >&2; exit 1; }
rm -rf "$CLASSES_DIR"
mkdir -p "$CLASSES_DIR"

mapfile -t JAVA_SRCS < <(find "$ROOT_DIR/android/stubs" "$ROOT_DIR/android/src" -name '*.java' | sort)
javac --release 8 -Xlint:all -d "$CLASSES_DIR" "${JAVA_SRCS[@]}"

echo "[3/3] Converting com/phoneaudio/*.class to build/receiver.dex..."
D8_BIN=""
if command -v d8 >/dev/null 2>&1; then
    D8_BIN="$(command -v d8)"
else
    D8_BIN="$(find /usr/lib/android-sdk/build-tools -maxdepth 2 -name d8 -type f 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$D8_BIN" ]]; then
    echo "error: d8 not found (checked PATH and /usr/lib/android-sdk/build-tools)" >&2
    exit 1
fi

mapfile -t APP_CLASSES < <(find "$CLASSES_DIR/com/phoneaudio" -name '*.class' | sort)
[[ ${#APP_CLASSES[@]} -gt 0 ]] || { echo "error: no app classes compiled" >&2; exit 1; }

# Only package com/phoneaudio/*.class — never include android/stubs classes.
TMP_DEX_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DEX_DIR"' EXIT
"$D8_BIN" --min-api 23 --output "$TMP_DEX_DIR" "${APP_CLASSES[@]}"
mv "$TMP_DEX_DIR/classes.dex" "$BUILD_DIR/receiver.dex"

ls -lh "$BUILD_DIR/sender" "$BUILD_DIR/receiver.dex"
echo "Build complete."
