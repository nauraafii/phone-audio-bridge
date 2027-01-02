# Phone Audio Bridge for Windows (experimental)

This host has not been validated on a physical Windows PC or Android device. See `docs/windows-plan.md` in the source tree for the remaining device and long-running checks. CI artifacts and locally cross-compiled ZIPs are experimental builds, not public releases.

## Run

Extract the ZIP to a writable folder and open PowerShell there:

```powershell
.\phone-audio.exe doctor
.\phone-audio.exe wifi
.\phone-audio.exe wifi --keep-speakers
# or, with Android USB debugging enabled and adb.exe on PATH:
.\phone-audio.exe usb
.\phone-audio.exe usb --serial DEVICE_SERIAL
.\phone-audio.exe usb --serial DEVICE_SERIAL --keep-speakers
```

For Wi-Fi, use discovery in the Android app or enter one of the displayed IPv4 addresses and the six-digit console PIN. Audio and PIN are unencrypted: use a trusted LAN. `doctor` checks the output endpoint, Process Loopback availability, local UDP bind, and availability of optional ADB; a successful bind does not prove that Windows Firewall allows traffic. If needed, create a Private-profile inbound UDP rule for this executable restricted to the local subnet in Windows Defender Firewall with Advanced Security. Audio/control uses UDP 19850 and discovery broadcasts use UDP 19851. Delete the rule in the same interface when finished. The program does not create firewall rules.

For USB, obtain `adb.exe` from Android SDK Platform Tools and authorize USB debugging on the phone. The ZIP's `receiver.dex` must stay next to the executable. It is built from the same checkout as the host. If more than one authorized device is connected, use `--serial`; list serials with `adb devices`. The program pushes a uniquely named DEX to the selected phone, creates a dynamic forward, and attempts to clean up its own receiver, forward and DEX on exit or startup failure. If a cable disconnect prevents cleanup, reconnect and inspect `adb forward --list` and `/data/local/tmp/` for the session's resources.

### Capture, loudness, and speaker auto-mute

- **Primary (Windows 10 Build 20348+ / Windows 11): WASAPI Process Loopback** (`VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK`, excluding this process tree). Audio is captured **pre-endpoint-volume at 100% unity gain**, so lowering or muting laptop speakers does not reduce phone loudness.
- **Automatic speaker mute:** When Process Loopback is active and `--keep-speakers` is **not** passed, the host leaves speakers untouched during Wi-Fi standby, mutes the default render endpoint (`IAudioEndpointVolume`) once a client connects (Wi-Fi `PAB_SUB` accepted or USB connected), tracks default render endpoint changes (restoring the old endpoint and muting the new one), and restores the previous mute state on disconnect (`PAB_BYE`, 6 s timeout, USB disconnect, `Ctrl+C`, `CTRL_CLOSE_EVENT`, or fallback to device loopback) **only if it applied the mute**. Pass `--keep-speakers` to keep local speakers audible.
- **Fallback (older Windows 10 or activation failure): default-endpoint WASAPI loopback.** Because muting the physical endpoint would silence standard device loopback, speakers are **never** muted in fallback mode, and Windows master volume affects captured loudness. Supported fallback endpoint formats are mono/stereo float32 or integer PCM 16/24/32-bit at 44.1 or 48 kHz; other formats are rejected and retried.
- **Opus settings:** Matches Linux `host/sender.c` (`160 kbps`, `OPUS_SIGNAL_MUSIC`, `OPUS_SET_INBAND_FEC(0)`, `OPUS_SET_COMPLEXITY(5)`).

Exclusive audio, protected content, Process Loopback unity-gain/auto-mute behavior, mute restoration on sleep/crash, and endpoint changes require physical Windows verification after rebuild. Ctrl+C stops the foreground process. To remove the host, delete its extracted folder and any firewall rule you created. No Android migration is needed.

## Build

On Windows x64, install Visual Studio 2022 with the Desktop development with C++ workload, CMake, Python 3, a JDK and Android SDK build-tools. In Developer PowerShell from the source tree:

```powershell
cmake -S host/windows -B build/windows -A x64
cmake --build build/windows --config Release
ctest --test-dir build/windows -C Release --output-on-failure
./host/windows/build-receiver.ps1
Copy-Item build/windows-receiver/receiver.dex build/windows/Release/
```

The first CMake configure downloads Opus 1.5.2 from Xiph and checks its SHA-256. Opus and the MSVC runtime are linked statically. The GitHub workflow builds the DEX from the same checkout, runs CTest, and creates a ZIP plus SHA-256. A clean-machine runtime check remains required. A locally cross-compiled MinGW ZIP may use a different runtime and includes its corresponding notices.
