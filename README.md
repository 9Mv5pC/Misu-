# Misu Player

A host–client synchronized music player for Android. One phone acts as the **Host**, other phones join over Wi-Fi, and everyone plays the same song at the same moment. No internet or cloud server is needed: devices talk directly to each other.

> **বাংলায় সংক্ষেপে:** Misu Player একটি Android অ্যাপ, যেখানে একটি ফোন Host হয় আর বাকি ফোনগুলো Wi-Fi দিয়ে join করে একসাথে একই গান একই সময়ে বাজায়। সার্ভার বা ইন্টারনেট লাগে না। নিচে ইংরেজিতে বিস্তারিত দেওয়া আছে, আর শেষে বাংলা সারাংশ আছে।

- **Package:** `com.aistudio.misuplayer.qxkrvn`
- **Android support:** Android 9 (API 28) and newer
- **Stack:** Kotlin, Jetpack Compose, Media3 / ExoPlayer, OkHttp, CameraX + ZXing
- **App languages:** English, বাংলা

---

## Features

### Home
- **Host a session** and **Join a session** buttons.
- A banner appears while a session is running so you can jump back to the player.

### Host screen
- **Song picker:** choose an audio file using the system file picker.
- **QR code:** a pairing QR with a 3-minute countdown and a *Refresh* button.
- **6-digit PIN:** for joining without scanning a QR code.
- **Join-window switch:** allow or stop new devices from joining.
- **Approval dialog:** the Host approves or rejects every join request.
- **Connected devices list:** name, status, sync error (ms), and *Kick* with a confirmation dialog. Up to 8 devices.
- **Start Playing:** enabled once a track is loaded and the approved devices are READY.

### Join screen
- **Scan QR Code** (camera) or **Enter IP & PIN**.
- **Auto-discovery** of sessions on the same Wi-Fi (mDNS service `_misuplayer._tcp`). If your router uses client isolation, use the Host phone's hotspot or enter the IP manually.
- **Step-by-step progress:**
  1. Connecting to the TLS 1.3 Host socket
  2. Verifying PAKE / QR challenge and the 4-digit SAS code
  3. Downloading and verifying SHA-256
  4. Codec and ExoPlayer verified, ready

### Song transfer
The Host sends the song to each client over TLS (HTTPS):
- HTTP Range resume for interrupted downloads
- Short-lived (5 minute) HMAC file token
- Free-space check before download
- SHA-256 verification after download. On mismatch the file is deleted immediately.

### Player screen
- Album artwork (embedded picture, with an icon fallback), title, and artist.
- Sync status chip, connected-device count chip, and live sync error in ms.
- Seek bar, Play/Pause, Previous, Next. These are **Host-only controls**; clients see a banner explaining why they are disabled.
- Volume slider (currently controls only that phone's own media volume).

### Synchronization engine
- Monotonic, NTP-style clock sync using `SYNC_PING` / `SYNC_PONG`, measuring RTT, offset, and samples.
- The Host broadcasts position and state snapshots, and clients correct drift.
- Heartbeats detect lost connections. A client that drops can reconnect while the app is still running.
- Per-device output latency compensation (see Settings).

### Settings
- Audio output **latency offset** from −300 ms to +300 ms per device, with a **Test Beep** (useful for Bluetooth speakers).
- Theme, keep-screen-on, and language (English / বাংলা).
- Battery-optimization help card for Xiaomi, Oppo, Vivo, and Samsung phones.

### Debug screen
Telemetry (state, role, offset, RTT, samples, epoch/seq, speed), a **Force resync** button, the device list, and log viewing/clearing.

### Background playback
Runs as a foreground Media3 `MediaSessionService` with a notification and media controls, so playback continues with the screen off. A Bluetooth control transport is also included as a helper.

---

## Security

Sessions are closed: only devices that know the QR or PIN **and** are approved by the Host can join.

- TLS 1.3 with **certificate pinning** (a missing or wrong pin is rejected).
- **SRP-6a PAKE** to verify the PIN, plus a 4-digit **SAS** check.
- Messages are encrypted and authenticated (AEAD), and session keys are rotated.
- A kicked device has its key revoked and cannot rejoin.

---

## Build

Requirements: JDK 17, Android SDK (compileSdk 36), Gradle 9.x.

```bash
git clone https://github.com/safayet8990p-maker/Music-MP.git
cd Music-MP

# The debug signing config expects a debug.keystore (it is git-ignored)
keytool -genkeypair -v -keystore debug.keystore \
  -storepass android -keypass android -alias androiddebugkey \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Android Debug,O=Android,C=US"

gradle lintDebug testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

**Release builds** read signing details from environment variables (`KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD`). Never commit a keystore or passwords. In GitHub Actions, store them as repository **Secrets**.

---

## How to use

1. Install the **same version** of the app on every phone.
2. Connect all phones to the same Wi-Fi (or to the Host phone's hotspot).
3. On the Host phone: **Host a session**, pick a song.
4. On the other phones: **Join a session**, scan the QR code or enter the Host IP and PIN.
5. The Host approves each device. Once everyone is READY, the Host taps **Start Playing**.

---

## Project structure

```
app/src/main/java/com/example/
  MainActivity.kt                 entry point, navigation, permissions
  misu/coresecurity/              TLS pinning, PAKE, AEAD, allowlist
  misu/coresync/                  clock sync engine
  misu/network/                   Wi-Fi / Bluetooth transports, downloads
  misu/player/                    playback service (ExoPlayer + MediaSession)
  misu/data/                      audio track repository
  misu/model/                     protocol models and UI strings
  misu/ui/                        ViewModel and screens
```

---

## Known limitations

- No repeat mode yet.
- No Sync button on the Player screen (a Force resync exists on the Debug screen).
- Connected-device count may not show correctly on client phones.
- The Host cannot yet control the volume of other devices.
- After closing the app, a device cannot automatically rejoin; it has to pair again.
- True audio alignment between phones should be checked by ear on real devices.

---

## বাংলা সারাংশ

**Misu Player** একটি Host-Client sync মিউজিক প্লেয়ার।

- **Host:** গান বাছে, QR/PIN দেখায়, প্রতিটি device approve করে, Start Playing চাপে।
- **Client:** QR scan বা IP + PIN দিয়ে join করে, গান ডাউনলোড ও যাচাই হলে একসাথে বাজে।
- **Sync:** clock sync, drift ঠিক করা, প্রতি device-এর latency offset (−৩০০ থেকে +৩০০ ms)।
- **নিরাপত্তা:** TLS 1.3, certificate pinning, PAKE, এনক্রিপ্টেড message, Kick করা device আর ফিরতে পারে না।
- **ভাষা:** English ও বাংলা।
- **সীমাবদ্ধতা:** Repeat, Player-এ Sync বাটন, সব device-এর volume Host থেকে নিয়ন্ত্রণ ও অ্যাপ বন্ধ করে আবার খুললে স্বয়ংক্রিয় rejoin এখনো নেই।
