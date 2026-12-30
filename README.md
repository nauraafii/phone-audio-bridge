# phone-audio-bridge

Low-latency, zero-APK Linux (PipeWire) to Android audio forwarder over USB ADB.

Built to work around an unresponsive 3.5 mm audio jack and broken internal laptop speakers by turning an Android phone into a lightweight wired audio receiver without motherboard repair or extra hardware.

## Architecture

```mermaid
flowchart LR
    A["Linux Apps"] --> B["PipeWire Virtual Sink (phone_audio)"]
    B --> C["pw-record (48 kHz, s16le, 2 ch, 10 ms)"]
    C -->|"stdout pipe"| D["build/sender (C, TCP_NODELAY)"]
    D -->|"adb forward tcp:19850 -> localabstract:phoneaudio"| E["Android Receiver (app_process DEX)"]
    E --> F["AudioTrack (LOW_LATENCY + drift guard)"]
```

### Design Choices

- **No APK / no Gradle (`scrcpy`-style `app_process`):** `Receiver.java` compiles against minimal compile-time stubs into a **~4.8 KB** DEX pushed to `/data/local/tmp/phone-audio.dex`. Stub classes are excluded from the DEX.
- **Zero transcoding overhead:** Streams raw PCM (`48 kHz`, `s16le`, stereo = `192 KB/s` / `~1.54 Mbps`), trivial over USB 2.0 and light on dual-core CPUs.
- **Bounded latency:** Uses `TCP_NODELAY`, `SO_SNDBUF = 16384`, `10 ms` framing, and `AudioTrack.PERFORMANCE_MODE_LOW_LATENCY` (API 26+). The receiver drops excess queued frames when socket backlog exceeds `~40 ms` (`4` packets) to prevent latency creep.
- **Safe sink lifecycle:** Captures the previous default sink and exact `module-null-sink` ID, restoring both automatically on `EXIT`, `INT`, or `TERM`.

## Wire Protocol (v1)

Every packet consists of a **12-byte little-endian header** followed by a raw PCM payload (`1920` bytes for a `10 ms` stereo frame at `48 kHz`, `16-bit`):

| Offset | Size | Field | Description |
| :--- | :--- | :--- | :--- |
| `0` | 2 B (`uint16`) | `magic` | Fixed frame marker `0x5041` (`"PA"` LE) |
| `2` | 4 B (`uint32`) | `seq` | Monotonic packet sequence number |
| `6` | 4 B (`uint32`) | `timestamp_us` | Host `CLOCK_MONOTONIC` offset in microseconds |
| `10` | 2 B (`uint16`) | `payload_len` | Payload length in bytes (`1..4096`, normally `1920`) |
| `12` | `payload_len` | `payload` | Interleaved `s16le` stereo PCM samples |

## Project Layout

```text
host/
  protocol.h              # Shared constants and explicit LE pack/unpack helpers
  sender.c                # C stdin-to-TCP frame sender with retry and 5 s stats
android/
  src/com/phoneaudio/
    Receiver.java         # Headless LocalServerSocket + AudioTrack receiver
  stubs/android/          # Compile-time-only Android API stubs (excluded from DEX)
scripts/
  build.sh                # Builds build/sender and build/receiver.dex
  phone-audio.sh          # CLI: doctor, start, stop, status
tests/
  test_framing.c          # Protocol header round-trip and bounds unit tests
  test_loopback.py        # End-to-end localhost TCP loopback test
```

## Requirements

**Host (Linux):**
- PipeWire with `pw-record` and `pactl`
- `adb` (Android Platform Tools)
- `gcc` (C11)
- `javac` (JDK 11+ / OpenJDK) and `d8` (Android Build-Tools; e.g. `google-android-build-tools-34.0.0-installer` on Debian)
- `python3` (for the loopback test)

**Device (Android):**
- Android 6.0+ (API 23+; API 26+ enables `PERFORMANCE_MODE_LOW_LATENCY`)
- **USB Debugging** enabled in Developer Options and a data-capable USB cable

## Quick Start

```bash
# 1. Build host sender and Android DEX
./scripts/build.sh

# 2. Verify host dependencies, artifacts, and ADB authorization
./scripts/phone-audio.sh doctor

# 3. Start audio forwarding (Ctrl+C stops and restores laptop speakers)
./scripts/phone-audio.sh start
```

### Other Commands

```bash
./scripts/phone-audio.sh status   # Show active sink, state file, and ADB forward
./scripts/phone-audio.sh stop     # Tear down any active session and restore sink
```

### Sender CLI Options

```text
./build/sender [-H host] [-p port] [-q]
  -H host   Target host (default: 127.0.0.1)
  -p port   Target TCP port (default: 19850)
  -q        Suppress periodic stderr statistics
```

## Verification

Run local tests without a connected phone:

```bash
bash -n scripts/build.sh scripts/phone-audio.sh
./scripts/build.sh
gcc -O2 -Wall -Wextra -Werror -std=c11 tests/test_framing.c -o build/test_framing && ./build/test_framing
python3 tests/test_loopback.py
```

Tested on a physical **Samsung `SM_A075F` (Android 17 / SDK 37)** with PipeWire 1.4.2 (`48 kHz`, `s16le`, stereo, `10 ms` frames, `~1547 kbps`).

## Troubleshooting

- **No sound in already-open apps:** Streams started before `./scripts/phone-audio.sh start` may remain attached to the previous sink. Pause/resume playback, reopen the tab, or switch the app's output to `PhoneAudio` in your sound settings.
- **No device in `adb devices`:** Confirm the cable carries data (not charge-only), enable **USB Debugging**, and accept the authorization prompt on the phone.
- **Laptop audio stuck on `PhoneAudio` after an abrupt crash:** Run `./scripts/phone-audio.sh stop` to unload the virtual sink and restore the previous default sink.

## Roadmap (v2)

- Wireless LAN mode over UDP with **Opus** encoding (`160-192 kbps`, lower bandwidth and better battery life)
- Silence/idle gating (DTX keepalive) to let the phone radio sleep during silence
- Lightweight CLI-built Android APK with foreground service, auto-discovery, and selectable buffer profiles
- Automatic migration of active PipeWire streams (`pactl move-sink-input`) on start

## License

[MIT](LICENSE)
