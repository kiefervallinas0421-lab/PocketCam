# PocketCam

Phone-as-dashcam / GoPro app with loop recording. Fully offline: no backend, no internet, no login.
Kotlin + Views + CameraX 1.3.4, minSdk 26, targetSdk 34.

## Build

### Option A: Android Studio
1. Open the `PocketCam` folder (File > Open).
2. Let Gradle sync (it downloads Gradle 8.7 per `gradle-wrapper.properties`; JDK 17 is bundled in recent Studio).
3. Plug in a phone (USB debugging on) and press Run, or Build > Build APK(s).

### Option B: Command line
```
gradle wrapper --gradle-version 8.7   # once, to create gradle-wrapper.jar
./gradlew assembleDebug
```
APK: `app/build/outputs/apk/debug/app-debug.apk`

### Option C: GitHub Actions (no Android Studio)
1. Push this project to a GitHub repo.
2. Open the **Actions** tab > "Build debug APK" > run (or just push to main).
3. Open the finished run and download the **PocketCam-debug-apk** artifact (a zip containing the APK).
4. Unzip, copy the APK to your phone, and install it (allow "install unknown apps").

## Where are the clips?
```
/storage/emulated/0/Android/data/com.example.loopcam/files/Movies/loop/        <- regular clips (auto-deleted)
/storage/emulated/0/Android/data/com.example.loopcam/files/Movies/important/   <- starred clips (never auto-deleted)
```
Filenames look like `clip_20260101_153000.mp4`.
On Android 11+ file managers may hide `Android/data`; use the in-app list, or connect the phone
to a PC by USB (MTP) and copy from that folder.
Uninstalling the app deletes these folders, including important clips, so copy out anything you want to keep first.

## How it works
- A foreground service (camera|microphone) records back-camera video + audio, 720p (falls back to SD), ~3 Mbps.
- Clips are split every N minutes (default 60). A gap of about a second between segments is normal while CameraX finalizes one file and starts the next.
- Cleanup runs when each segment starts and whenever the app opens or you tap REFRESH:
  1. delete /loop clips older than N days (default 2),
  2. if /loop is over the max GB (default 30) or free space is under 2 GB, delete the oldest clips first.
- The clip being recorded is never deleted. Starred clips are never auto-deleted. Un-starring moves the clip back and restarts its N-day timer.
- "Mark current recording as important" moves the in-progress clip to /important when its segment ends (or when you press STOP).
- Setting changes (segment length, days, GB) apply from the next segment. The landscape checkbox applies on the next START.
- Rough storage: 3 Mbps is about 1.4 GB per hour, so the 30 GB cap (about 21 hours) will kick in before the 2-day limit.

## IMPORTANT: set battery to "Unrestricted"
Infinix (XOS), Xiaomi (MIUI/HyperOS), Oppo/Realme (ColorOS) and similar ROMs aggressively kill background apps, which stops your recording.
- Settings > Apps > PocketCam > **Battery** > **Unrestricted** (a.k.a. "No restrictions" / "Don't optimize").
- Xiaomi: also enable **Autostart** and set Battery saver to "No restrictions".
- Oppo/Realme: allow **Auto launch** and **Background activity**.
- Infinix/Tecno: Phone Master / Settings > Battery > App launch > PocketCam > manage manually, enable all.
- Lock the app in the Recents screen (pull down or tap the lock icon on the app card).
- Keep the phone charging when used as a dashcam, and avoid power-saving mode.

## Notes
- Recording must be started while the app is on screen (Android 14 rules for camera foreground services).
- If Android kills the service, it will not auto-restart (a background camera start would be blocked); open the app and press START again.
- Video orientation is fixed at start. Use the Landscape checkbox to match how you mount the phone; if the image is upside-down, change `Surface.ROTATION_90` to `Surface.ROTATION_270` in `RecordingService.kt`.
