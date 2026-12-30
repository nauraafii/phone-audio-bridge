#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/build"
SENDER_BIN="$BUILD_DIR/sender"
DEX_FILE="$BUILD_DIR/receiver.dex"
REMOTE_DEX="/data/local/tmp/phone-audio.dex"
SINK_NAME="phone_audio"
PORT="19850"
STATE_DIR="${XDG_RUNTIME_DIR:-/tmp}/phone-audio-bridge"
STATE_FILE="$STATE_DIR/state"

usage() {
    cat <<EOF
Usage: $(basename "$0") <command>

Commands:
  doctor   Check host tools, build artifacts, and ADB device status
  start    Forward PipeWire audio to Android over USB ADB (Ctrl+C to stop)
  stop     Stop any active session and restore previous default audio sink
  status   Show active sink, ADB forward, and process status
EOF
}

require_cmd() {
    command -v "$1" >/dev/null 2>&1
}

get_adb_device() {
    adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}'
}

cmd_doctor() {
    local ok=1
    echo "=== phone-audio-bridge doctor ==="
    for c in pw-record pactl adb gcc javac; do
        if require_cmd "$c"; then
            printf "  [OK]   %s (%s)\n" "$c" "$(command -v "$c")"
        else
            printf "  [MISS] %s\n" "$c"
            ok=0
        fi
    done

    local d8_bin=""
    if require_cmd d8; then
        d8_bin="$(command -v d8)"
    else
        d8_bin="$(find /usr/lib/android-sdk/build-tools -maxdepth 2 -name d8 -type f 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
    if [[ -n "$d8_bin" ]]; then
        printf "  [OK]   d8 (%s)\n" "$d8_bin"
    else
        printf "  [MISS] d8\n"
        ok=0
    fi

    for f in "$SENDER_BIN" "$DEX_FILE"; do
        if [[ -s "$f" ]]; then
            printf "  [OK]   %s (%s)\n" "${f#$ROOT_DIR/}" "$(stat -c '%s bytes' "$f")"
        else
            printf "  [MISS] %s (run ./scripts/build.sh)\n" "${f#$ROOT_DIR/}"
            ok=0
        fi
    done

    local dev=""
    if require_cmd adb; then
        dev="$(get_adb_device || true)"
    fi
    if [[ -n "$dev" ]]; then
        printf "  [OK]   ADB device: %s\n" "$dev"
    else
        printf "  [WARN] No authorized ADB device connected (enable USB Debugging and connect USB)\n"
    fi

    if [[ "$ok" -eq 1 ]]; then
        echo "Host environment ready."
        return 0
    fi
    return 1
}

restore_from_state() {
    local prev_sink=""
    local module_id=""
    local receiver_pid=""
    if [[ -f "$STATE_FILE" ]]; then
        # shellcheck disable=SC1090
        source "$STATE_FILE"
    fi
    if [[ -n "${receiver_pid:-}" ]] && kill -0 "$receiver_pid" 2>/dev/null; then
        kill "$receiver_pid" 2>/dev/null || true
        wait "$receiver_pid" 2>/dev/null || true
    fi
    if require_cmd adb; then
        adb forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
        adb shell pkill -f "com.phoneaudio.Receiver" >/dev/null 2>&1 || true
    fi
    if [[ -n "${prev_sink:-}" ]] && require_cmd pactl; then
        pactl set-default-sink "$prev_sink" >/dev/null 2>&1 || true
    fi
    if [[ -n "${module_id:-}" ]] && require_cmd pactl; then
        pactl unload-module "$module_id" >/dev/null 2>&1 || true
    fi
    rm -f "$STATE_FILE"
}

cmd_stop() {
    if [[ -f "$STATE_FILE" ]]; then
        restore_from_state
        echo "Stopped and restored previous audio sink."
    else
        adb forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
        adb shell pkill -f "com.phoneaudio.Receiver" >/dev/null 2>&1 || true
        echo "No saved state found; cleaned up ADB forward/receiver."
    fi
}

cmd_status() {
    echo "=== phone-audio-bridge status ==="
    if [[ -f "$STATE_FILE" ]]; then
        echo "  state file: present ($STATE_FILE)"
        sed 's/^/    /' "$STATE_FILE"
    else
        echo "  state file: none"
    fi
    if require_cmd pactl; then
        echo "  default sink: $(pactl get-default-sink 2>/dev/null || echo unknown)"
        if pactl list short sinks 2>/dev/null | grep -q "$SINK_NAME"; then
            echo "  virtual sink '$SINK_NAME': active"
        else
            echo "  virtual sink '$SINK_NAME': inactive"
        fi
    fi
    if require_cmd adb; then
        local fwd
        fwd="$(adb forward --list 2>/dev/null | grep "tcp:$PORT" || true)"
        echo "  adb forward: ${fwd:-none}"
    fi
}

cmd_start() {
    for c in pw-record pactl adb; do
        require_cmd "$c" || { echo "error: $c not found" >&2; exit 1; }
    done
    [[ -x "$SENDER_BIN" && -s "$DEX_FILE" ]] || {
        echo "error: build artifacts missing; run ./scripts/build.sh first" >&2
        exit 1
    }

    local dev
    dev="$(get_adb_device || true)"
    [[ -n "$dev" ]] || {
        echo "error: no authorized ADB device found (check 'adb devices')" >&2
        exit 1
    }

    mkdir -p "$STATE_DIR"
    if [[ -f "$STATE_FILE" ]]; then
        restore_from_state
    fi

    local prev_sink module_id receiver_pid=""
    prev_sink="$(pactl get-default-sink)"
    module_id="$(pactl load-module module-null-sink "sink_name=$SINK_NAME" "sink_properties=device.description=PhoneAudio")"
    printf 'prev_sink=%q\nmodule_id=%q\n' "$prev_sink" "$module_id" > "$STATE_FILE"

    cleanup() {
        local rc=$?
        trap - EXIT INT TERM
        echo ""
        echo "Cleaning up and restoring sink '$prev_sink'..."
        restore_from_state
        exit "$rc"
    }
    trap cleanup EXIT INT TERM

    pactl set-default-sink "$SINK_NAME"

    echo "Pushing receiver DEX to device ($dev)..."
    adb push "$DEX_FILE" "$REMOTE_DEX" >/dev/null
    adb forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
    adb forward "tcp:$PORT" "localabstract:phoneaudio" >/dev/null

    echo "Starting Android Receiver..."
    local ready_log="$STATE_DIR/receiver.log"
    : > "$ready_log"
    adb shell "CLASSPATH=$REMOTE_DEX app_process / com.phoneaudio.Receiver" > "$ready_log" 2>&1 &
    receiver_pid=$!
    printf 'prev_sink=%q\nmodule_id=%q\nreceiver_pid=%q\n' "$prev_sink" "$module_id" "$receiver_pid" > "$STATE_FILE"

    local ready=0
    for _ in $(seq 1 30); do
        if grep -q "PHONE_AUDIO_READY" "$ready_log" 2>/dev/null; then
            ready=1
            break
        fi
        if ! kill -0 "$receiver_pid" 2>/dev/null; then
            echo "error: Android receiver exited early:" >&2
            cat "$ready_log" >&2
            exit 1
        fi
        sleep 0.1
    done
    if [[ "$ready" -ne 1 ]]; then
        echo "error: timed out waiting for Android receiver:" >&2
        cat "$ready_log" >&2
        exit 1
    fi

    echo "Forwarding audio (48 kHz, s16le, stereo, 10 ms frames). Press Ctrl+C to stop."
    pw-record --raw \
        --target "$SINK_NAME" \
        --properties '{ stream.capture.sink = true }' \
        --rate 48000 \
        --channels 2 \
        --format s16 \
        --latency 10ms \
        - | "$SENDER_BIN" -H 127.0.0.1 -p "$PORT"
}

case "${1:-}" in
    doctor) cmd_doctor ;;
    start)  cmd_start ;;
    stop)   cmd_stop ;;
    status) cmd_status ;;
    *)      usage; exit 2 ;;
esac
