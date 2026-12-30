# phone-audio-bridge (v2)

Tool ultra-ringan untuk meneruskan audio laptop Linux (**PipeWire**) ke HP Android — mendukung **Wi-Fi (UDP + Opus + APK ringan tanpa Gradle)** dan **USB ADB (Raw PCM lossless)**.

## Fitur Utama v2

- **Mode Wi-Fi (Default):** Codec **Opus 160 kbps** (20 ms, 48 kHz stereo, FEC aktif) — hemat bandwidth ~9,6× dibanding raw PCM dan lebih awet baterai.
- **Auto-Discovery LAN:** Broadcast beacon UDP `:19851` (plus input IP manual jika Wi-Fi kampus memblokir broadcast).
- **Silence / Idle Gating (DTX):** Setelah sunyi > 1,5 detik, sender berhenti mengirim frame audio dan hanya mengirim *keepalive* 1 Hz; `AudioTrack` HP otomatis pause sehingga radio Wi-Fi bisa istirahat.
- **2 Profil Buffer di APK:** *Low Latency* (~40 ms) dan *Smooth* (~80 ms).
- **Auto-Move Stream & Shortcut Global:** Otomatis memindahkan aplikasi yang sedang bermain ke `PhoneAudio` saat mulai, dan mengembalikan ke speaker asal saat berhenti.
- **Mode USB Tetap Tersedia:** Raw PCM 10 ms via ADB (`app_process` DEX ~5 KB, bebas kabel kalau ingin nirkabel).

## Build

Dependensi Ubuntu/Debian/Mint: `gcc`, `pkg-config`, `libopus-dev`, `default-jdk-headless`, `google-android-build-tools-34.0.0-installer`, `google-android-platform-34-installer`, `adb`.

```bash
./scripts/build.sh
./scripts/phone-audio.sh install-cli   # memasang command global 'phone-audio'
phone-audio doctor
```

Output build (di-ignore Git):
- `build/sender` (C + `libopus`)
- `build/receiver.dex` (mode USB `app_process`)
- `build/phone-audio.apk` (mode Wi-Fi standalone APK)

## Pemakaian Harian

### 1. Mode Wi-Fi (Bebas Kabel)
Pasang APK sekali saja lewat kabel USB:
```bash
phone-audio install-apk
```
Lalu **cabut kabel USB** dan jalankan:
```bash
phone-audio wifi
```
Buka aplikasi **Phone Audio Bridge** di HP → tap laptop yang muncul (atau isi IP manual) → **Connect**.
Tekan `Ctrl+C` di laptop atau **Disconnect** di notifikasi HP untuk berhenti.

### 2. Mode USB (Lossless, Tanpa APK)
```bash
phone-audio usb
```

### Perintah Lain
```bash
phone-audio status
phone-audio stop
```

## Pengujian Lokal

```bash
gcc -O2 -Wall -Wextra -Werror -std=c11 tests/test_framing.c -o build/test_framing && ./build/test_framing
python3 tests/test_loopback.py
```
