#!/usr/bin/env bash
# Real PipeWire graph and CLI. No hardware monitors, LAN traffic or user state.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cp -r "$root/scripts" "$tmp/"
mkdir "$tmp/build"
cp "$root/build/sender" "$tmp/build/real-sender"
cd "$tmp"
export HOME="$tmp" XDG_RUNTIME_DIR="$tmp" XDG_CONFIG_HOME="$tmp/config" XDG_STATE_HOME="$tmp/state"
export PIPEWIRE_RUNTIME_DIR="$tmp" PULSE_SERVER="unix:$tmp/pulse/native" PATH=/usr/bin:/bin
unset PIPEWIRE_REMOTE PIPEWIRE_CONFIG_DIR PULSE_SINK
export PA_PIN=testonly GIO_USE_VFS=local
export TEST_PORT="$(python3 -c 'import socket; s=socket.socket(type=socket.SOCK_DGRAM); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
cat > build/sender <<'WRAPPER'
#!/bin/bash
exec "$HOME/build/real-sender" "$@" -H 127.0.0.1 -p "$TEST_PORT" -d 0
WRAPPER
chmod +x build/sender
dbus-run-session -- bash -eu <<'INNER'
pipewire >pw.log 2>&1 & pw=$!
for i in {1..60}; do [[ -S "$HOME/pipewire-0" ]] && break; sleep .1; done
pipewire-pulse >pulse.log 2>&1 & pulse=$!
wireplumber -p policy >wp.log 2>&1 & wp=$!
cleanup() {
    scripts/phone-audio.sh stop >/dev/null || true
    kill "$wp" "$pulse" "$pw" 2>/dev/null || true
    wait || true
}
trap cleanup EXIT
for i in {1..60}; do pactl info >/dev/null 2>&1 && break; sleep .1; done
pactl load-module module-null-sink sink_name=laptop >/dev/null
pactl load-module module-null-sink sink_name=hdmi >/dev/null
for i in {1..60}; do pactl set-default-sink laptop 2>/dev/null && break; sleep .1; done
pactl set-default-sink laptop
pacat --playback --raw < /dev/zero 2>/dev/null &
pacat --playback --raw --device=hdmi < /dev/zero 2>/dev/null &
sleep .5
scripts/phone-audio.sh wifi --bg >/dev/null || { cat phone-audio-bridge/sender.log; exit 1; }
python3 - <<'PY'
import socket, subprocess, time, os, pathlib, math, signal
s=socket.socket(type=socket.SOCK_DGRAM)
s.connect(('127.0.0.1',int(os.environ['TEST_PORT'])))
def wait_route(name):
    start=time.monotonic()
    while time.monotonic()-start<5:
        default=subprocess.check_output(['pactl','get-default-sink'],text=True).strip()
        if default==name:
            sinks={i.split()[0]:i.split()[1] for i in subprocess.check_output(['pactl','list','short','sinks'],text=True).splitlines()}
            streams=[sinks[i.split()[1]] for i in subprocess.check_output(['pactl','list','short','sink-inputs'],text=True).splitlines()]
            if sorted(streams)==sorted([name,'hdmi']):
                return round((time.monotonic()-start)*1000)
        time.sleep(.02)
    print(pathlib.Path('phone-audio-bridge/sender.log').read_text())
    raise AssertionError((name,default,subprocess.check_output(['pactl','list','short','sink-inputs'])))
wait_route('laptop')
latencies=[]
for _ in range(int(os.environ.get('PAB_CYCLES', '3'))):
    s.send(b'PAB_SUB testonly\n')
    wait_route('phone_audio')
    s.send(b'PAB_BYE\n')
    latencies.append(wait_route('laptop'))
print('Disconnect to restored graph (ms)',latencies,'p95',sorted(latencies)[math.ceil(.95*len(latencies))-1])
s.send(b'PAB_SUB testonly\n')
wait_route('phone_audio')
cli='scripts/phone-audio.sh'
subprocess.run([cli,'stop'],check=True)
wait_route('laptop')
# Simulate a supervisor crash, then require a clean restart on the same port.
subprocess.run([cli,'wifi','--bg'],check=True,stdout=subprocess.DEVNULL)
state=dict(l.split('=',1) for l in pathlib.Path('phone-audio-bridge/state').read_text().splitlines())
os.kill(int(state['pgid']),signal.SIGKILL)
time.sleep(.15)
subprocess.run([cli,'wifi','--bg'],check=True,stdout=subprocess.DEVNULL)
subprocess.run([cli,'stop'],check=True)
wait_route('laptop')
print('PipeWire routing and restart passed')
PY
if pactl list short sinks | grep -q phone_audio; then exit 1; fi
INNER
