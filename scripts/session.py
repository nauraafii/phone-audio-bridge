"""Own the capture pipeline for one CLI session, including partial startup."""
import fcntl
import os
from pathlib import Path
import secrets
import select
import signal
import socket
from contextlib import ExitStack
import subprocess as sp
import sys
import time

from routing import BRIDGE, ROOT, STATE, event, pactl, read_state, save

PROJECT = Path(__file__).resolve().parents[1]
SENDER = PROJECT / 'build/sender'
HOOK = PROJECT / 'scripts/phone-audio.sh'
LOG = ROOT / 'sender.log'
RECEIVER_LOG = ROOT / 'receiver.log'
FINAL = 1 << 63


def matches(pid, marker):
    try:
        return pid > 1 and marker in Path(f'/proc/{pid}/cmdline').read_bytes().split(b'\0')
    except OSError:
        return False


def unload(state):
    module = state.get('module_id')
    if not module:
        return
    for line in pactl('list', 'short', 'modules').splitlines():
        fields = line.split()
        if fields[:2] == [module, 'module-null-sink'] and 'sink_name='+BRIDGE in fields:
            pactl('unload-module', module)


def cleanup(state):
    session = state['session']
    if read_state().get('session') != session:
        return
    if state.get('device') and state.get('forward'):
        adb = ['adb', '-s', state['device'], 'forward']
        try:
            listing = sp.check_output(adb + ['--list'], text=True, timeout=2)
            if any(line.split() == [state['device'], 'tcp:'+state['forward'], 'localabstract:phoneaudio']
                   for line in listing.splitlines()):
                sp.run(adb + ['--remove', 'tcp:'+state['forward']], timeout=2, check=True)
        except (OSError, sp.SubprocessError) as exc:
            print('ADB cleanup:', exc, file=sys.stderr)
    try:
        event('disconnect', session, FINAL)
    finally:
        # A missing physical output must not strand the virtual device.
        unload(state)
        STATE.unlink(missing_ok=True)


def stop():
    state = read_state()
    if not state:
        return
    pid = int(state.get('pgid') or 0)
    session = state.get('session')
    if session and matches(pid, os.fsencode(__file__)) and matches(pid, session.encode()):
        os.kill(pid, signal.SIGTERM)
        for _ in range(100):
            if not STATE.exists():
                return
            if not matches(pid, session.encode()):
                break
            time.sleep(.05)
        if matches(pid, session.encode()):
            raise RuntimeError('Session is still stopping. Check phone-audio logs.')
    if not STATE.exists():
        return
    if not session:
        # Migrating from v2.4. Never use broad pkill or an unverified group.
        if pid > 1 and Path(f'/proc/{pid}').exists():
            if not matches(pid, os.fsencode(SENDER)) or os.getpgid(pid) != pid:
                raise RuntimeError('Cannot verify owner of legacy session')
            os.killpg(pid, signal.SIGTERM)
        state.update(session='legacy', routed='1')
        save(state)
    elif pid > 1:
        # A killed supervisor may leave its dedicated process group alive.
        for proc in Path('/proc').glob('[0-9]*'):
            try:
                child = int(proc.name)
                if os.getpgid(child) != pid or os.getsid(child) != pid:
                    continue
                if (b'PA_SESSION=' + session.encode()) in (proc/'environ').read_bytes().split(b'\0'):
                    os.kill(child, signal.SIGTERM)
            except (ProcessLookupError, PermissionError, FileNotFoundError):
                continue
    cleanup(state)


def ready(path, marker, children):
    for _ in range(150):
        if any(p.poll() is not None for p in children):
            raise RuntimeError('Pipeline exited during startup')
        if marker in path.read_text(errors='replace'):
            return
        time.sleep(.025)
    raise RuntimeError('Timeout waiting for '+marker)


def supervise(mode, bitrate, session, device):
    wifi = mode == 'wifi'
    os.environ['PA_SESSION'] = session
    pin = os.environ.pop('PA_PIN', '')
    children = []
    resources = ExitStack()
    state = dict(mode=mode, session=session, pgid=str(os.getpid()), device=device,
                 bitrate=bitrate, port='19850', connected='0', routing='ok')
    def terminate(*_):
        raise SystemExit(0)
    signal.signal(signal.SIGTERM, terminate)
    try:
        if not wifi:
            adb = ['adb', '-s', device]
            remote = '/data/local/tmp/phone-audio.dex'
            sp.run(adb+['push', PROJECT/'build/receiver.dex', remote],
                   stdout=sys.stderr, check=True, timeout=10)
            port = sp.check_output(adb+['forward', 'tcp:0', 'localabstract:phoneaudio'],
                                   text=True, timeout=5).strip()
            if not port.isdecimal():
                raise RuntimeError('ADB did not allocate a forwarding port')
            state.update(forward=port, port=port)
            save(state)
            with RECEIVER_LOG.open('w') as log:
                children.append(sp.Popen(adb+['shell', f'CLASSPATH={remote} app_process / com.phoneaudio.Receiver'],
                                         stdout=log, stderr=log))
            ready(RECEIVER_LOG, 'PHONE_AUDIO_READY', children)

        state['prev_sink'] = pactl('get-default-sink')
        state['module_id'] = pactl('load-module', 'module-null-sink', 'sink_name='+BRIDGE,
                                   'sink_properties=device.description=PhoneAudio')
        save(state)
        capture = sp.Popen(['pw-record', '--raw', '--target', BRIDGE, '--properties',
                            '{ stream.capture.sink = true }', '--rate', '48000', '--channels', '2',
                            '--format', 's16', '--latency', '20ms' if wifi else '10ms', '-'], stdout=sp.PIPE)
        children.append(capture)
        args = [SENDER, '-m', mode, '-p', state['port']]
        if wifi:
            args += ['-b', bitrate, '-e', HOOK]
        env = dict(os.environ, PA_PIN=pin)
        env.pop('PA_EVENT_FD', None)
        pass_fds = ()
        if wifi and hasattr(os, 'pidfd_open'):
            reader, writer = socket.socketpair(type=socket.SOCK_DGRAM)
            resources.enter_context(reader)
            resources.enter_context(writer)
            pass_fds = (writer.fileno(),)
            env['PA_EVENT_FD'] = str(writer.fileno())
        sender = sp.Popen(args, stdin=capture.stdout, stdout=sys.stderr,
                          env=env, pass_fds=pass_fds)
        children.append(sender)
        capture.stdout.close()
        ready(LOG, f'PAB_READY {session} hook=1' if wifi else 'sender[usb]: connected', children)
        if not wifi:
            event('connect', session, 1)
        if pass_fds:
            writer.close()
            monitors = []
            for child in children:
                fd = os.pidfd_open(child.pid)
                resources.callback(os.close, fd)
                monitors.append(fd)
        print('ready', flush=True)
        sys.stdout.close()
        # The private datagram socket preserves message boundaries. Child exit
        # descriptors let us sleep until a transition or a pipeline failure.
        if pass_fds:
            while True:
                readable, _, _ = select.select([reader, *monitors], [], [])
                if readable != [reader]:
                    break
                action, seq = reader.recv(64).decode('ascii').split()
                try:
                    event(action, session, int(seq))
                except Exception as exc:
                    print('routing failed:', exc, file=sys.stderr)
        else:
            pid, status = os.wait()
            for p in children:
                if p.pid == pid:
                    p.returncode = os.waitstatus_to_exitcode(status)
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        resources.close()
        for p in reversed(children):
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=1)
                except sp.TimeoutExpired:
                    p.kill()
                    p.wait()
        cleanup(state)


def main():
    os.umask(0o077)
    ROOT.mkdir(mode=0o700, exist_ok=True)
    if ROOT.is_symlink() or ROOT.stat().st_uid != os.getuid():
        raise RuntimeError('Invalid session directory')
    if sys.argv[1] == 'run':
        supervise(*sys.argv[2:])
        return
    with (ROOT/'control.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        stop()
        mode = sys.argv[1]
        if mode == 'stop':
            return
        with LOG.open('w') as log:
            child = sp.Popen([sys.executable, '-B', __file__, 'run', mode, sys.argv[2],
                              str(secrets.randbits(63)), sys.argv[3]], start_new_session=True,
                             stdin=sp.DEVNULL, stdout=sp.PIPE, stderr=log, text=True)
            if not select.select([child.stdout], [], [], 30)[0] or child.stdout.readline() != 'ready\n':
                if child.poll() is None:
                    child.terminate()
                child.wait(timeout=8)
                raise RuntimeError('Startup failed. See '+str(LOG))


if __name__ == '__main__':
    try:
        main()
    except Exception as exc:
        print('phone-audio:', exc, file=sys.stderr)
        sys.exit(1)
