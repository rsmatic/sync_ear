# SyncEar

An Android app that connects several phones over WiFi so they can be used as a **wireless in-ear monitor / intercom**.
Each phone's microphone (or headset mic) is heard by everyone in the group through their headset.

## Download

Latest APK: **https://github.com/rsmatic/sync_ear/releases/latest/download/SyncEar.apk**

A new APK is built automatically by GitHub Actions on every push to `main`.

## How it works

- One phone is the **Host**. The others **join**. Everyone must be on the same WiFi, or connected to the host's Hotspot.
- Each phone sends its mic audio to the host over UDP, as 48 kHz mono audio in 10 ms packets.
- The host relays the audio to everyone else. Each phone mixes the voices it receives into the headset.
- Joining phones find the host automatically via UDP broadcast. You can also type in the host's IP.
- Audio keeps running with the screen off, using a foreground service with a notification.

## Features

- Big mute / unmute button
- "Hear my own voice": self-monitoring, like an in-ear monitor
- Member list with a green dot when someone is talking
- Volume buttons control what you hear

## Installing

1. Open the download link on each phone.
2. Tap the downloaded **SyncEar.apk**.
3. Allow "Install unknown apps" for your browser or file manager if asked.
4. If Play Protect warns you, choose **Install anyway**. It warns because this is a debug build, not a Play Store app.

## Usage

1. On the host phone, enter your name and tap **Be the Host**.
2. On the other phones, tap **Join ...**. If the host isn't listed, type the IP shown on the host's screen.
3. Put on your headset and talk.

## Building locally

1. Install [Android Studio](https://developer.android.com/studio).
2. **File → Open** and select this folder.
3. Wait for Gradle sync, then press **Run ▶** with a phone connected (USB debugging on).

Minimum: Android 7.0 (API 24).

## Notes

- **Latency**: about 80–150 ms on good WiFi with a wired headset. **Bluetooth** headsets add roughly 150–250 ms,
  so wired is better for musicians.
- **5 GHz WiFi** or the host's Hotspot gives the best results.
- Some routers, especially public or hotel WiFi, use "client isolation", so phones can't see each other.
  Use the host's Hotspot instead.
- Audio is raw, with no echo cancellation. Use headsets to avoid feedback.

## Code layout

| File | Purpose |
|---|---|
| `Session.kt` | Engine: UDP networking, mic capture, playback, host relay |
| `JitterMixer.kt` | Per-member jitter buffer and audio mixing |
| `Discovery.kt` | Finding the host on WiFi |
| `SessionService.kt` | Foreground service so audio keeps running with the screen off |
| `MainActivity.kt` | UI (Jetpack Compose) |
| `Protocol.kt` | Packet format and network helpers |
