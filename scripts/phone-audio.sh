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

CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/phone-audio-bridge"
CONFIG_FILE="$CONFIG_DIR/config"
STATE_DIR="${XDG_RUNTIME_DIR:-/tmp}/phone-audio-bridge"
STATE_FILE="$STATE_DIR/state"
SENDER_LOG="$STATE_DIR/sender.log"
RECEIVER_LOG="$STATE_DIR/receiver.log"

BITRATE=160000
SHOW_LOG_ON_START=0
PIN=""

if [[ -t 1 && -z "${NO_COLOR:-}" ]]; then
    C_RST=$'\033[0m'
    C_BOLD=$'\033[1m'
    C_DIM=$'\033[2m'
    C_GREEN=$'\033[32m'
    C_AMBER=$'\033[33m'
    C_RED=$'\033[31m'
else
    C_RST=""; C_BOLD=""; C_DIM=""; C_GREEN=""; C_AMBER=""; C_RED=""
fi

ensure_private_dir() {
    local dir="$1"
    mkdir -p "$dir"
    chmod 700 "$dir"
}

generate_pin() {
    if command -v shuf >/dev/null 2>&1; then
        shuf -i 100000-999999 -n 1
    else
        od -An -N3 -tu4 /dev/urandom | awk '{printf "%06d", ($1 % 900000) + 100000}'
    fi
}

# Safe key=value reader: never executes shell syntax from config/state files.
read_kv_file() {
    local file="$1"
    shift
    [[ -f "$file" ]] || return 0
    local line key val
    while IFS= read -r line || [[ -n "$line" ]]; do
        [[ -n "$line" && "$line" != \#* && "$line" == *=* ]] || continue
        key="${line%%=*}"
        val="${line#*=}"
        # Strip matching outer single or double quotes if present.
        if [[ "$val" == \'*\' && ${#val} -ge 2 ]]; then
            val="${val:1:${#val}-2}"
        elif [[ "$val" == \"*\" && ${#val} -ge 2 ]]; then
            val="${val:1:${#val}-2}"
        fi
        for allowed in "$@"; do
            if [[ "$key" == "$allowed" ]]; then
                printf -v "KV_${key}" '%s' "$val"
                break
            fi
        done
    done < "$file"
}

load_config() {
    KV_BITRATE=""
    KV_SHOW_LOG_ON_START=""
    KV_PIN=""
    read_kv_file "$CONFIG_FILE" BITRATE SHOW_LOG_ON_START PIN

    if [[ -n "${PA_BITRATE:-}" && "$PA_BITRATE" =~ ^[0-9]+$ ]]; then
        BITRATE="$PA_BITRATE"
    elif [[ "$KV_BITRATE" =~ ^[0-9]+$ ]]; then
        BITRATE="$KV_BITRATE"
    else
        BITRATE=160000
    fi

    if [[ "$KV_SHOW_LOG_ON_START" == "1" ]]; then
        SHOW_LOG_ON_START=1
    else
        SHOW_LOG_ON_START=0
    fi

    if [[ -n "${PA_PIN:-}" && "$PA_PIN" =~ ^[A-Za-z0-9]{4,32}$ ]]; then
        PIN="$PA_PIN"
    elif [[ "$KV_PIN" =~ ^[A-Za-z0-9]{4,32}$ ]]; then
        PIN="$KV_PIN"
    else
        PIN="$(generate_pin)"
        save_config
    fi
}

save_config() {
    ensure_private_dir "$CONFIG_DIR"
    (
        umask 077
        cat > "$CONFIG_FILE" <<EOF
BITRATE=$BITRATE
SHOW_LOG_ON_START=$SHOW_LOG_ON_START
PIN=$PIN
EOF
    )
    chmod 600 "$CONFIG_FILE"
}

require_cmd() {
    command -v "$1" >/dev/null 2>&1
}

get_adb_device() {
    require_cmd adb || return 0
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
        [[ "$id" =~ ^[0-9]+$ ]] || continue
        pactl move-sink-input "$id" "$target" >/dev/null 2>&1 || true
    done < <(pactl list short sink-inputs 2>/dev/null || true)
}

read_state() {
    KV_mode=""
    KV_prev_sink=""
    KV_module_id=""
    KV_pgid=""
    KV_receiver_pid=""
    KV_bitrate=""
    KV_port=""
    read_kv_file "$STATE_FILE" mode prev_sink module_id pgid receiver_pid bitrate port

    ST_MODE="$KV_mode"
    ST_PREV_SINK="$KV_prev_sink"
    ST_MODULE_ID="$KV_module_id"
    ST_PGID="$KV_pgid"
    ST_RECEIVER_PID="$KV_receiver_pid"
    ST_BITRATE="$KV_bitrate"
    ST_PORT="${KV_port:-$PORT}"
}

is_session_alive() {
    read_state
    if [[ -n "$ST_PGID" && "$ST_PGID" =~ ^[0-9]+$ ]]; then
        kill -0 -- "-$ST_PGID" 2>/dev/null && return 0
    fi
    if [[ -f "$STATE_FILE" ]] && pgrep -f "$SENDER_BIN" >/dev/null 2>&1; then
        return 0
    fi
    return 1
}

last_stream_line() {
    if [[ -s "$SENDER_LOG" ]]; then
        grep -E '^sender\[.*\]: (frames=|client |rejected)|^sender: (wifi client|connected|failed)' "$SENDER_LOG" 2>/dev/null | tail -n 1 || true
    fi
}

cleanup_stale_sinks() {
    require_cmd pactl || return 0
    while read -r mid mname margs; do
        if [[ "$mname" == "module-null-sink" && "$margs" == *"sink_name=${SINK_NAME}"* ]]; then
            pactl unload-module "$mid" >/dev/null 2>&1 || true
        fi
    done < <(pactl list short modules 2>/dev/null || true)
}

stop_session() {
    read_state
    if [[ -n "$ST_PGID" && "$ST_PGID" =~ ^[0-9]+$ ]]; then
        kill -TERM -- "-$ST_PGID" 2>/dev/null || true
        sleep 0.2
        kill -KILL -- "-$ST_PGID" 2>/dev/null || true
    else
        pkill -TERM -f "$SENDER_BIN" 2>/dev/null || true
        pkill -TERM -f "pw-record --raw --target $SINK_NAME" 2>/dev/null || true
    fi
    if [[ -n "$ST_RECEIVER_PID" && "$ST_RECEIVER_PID" =~ ^[0-9]+$ ]] && kill -0 "$ST_RECEIVER_PID" 2>/dev/null; then
        kill "$ST_RECEIVER_PID" 2>/dev/null || true
        wait "$ST_RECEIVER_PID" 2>/dev/null || true
    fi
    if require_cmd adb; then
        adb forward --remove "tcp:${ST_PORT:-$PORT}" >/dev/null 2>&1 || true
        adb shell pkill -f "com.phoneaudio.Receiver" >/dev/null 2>&1 || true
    fi
    if [[ -n "$ST_PREV_SINK" && "$ST_PREV_SINK" != "$SINK_NAME" ]] && require_cmd pactl; then
        pactl set-default-sink "$ST_PREV_SINK" >/dev/null 2>&1 || true
        move_sink_inputs "$ST_PREV_SINK"
    else
        local fallback_sink
        fallback_sink="$(pactl list short sinks 2>/dev/null | awk -v s="$SINK_NAME" '$2 != s {print $2; exit}' || true)"
        if [[ -n "$fallback_sink" ]]; then
            pactl set-default-sink "$fallback_sink" >/dev/null 2>&1 || true
            move_sink_inputs "$fallback_sink"
        fi
    fi
    if [[ -n "$ST_MODULE_ID" && "$ST_MODULE_ID" =~ ^[0-9]+$ ]] && require_cmd pactl; then
        pactl unload-module "$ST_MODULE_ID" >/dev/null 2>&1 || true
    fi
    cleanup_stale_sinks
    rm -f "$STATE_FILE"
}

setup_virtual_sink_standby() {
    local prev_sink module_id
    prev_sink="$(pactl get-default-sink 2>/dev/null || true)"
    if [[ -z "$prev_sink" || "$prev_sink" == "$SINK_NAME" ]]; then
        prev_sink="$(pactl list short sinks 2>/dev/null | awk -v s="$SINK_NAME" '$2 != s {print $2; exit}' || true)"
    fi
    cleanup_stale_sinks
    module_id="$(pactl load-module module-null-sink "sink_name=$SINK_NAME" "sink_properties=device.description=PhoneAudio")"
    SETUP_PREV_SINK="$prev_sink"
    SETUP_MODULE_ID="$module_id"
}

cmd_on_event() {
    local ev="${1:-}"
    read_state
    require_cmd pactl || return 0
    case "$ev" in
        connect)
            if pactl list short sinks 2>/dev/null | awk '{print $2}' | grep -qx "$SINK_NAME"; then
                pactl set-default-sink "$SINK_NAME" >/dev/null 2>&1 || true
                move_sink_inputs "$SINK_NAME"
            fi
            ;;
        disconnect)
            local target="$ST_PREV_SINK"
            if [[ -z "$target" || "$target" == "$SINK_NAME" ]]; then
                target="$(pactl list short sinks 2>/dev/null | awk -v s="$SINK_NAME" '$2 != s {print $2; exit}' || true)"
            fi
            if [[ -n "$target" ]]; then
                pactl set-default-sink "$target" >/dev/null 2>&1 || true
                move_sink_inputs "$target"
            fi
            ;;
    esac
}

setup_virtual_sink() {
    setup_virtual_sink_standby
    pactl set-default-sink "$SINK_NAME"
    move_sink_inputs "$SINK_NAME"
}

write_state() {
    ensure_private_dir "$STATE_DIR"
    (
        umask 077
        cat > "$STATE_FILE" <<EOF
mode=$1
prev_sink=$2
module_id=$3
pgid=$4
receiver_pid=$5
bitrate=$6
port=$7
EOF
    )
}

start_wifi_bg() {
    for c in pw-record pactl setsid; do
        require_cmd "$c" || { echo "error: missing $c" >&2; return 1; }
    done
    [[ -x "$SENDER_BIN" ]] || { echo "error: missing $SENDER_BIN (run rebuild)" >&2; return 1; }

    ensure_private_dir "$STATE_DIR"
    if is_session_alive || [[ -f "$STATE_FILE" ]]; then
        stop_session
    fi

    setup_virtual_sink_standby
    (umask 077; : > "$SENDER_LOG")

    setsid env PA_PIN="$PIN" bash -c \
        'pw-record --raw --target "$1" --properties "{ stream.capture.sink = true }" --rate 48000 --channels 2 --format s16 --latency 20ms - 2>>"$2" | exec "$3" -m wifi -H 0.0.0.0 -p "$4" -d "$5" -b "$6" -e "$7" >>"$2" 2>&1' \
        _ "$SINK_NAME" "$SENDER_LOG" "$SENDER_BIN" "$PORT" "$DISCOVERY_PORT" "$BITRATE" "$SELF_PATH" \
        </dev/null >/dev/null 2>&1 &
    local pgid=$!

    write_state wifi "$SETUP_PREV_SINK" "$SETUP_MODULE_ID" "$pgid" "" "$BITRATE" "$PORT"

    sleep 0.25
    if ! kill -0 -- "-$pgid" 2>/dev/null; then
        echo "error: wifi sender exited early:" >&2
        tail -n 20 "$SENDER_LOG" >&2 || true
        stop_session
        return 1
    fi

    local ip
    ip="$(get_lan_ip || echo 'unknown')"
    echo "standby wifi: udp ${ip}:${PORT} (discovery ${DISCOVERY_PORT}, opus $((BITRATE / 1000))k, pin=${PIN})"
    echo "speakers stay active until phone connects | pgid=$pgid | log: $SENDER_LOG"
}

start_usb_bg() {
    for c in pw-record pactl adb setsid; do
        require_cmd "$c" || { echo "error: missing $c" >&2; return 1; }
    done
    [[ -x "$SENDER_BIN" && -s "$DEX_FILE" ]] || {
        echo "error: missing build artifacts (run rebuild)" >&2
        return 1
    }

    local dev
    dev="$(get_adb_device || true)"
    [[ -n "$dev" ]] || { echo "error: no authorized adb device" >&2; return 1; }

    ensure_private_dir "$STATE_DIR"
    if is_session_alive || [[ -f "$STATE_FILE" ]]; then
        stop_session
    fi

    setup_virtual_sink
    (umask 077; : > "$SENDER_LOG"; : > "$RECEIVER_LOG")

    adb push "$DEX_FILE" "$REMOTE_DEX" >/dev/null
    adb forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
    adb forward "tcp:$PORT" "localabstract:phoneaudio" >/dev/null

    setsid adb shell "CLASSPATH=$REMOTE_DEX app_process / com.phoneaudio.Receiver" </dev/null >"$RECEIVER_LOG" 2>&1 &
    local receiver_pid=$!

    local ready=0
    for _ in $(seq 1 30); do
        if grep -q "PHONE_AUDIO_READY" "$RECEIVER_LOG" 2>/dev/null; then
            ready=1
            break
        fi
        if ! kill -0 "$receiver_pid" 2>/dev/null; then
            echo "error: android receiver exited early:" >&2
            cat "$RECEIVER_LOG" >&2 || true
            write_state usb "$SETUP_PREV_SINK" "$SETUP_MODULE_ID" "" "$receiver_pid" 1536000 "$PORT"
            stop_session
            return 1
        fi
        sleep 0.1
    done
    if [[ "$ready" -ne 1 ]]; then
        echo "error: timeout waiting for PHONE_AUDIO_READY" >&2
        write_state usb "$SETUP_PREV_SINK" "$SETUP_MODULE_ID" "" "$receiver_pid" 1536000 "$PORT"
        stop_session
        return 1
    fi

    setsid bash -c \
        'pw-record --raw --target "$1" --properties "{ stream.capture.sink = true }" --rate 48000 --channels 2 --format s16 --latency 10ms - 2>>"$2" | "$3" -m usb -H 127.0.0.1 -p "$4" >>"$2" 2>&1 || true; "$5" _on-event disconnect >/dev/null 2>&1 || true' \
        _ "$SINK_NAME" "$SENDER_LOG" "$SENDER_BIN" "$PORT" "$SELF_PATH" \
        </dev/null >/dev/null 2>&1 &
    local pgid=$!

    write_state usb "$SETUP_PREV_SINK" "$SETUP_MODULE_ID" "$pgid" "$receiver_pid" 1536000 "$PORT"

    echo "started usb: tcp 127.0.0.1:${PORT} -> $dev (pcm 48k s16le 10ms)"
    echo "background pgid=$pgid | log: $SENDER_LOG"
}

cmd_logs() {
    ensure_private_dir "$STATE_DIR"
    touch "$SENDER_LOG"
    echo "${C_DIM}--- tail $SENDER_LOG (ctrl+c to return) ---${C_RST}"
    local prev_int
    prev_int="$(trap -p INT || true)"
    trap 'echo ""' INT
    tail -n 30 -f "$SENDER_LOG" || true
    if [[ -n "$prev_int" ]]; then
        eval "$prev_int"
    else
        trap - INT
    fi
}

cmd_pin() {
    local arg="${1:-}"
    if [[ -z "$arg" ]]; then
        echo "$PIN"
        return 0
    fi
    if [[ "$arg" == "rotate" ]]; then
        PIN="$(generate_pin)"
    elif [[ "$arg" =~ ^[A-Za-z0-9]{4,32}$ ]]; then
        PIN="$arg"
    else
        echo "error: pin must be 4-32 alphanumeric chars (or 'rotate')" >&2
        return 2
    fi
    save_config
    echo "saved pin: $PIN (applies on next wifi start)"
}

cmd_status() {
    local ip dev sink state_txt mode_txt
    ip="$(get_lan_ip || echo unknown)"
    dev="$(get_adb_device || true)"
    sink="$(pactl get-default-sink 2>/dev/null || echo unknown)"
    read_state
    if is_session_alive; then
        mode_txt="${ST_MODE:-active}"
        if [[ "$mode_txt" == "wifi" && "$sink" != "$SINK_NAME" ]]; then
            state_txt="STANDBY [wifi]"
        else
            state_txt="STREAMING [$mode_txt]"
        fi
    else
        state_txt="STOPPED"
    fi
    echo "state        : $state_txt"
    echo "endpoint     : ${ip}:${PORT}/udp (discovery ${DISCOVERY_PORT}/udp)"
    echo "pin          : $PIN"
    echo "sink         : $sink"
    echo "opus-bitrate : $((BITRATE / 1000)) kbps"
    echo "log-on-start : $([[ "$SHOW_LOG_ON_START" -eq 1 ]] && echo live || echo hidden)"
    echo "adb          : ${dev:-none}"
    if [[ "$state_txt" != "STOPPED" ]]; then
        if [[ -n "$ST_PGID" ]]; then
            echo "pgid         : $ST_PGID"
        fi
        local line
        line="$(last_stream_line || true)"
        if [[ -n "$line" ]]; then
            echo "last-log     : $line"
        fi
    fi
}

cmd_doctor() {
    local ok=1
    echo "host checks:"
    for c in pw-record pactl adb gcc javac d8 aapt2 zipalign apksigner keytool pkg-config setsid; do
        if require_cmd "$c"; then
            printf "  ok    %-10s %s\n" "$c" "$(command -v "$c")"
        else
            printf "  miss  %-10s\n" "$c"
            ok=0
        fi
    done

    if pkg-config --exists opus 2>/dev/null; then
        printf "  ok    %-10s %s\n" "libopus" "$(pkg-config --modversion opus)"
    else
        printf "  miss  %-10s\n" "libopus-dev"
        ok=0
    fi

    local android_jar
    android_jar="$(find /usr/lib/android-sdk/platforms -name android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
    if [[ -n "$android_jar" ]]; then
        printf "  ok    %-10s %s\n" "android" "$android_jar"
    else
        printf "  miss  %-10s\n" "android.jar"
        ok=0
    fi

    echo "artifacts:"
    for f in "$SENDER_BIN" "$DEX_FILE" "$APK_FILE"; do
        if [[ -s "$f" ]]; then
            printf "  ok    %-22s %s bytes\n" "${f#$ROOT_DIR/}" "$(stat -c '%s' "$f")"
        else
            printf "  miss  %-22s\n" "${f#$ROOT_DIR/}"
            ok=0
        fi
    done

    echo "network:"
    local ip dev
    ip="$(get_lan_ip || echo unknown)"
    dev="$(get_adb_device || true)"
    printf "  lan   %s (udp %s, discovery %s)\n" "$ip" "$PORT" "$DISCOVERY_PORT"
    printf "  pin   %s (config %s)\n" "$PIN" "$(stat -c '%a' "$CONFIG_FILE" 2>/dev/null || echo missing)"
    printf "  adb   %s\n" "${dev:-none}"
    if require_cmd ufw; then
        local ufw_out
        ufw_out="$(ufw status 2>/dev/null || true)"
        if [[ -n "$ufw_out" ]]; then
            printf "  ufw   %s\n" "$(head -n 1 <<< "$ufw_out")"
            grep -q "${PORT}" <<< "$ufw_out" || echo "  note  allow LAN: sudo ufw allow from 192.168.1.0/24 to any port ${PORT} proto udp"
        else
            echo "  ufw   installed (run 'sudo ufw status' to check rule for ${PORT}/udp)"
        fi
    fi

    return $(( ok == 1 ? 0 : 1 ))
}

cmd_install_cli() {
    mkdir -p "$HOME/.local/bin"
    ln -sf "$SELF_PATH" "$HOME/.local/bin/phone-audio"
    echo "installed: $HOME/.local/bin/phone-audio -> $SELF_PATH"
}

cmd_install_apk() {
    require_cmd adb || { echo "error: missing adb" >&2; return 1; }
    [[ -s "$APK_FILE" ]] || { echo "error: missing $APK_FILE (run rebuild)" >&2; return 1; }
    local dev
    dev="$(get_adb_device || true)"
    [[ -n "$dev" ]] || { echo "error: no authorized adb device" >&2; return 1; }
    adb install -r "$APK_FILE"
}

cmd_rebuild() {
    "$ROOT_DIR/scripts/build.sh"
}

pause_prompt() {
    [[ -t 0 ]] || return 0
    printf "\n%spress enter to continue...%s" "$C_DIM" "$C_RST"
    read -r _ || true
}

render_header() {
    local ip dev sink state_badge endpoint_txt codec_txt log_txt line
    ip="$(get_lan_ip || echo unknown)"
    dev="$(get_adb_device || true)"
    sink="$(pactl get-default-sink 2>/dev/null || echo unknown)"
    log_txt="$([[ "$SHOW_LOG_ON_START" -eq 1 ]] && echo live || echo hidden)"
    read_state

    if is_session_alive; then
        if [[ "$ST_MODE" == "usb" ]]; then
            state_badge="${C_GREEN}STREAMING${C_RST} [usb]"
            endpoint_txt="127.0.0.1:${ST_PORT:-$PORT}/tcp"
            codec_txt="pcm 48k s16le 10ms"
        elif [[ "$sink" == "$SINK_NAME" ]]; then
            state_badge="${C_GREEN}STREAMING${C_RST} [wifi]"
            endpoint_txt="${ip}:${ST_PORT:-$PORT}/udp"
            codec_txt="opus $((${ST_BITRATE:-$BITRATE} / 1000))k 20ms"
        else
            state_badge="${C_AMBER}STANDBY${C_RST} [wifi]"
            endpoint_txt="${ip}:${ST_PORT:-$PORT}/udp"
            codec_txt="opus $((${ST_BITRATE:-$BITRATE} / 1000))k 20ms"
        fi
    else
        state_badge="${C_DIM}STOPPED${C_RST}"
        endpoint_txt="${ip}:${PORT}/udp"
        codec_txt="opus $((BITRATE / 1000))k 20ms"
    fi

    [[ -t 1 ]] && clear || true
    printf "%sphone-audio-bridge v2.4%s\n" "$C_BOLD" "$C_RST"
    printf "%s----------------------------------------------------%s\n" "$C_DIM" "$C_RST"
    printf "  %-12s %s\n" "state" "$state_badge"
    printf "  %-12s %s  |  pin: %s%s%s\n" "endpoint" "$endpoint_txt" "$C_BOLD" "$PIN" "$C_RST"
    printf "  %-12s %s\n" "codec" "$codec_txt"
    printf "  %-12s %s\n" "sink" "$sink"
    printf "  %-12s %s  |  adb: %s\n" "log-on-start" "$log_txt" "${dev:-none}"
    if is_session_alive; then
        line="$(last_stream_line || true)"
        [[ -n "$line" ]] && printf "  %-12s %s%s%s\n" "telemetry" "$C_DIM" "$line" "$C_RST"
    fi
    printf "%s----------------------------------------------------%s\n" "$C_DIM" "$C_RST"
    printf "  [1] start wifi (udp/opus)\n"
    printf "  [2] start usb (adb/pcm)\n"
    printf "  [3] stop & restore sink\n"
    printf "  [4] live log (ctrl+c returns)\n"
    printf "  [5] toggle log-on-start (%s)\n" "$log_txt"
    printf "  [6] set opus bitrate (%sk)\n" "$((BITRATE / 1000))"
    printf "  [7] reroute active streams\n"
    printf "  [8] install apk (adb)\n"
    printf "  [9] doctor & firewall\n"
    printf "  [p] set / rotate pin\n"
    printf "  [b] rebuild\n"
    printf "  [r] refresh\n"
    printf "  [0] exit (keep background)\n"
    printf "%s----------------------------------------------------%s\n" "$C_DIM" "$C_RST"
}

menu_set_bitrate() {
    printf "\n  [1] 96 kbps  [2] 128 kbps  [3] 160 kbps  [4] 256 kbps\n"
    printf "bitrate > "
    local bchoice=""
    read -r bchoice || return 0
    case "$bchoice" in
        1) BITRATE=96000 ;;
        2) BITRATE=128000 ;;
        3) BITRATE=160000 ;;
        4) BITRATE=256000 ;;
        *) echo "unchanged"; return 0 ;;
    esac
    save_config
    echo "saved bitrate: $((BITRATE / 1000)) kbps (applies on next start)"
}

menu_set_pin() {
    printf "\n  current pin: %s\n" "$PIN"
    printf "  enter new 4-32 char pin, or 'r' to rotate, blank to cancel > "
    local pchoice=""
    read -r pchoice || return 0
    if [[ -z "$pchoice" ]]; then
        echo "unchanged"
        return 0
    fi
    if [[ "$pchoice" == "r" || "$pchoice" == "R" ]]; then
        cmd_pin rotate
    else
        cmd_pin "$pchoice" || true
    fi
}

cmd_menu() {
    while true; do
        render_header
        printf "select > "
        local choice=""
        if ! read -r choice; then
            echo ""
            break
        fi
        echo ""
        case "$choice" in
            1)
                if start_wifi_bg && [[ "$SHOW_LOG_ON_START" -eq 1 ]]; then
                    cmd_logs
                else
                    pause_prompt
                fi
                ;;
            2)
                if start_usb_bg && [[ "$SHOW_LOG_ON_START" -eq 1 ]]; then
                    cmd_logs
                else
                    pause_prompt
                fi
                ;;
            3)
                stop_session
                echo "stopped and restored sink."
                pause_prompt
                ;;
            4)
                cmd_logs
                ;;
            5)
                if [[ "$SHOW_LOG_ON_START" -eq 1 ]]; then
                    SHOW_LOG_ON_START=0
                else
                    SHOW_LOG_ON_START=1
                fi
                save_config
                echo "log-on-start: $([[ "$SHOW_LOG_ON_START" -eq 1 ]] && echo live || echo hidden)"
                sleep 0.4
                ;;
            6)
                menu_set_bitrate
                pause_prompt
                ;;
            7)
                if is_session_alive; then
                    move_sink_inputs "$SINK_NAME"
                    echo "rerouted active sink inputs -> $SINK_NAME"
                else
                    echo "not running; start wifi or usb first."
                fi
                pause_prompt
                ;;
            8)
                cmd_install_apk || true
                pause_prompt
                ;;
            9)
                cmd_doctor || true
                pause_prompt
                ;;
            p|P)
                menu_set_pin
                pause_prompt
                ;;
            b|B)
                cmd_rebuild || true
                pause_prompt
                ;;
            r|R|"")
                ;;
            0|q|Q)
                if is_session_alive; then
                    echo "exited menu (streaming continues in background)."
                fi
                break
                ;;
            *)
                echo "unknown option: $choice"
                sleep 0.5
                ;;
        esac
    done
}

usage() {
    cat <<EOF
usage: $(basename "$0") [command]

commands:
  (none) | menu         open interactive toolbox
  wifi [--bg|--fg]      start wireless udp/opus stream (alias: start)
  usb  [--bg|--fg]      start usb adb/pcm stream
  logs                  tail live sender log (ctrl+c exits viewer only)
  stop                  stop background stream and restore default sink
  status                print compact session state
  pin [value|rotate]    show, set, or rotate wireless auth pin
  doctor                check toolchain, artifacts, network, and ufw
  install-apk           install build/phone-audio.apk via adb
  install-cli           symlink ~/.local/bin/phone-audio
EOF
}

load_config

case "${1:-menu}" in
    menu)
        cmd_menu
        ;;
    wifi|start)
        flag="${2:-}"
        start_wifi_bg
        if [[ "$flag" == "--fg" || ( "$flag" != "--bg" && "$SHOW_LOG_ON_START" -eq 1 ) ]]; then
            cmd_logs
        fi
        ;;
    usb)
        flag="${2:-}"
        start_usb_bg
        if [[ "$flag" == "--fg" || ( "$flag" != "--bg" && "$SHOW_LOG_ON_START" -eq 1 ) ]]; then
            cmd_logs
        fi
        ;;
    logs|log)
        cmd_logs
        ;;
    stop)
        stop_session
        echo "stopped."
        ;;
    status)
        cmd_status
        ;;
    pin)
        cmd_pin "${2:-}"
        ;;
    doctor)
        cmd_doctor
        ;;
    install-apk)
        cmd_install_apk
        ;;
    install-cli)
        cmd_install_cli
        ;;
    _on-event)
        cmd_on_event "${2:-}"
        ;;
    -h|--help|help)
        usage
        ;;
    *)
        usage
        exit 2
        ;;
esac
