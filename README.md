# phone-audio-bridge

Low-latency PipeWire-to-Android audio forwarder with **Wi-Fi (UDP + Opus)** and **USB ADB (Raw PCM)** modes.

## Features

- **Interactive CLI Toolbox (`phone-audio`):** detached background streaming (`setsid`), live telemetry, optional live log viewer (`ctrl+c` returns to menu without dropping audio), persistent config (`~/.config/phone-audio-bridge/config`).
- **Wireless Mode (UDP `:19850`, Opus `96–256 kbps`, 20 ms, FEC):** ~9.6× lower bandwidth than raw PCM, LAN discovery beacon on UDP `:19851`.
- **Silence / Idle Gating (DTX):** stops audio packets after 1.5 s silence (1 Hz keepalive) and pauses Android `AudioTrack` to save battery.
- **Lightweight Android APK (`phone-audio.apk`, ~37 KB):** CLI-built (zero Gradle/AndroidX), adaptive *Matte Graphite* / *Warm Paper* UI, live stereo L/R meter with peak hold, quick Mute, *Low latency (40 ms)* / *Smooth (80 ms)* segmented switch, and `mediaPlayback` Foreground Service.
- **USB Mode (TCP `:19850` via ADB, Raw PCM 10 ms):** lossless fallback via `app_process` DEX (`~5 KB`).

## Build

Dependencies (Debian/Ubuntu/Mint): `gcc`, `pkg-config`, `libopus-dev`, `default-jdk-headless`, `google-android-build-tools-34.0.0-installer`, `google-android-platform-34-installer`, `adb`.

```bash
./scripts/build.sh
./scripts/phone-audio.sh install-cli
```

Outputs (gitignored): `build/sender`, `build/receiver.dex`, `build/phone-audio.apk`.

## Usage

### Interactive Toolbox
```bash
phone-audio
```

### Direct Commands
```bash
phone-audio wifi [--bg|--fg]   # start wireless udp/opus stream
phone-audio usb  [--bg|--fg]   # start usb adb/pcm stream
phone-audio logs               # tail live sender log
phone-audio status             # print compact session state
phone-audio stop               # stop stream and restore default sink
phone-audio doctor             # check toolchain, artifacts, network, ufw
phone-audio install-apk        # install build/phone-audio.apk via adb
```

If `ufw` is active on Linux:
```bash
sudo ufw allow from 192.168.1.0/24 to any port 19850 proto udp comment 'phone-audio-bridge'
```

## Tests

```bash
gcc -O2 -Wall -Wextra -Werror -std=c11 tests/test_framing.c -o build/test_framing && ./build/test_framing
python3 tests/test_loopback.py
```
