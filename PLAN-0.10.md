# FrameDori 0.10 plan: what is left from the master prompt

Written 2026-12-23 on branch `feature/moments-v0.9` (pushed at `f32085f`). Work goes on a new local branch `feature/compose-v0.10` cut from that tip. Nothing is pushed or merged without the owner's yes. Originals are never changed. Android 0.10.0 (code 21), database v7 to v8, additive only.

## What exists already (checked in the code, not assumed)

- Android 0.9.0: tags, moments, trips (date ranges), smile suggestions (prototype), shot planner with CSV/JSON export, Precise and Fast trim.
- Windows: `cli.py` tags, moments, `shots`, `shots-check`; `edit.py` transcribe (faster-whisper, Hindi with the medium model), word captions, on-screen text, music, face-aimed crop, one clip per render. `SKILL.md` says "There is no automatic joining of shots yet".
- `VideoTranscode.trim` decodes straight onto the encoder surface: no GL, so it cannot crop, scale or join.

## Milestones, in order. One local commit per milestone, tests green before the next.

### A. Small gaps (Android and notes)
1. `PROGRESS.md` line 254: the branch is pushed.
2. "Limited media access" card: with full access, say the items are no longer on the phone; keep the old wording only for real partial access.
3. Moment Play stops at the end of the moment (player gets an optional end time).
4. Player scrub bar seeks to the exact frame on release.
5. Photo editor: when the original is larger than the 3200 px load target, offer "Save at original size" and decode in tiles or refuse with the reason; never silently save smaller. Final size is always shown.
Check: unit tests for the changed logic, lint, a phone check later.

### B. Windows
1. `edit.py subs <words.json> --format srt|vtt --out f [--trim a b]`: subtitle export from the transcript.
2. `cli.py shots-render <plan.json> <folder> --dest 9:16 --out f.mp4 [--fit crop|blur]`: runs `shots-check` first and refuses on missing or out-of-range shots, cuts each shot, frames it to the destination (face-aimed crop or blurred fit, same code as `edit.py render`), joins them, normalises loudness, checks size, duration and audio of the result, writes a preview image.
3. Trips: `cli.py trips add|list|delete` stored in the folder library; `shots --trip` filters by date range.
4. Smile suggestions: Python port of `SmileLogic` using the YuNet landmarks, written as suggested moments only, never confirmed. Parity vectors shared with the Kotlin test.
Check: Python tests with generated clips (lavfi), an ffprobe check of the rendered file, parity vectors on both sides.

### C. Android video composer (the large piece)
1. `VideoCompose`: decoder to an OpenGL ES surface to the encoder. Segments from one or more sources, one output size, crop (with a manual horizontal and vertical offset) or fit with bars, rotation handled. Audio is copied only when every segment has the same audio format; otherwise the result is silent and the screen says so before export.
2. Editor: "Cut out the middle" (second range removed), "Join with more clips" (from the current selection), "Frame as" 9:16, 16:9, 4:5, 1:1 or custom, with crop offset.
3. Same safety as now: copy only, free-space check, validated output, failed files removed, cancel works.
Check: emulator runs with synthetic clips, ffprobe of each output (frames, size, duration, first and last timecode), then the phone.

### D. Android transcripts and hand-off
1. SRT and VTT import (made on the PC by B1 or any tool) into a `transcript` table, searchable, with "Add as moment" from a line. No speech recognition on the phone (see deferred).
2. Plan export adds a Notion-ready board CSV and a plain posting checklist. No account, no upload.
Check: parser tests with Hindi, English and mixed lines, malformed files, huge files.

### E. Documents
`SKILL.md`, `android/README.md`, `PROGRESS.md`, and the client manual script `docs/content_manual.py`. Packaged zips are rebuilt only if no desktop app runs from `dist/`.

### F. Verify
50+ Android unit tests, `lintDebug`, `assembleRelease`, Python tests, emulator for C, packaged EXE smoke test if rebuilt. Then, once the owner gives phone access: install over 0.9.0, upgrade check, A to D on the phone with synthetic clips only, the Detailed scan on a small chosen folder only, the partial-access check only with the owner's yes, and Fast trim on one real clip the owner picks.

## Deferred on purpose, each needs a decision from the owner

- Automatic theme or scene labels: needs a model. Candidates must have licence, checksum, size and accuracy checked on annotated samples first, and a download needs the owner's yes. Tags stay manual and suggestions stay empty until then.
- Speech recognition on Android: a Whisper-class model is tens to hundreds of MB. Phone uses imported transcripts instead.
- Private Google Drive (OAuth): needs an OAuth client the owner creates; no secrets in the APK. Public folder photos keep working.
- Eddie AI, VideoDB, Descript, Notion, Buffer, vidIQ connectors: no supported integration was verified, none is connected here. Files only.
- Face tracking, speed changes, music on Android, multitrack timeline, automatic posting: out of scope.
