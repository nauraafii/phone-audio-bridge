#!/usr/bin/env bash
set -euo pipefail

SELF_PATH="$(readlink -f "${BASH_SOURCE[0]}")"
ROOT_DIR="$(cd "$(dirname "$SELF_PATH")/.." && pwd)"
if [[ "${1:-}" == _on-event ]]; then
    [[ $# == 4 && ( "$2" == connect || "$2" == disconnect ) ]] || exit 2
    exec python3 -BS "$ROOT_DIR/scripts/routing.py" "$2" "$3" "$4"
fi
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

read_state() {
    KV_mode="" KV_pgid="" KV_bitrate="" KV_port="" KV_session="" KV_connected="" KV_routing=""
    read_kv_file "$STATE_FILE" mode pgid bitrate port session connected routing
    ST_MODE="$KV_mode"
    ST_PGID="$KV_pgid"
    ST_BITRATE="$KV_bitrate"
    ST_PORT="${KV_port:-$PORT}"
}

is_session_alive() {
    read_state
    [[ "$ST_PGID" =~ ^[1-9][0-9]+$ ]] && kill -0 "$ST_PGID" 2>/dev/null
}

session_label() {
    if [[ "$KV_routing" == failed ]]; then
        echo "ROUTING FAILED [$ST_MODE]"
    elif ! is_session_alive; then
        echo STOPPED
    elif [[ -z "$KV_session" ]]; then
        echo "LEGACY [$ST_MODE] restart required"
    elif [[ "$KV_connected" == 1 ]]; then
        echo "STREAMING [$ST_MODE]"
    else
        echo "STANDBY [$ST_MODE]"
    fi
}

last_stream_line() {
    if [[ -s "$SENDER_LOG" ]]; then
        grep -E '^sender\[.*\]: (frames=|client |rejected)|^sender: (wifi client|connected|failed)' "$SENDER_LOG" 2>/dev/null | tail -n 1 || true
    fi
}

stop_session() {
    python3 -B "$ROOT_DIR/scripts/session.py" stop
}

start_session() {
    local mode="$1" dev="" rate="$BITRATE"
    for c in python3 pw-record pactl; do
        require_cmd "$c" || { echo "error: missing $c" >&2; return 1; }
    done
    [[ -x "$SENDER_BIN" && -x "$SELF_PATH" ]] || { echo "missing sender or executable hook" >&2; return 1; }
    if [[ "$mode" == usb ]]; then
        dev="$(get_adb_device || true)"
        [[ -n "$dev" && -s "$DEX_FILE" ]] || { echo "missing authorized device or receiver.dex" >&2; return 1; }
        rate=1536000
    fi
    ensure_private_dir "$STATE_DIR"
    PA_PIN="$PIN" python3 -B "$ROOT_DIR/scripts/session.py" "$mode" "$rate" "$dev" || return 1
    read_state
    session_label
    if [[ "$mode" == wifi ]]; then
        echo "udp $(get_lan_ip || echo unknown):$PORT (discovery $DISCOVERY_PORT, opus $((rate / 1000))k)"
        echo "Use phone-audio pin to show the pairing PIN."
    fi
    echo "pgid=$ST_PGID | log: $SENDER_LOG"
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
    state_txt="$(session_label)"
    echo "state        : $state_txt"
    if [[ "$ST_MODE" == usb ]]; then
        echo "endpoint     : 127.0.0.1:${ST_PORT}/tcp"
    else
        echo "endpoint     : ${ip}:${PORT}/udp (discovery ${DISCOVERY_PORT}/udp)"
    fi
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
    for c in python3 pw-record pactl adb gcc javac d8 aapt2 zipalign apksigner keytool pkg-config setsid; do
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
    printf "  config mode %s\n" "$(stat -c '%a' "$CONFIG_FILE" 2>/dev/null || echo missing)"
    printf "  adb   %s\n" "${dev:-none}"
    if [[ -n "$dev" ]]; then
        local wl
        wl="$(adb -s "$dev" shell dumpsys deviceidle whitelist 2>/dev/null || true)"
        if grep -q "com.phoneaudio.app" <<< "$wl"; then
            printf "  %-5s %-10s %s\n" "ok" "battery" "unrestricted (whitelisted)"
        else
            printf "  %-5s %-10s %s\n" "warn" "battery" "restricted (set Unrestricted in App Info)"
        fi
    fi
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

    if is_session_alive && [[ "$ST_MODE" == usb ]]; then
        endpoint_txt="127.0.0.1:${ST_PORT:-$PORT}/tcp"
        codec_txt="pcm 48k s16le 10ms"
    else
        endpoint_txt="${ip}:${PORT}/udp"
        codec_txt="opus $((${ST_BITRATE:-$BITRATE} / 1000))k 20ms"
    fi
    state_badge="$(session_label)"
    [[ -t 1 ]] && clear || true
    printf "%sphone-audio-bridge v2.7.0%s\n" "$C_BOLD" "$C_RST"
    printf "%s----------------------------------------------------%s\n" "$C_DIM" "$C_RST"
    printf "  %-12s %s\n" "state" "$state_badge"
    printf "  %-12s %s\n" "endpoint" "$endpoint_txt"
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
    printf "  [7] force all streams to phone\n"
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
                if "$SELF_PATH" wifi --bg && [[ "$SHOW_LOG_ON_START" -eq 1 ]]; then
                    cmd_logs
                else
                    pause_prompt
                fi
                ;;
            2)
                if "$SELF_PATH" usb --bg && [[ "$SHOW_LOG_ON_START" -eq 1 ]]; then
                    cmd_logs
                else
                    pause_prompt
                fi
                ;;
            3)
                if stop_session; then echo "stopped."; fi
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
                if is_session_alive && [[ "$KV_connected" == 1 ]]; then
                    while read -r id _; do
                        pactl move-sink-input "$id" "$SINK_NAME" || true
                    done < <(pactl list short sink-inputs)
                else
                    echo "no connected client"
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
                if cmd_rebuild; then exec "$SELF_PATH" menu; fi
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
        start_session wifi
        if [[ "$flag" == "--fg" || ( "$flag" != "--bg" && "$SHOW_LOG_ON_START" -eq 1 ) ]]; then
            cmd_logs
        fi
        ;;
    usb)
        flag="${2:-}"
        start_session usb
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
    -h|--help|help)
        usage
        ;;
    *)
        usage
        exit 2
        ;;
esac
