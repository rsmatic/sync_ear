# SyncEar

Android app na nagkokonekta ng ilang phone gamit ang WiFi para magamit na **wireless in-ear monitor / intercom**.
Ang mic ng bawat phone (o mic ng headset) ay naririnig ng lahat ng kasali sa kanilang headset.

## Paano gumagana

- Isang phone ang **Host**. Ang iba ay **sumasali** (dapat iisang WiFi, o naka-connect sa Hotspot ng host).
- Bawat phone ay nagpapadala ng mic audio sa host (UDP, 48 kHz mono, 10 ms na packet).
- Ipinapasa ng host ang audio sa lahat ng iba. Bawat phone ay pinaghahalo (mix) ang mga boses papunta sa headset.
- Kusang nakikita ang host sa WiFi (UDP broadcast). Pwede ring i-type ang IP ng host.
- Tuloy pa rin ito kahit naka-off ang screen (foreground service na may notification).

## Mga feature

- Mute / unmute ng mic (malaking button)
- "Marinig ang sariling boses": self-monitoring na parang in-ear
- Listahan ng mga kasali, may berdeng ilaw kapag may nagsasalita
- Volume buttons para sa lakas ng naririnig

## Paano i-build

1. I-install ang [Android Studio](https://developer.android.com/studio) (kasama na ang JDK at Android SDK).
2. **File → Open** → piliin ang folder na ito (`sync_ear`).
3. Hintaying matapos ang Gradle sync (ida-download nito ang Gradle 8.9 at mga library).
4. Isaksak ang phone (naka-on ang USB debugging), tapos pindutin ang **Run ▶**.
5. Para sa APK na ipapasa sa ibang phone: **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
   Lalabas ito sa `app/build/outputs/apk/debug/app-debug.apk`.

Minimum: Android 7.0 (API 24).

## Paano gamitin

1. Sa host phone: ilagay ang pangalan, tapos pindutin ang **Maging Host**.
2. Sa ibang phone: dapat lumabas ang **Sumali kay ...**. Kung hindi lumabas, i-type ang IP na nakikita sa host screen.
3. Isuot ang headset, tapos magsalita.

## Mga paalala

- **Delay**: humigit-kumulang 80–150 ms sa magandang WiFi gamit ang wired headset. Ang **Bluetooth** headset ay
  nagdadagdag ng mga 150–250 ms, kaya mas mainam ang wired para sa musikero.
- Mas mabilis at mas stable kung **5 GHz WiFi** o Hotspot ng host ang gamit.
- May mga router (lalo na sa public/hotel WiFi) na may "client isolation" kaya hindi magkakakita ang mga phone.
  Gamitin na lang ang Hotspot ng host.
- Raw audio ito na walang echo cancellation. Gumamit ng headset para hindi bumalik ang tunog sa mic (feedback).

## Istruktura ng code

| File | Laman |
|---|---|
| `Session.kt` | Engine: UDP networking, mic capture, playback, host relay |
| `JitterMixer.kt` | Jitter buffer bawat kasali at pag-mix ng audio |
| `Discovery.kt` | Paghahanap ng host sa WiFi |
| `SessionService.kt` | Foreground service para tuloy kahit naka-off ang screen |
| `MainActivity.kt` | UI (Jetpack Compose) |
| `Protocol.kt` | Format ng packet at network helpers |
