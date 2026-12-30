# phone-audio-bridge

Low-latency PipeWire-to-Android audio forwarder with **Wi-Fi (UDP + Opus + PIN auth)** and **USB ADB (Raw PCM)** modes.

## Screenshots

### Interactive CLI Toolbox
![phone-audio CLI Toolbox](docs/screenshots/cli-toolbox.png)

### Android App (Adaptive Dark / Light)
<table>
  <tr>
    <td align="center">
      <img src="docs/screenshots/android-dark.png" width="270" alt="Phone Audio Bridge Dark Mode (Matte Graphite)" />
      <br /><sub><b>Dark</b> — Matte Graphite</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/android-light.png" width="270" alt="Phone Audio Bridge Light Mode (Warm Paper)" />
      <br /><sub><b>Light</b> — Warm Paper</sub>
    </td>
  </tr>
</table>

## Features

- **Interactive CLI Toolbox (`phone-audio`):** detached background streaming (`setsid`), `STANDBY`/`STREAMING` live state, live log viewer (`ctrl+c` returns to menu without dropping audio), safe `key=value` config (`~/.config/phone-audio-bridge/config`, `chmod 600`).
- **Smart Auto-Switch & Instant Disconnect (v2.4):** laptop stays on internal speakers in `STANDBY [wifi]` until phone connects, switches automatically on `Connect`, restores speakers on `Disconnect` / timeout / USB unplug; stopping host sends `3× PAB_HOST_BYE` (`< 50 ms` phone disconnect) plus `PortUnreachableException`, `5 s` loss, and `6 s` handshake timeouts.
- **Wireless Mode (UDP `:19850`, Opus `96–256 kbps`, 20 ms):** dedicated audio bitrate (`OPUS_SET_INBAND_FEC(0)` since `MediaCodec` ignores in-band FEC), `OPUS_RESET_STATE` on wake from silence, LAN discovery beacon on UDP `:19851`.
- **LAN Security:** 6-digit PIN authentication (constant-time comparison on host, `PAB_DENY` on mismatch) + strict sender IP/port validation on Android.
- **Efficiency & Silence Gating (DTX):** early-exit silence detection (skipped in standby), stops audio packets after 1.5 s silence (1 Hz keepalive), adaptive Android socket timeout (`250 ms` idle / `10 ms` active), `600 ms` auto-pause fallback, `WifiLock` released after 10 s idle, and quiet idle logs.
- **Lightweight Android APK (`phone-audio.apk`, ~39 KB):** CLI-built (zero Gradle/AndroidX), adaptive *Matte Graphite* / *Warm Paper* UI, live stereo L/R meter with peak hold, quick Mute, auto-mute on headset unplug (`ACTION_AUDIO_BECOMING_NOISY`), UDP burst drain, sender-restart sequence recovery, `MulticastLock` discovery, and `mediaPlayback` Foreground Service.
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
phone-audio wifi [--bg|--fg]   # start wireless udp/opus stream (PIN required by client)
phone-audio usb  [--bg|--fg]   # start usb adb/pcm stream
phone-audio pin [val|rotate]   # show, set, or rotate wireless auth PIN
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
