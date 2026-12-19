# Find My Photos (Android)

Paste a Google Drive folder link, scan it once, then find the photos you are in with a selfie. Same face models as the
Windows app (YuNet + SFace through OpenCV), all matching on the phone. Photos are not kept: only a 160 px thumbnail and
a face fingerprint per face are stored, one small database per folder.

## Install on your phone (debug build)
1. Phone: Settings > About phone > tap "Build number" 7 times > Settings > Developer options > turn on USB debugging.
2. Connect the phone by USB and accept the prompt on the phone.
3. On the PC, from the project folder:
   `E:\Android\Sdk\platform-tools\adb.exe install -r dist\FindMyPhotos-0.1.0-debug.apk`
   (or copy the .apk to the phone, open it and allow "install unknown apps").

## Drive API key (free)
1. https://console.cloud.google.com > create a project (any name).
2. APIs & Services > Library > search "Google Drive API" > Enable.
3. APIs & Services > Credentials > Create credentials > API key.
4. Edit the key > API restrictions > Restrict key > tick only "Google Drive API" > Save.
5. Give it to the app, either way:
   - first start: paste it into the key box (saved on that phone), or
   - put it alone on one line in `android/drive.key`, then rebuild (`android\build.cmd`): every install then has it built in.
6. The Drive folder must be shared as "Anyone with the link" > Viewer. A private folder cannot be read with a key alone.

Do not post the key publicly. It is only restricted to the Drive API, so someone else could use up your free quota with it.

## Build
`android\build.cmd` (needs the Android SDK and Android Studio's JDK; both are already on this PC).

## Known limits (v0.1)
- Not run on a phone yet. The screen opens in the emulator; face matching and the Drive part are untested.
- The scan stops if the app is closed (it resumes where it left off). Keep the screen on and stay on Wi-Fi.
- Photos only. Videos in the folder are skipped.
- Only "anyone with the link" folders. Google sign-in for private folders is not built.
- OpenCV's libraries are not 16 KB aligned, so Android 15+ phones show a one-time compatibility notice. It still runs.
- The APK is a 123 MB debug build, not signed for the Play Store.
