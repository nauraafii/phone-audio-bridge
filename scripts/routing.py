"""Serialize sender events and restore only streams following the bridge."""
import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(os.environ.get('XDG_RUNTIME_DIR') or '/tmp') / 'phone-audio-bridge'
STATE = ROOT / 'state'
BRIDGE = 'phone_audio'


def read_state():
    if not STATE.exists():
        return {}
    return dict(line.split('=', 1) for line in STATE.read_text().splitlines() if '=' in line)


def save(state):
    temp = STATE.with_suffix('.new')
    temp.write_text(''.join(f'{key}={value}\n' for key, value in state.items()))
    temp.replace(STATE)


def pactl(*args):
    return subprocess.check_output(['pactl', *args], text=True, timeout=3, env=dict(os.environ, LC_ALL='C')).strip()


def objects(kind):
    return json.loads(pactl('-f', 'json', 'list', kind))


def speaker(sinks):
    for name, sink in sinks.items():
        if sink['properties'].get('device.api') != 'alsa':
            continue
        for port in sink.get('ports', []):
            if (port.get('type') == 'Speaker' or port['name'] == 'analog-output-speaker') and \
                    port.get('availability') not in ('not available', 'no'):
                return name, port['name']
    raise RuntimeError('Previous output unavailable and no internal speaker found')


def route(state, connect):
    graph = json.loads(pactl('-f', 'json', 'list'))
    sinks = {s['name']: s for s in graph['sinks']}
    current = pactl('get-default-sink')
    if connect:
        if current == BRIDGE and state.get('routed') == '1':
            return
        if current not in sinks or current == BRIDGE:
            raise RuntimeError('Cannot determine original audio output')
        state.update(prev_sink=current, prev_port=sinks[current].get('active_port') or '', routed='1')
        save(state)  # recoverable even if a later pactl operation fails
        source, target = current, BRIDGE
    else:
        if state.get('routed') != '1':
            return
        source = BRIDGE
        target = current if current != BRIDGE else state.get('prev_sink')
        old_port = state.get('prev_port')
        missing_port = (current == BRIDGE and old_port and
                        sinks.get(target, {}).get('active_port') != old_port and
                        not any(p['name'] == old_port and p.get('availability') not in ('no','not available')
                                for p in sinks.get(target, {}).get('ports', [])))
        # Preserve a newer manual port choice. Unplugged headphones may
        # disappear without changing the sink name.
        if target not in sinks or target == BRIDGE or missing_port:
            target, port = speaker(sinks)
            if sinks[target].get('active_port') != port:
                pactl('set-sink-port', target, port)
            message = 'Previous output unavailable. Restoring internal speakers.'
            print(message, file=sys.stderr)
            try:
                subprocess.Popen(['notify-send', 'Phone Audio Bridge', message],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except OSError:
                pass

    source_id = sinks.get(source, {}).get('index')
    eligible = {}
    for stream in graph['sink_inputs']:
        props = stream['properties']
        if stream['sink'] != source_id or props.get('object.serial') is None:
            continue
        if connect and any(props.get(k) for k in ('target.object', 'node.target', 'target.node')):
            continue
        eligible[stream['index']] = props.get('object.serial')
    if current != target:
        pactl('set-default-sink', target)
    if current != target and pactl('get-default-sink') != target:
        raise RuntimeError('Default output changed during routing')
    moved = False
    for stream in objects('sink-inputs'):
        i = stream['index']
        if stream['sink'] == source_id and i in eligible and eligible[i] == stream['properties'].get('object.serial'):
            pactl('move-sink-input', str(i), target)
            moved = True
    if moved and any(s['sink'] == source_id and s['index'] in eligible and
           eligible[s['index']] == s['properties'].get('object.serial') for s in objects('sink-inputs')):
        raise RuntimeError('One or more streams failed to move')
    state['routed'] = '1' if connect else '0'


def event(action, session, seq):
    with (ROOT / 'routing.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        state = read_state()
        if not session or state.get('session') != session or seq <= int(state.get('event', 0)):
            return
        connect = action == 'connect'
        state.update(event=str(seq), connected=str(int(connect)), routing='pending')
        save(state)
        try:
            route(state, connect)
        except Exception:
            state['routing'] = 'failed'
            raise
        else:
            state['routing'] = 'ok'
        finally:
            save(state)


if __name__ == '__main__':
    os.umask(0o077)
    try:
        event(sys.argv[1], sys.argv[2], int(sys.argv[3]))
    except Exception as exc:
        with (ROOT / 'sender.log').open('a') as log:
            print('routing failed:', exc, file=log)
        sys.exit(1)
