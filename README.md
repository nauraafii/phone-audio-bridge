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

- **Interactive CLI Toolbox (`phone-audio`):** detached background streaming, `STANDBY`/`STREAMING` live state, live log viewer (`ctrl+c` returns to menu without dropping audio), safe `key=value` config (`~/.config/phone-audio-bridge/config`, `chmod 600`).
- **Smart Auto-Switch (v2.5)** keeps the current output in standby. Connect snapshots the current default and follows its streams. Disconnect honors a newer manual selection, otherwise restores the prior output. If that device disappears, the bridge looks for an internal speaker and requests a desktop notification. Streams already routed to another output such as HDMI stay there. Menu option 7 explicitly overrides this for all streams.
- **Session lifecycle** uses numbered events, a private local socket and a fallback event hook. Android sends up to three BYEs before closing on user disconnect. Profile changes keep the subscription. Host shutdown sends three HOST_BYEs. If control packets are lost, the host expires the subscription six seconds after the last renewal.
- **Upgrade from v2.4** requires exiting the old interactive menu with `0`, then reopening the updated CLI and restarting the session. Update the Android app too for phone-side disconnect fixes. `LEGACY` indicates an old running session. For `ROUTING FAILED`, check `phone-audio logs` and select a working output before retrying.
- **Wireless Mode (UDP `:19850`, Opus `96–256 kbps`, 20 ms):** dedicated audio bitrate (`OPUS_SET_INBAND_FEC(0)` since `MediaCodec` ignores in-band FEC), `OPUS_RESET_STATE` on wake from silence, LAN discovery beacon on UDP `:19851` (automatically paused while a client is connected and resumed on disconnect).
- **Trusted LAN only.** Use `phone-audio pin` to show the pairing PIN. The default is six digits. UDP source filtering and PIN checks do not encrypt the audio or the PIN.
- **Efficiency & Silence Gating (DTX):** early-exit silence detection (skipped in standby), stops audio packets after 1.5 s silence (1 Hz keepalive), adaptive Android socket timeout (`250 ms` idle / `2 ms` PCM flush / `10 ms` active), `600 ms` auto-pause fallback, `WifiLock` released after 10 s idle, screen-off `PAB_PING` uplink pacing (30 ms, DSCP EF `0xB8`), and quiet idle logs. An established Android session probes the host if replies stop. It tries a fresh UDP socket and can recover for up to 45 seconds. Explicit Disconnect and graceful host shutdown still end the session promptly.
- **Smooth playback (v2.7.0):** O(1) 32-slot circular ring buffer (`640 ms` backing capacity, zero per-packet allocation, `timestamp_us` transit jitter & clock-drift tracking) with **3 buffer profiles** (`Low · 40ms`, `Smooth · 80ms`, `Safe · 360ms`). On `Low` and `Smooth`, an **Adaptive Screen-Off Cushion** expands the queue target to `360 ms` (`520 ms` burst headroom) on screen-off or `>=120 ms` arrival gaps with `8 ms` soft PCM fade-in/out to prevent dropped bursts and clicks, then returns to steady-state via `PlaybackParams` (`1.03x`, with clean single re-anchor fallback when a device HAL rejects `PlaybackParams`, as observed on SM-A075F). Downlink UDP uses default `AC_BE` (`0x00`) rather than `AC_VO` (`0xB8`). Use `Safe · 360ms` when you want zero transition pause during screen-off music playback.
- **Lightweight Android APK (`phone-audio.apk`, ~46 KB):** CLI-built (zero Gradle/AndroidX), adaptive *Matte Graphite* / *Warm Paper* UI, live stereo L/R meter with peak hold, quick Mute, auto-mute on headset unplug (`ACTION_AUDIO_BECOMING_NOISY`), `AudioRouting` route-change reset, UDP burst drain (`24`), sender-restart sequence recovery, `MulticastLock` discovery (paused while connected), battery-optimization status banner, and `mediaPlayback` Foreground Service.
- **USB Mode (dynamic local TCP port via ADB, Raw PCM 10 ms):** PCM fallback via `app_process` DEX (`~5 KB`) with `THREAD_PRIORITY_URGENT_AUDIO` and `ERROR_DEAD_OBJECT` output-route recovery.
- **OEM Wi-Fi note:** On devices such as Samsung SM-A075F (MediaTek MT6631, Android 17), `CMD_SET_SUSPEND_OPT_ENABLED screen=off` forces ~4× 240–327 ms DTIM sleep cycles right as the screen turns off even under 200 pps DSCP EF traffic, and `wifi_suspend_optimizations_enabled=0` is ignored by mainline Wi-Fi. Use **Safe · 360ms**, disable **Intelligent Wi-Fi → Wi-Fi power saving mode** / **Switch to better Wi-Fi networks**, or switch to **USB mode** for guaranteed zero-stutter transitions.

## Windows (experimental)

A Windows Wi-Fi host is under development; see [its build and usage guide](host/windows/README.md) and [the Windows plan](docs/windows-plan.md). Wi-Fi and USB have not yet been validated on physical Windows or Android devices.

## Build

Runtime requires Linux, Bash, Python 3.9+, PipeWire with pipewire-pulse, pw-record and pactl with JSON support. Desktop notifications use notify-send when available. USB also requires adb.

Build dependencies (Debian/Ubuntu/Mint): `gcc`, `pkg-config`, `libopus-dev`, `default-jdk-headless`, `google-android-build-tools-34.0.0-installer`, `google-android-platform-34-installer`, `adb`.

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
python3 -B -m unittest discover -s tests -p test_cli.py
javac --release 8 -d build/test-java android-app/src/com/phoneaudio/app/{SessionWorker,IdleRecovery,PlayoutQueue}.java android-app/tests/{SessionStopTest,IdleRecoveryTest,PlayoutQueueTest}.java
java -ea -cp build/test-java com.phoneaudio.app.SessionStopTest
java -ea -cp build/test-java com.phoneaudio.app.IdleRecoveryTest
java -ea -cp build/test-java com.phoneaudio.app.PlayoutQueueTest
# Optional isolated audio graph with WirePlumber 0.5, pacat and dbus-run-session
PAB_CYCLES=30 tests/test_pipewire.sh
```
