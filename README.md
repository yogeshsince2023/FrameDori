# FrameDori

FrameDori sorts and finds videos and photos by their shape and by the people in them. It copies files and never moves or changes the originals. It has two apps and a Claude skill that share the same ideas.

## What is here

| Folder | What it is |
|---|---|
| `sorter/` | The Windows app (Video AutoFilter), the command line behind it, and the `media-autofilter` Claude skill. Python. |
| `android/` | Find My Photos for Android. It finds the photos you are in, on the phone or in a shared Google Drive folder. Kotlin. |
| `docs/` | The Installation Guide and User Manual for clients, as Word and PDF. `python docs/build_docs.py` rebuilds them. |
| `PROGRESS.md` | The dated log of every build and change, with what was and was not tested. |

## What it does

- Sorts videos and photos into platform folders (Instagram, Facebook, YouTube, TikTok, LinkedIn) by aspect ratio. Custom rules such as `Portrait=1080:1920` are simplified, so 1080:1920 and 9:16 are the same shape. Folders that sorting creates are marked and are not scanned again as originals.
- Groups people by face, filters by person, ratio, length and quality, and exports the result.
- Edits videos from a plain description, through Claude.
- On Android, scans a phone or a Google Drive folder, groups people, finds you from a selfie, and saves the matches. Faces are matched on the device and photos are not uploaded.

Face detection and matching use YuNet and SFace through OpenCV. Windows uses the full model. Android uses the smaller INT8 model, which scored the same on our test.

## Run and build

Windows app and command line, from the project folder:

    .venv\Scripts\python sorter\app.py
    .venv\Scripts\python sorter\cli.py sort <folder> --dry-run
    .venv\Scripts\python sorter\test_library.py

Build the Windows app and the Claude skill package (outputs go to `dist/`):

    python build_app.py
    python build_skill.py

Build the Android app. This needs the Android SDK and a Google Drive API key in `android/drive.key` (see `android/README.md`):

    android\build.cmd

## Things to know

- The Drive API key is built into the Android app. Restrict it to the Drive API and to this app's package before sharing the app, and keep `android/drive.key` out of git.
- The Android release build is signed with a test key. A Play Store release needs its own signing key.
- Face data is personal data. Test footage and photos are not in this repository.
