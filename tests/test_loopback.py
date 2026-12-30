#!/usr/bin/env python3
"""Loopback integration test for build/sender using an ephemeral localhost TCP server."""

import os
import socket
import struct
import subprocess
import sys
import threading

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SENDER = os.path.join(ROOT, "build", "sender")

MAGIC = 0x5041
HEADER_BYTES = 12
PCM_BYTES = 1920
FRAME_COUNT = 200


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


def main() -> int:
    if not os.path.isfile(SENDER):
        print(f"error: missing {SENDER}; run ./scripts/build.sh first", file=sys.stderr)
        return 1

    pcm_stream = bytes(((i * 37 + (i >> 8) * 13) & 0xFF) for i in range(FRAME_COUNT * PCM_BYTES))
    received_frames = []
    errors = []

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    srv.settimeout(10.0)
    port = srv.getsockname()[1]

    def server_worker() -> None:
        try:
            conn, _ = srv.accept()
            conn.settimeout(10.0)
            with conn:
                while True:
                    hdr = recv_exact(conn, HEADER_BYTES)
                    if not hdr:
                        break
                    if len(hdr) != HEADER_BYTES:
                        errors.append(f"truncated header: {len(hdr)} bytes")
                        break
                    magic, seq, ts_us, payload_len = struct.unpack("<HIIH", hdr)
                    payload = recv_exact(conn, payload_len)
                    if len(payload) != payload_len:
                        errors.append(f"truncated payload at seq={seq}: {len(payload)}/{payload_len}")
                        break
                    received_frames.append((magic, seq, ts_us, payload_len, payload))
        except Exception as exc:  # pragma: no cover
            errors.append(f"server exception: {exc}")
        finally:
            srv.close()

    thread = threading.Thread(target=server_worker, daemon=True)
    thread.start()

    proc = subprocess.run(
        [SENDER, "-H", "127.0.0.1", "-p", str(port), "-q"],
        input=pcm_stream,
        capture_output=True,
        timeout=15,
    )
    thread.join(timeout=10)

    if proc.returncode != 0:
        print(f"error: sender exited {proc.returncode}: {proc.stderr.decode(errors='replace')}", file=sys.stderr)
        return 1
    if errors:
        for e in errors:
            print(f"error: {e}", file=sys.stderr)
        return 1
    if len(received_frames) != FRAME_COUNT:
        print(f"error: expected {FRAME_COUNT} frames, got {len(received_frames)}", file=sys.stderr)
        return 1

    prev_ts = -1
    for idx, (magic, seq, ts_us, payload_len, payload) in enumerate(received_frames):
        if magic != MAGIC:
            print(f"error: frame {idx} bad magic 0x{magic:04x}", file=sys.stderr)
            return 1
        if seq != idx:
            print(f"error: frame {idx} expected seq={idx}, got {seq}", file=sys.stderr)
            return 1
        if payload_len != PCM_BYTES:
            print(f"error: frame {idx} expected len={PCM_BYTES}, got {payload_len}", file=sys.stderr)
            return 1
        if ts_us < prev_ts:
            print(f"error: frame {idx} non-monotonic timestamp {ts_us} < {prev_ts}", file=sys.stderr)
            return 1
        expected_payload = pcm_stream[idx * PCM_BYTES : (idx + 1) * PCM_BYTES]
        if payload != expected_payload:
            print(f"error: frame {idx} payload mismatch", file=sys.stderr)
            return 1
        prev_ts = ts_us

    print(f"test_loopback: PASS ({FRAME_COUNT} frames, {FRAME_COUNT * PCM_BYTES} PCM bytes verified)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
