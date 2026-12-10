# SyncEar

An Android app that connects several phones over WiFi so they can be used as a **wireless in-ear monitor / intercom**.
Each phone's microphone (or headset mic) is heard by everyone in the group through their headset.

## Download

Latest APK: **https://github.com/rsmatic/sync_ear/releases/latest/download/SyncEar.apk**

A new APK is built automatically by GitHub Actions on every push to `main`.

## How it works

- One phone is the **Host**. By default it **creates its own WiFi network** (Android LocalOnlyHotspot) and shows a
  QR code. The other phones scan it with their camera to join. You can also turn this off and use a normal WiFi router.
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

1. On the host phone, enter your name, leave **Create WiFi from this phone** on, and tap **Be the Host**.
   Allow the permissions. On Android 8–12, Location must be turned on (Android requires it to create a hotspot).
2. On the other phones, open SyncEar and tap **Scan QR to join**, then scan the QR code on the host's screen.
   The app connects to the host's WiFi by itself (tap **Connect** if Android asks) and joins the group.
   - A host on a normal WiFi router shows a "Scan to join" QR with its IP instead. Scanning it joins directly.
   - Without the scanner: scan with the camera app or pick the WiFi in Settings, then tap **Join ...**,
     or type the IP shown on the host's screen.
3. Put on your headset and talk.

## Low-latency tricks used

- Low-latency mic path (`VOICE_PERFORMANCE` on Android 10+) and low-latency playback track
- Playback buffer starts at 2 hardware bursts and only grows if the device glitches
- Adaptive jitter buffer: starts at 20 ms per sender and grows only on real network jitter
- "Hear my own voice" skips the network and jitter buffer entirely
- WiFi low-latency lock, voice-priority (DSCP EF) packets, and sockets pinned to WiFi

## Building locally

1. Install [Android Studio](https://developer.android.com/studio).
2. **File → Open** and select this folder.
3. Wait for Gradle sync, then press **Run ▶** with a phone connected (USB debugging on).

Minimum: Android 7.0 (API 24).

## Notes

- **Latency**: roughly 40–80 ms on the host's own WiFi with a wired headset (depends on the phone). **Bluetooth** headsets add roughly 150–250 ms,
  so wired is better for musicians.
- **Bluetooth earbuds (mic + sound)**: turn on "Use Bluetooth earbuds" on the home screen. This uses Bluetooth call mode
  (SCO, or LE Audio on Android 13+ earbuds that support it). Call mode is the only way to use the earbuds' mic. It has
  less delay than music mode, but phone-call sound quality. Connect the earbuds before starting the group.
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
