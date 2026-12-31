#!/usr/bin/env python3
"""Loopback integration tests for build/sender: USB (TCP PCM) + Wi-Fi (UDP Opus, PIN auth, DTX)."""

import math
import os
import select
import shutil
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SENDER = os.path.join(ROOT, "build", "sender")

MAGIC = 0x5042
VERSION = 2
FLAG_OPUS = 0x01
FLAG_KEEPALIVE = 0x02
FLAG_SILENCE_START = 0x04
HEADER_BYTES = 16
HEADER_FMT = "<HBBIIHH"
PCM_10MS = 1920
PCM_20MS = 3840
TEST_PIN = "654321"


def recv_exact(conn: socket.socket, n: int) -> bytes:
    chunks = []
    remaining = n
    while remaining > 0:
        data = conn.recv(remaining)
        if not data:
            break
        chunks.append(data)
        remaining -= len(data)
    return b"".join(chunks)


def test_usb_tcp() -> None:
    frame_count = 200
    pcm_stream = bytes(((i * 37 + (i >> 8) * 13) & 0xFF) for i in range(frame_count * PCM_10MS))
    frames = []
    errors = []

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    srv.settimeout(10.0)
    port = srv.getsockname()[1]

    def worker() -> None:
        try:
            conn, _ = srv.accept()
            conn.settimeout(10.0)
            with conn:
                while True:
                    hdr = recv_exact(conn, HEADER_BYTES)
                    if not hdr:
                        break
                    magic, ver, flags, seq, ts_us, plen, sframes = struct.unpack(HEADER_FMT, hdr)
                    payload = recv_exact(conn, plen)
                    if len(payload) != plen:
                        errors.append(f"truncated payload at seq={seq}")
                        break
                    frames.append((magic, ver, flags, seq, ts_us, plen, sframes, payload))
        except Exception as exc:
            errors.append(str(exc))
        finally:
            srv.close()

    t = threading.Thread(target=worker, daemon=True)
    t.start()

    proc = subprocess.run(
        [SENDER, "-m", "usb", "-H", "127.0.0.1", "-p", str(port), "-q"],
        input=pcm_stream,
        capture_output=True,
        timeout=15,
    )
    t.join(timeout=10)

    assert proc.returncode == 0, f"usb sender rc={proc.returncode}: {proc.stderr.decode()}"
    assert not errors, f"usb server errors: {errors}"
    assert len(frames) == frame_count, f"expected {frame_count} frames, got {len(frames)}"

    prev_ts = -1
    for i, (magic, ver, flags, seq, ts_us, plen, sframes, payload) in enumerate(frames):
        assert magic == MAGIC and ver == VERSION and flags == 0
        assert seq == i, f"seq mismatch {seq} != {i}"
        assert plen == PCM_10MS and sframes == 480
        assert ts_us >= prev_ts
        assert payload == pcm_stream[i * PCM_10MS : (i + 1) * PCM_10MS]
        prev_ts = ts_us

    print(f"test_loopback[usb]: PASS ({frame_count} frames, {frame_count * PCM_10MS} PCM bytes verified)")


def find_free_udp_port() -> int:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def test_wifi_udp_opus_pin_and_dtx() -> None:
    port = find_free_udp_port()
    with tempfile.TemporaryDirectory() as tmpdir:
        event_log = os.path.join(tmpdir, "events.log")
        hook_path = os.path.join(tmpdir, "hook.sh")
        with open(hook_path, "w", encoding="utf-8") as hf:
            hf.write(f'#!/usr/bin/env bash\necho "$*" >> "{event_log}"\n')
        os.chmod(hook_path, os.stat(hook_path).st_mode | stat.S_IXUSR)

        env = os.environ.copy()
        env.pop("PA_SESSION", None)
        env["PA_PIN"] = TEST_PIN
        proc = subprocess.Popen(
            [SENDER, "-m", "wifi", "-H", "127.0.0.1", "-p", str(port), "-d", "0", "-e", hook_path, "-q"],
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            env=env,
        )

        cli = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        cli.settimeout(0.5)

        try:
            # 1. Missing PIN must be denied.
            denied_missing = False
            for _ in range(30):
                cli.sendto(b"PAB_SUB\n", ("127.0.0.1", port))
                try:
                    data, _ = cli.recvfrom(128)
                    if data.startswith(b"PAB_DENY"):
                        denied_missing = True
                        break
                except socket.timeout:
                    time.sleep(0.05)
            assert denied_missing, "missing PIN was not rejected with PAB_DENY"

            # 2. Wrong PIN must be denied.
            cli.sendto(b"PAB_SUB 000000\n", ("127.0.0.1", port))
            data, _ = cli.recvfrom(128)
            assert data.startswith(b"PAB_DENY"), f"wrong PIN expected PAB_DENY, got {data!r}"

            # 3. Correct PIN must be accepted with PAB_ACK.
            cli.sendto(f"PAB_SUB {TEST_PIN}\n".encode("ascii"), ("127.0.0.1", port))
            data, _ = cli.recvfrom(128)
            assert data.startswith(b"PAB_ACK"), f"valid PIN expected PAB_ACK, got {data!r}"

            opus_count = 0
            silence_start_count = 0
            keepalive_count = 0
            expected_seq = None
            stop_rx = threading.Event()
            rx_errors = []

            def receiver() -> None:
                nonlocal opus_count, silence_start_count, keepalive_count, expected_seq
                while not stop_rx.is_set():
                    try:
                        pkt, _ = cli.recvfrom(4200)
                    except socket.timeout:
                        continue
                    if len(pkt) < HEADER_BYTES:
                        continue
                    magic, ver, flags, seq, _ts, plen, sframes = struct.unpack(HEADER_FMT, pkt[:HEADER_BYTES])
                    if magic != MAGIC or ver != VERSION:
                        rx_errors.append(f"bad header magic=0x{magic:x} ver={ver}")
                        continue
                    if expected_seq is not None and seq != expected_seq:
                        rx_errors.append(f"seq gap {seq} != {expected_seq}")
                    expected_seq = (seq + 1) & 0xFFFFFFFF
                    if flags & FLAG_SILENCE_START:
                        silence_start_count += 1
                        if plen != 0:
                            rx_errors.append("silence_start expected len=0")
                    elif flags & FLAG_KEEPALIVE:
                        keepalive_count += 1
                        if plen != 0:
                            rx_errors.append("keepalive expected len=0")
                    elif flags & FLAG_OPUS:
                        if plen <= 0 or HEADER_BYTES + plen != len(pkt) or sframes != 960:
                            rx_errors.append(f"bad opus frame plen={plen} pkt={len(pkt)} sframes={sframes}")
                        else:
                            opus_count += 1

            rx_thread = threading.Thread(target=receiver, daemon=True)
            rx_thread.start()

            sr = 48000
            sine_frame = bytearray(PCM_20MS)
            for i in range(960):
                s = int(32767 * 0.25 * math.sin(2.0 * math.pi * 440.0 * i / sr))
                struct.pack_into("<hh", sine_frame, i * 4, s, s)
            silence_frame = bytes(PCM_20MS)

            assert proc.stdin is not None
            for _ in range(25):
                proc.stdin.write(sine_frame)
                proc.stdin.flush()
                time.sleep(0.01)

            for _ in range(140):
                proc.stdin.write(silence_frame)
                proc.stdin.flush()
                time.sleep(0.02)

            cli.sendto(b"PAB_BYE\n", ("127.0.0.1", port))
            time.sleep(0.2)
            stop_rx.set()
            rx_thread.join(timeout=2)

            # 4. Re-subscribe, send SIGTERM, verify PAB_HOST_BYE arrives immediately.
            cli.sendto(f"PAB_SUB {TEST_PIN}\n".encode("ascii"), ("127.0.0.1", port))
            got_ack = False
            for _ in range(10):
                data, _ = cli.recvfrom(128)
                if data.startswith(b"PAB_ACK"):
                    got_ack = True
                    break
            assert got_ack, "re-subscribe did not receive PAB_ACK"

            proc.terminate()
            got_host_bye = False
            deadline = time.time() + 1.5
            while time.time() < deadline:
                try:
                    data, _ = cli.recvfrom(128)
                    if data.startswith(b"PAB_HOST_BYE"):
                        got_host_bye = True
                        break
                except socket.timeout:
                    continue
            assert got_host_bye, "expected PAB_HOST_BYE on sender SIGTERM"

            proc.stdin.close()
            rc = proc.wait(timeout=5)
            stderr = proc.stderr.read().decode(errors="replace") if proc.stderr else ""
            assert rc == 0, f"wifi sender rc={rc}: {stderr}"
            assert not rx_errors, f"wifi rx errors: {rx_errors}"
            assert opus_count >= 25, f"expected >=25 opus frames, got {opus_count}"
            assert silence_start_count == 1, f"expected 1 SILENCE_START, got {silence_start_count}"
            assert keepalive_count >= 1, f"expected >=1 KEEPALIVE, got {keepalive_count}"

            with open(event_log, "r", encoding="utf-8") as ef:
                events = [ln.strip() for ln in ef if ln.strip()]
            assert sorted(events) == sorted(["_on-event connect", "_on-event disconnect"] * 2), events
            assert "PAB_READY" not in stderr, stderr

            print(
                f"test_loopback[wifi]: PASS "
                f"(pin_auth=ok, opus={opus_count}, silence_start={silence_start_count}, "
                f"keepalive={keepalive_count}, host_bye=ok, hooks=ok)"
            )
        finally:
            cli.close()
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=3)


def test_wifi_session_hooks() -> None:
    with tempfile.TemporaryDirectory() as tmpdir, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
        cli.settimeout(2)
        address = ("127.0.0.1", find_free_udp_port())
        hook = os.path.join(tmpdir, "hook.sh")
        log = os.path.join(tmpdir, "events.log")
        with open(hook, "w", encoding="utf-8") as hf:
            hf.write("""#!/bin/sh
echo "$*" >> "$EVENT_LOG"
if [ "/proc/$$/fd/$EXTRA_FD" -ef /dev/null ]; then exit 12; fi
if [ "$4" = 1 ]; then exit 17; fi
""")
        cmd = [SENDER, "-m", "wifi", "-H", address[0], "-p", str(address[1]), "-d", "0", "-e", hook, "-q"]
        env = dict(os.environ, PA_SESSION="1234567890123456789", PA_PIN="", EVENT_LOG=log)

        def assert_rejected(environment):
            result = subprocess.run(cmd, env=environment, input=b"", capture_output=True, timeout=2)
            assert result.returncode != 0 and b"PAB_READY" not in result.stderr, result

        assert_rejected(env)  # Non-executable hook.
        os.chmod(hook, 0o700)
        assert_rejected(dict(env, PA_SESSION="123x"))
        with open(os.devnull, "rb") as extra:
            env["EXTRA_FD"] = str(extra.fileno())
            proc = subprocess.Popen(cmd, env=env, stdin=subprocess.PIPE, stderr=subprocess.PIPE,
                                    pass_fds=(extra.fileno(),))
            try:
                assert proc.stderr and select.select([proc.stderr], [], [], 2)[0], "no readiness signal"
                ready = proc.stderr.readline()
                assert ready == b"PAB_READY 1234567890123456789 hook=1\n", ready
                assert_rejected(env)  # Second sender cannot claim the same UDP port.
                for message in (b"PAB_SUB", b"PAB_SUB", b"PAB_BYE", b"PAB_SUB"):
                    cli.sendto(message, address)
                    if message == b"PAB_SUB":
                        assert cli.recv(128) == b"PAB_ACK\n"
                _, stderr = proc.communicate(timeout=3)  # EOF while connected.
                assert proc.returncode == 0 and b"exited with status 17" in stderr, stderr
                assert b"status 12" not in stderr, stderr
                assert cli.recv(128) == b"PAB_HOST_BYE\n"
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=2)

        with open(log, encoding="utf-8") as ef:
            events = sorted(ef.read().splitlines(), key=lambda line: int(line.split()[-1]))
        assert events == [
            f"_on-event {event} {env['PA_SESSION']} {i}"
            for i, event in enumerate(("connect", "disconnect", "connect", "disconnect"), 1)
        ], events
        print("test_loopback[session]: PASS (readiness, validation, hook numbering, fd isolation, errors, EOF)")


def test_wifi_ping_keeps_session_alive() -> None:
    port = find_free_udp_port()
    with tempfile.TemporaryDirectory() as tmpdir, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
        event_log = os.path.join(tmpdir, "events.log")
        hook_path = os.path.join(tmpdir, "hook.sh")
        with open(hook_path, "w", encoding="utf-8") as hf:
            hf.write(f'#!/usr/bin/env bash\necho "$2" >> "{event_log}"\n')
        os.chmod(hook_path, 0o700)
        env = dict(os.environ, PA_PIN="")
        env.pop("PA_SESSION", None)
        proc = subprocess.Popen(
            [SENDER, "-m", "wifi", "-H", "127.0.0.1", "-p", str(port), "-d", "0", "-e", hook_path, "-q"],
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            env=env,
        )
        cli.settimeout(0.5)
        try:
            got_ack = False
            for _ in range(30):
                cli.sendto(b"PAB_SUB\n", ("127.0.0.1", port))
                try:
                    if cli.recvfrom(128)[0] == b"PAB_ACK\n":
                        got_ack = True
                        break
                except socket.timeout:
                    time.sleep(0.05)
            assert got_ack, "initial PAB_SUB was not acknowledged"

            # Keep the session alive past the 6 s subscribe timeout using PAB_PING only.
            for _ in range(14):
                cli.sendto(b"PAB_PING\n", ("127.0.0.1", port))
                time.sleep(0.5)
            # PAB_PING must not generate a downlink PAB_ACK reply.
            cli.settimeout(0.1)
            unexpected = None
            try:
                unexpected = cli.recvfrom(128)[0]
            except socket.timeout:
                pass
            assert unexpected is None, f"PAB_PING must not trigger reply, got {unexpected!r}"
            cli.sendto(b"PAB_BYE\n", ("127.0.0.1", port))
            time.sleep(0.2)
            assert proc.stdin is not None
            proc.stdin.close()
            rc = proc.wait(timeout=5)
            assert rc == 0, f"ping sender rc={rc}"
            with open(event_log, "r", encoding="utf-8") as ef:
                events = [ln.strip() for ln in ef if ln.strip()]
            assert events == ["connect", "disconnect"], events
            print("test_loopback[ping]: PASS (keeps session >6s with zero downlink reply or extra hook)")
        finally:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=3)


def test_wifi_beacon_gating() -> None:
    strace = shutil.which("strace")
    if not strace:
        print("test_loopback[beacon]: SKIP (strace not installed)")
        return
    port = find_free_udp_port()
    disc_port = find_free_udp_port()
    with tempfile.TemporaryDirectory() as tmpdir, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
        trace_path = os.path.join(tmpdir, "strace.log")
        env = dict(os.environ, PA_PIN="")
        env.pop("PA_SESSION", None)
        proc = subprocess.Popen(
            [strace, "-q", "-e", "trace=sendto", "-o", trace_path,
             SENDER, "-m", "wifi", "-H", "127.0.0.1", "-p", str(port),
             "-d", str(disc_port), "-q"],
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            env=env,
        )
        cli.settimeout(0.5)
        try:
            def beacon_count() -> int:
                try:
                    with open(trace_path, "r", encoding="utf-8", errors="replace") as tf:
                        return sum(1 for ln in tf if "PAB2|" in ln)
                except FileNotFoundError:
                    return 0

            # 1. Initial beacon while waiting.
            deadline = time.time() + 2.0
            while time.time() < deadline and beacon_count() < 1:
                time.sleep(0.05)
            initial = beacon_count()
            assert initial >= 1, f"expected initial PAB2 beacon, got {initial}"

            # 2. Subscribe and verify beacons stay paused past BEACON_INTERVAL (2 s).
            got_ack = False
            for _ in range(20):
                cli.sendto(b"PAB_SUB\n", ("127.0.0.1", port))
                try:
                    if cli.recvfrom(128)[0] == b"PAB_ACK\n":
                        got_ack = True
                        break
                except socket.timeout:
                    time.sleep(0.05)
            assert got_ack, "beacon test PAB_SUB not acknowledged"
            time.sleep(0.15)
            connected_start = beacon_count()
            for _ in range(6):
                cli.sendto(b"PAB_PING\n", ("127.0.0.1", port))
                time.sleep(0.45)
            connected_end = beacon_count()
            assert connected_end == connected_start, (
                f"beacons must stop while connected ({connected_start} -> {connected_end})"
            )

            # 3. Disconnect and verify beacon resumes promptly.
            cli.sendto(b"PAB_BYE\n", ("127.0.0.1", port))
            deadline = time.time() + 1.5
            while time.time() < deadline and beacon_count() <= connected_end:
                time.sleep(0.05)
            after_bye = beacon_count()
            assert after_bye > connected_end, (
                f"beacon must resume after PAB_BYE ({connected_end} -> {after_bye})"
            )

            assert proc.stdin is not None
            proc.stdin.close()
            rc = proc.wait(timeout=5)
            assert rc == 0, f"beacon sender rc={rc}"
            print(f"test_loopback[beacon]: PASS (wait={initial}, connected=+0, resumed=+{after_bye - connected_end})")
        finally:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=3)


def main() -> int:
    if not os.path.isfile(SENDER):
        print(f"error: missing {SENDER}; run ./scripts/build.sh first", file=sys.stderr)
        return 1
    test_wifi_session_hooks()
    test_wifi_beacon_gating()
    test_wifi_ping_keeps_session_alive()
    test_usb_tcp()
    test_wifi_udp_opus_pin_and_dtx()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
