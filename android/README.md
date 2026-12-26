# Find My Photos (Android / FrameDori Mobile)

Pure Kotlin + Android Views app (`android.useAndroidX=false`) with on-device OpenCV face matching (YuNet + SFace INT8), zero mandatory accounts, and copy-only exports. Originals are never modified or overwritten.

## Release History (branch `feature/android-gallery-v0.4.2`)

| Version | Code | Deliverable | Size (bytes) | SHA-256 |
|---|---:|---|---:|---|
| 0.4.1 (baseline) | 5 | Preserved on `main` / `backup/pre-gallery-v0.4.1` | 20,805,596 | baseline |
| 0.4.2 | 6 | Full photo viewer (`PhotoViewer`, `ZoomImageView`, `ShareProvider`, `PhotoLogic`) | 20,855,236 | `C0A5DF3BE45B3E2049F976518A275072FB33B1CE868C2A689BCDC6216FB90BAA` |
| 0.4.3 | 7 | Collections, Favourites, multi-select, search, sort & filter presets (DB v6) | 20,892,340 | `CBC45099ACDE109F2F472EFF79DFF6BCD38B68986C1A67125CE872127EEA886E` |
| 0.5.0 | 8 | Video indexing, All/Photos/Videos filters, duration badges & streaming player | 20,907,132 | `7B14AFF8872AECA3D1BE59CE0763BD6868C062DF18865B783DA48129C1480437` |
| 0.6.0 | 9 | Non-destructive copy-only photo editor (`PhotoEditorDialog`, undo/redo) | 20,919,592 | `E50127415A2B9DC014FC19AD96FFA2EC82CC5293CCFCAFC5ED773275C05F57F7` |
| 0.7.0 | 10 | Lossless video trim/mute/rotate copy editor (`MediaExtractor` + `MediaMuxer`) | 20,926,728 | `D4398EE40BBDCAEC0D8DCF0F0870B5484DEC10DF312493C72233BA59626A4FC4` |
| 0.8.0 | 11 | Allowlisted desktop/AI command & preset JSON contract (`CommandContract`) | 20,926,728 | `FEC9AF8D88A4FEDF2FFFC5CD6F0C3729143FADA33A65B74054A1071504078CB0` |
| 0.8.1 | 12 | Critical stability fixes: main-thread save/toast, video permissions & pruning, streaming video export, keyframe-safe trim + validation, metadata backfill, count labels | 20,933,324 | `B2FCE0ED991843464A47F381B366DD49B8E36F048030F5B3677E0B27AF2C11D6` |
| 0.8.2 | 13 | Precise video trim (re-encode), audio sync in fast trim, media counters, keep records under limited access | 20,938,320 | commit `2b28444` |
| 0.8.3 | 14 | B-frame-safe fast trim timestamps, live video editor UI + timeline + Play selected + full cancel, hide inaccessible media under restricted access + Clear cache, compact scan card, mixed photo/video swipe, complete presets | 20,949,512 | `C84E5EC2CE35F11C699611898A3F3212BD3D0F73D60F8CF2202CA4C1B5014DB2` |
| 0.8.4 | 15 | Photo editor off-UI-thread rendering, tools on demand, throttled video scrubbing | 20,950,968 | commit `a662280` |
| 0.8.5 | 16 | Video FPS filter UI (`Any FPS`, `24+`, `30+`, `50+`, `60+`, `120`), `Filters (N)` badge includes video filters, cleaner `"X of Y videos"` wording | 20,951,648 | `3795B928094EEB4174ACC861A227204C1483001CEA87405CC386EE83956370BC` |
| 0.8.6 | 17 | Fix Android 14+ partial permission check (`READ_MEDIA_VISUAL_USER_SELECTED` no longer counts as full video access) | 20,952,468 | `B2C4A7037067D278CAA9BD702AD63F639938B23C73A3D97C0AE4411DC2CB486A` |
| 0.8.7 | 18 | Single Info button in top bar, removed unnecessary overflow menu (`Next`/`Prev`/`Zoom`), Edit routes videos to `VideoEditorDialog`, loading spinner in `PhotoEditorDialog` | 20,951,768 | `CCF267600F49DCE0BACE5FA95B49AF73BB36D4A6C66E951C13BDBA15B8A288E3` |
| 0.8.8 | 19 | Periodic video face recognition (`Scan videos for faces` in Find me, YuNet+SFace on sampled keyframes, photo+video match counts) | 20,955,544 | `2D47247C349C2FFD3923C197DE2DB959C29A1A2CE03E66A4B0AE7EF0852510C1` |
| 0.9.0 | 20 | Tags, moments, trips, smile-suggestion prototype, shot planner with CSV/JSON export (DB v7, additive) | 21,018,908 | `2AD5F7F49FB4C0F10CC7AD6E22ADD8B51D7A16E598C13A615E1A8244EADAAFC4` |
| 0.10.0 | 21 | Reshape and cut out a middle part in the video editor, "Make video from this plan", subtitle import (`.srt`/`.vtt`) with searchable transcripts, board CSV and posting checklist in plan export (DB v8, additive). Run on one phone with synthetic clips on 2026-12-26 (see `PROGRESS.md`) | 21,067,220 | `7B044ACB4215ECB75DCF58EFD3FECD1DDB8C37CBA435B9701EDAA39C29ED88B` |

## Build & Verify

From `android/` (with `JAVA_HOME` set to JDK 17 and `ANDROID_HOME` set to the Android SDK):

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleRelease --console=plain
```

All 10 unit test suites (86 tests) cover:
- `ShapesTest`: 3% tolerance boundaries (`9705×10000` accepted, `10305×10000` rejected for `1:1`; `45:8` cases), decimal custom ratios, invalid zero/Inf/NaN rejection, platform rules.
- `PhotoLogicTest`: viewer navigation bounds, removal/refresh index resolution, duplicate-safe naming & regex, metadata formatting.
- `GalleryModelsTest`: combined filtering, sorting, selection pruning/invert, estimated size with unknown counts.
- `VideoLogicTest`: media type, duration, resolution, audio, FPS filters, unknown metadata semantics, rotation-aware display ratio.
- `EditRecipeTest`: undo/redo/reset stack, center crop math, filename/byte estimation.
- `CommandContractTest`: allowlisted verb validation, shell-token rejection, schema versioning, preset JSON encoding.
- `VideoEditSpecTest`: video edit request validation.
- `MomentsTest`: tags and moment rules, smile maths, shot planner (hook, shortfall, crop notes, determinism), plan CSV/JSON/board CSV/checklist export (formula-injection guard, no device paths), `source_key` values shared with the Windows tests.
- `ComposeLogicTest`: output size per shape, crop window, black-bar share, cut-out pieces, plan rows to pieces, PCM channel and sample-rate conversion (chunked equals whole).
- `TranscriptTest`: `.srt`/`.vtt` reading (English, Hindi, mixed, byte-order mark, UTF-16, malformed blocks, limits), moment range, search words and SQL LIKE escaping.

Gradle on a PC with little free memory: run one task at a time, e.g. `gradlew testDebugUnitTest --no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1024m -XX:+UseSerialGC"`; `lintDebug` needs about `-Xmx1400m`.

## Drive API key

Place your restricted Google Drive API key (one line) in `android/drive.key` before building. Never commit `android/drive.key`.

## Device Verification Checklist (pending physical device)

No device was attached via `adb devices` during this build session. Before publishing, verify on a dedicated test device or emulator with disposable media:
1. Clean install & in-place upgrade from `0.4.1` → `0.8.0` (verify DB v5 → v6 preserves sources, photos, faces, names, rejections).
2. Photo viewer: swipe left/right in Library, Person details, Find me strong, and Maybe you; verify `X / N` counter, pinch/double-tap zoom, pan, single-tap chrome toggle, swipe-down dismiss, swipe-up/Info details sheet, Share chooser, Save duplicate check, Drive download/cancel/retry, and review buttons bound to displayed ID.
3. Grid refresh: verify filtered counts and Save labels stay synced after background dimension refresh.
4. Collections & multi-select: long-press selection, All/Invert/Clear, size summary, Favourite toggle persistence, named collections, and clear recent history.
5. Video: grant/deny `READ_MEDIA_VIDEO`, verify All/Photos/Videos filters, duration badges, playback controls, frame capture, streaming export, and lossless trim/mute/rotate copy export.
6. Photo editor: crop, rotate, flip, sliders, watermark, Before/After, undo/redo, save copy (verify original untouched).
7. Accessibility & rotation: TalkBack labels, ≥ 48 dp touch targets, large text, rotation restore by source+ID.
8. 0.10.0 (run on one phone with synthetic clips on 2026-12-26 and passed, except a `.vtt` import, a Drive item in a plan and opening the CSV files in a spreadsheet, which are still pending; use disposable clips): install over 0.9.0 and check the index, tags and moments survive (DB v7 → v8); Edit on a video with "Remove the selected part" and each "Frame as" shape, then `ffprobe` the copy (size, length, sound, and that a clip recorded with a rotation tag is upright); "Make video from this plan" for two destinations, including a silent clip and a Drive item; import a `.srt` and a `.vtt` into a video's Transcript, search it, play a line, save a line as a moment, then search the Library by a spoken word; Export files writes four files and they open in a spreadsheet.

## Rollback

Revert the isolated feature commits on `feature/android-gallery-v0.4.2` and ship a compatible forward update. Do not downgrade over a DB v6 database without verifying schema compatibility (DB v6 is additive; `0.4.1` only expects v5 columns). The same holds for v7 (0.9.0) and v8 (0.10.0): both only add tables, but an older app cannot open a newer database file, so install over, never downgrade, and keep a copy of the index if a rollback may be needed.
