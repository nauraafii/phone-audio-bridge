# Windows Verification Handoff (Phone Audio Bridge)

Written: `2027-01-02`. Every claim below reflects the state observed at that time; re-check `git status`, branch HEAD, and CI before making changes.

## Current State

- **Repository:** `https://github.com/nauraafii/phone-audio-bridge.git`
- **Branch to check out:** `feat/windows-support` (latest pushed commit: `e610aeb`)
- **Android APK:** `v2.7.0` (`versionCode=10`, `minSdk=29`, `targetSdk=34`) on `main` (`330c28c`) — already published in GitHub Releases (`v2.7.0`).
- **CI status on `e610aeb` (`windows.yml`, run `53294277466`):**
  - Build MSVC (`windows-2022`): PASS
  - `framing`: PASS (`0.01s`)
  - `audio`: PASS (`0.00s`)
  - `usb-integration`: PASS (`0.55s`)
  - `wifi-integration`: **FAIL** at `host/windows/test_wifi.py:59` (`assert byes==[b'PAB_HOST_BYE\n']*3`)

## Relevant Files

- `host/windows/main.cpp` — WASAPI Process Loopback (`ActivateAudioInterfaceAsync` loaded dynamically from `mmdevapi.dll`, fallback to device loopback), Wi-Fi UDP/Opus host (`OPUS_SIGNAL_MUSIC`, `INBAND_FEC=0`, `COMPLEXITY=5`), `doctor`, `--keep-speakers`
- `host/windows/mute.hpp` — RAII `SpeakerMuteGuard` (`IAudioEndpointVolume` on default `eRender`/`eConsole`)
- `host/windows/usb.hpp` — ADB USB PCM host integrated with `SpeakerMuteGuard`
- `host/windows/audio.hpp` — queue and 44.1/48 kHz resampler
- `host/windows/CMakeLists.txt` — MSVC/MinGW build & CTest definitions (note pre-existing typo: `WIN32_LEAN_AND_ME` instead of `WIN32_LEAN_AND_MEAN`)
- `host/windows/test_wifi.py` — synthetic Wi-Fi integration test (currently failing in CI at line 59)
- `host/windows/README.md` — Windows user/build guide
- `docs/windows-plan.md` — architecture and phased roadmap

## Step-by-Step Tasks for the Windows AI Agent

1. **Sync & verify repo state**
   ```powershell
   git fetch origin
   git checkout feat/windows-support
   git pull origin feat/windows-support
   git status -sb
   git log -1 --oneline
   ```

2. **Reproduce & fix `wifi-integration` failure (`host/windows/test_wifi.py:59`)**
   - Configure and build Release x64:
     ```powershell
     cmake -S host/windows -B build/windows -A x64
     cmake --build build/windows --config Release
     ctest --test-dir build/windows -C Release --output-on-failure
     ```
   - Inspect actual contents of `byes` when `test_idle()` fails. Hypothesis to verify: a `KEEPALIVE` packet (`1 s` interval) may arrive after `CTRL_BREAK_EVENT` and before the 3 `PAB_HOST_BYE\n` packets.
   - Fix the root cause cleanly (in `test_wifi.py` if it is a test-filtering bug, or in `main.cpp` if host shutdown actually drops/corrupts `PAB_HOST_BYE`).
   - Also fix the pre-existing `WIN32_LEAN_AND_ME` typo in `host/windows/CMakeLists.txt` (verify build stays clean under MSVC `/W4 /EHsc`).
   - Re-run `ctest` until all 4 tests pass (`framing`, `audio`, `wifi-integration`, `usb-integration`).

3. **Run `doctor` and confirm Process Loopback**
   ```powershell
   .\build\windows\Release\phone-audio.exe doctor
   ```
   - Confirm output prints `Process loopback: available`.
   - Record Windows version/build (`winver` / `Get-ComputerInfo` OS build) alongside the output.

4. **Physical Wi-Fi verification (with Android APK v2.7.0 on same LAN)**
   - **Standby:** start `.\build\windows\Release\phone-audio.exe wifi` (do not connect APK yet). Confirm laptop speakers stay **unmuted**.
   - **Connect & unity gain:** connect APK using the displayed IPv4 + 6-digit PIN. Confirm laptop speakers automatically **mute**, and phone audio stays at **full loudness (comparable to Linux)** even when Windows volume is lowered to ~20% or muted manually.
   - **Auto-mute restore paths** (verify each individually):
     - Tap Disconnect in APK (`PAB_BYE`) -> speakers restore automatically.
     - Network/Wi-Fi drop past 6 s timeout -> speakers restore automatically.
     - Press `Ctrl+C` while connected -> speakers restore automatically.
     - Close the terminal window (`CTRL_CLOSE_EVENT`) while connected -> speakers restore automatically.
     - Switch default Windows output device (e.g. plug/unplug headset or switch to HDMI) while connected -> previous endpoint restored and new default muted.
   - **`--keep-speakers`:** run `.\build\windows\Release\phone-audio.exe wifi --keep-speakers` and confirm laptop speakers stay audible while streaming to phone.
   - **Stability:** check latency, lip-sync, and screen-off behavior on phone; record any underruns/dropouts or console errors.

5. **Physical USB verification**
   - Build `receiver.dex` if not already placed next to `phone-audio.exe`:
     ```powershell
     .\host\windows\build-receiver.ps1
     Copy-Item build\windows-receiver\receiver.dex build\windows\Release\
     ```
   - Run `.\build\windows\Release\phone-audio.exe usb` (or `--serial <ID>` if multiple devices are attached).
   - Verify audio quality, speaker auto-mute on connect, restore on `Ctrl+C`, and clean handling/recovery when the USB cable is unplugged.

6. **Report & decide integration**
   - Summarize: exact files modified, `ctest` output, `doctor` output, Windows build number, pass/fail table for every physical check, and any remaining issues.
   - Only commit/push fixes to `feat/windows-support` or merge into `main` when authorized by the user.
