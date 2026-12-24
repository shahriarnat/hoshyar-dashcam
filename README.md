![Hoshyar Dashcam](docs/cover.jpg)

# Hoshyar Dashcam

[فارسی](README.fa.md) · **English**

A **free and open-source Android app** for viewing and managing Wi-Fi dashcams. It is an alternative to vendor apps such as Viidure, with more features and **no license, no ads, no account and no tracking**.

- Android 7.0 (API 24) or newer
- Release APK of about 4 MB
- Persian (right-to-left) and English interface
- MIT license

---

## Features

### Connecting to the camera

- **Automatic camera detection.** Supported families:
  - Novatek (`192.168.1.254`)
  - Viidure-style cameras with the App API (`192.168.169.1` or `192.168.0.1`, port 80 or 8083)
  - HiSilicon / HiDvr (`192.168.0.1`)
  - MStar / SigmaStar (`192.72.1.1`)
  - Allwinner (`192.168.10.1`)
  - JieLi (`192.168.1.1`)
  - GoPlus (`192.168.25.1`)
  - iCatch (`192.168.1.1`)
  - Ambarella (`192.168.42.1`)
  - If the camera is at none of the usual addresses, every address on the current Wi-Fi is searched. No IP is needed.
  - a generic RTSP/HTTP mode

  The Wi-Fi gateway address is tried as well, and the last working camera is remembered.
- **One-tap Wi-Fi join.** Enter the camera's Wi-Fi name and password once and the app joins it without leaving the app (Android 10+).
- **Several cameras, saved as profiles.** Save each camera under a name (for example "Front car camera"). A profile keeps:
  - Wi-Fi name and password
  - camera IP
  - protocol
  - custom live URL and the RTSP-over-TCP setting
  - an optional camera login (username and password)

  Saved cameras are listed on the Camera tab: one tap joins the Wi-Fi and connects, with nothing to type again. After an automatic connection, **Save camera** fills the profile in from the live connection. Profiles can be edited or deleted, also from **Settings → Saved cameras**.
- **Connects by itself.** When the app is open and the phone joins the Wi-Fi of a saved camera, the app connects without a tap. Location must be on, because Android hides the Wi-Fi name otherwise. Can be switched off in Settings.
- **Network binding.** The camera's Wi-Fi has no internet, so Android often routes traffic elsewhere. The app sends its camera traffic over that Wi-Fi anyway and notices when the link drops.
- **Manual override.** A custom IP, a preferred protocol (asked first, then the others), or a custom live-stream URL for cameras that auto-detection misses.

### Live view and remote control

- RTSP (over TCP or UDP) and MJPEG live view, with a low-latency mode and fullscreen.
- Several stream URLs are tried automatically, and you can switch the live source by hand.
- Start/stop recording, take a photo with the camera, or save a snapshot of the live picture on the phone.
- **Mirror or turn the picture** in live view and in the player, for a camera mounted upside down or facing back.
- **Night vision** in three levels brightens a dark picture, in live view and in the player. Snapshots are saved as you see them; the video itself is not changed.

### Driving and safety

These work while live view is open and use the phone's own GPS.

- **Speed warning:** shows the speed over the picture and beeps above the limit you choose.
- **Break reminder** after the driving time you choose.
- **SOS button:** opens the dialer, or a text message with your location, for your emergency number. You make the call or send the message yourself.
- Warnings when the camera reports no memory card, and when the phone gets too hot (Android 10+).

### Memory card browser

- Files are grouped as **normal**, **event / locked**, **parking** and **photo**, with thumbnails, card size and free space.
- Front, rear and inside lenses are detected from file names.
- Select several files to download or delete them in one go.
- Clips can play straight from the camera card, without downloading first.

### Downloads

- A download queue that shows speed and progress.
- **Downloads go on in the background**, with the screen off or the app closed. A notification shows the progress and has a cancel button. Offline map downloads work the same way.
- After a short Wi-Fi drop, the download waits up to a minute for the camera and goes on where it stopped. If the camera stays away, the queue ends, and one tap retries every failed file.
- Interrupted downloads resume where they stopped (HTTP Range).
- **Event clips (crash / impact) can download automatically** as soon as you open the file list.
- Downloads can optionally be copied to the phone gallery (`Movies/HoshyarDashcam`).

### Video player

- Speeds from 0.25× to 8×, frame-by-frame stepping, and frame snapshots.
- A **GPS route on a map, synced with the video**, plus a speed badge, distance and **GPX export**.
  - Reads the GPS data Novatek cameras embed in their MP4/MOV files.
  - Reads side-car NMEA files (`.NMEA`, `.txt`, `.log`).
- Opens dashcam videos from any file manager ("Open with…").

### Cutting and sharing clips

- Cut a part out of a downloaded video, for example the 30 seconds around an accident, and share it right away.
- Without text the cut is lossless and quick. It starts at the key frame before the chosen point, so up to a few seconds earlier.
- **Date and time, speed and GPS position** can be written on the picture. The video is then encoded again and starts exactly at the chosen point.
- Your **number plate or any other text** can be written on it too.
- **Hide a part of the picture**, such as a face or a plate: draw a box with your finger and it becomes a mosaic. The box stays in place; it does not follow a moving car.
- The GPS route of the part is kept with the clip in the app.

### Trip report

- Distance, driving time, average and top speed for each day, from the GPS data in the downloaded videos.
- The whole route of the day on the map, or one trip at a time. A break of more than five minutes starts a new trip.
- Share the numbers as text or the route as GPX.

### Day timeline

All clips of a day appear on one time axis, the way a dashcam records them:

- **Back-to-back playback** across clips, with one continuous clock.
- **Drag to scrub, tap to jump, pinch to zoom** from seconds up to the whole day. Gaps where nothing was recorded snap to the next clip.
- Colour-coded clips: **normal** (amber), **event / locked** (orange) and **parking** (blue). Photos appear as dots.
- Previous / next clip, ±10 seconds, **jump to the next event**, and speeds from 0.5× to 8×.
- Day chips, a **front / rear camera switch**, snapshots, fullscreen, and the GPS map for downloaded clips.
- Damaged clips, such as the last one of a drive cut off when the ignition switches off, are skipped with a message. Playback stops if several clips in a row fail or the camera connection drops.
- Works with downloaded files and with files still on the camera card. Open it from the Gallery, from Camera files, or from the player (it opens at that clip).

### Offline maps

- **Vector maps (Mapsforge) drawn on the phone itself.** The map works with no internet at all, including **while the phone is connected to the camera's Wi-Fi**.
- Download maps in the app, with pause and resume:

  | Region | Size |
  |---|---|
  | Iran | ~307 MB |
  | Turkey | ~614 MB |
  | Iraq | ~105 MB |
  | Armenia | ~47 MB |
  | Azerbaijan | ~56 MB |
  | Turkmenistan | ~60 MB |
  | Afghanistan | ~143 MB |
  | Pakistan | ~198 MB |
  | Persian Gulf states (Saudi Arabia, Kuwait, Bahrain, Qatar, UAE, Oman) | ~328 MB |

- **Import any Mapsforge v5 `.map` file** for other countries.
- Three map modes:
  - *Automatic*: offline while connected to the camera or without internet, online otherwise.
  - *Always online*: OpenStreetMap tiles.
  - *Always offline*.

### Camera settings

- Resolution, loop recording length, WDR/HDR, exposure, motion detection, audio, date stamp, G-sensor and parking G-sensor, parking mode, time-lapse, and more. What you see depends on what the camera exposes over Wi-Fi.
- HiSilicon / HiDvr settings can be changed as well.
- Clock sync: on demand, or automatically on every connection.
- Memory card format, behind two separate confirmation steps.

### Gallery

- Downloaded videos and photos in one place.
- Share, save to the phone gallery, or delete.
- **Storage limit** (off by default): when the videos on the phone reach the size you choose, the oldest normal and parking videos are deleted. Event / locked videos, photos and clips are never deleted automatically.

- **Delete after a time** (off by default): normal and parking videos are deleted the chosen number of days after their download. The same files as above are kept.

### Look and app lock

- Dark, light or system theme.
- Solar Hijri (Shamsi) or Gregorian dates, by the app language or as you choose.
- Kilometres or miles.
- **App lock** with fingerprint, face or the phone's PIN.
- Reset of all settings, a short help page and a link to new versions.

### Diagnostics

- Send raw requests to the camera and read the full detection log.
- Copy the result with one button, to report a camera that is not supported yet.

---

## Privacy

- No account, no ads, no analytics.
- No personal data leaves the phone. The internet is used only for maps.
- Wi-Fi passwords and camera logins are stored only in the app's private storage, and are left out of Google cloud backups. A camera login is sent only to that camera's address, and only when the camera asks for it.
- Permissions, and why they are needed:
  - **Location / Nearby Wi-Fi devices:** Android requires these to read the name of the connected Wi-Fi and to join the camera network. The location is also read while live view is open if the speed warning is on, and for the SOS message. It stays on the phone unless you send that message.
  - **Local network (Android 17 and later):** without it, Android silently blocks every connection to the camera. The app asks for it at first start. If it was denied, the app says so when connecting and it can be allowed in the phone's settings.
  - **Notifications (Android 13 and later):** to show download progress. Asked for at the first download; downloads also work without it.
  - **Foreground service:** to keep downloads running while the app is not on screen.
  - **Network / Wi-Fi state:** to detect and bind to the camera Wi-Fi.
  - **Storage:** only on Android 9 and older, to save files to the gallery.

---

## Installation

Download or build `app-release.apk` and install it on the phone. Installing from unknown sources must be allowed.

## Quick start

1. Turn on the camera's Wi-Fi.
2. Connect the phone to it from Android's Wi-Fi settings, or tap **Join camera Wi-Fi** in the app. If Android warns about "no internet", choose to stay connected.
3. Tap **Connect to camera**. The camera type is detected automatically.
4. Tap **Save camera** to keep this camera as a profile. Next time, tap its name on the Camera tab.
5. Browse **Camera files**, download clips, and watch them in the **Gallery** or on the **Timeline**.

If the camera is not found, make sure the phone is on the camera's Wi-Fi, then open **Diagnostics** and copy the log into a bug report. An IP or a range such as `192.168.0.0/24` can also be set in **Settings**.

**Tip:** download an offline map once, while you have internet (**Settings → Offline maps**). The GPS route will then show even while you are connected to the camera.

---

## Camera support status

| Protocol | Status |
|---|---|
| **Novatek** (`?custom=1&cmd=NNNN`) | Based on community documentation (dashcamtalk). Tested against a simulated camera. |
| **Viidure / App API** (`/app/...`) | Commands are the ones these cameras are known to accept. Tested against a simulated camera, not yet on a real one. Response parsing is lenient. |
| **HiSilicon (HiDvr)** | Same as above. The number of the live channel is asked from the camera (`rtsp://IP:554/livestream/<channel>`). |
| **MStar / SigmaStar** (`Config.cgi`) | Detection, live view, files, photo and clock. Detection and the file list were tested against a simulated camera; nothing on a real one yet. |
| **Allwinner** (port 8082) | Detection, live view, files, recording, photo, clock and settings. Simulated camera only. |
| **JieLi** (port 3333) | Detection, live view, files, recording, photo, clock and settings. Simulated camera only. |
| **GoPlus** (port 8081) | Detection, live view, files, recording, photo and clock. Camera settings are not offered. Simulated camera only. |
| **iCatch** (PTP/IP, port 15740) | Detection, live view, files, recording, photo and clock. How to switch the camera between its modes is not known, so some models may refuse a command. Simulated camera only. |
| **Ambarella** (port 7878) | Detection, live view, files, recording, photo, clock and settings. Written from general knowledge of these cameras. Simulated camera only. |
| **Generic** | Any camera with an RTSP stream or an HTML file listing. |

The simulated cameras were written for this project from the same knowledge as the app, so they cannot show where a real camera behaves differently. Reports from real cameras are very welcome.

If your camera does not fully work, open **Diagnostics**, tap **Copy**, and send the output together with the camera model so support can be added.

---

## Building from source

Requirements: Android SDK (compileSdk 37.1) and JDK 17 or newer.

```powershell
.\gradlew.bat assembleRelease      # APK: app/build/outputs/apk/release/app-release.apk
.\gradlew.bat testDebugUnitTest    # unit tests (camera protocols, GPS, trips, timeline)
```

The build uses Kotlin, Jetpack Compose (Material 3), Media3 ExoPlayer (with RTSP), OkHttp, Coil, osmdroid and Mapsforge.

### Signing

Without a key of your own, the release build is signed with the debug key. To use your own key, create one:

```powershell
keytool -genkeypair -v -keystore hoshyar.jks -alias hoshyar -keyalg RSA -keysize 4096 -validity 10000
```

Then put a file named `keystore.properties` in the project folder:

```properties
storeFile=hoshyar.jks
storePassword=...
keyAlias=hoshyar
keyPassword=...
```

Both files are ignored by Git. Keep a copy of the key in a safe place: updates must be signed with the same key. Android does not install an APK with a different signature over the old one, so the app has to be uninstalled once when the key changes, and its downloaded videos and saved cameras go with it.

### Project layout

```
app/src/main/java/com/phanoos/hoshyardashcam/
├── cam/    Camera protocols (one file per family) and auto-detection
├── net/    HTTP client, camera Wi-Fi join / network binding, local bridge for socket cameras
├── data/   Settings, camera profiles, downloads, local media, offline maps, timeline and trips
├── gps/    GPS extraction from Novatek MP4/MOV and NMEA files
├── media/  Cutting clips and writing text on the picture
└── ui/     Compose screens: live, saved cameras, files, gallery, player, timeline, clips, trips, maps, settings
```

---

## Known limitations

- While the phone is on the camera's Wi-Fi, the online map cannot load because that network has no internet. Install an offline map to see maps in this state.
- The app shows and controls a dashcam; it does not turn the phone into one. Speed and break warnings stop when live view is closed.
- Lane, distance and drowsiness warnings, cloud backup, encrypted videos, automatic face or plate blurring and camera firmware updates are not included.
- Seeking within clips that play straight from the camera card lands on the nearest keyframe, up to about a second off. This keeps the camera from being flooded with requests.
- The release build is signed with the debug key unless you add your own (see [Signing](#signing)). That is fine for direct installation, but publishing to a store needs your own key.

---

## License

**MIT**: free to use, modify and distribute. See [LICENSE](LICENSE).

Third-party components:

- AndroidX / Jetpack Compose, Media3 ExoPlayer, OkHttp, Coil, osmdroid: Apache 2.0
- Mapsforge and osmdroid-mapsforge: LGPLv3
- Map data: © OpenStreetMap contributors (ODbL). Offline map files come from download.mapsforge.org and its mirrors.
