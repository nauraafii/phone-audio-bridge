#!/usr/bin/env bash
set -euo pipefail

SELF_PATH="$(readlink -f "${BASH_SOURCE[0]}")"
ROOT_DIR="$(cd "$(dirname "$SELF_PATH")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/build"
SENDER_BIN="$BUILD_DIR/sender"
DEX_FILE="$BUILD_DIR/receiver.dex"
APK_FILE="$BUILD_DIR/phone-audio.apk"
REMOTE_DEX="/data/local/tmp/phone-audio.dex"
SINK_NAME="phone_audio"
PORT="19850"
DISCOVERY_PORT="19851"
BITRATE="${PA_BITRATE:-160000}"
STATE_DIR="${XDG_RUNTIME_DIR:-/tmp}/phone-audio-bridge"
STATE_FILE="$STATE_DIR/state"

usage() {
    cat <<EOF
Usage: $(basename "$0") <command>

Commands:
  wifi         Start wireless UDP+Opus streaming (default for 'start'; Ctrl+C to stop)
  usb          Start USB ADB Raw PCM streaming (Ctrl+C to stop)
  start        Alias for 'wifi'
  stop         Stop active session and restore previous audio sink
  status       Show active sink, port forward, and state
  doctor       Check host tools, build artifacts, LAN IP, and ADB device
  install-apk  Install build/phone-audio.apk onto connected Android device via ADB
  install-cli  Create ~/.local/bin/phone-audio symlink for global use
EOF
}

require_cmd() {
    command -v "$1" >/dev/null 2>&1
}

get_adb_device() {
    adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}'
}

get_lan_ip() {
    ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}' || \
        hostname -I 2>/dev/null | awk '{print $1}'
}

move_sink_inputs() {
    local target="$1"
    require_cmd pactl || return 0
    while read -r id _; do
        [[ -n "$id" ]] || continue
        pactl move-sink-input "$id" "$target" >/dev/null 2>&1 || true
    done < <(pactl list short sink-inputs 2>/dev/null || true)
}

cmd_doctor() {
    local ok=1
    echo "=== phone-audio-bridge doctor ==="
    for c in pw-record pactl adb gcc javac d8 aapt2 zipalign apksigner keytool pkg-config; do
        if require_cmd "$c"; then
            printf "  [OK]   %s (%s)\n" "$c" "$(command -v "$c")"
        else
            printf "  [MISS] %s\n" "$c"
            ok=0
        fi
    done

    if pkg-config --exists opus 2>/dev/null; then
        printf "  [OK]   libopus (%s)\n" "$(pkg-config --modversion opus)"
    else
        printf "  [MISS] libopus-dev\n"
        ok=0
    fi

    local android_jar
    android_jar="$(find /usr/lib/android-sdk/platforms -name android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
    if [[ -n "$android_jar" ]]; then
        printf "  [OK]   android.jar (%s)\n" "$android_jar"
    else
        printf "  [MISS] android.jar\n"
        ok=0
    fi

    for f in "$SENDER_BIN" "$DEX_FILE" "$APK_FILE"; do
        if [[ -s "$f" ]]; then
            printf "  [OK]   %s (%s)\n" "${f#$ROOT_DIR/}" "$(stat -c '%s bytes' "$f")"
        else
            printf "  [MISS] %s (run ./scripts/build.sh)\n" "${f#$ROOT_DIR/}"
            ok=0
        fi
    done

    local ip
    ip="$(get_lan_ip || true)"
    printf "  [INFO] LAN IP: %s\n" "${ip:-unknown}"

    local dev=""
    if require_cmd adb; then
        dev="$(get_adb_device || true)"
    fi
    if [[ -n "$dev" ]]; then
        printf "  [OK]   ADB device: %s\n" "$dev"
    else
        printf "  [INFO] No USB ADB device connected (not needed for Wi-Fi mode)\n"
    fi

    [[ "$ok" -eq 1 ]] && echo "Host environment ready." && return 0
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
        move_sink_inputs "$prev_sink"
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
    echo "  LAN IP: $(get_lan_ip || echo unknown)"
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

cmd_install_cli() {
    mkdir -p "$HOME/.local/bin"
    ln -sf "$SELF_PATH" "$HOME/.local/bin/phone-audio"
    echo "Installed global command: $HOME/.local/bin/phone-audio -> $SELF_PATH"
    command -v phone-audio >/dev/null 2>&1 || \
        echo "Note: ensure $HOME/.local/bin is in your PATH."
}

cmd_install_apk() {
    require_cmd adb || { echo "error: adb not found" >&2; exit 1; }
    [[ -s "$APK_FILE" ]] || { echo "error: $APK_FILE missing; run ./scripts/build.sh" >&2; exit 1; }
    local dev
    dev="$(get_adb_device || true)"
    [[ -n "$dev" ]] || { echo "error: no authorized ADB device connected" >&2; exit 1; }
    adb install -r "$APK_FILE"
    echo "Installed Phone Audio Bridge APK on $dev. You can unplug USB and use 'phone-audio wifi'."
}

setup_virtual_sink() {
    local prev_sink module_id
    prev_sink="$(pactl get-default-sink)"
    module_id="$(pactl load-module module-null-sink "sink_name=$SINK_NAME" "sink_properties=device.description=PhoneAudio")"
    printf 'prev_sink=%q\nmodule_id=%q\n' "$prev_sink" "$module_id" > "$STATE_FILE"
    pactl set-default-sink "$SINK_NAME"
    move_sink_inputs "$SINK_NAME"
    SETUP_PREV_SINK="$prev_sink"
    SETUP_MODULE_ID="$module_id"
}

cmd_wifi() {
    for c in pw-record pactl; do
        require_cmd "$c" || { echo "error: $c not found" >&2; exit 1; }
    done
    [[ -x "$SENDER_BIN" ]] || { echo "error: $SENDER_BIN missing; run ./scripts/build.sh" >&2; exit 1; }

    mkdir -p "$STATE_DIR"
    [[ -f "$STATE_FILE" ]] && restore_from_state

    setup_virtual_sink
    cleanup() {
        local rc=$?
        trap - EXIT INT TERM
        echo ""
        echo "Cleaning up and restoring sink '$SETUP_PREV_SINK'..."
        restore_from_state
        exit "$rc"
    }
    trap cleanup EXIT INT TERM

    local ip
    ip="$(get_lan_ip || echo 'unknown')"
    echo "=== Phone Audio Bridge (Wi-Fi Opus) ==="
    echo "  Laptop IP : $ip"
    echo "  UDP Port  : $PORT (Discovery beacon: $DISCOVERY_PORT)"
    echo "  Bitrate   : $((BITRATE / 1000)) kbps Opus, 20 ms frames, silence gating ON"
    echo "  Open 'Phone Audio Bridge' on your phone and tap Connect."
    echo "  Press Ctrl+C to stop and restore laptop speakers."

    pw-record --raw \
        --target "$SINK_NAME" \
        --properties '{ stream.capture.sink = true }' \
        --rate 48000 \
        --channels 2 \
        --format s16 \
        --latency 20ms \
        - | "$SENDER_BIN" -m wifi -H 0.0.0.0 -p "$PORT" -d "$DISCOVERY_PORT" -b "$BITRATE"
}

cmd_usb() {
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
    [[ -f "$STATE_FILE" ]] && restore_from_state

    setup_virtual_sink
    cleanup() {
        local rc=$?
        trap - EXIT INT TERM
        echo ""
        echo "Cleaning up and restoring sink '$SETUP_PREV_SINK'..."
        restore_from_state
        exit "$rc"
    }
    trap cleanup EXIT INT TERM

    echo "Pushing receiver DEX to device ($dev)..."
    adb push "$DEX_FILE" "$REMOTE_DEX" >/dev/null
    adb forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
    adb forward "tcp:$PORT" "localabstract:phoneaudio" >/dev/null

    echo "Starting Android Receiver..."
    local ready_log="$STATE_DIR/receiver.log"
    : > "$ready_log"
    adb shell "CLASSPATH=$REMOTE_DEX app_process / com.phoneaudio.Receiver" > "$ready_log" 2>&1 &
    local receiver_pid=$!
    printf 'prev_sink=%q\nmodule_id=%q\nreceiver_pid=%q\n' "$SETUP_PREV_SINK" "$SETUP_MODULE_ID" "$receiver_pid" > "$STATE_FILE"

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
    [[ "$ready" -eq 1 ]] || {
        echo "error: timed out waiting for Android receiver:" >&2
        cat "$ready_log" >&2
        exit 1
    }

    echo "Forwarding USB Raw PCM (48 kHz, s16le, stereo, 10 ms). Press Ctrl+C to stop."
    pw-record --raw \
        --target "$SINK_NAME" \
        --properties '{ stream.capture.sink = true }' \
        --rate 48000 \
        --channels 2 \
        --format s16 \
        --latency 10ms \
        - | "$SENDER_BIN" -m usb -H 127.0.0.1 -p "$PORT"
}

case "${1:-}" in
    wifi|start)  cmd_wifi ;;
    usb)         cmd_usb ;;
    stop)        cmd_stop ;;
    status)      cmd_status ;;
    doctor)      cmd_doctor ;;
    install-apk) cmd_install_apk ;;
    install-cli) cmd_install_cli ;;
    *)           usage; exit 2 ;;
esac
