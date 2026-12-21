# Progress: what is built

Read this file first to see what exists, where it lives and what is left, without reading the code. Add a dated entry to the **Log** at the bottom every time something is built or changed.

## The goal

1. Connect a folder of raw videos.
2. Filter them automatically by person and by shape for Instagram, YouTube, Facebook and other platforms.
3. Add music, a script and captions.
4. Claude edits the video.
5. The client approves it.

Steps 1 and 2 are built. Step 3 and the editing part of step 4 are built, but not tested on real client footage. Step 5 is not started.

## Status

| Part | Status | Where |
|---|---|---|
| Research: tools and repos | Done | `RESEARCH.md` |
| Phase 0: video skills installed and tested on Windows | Done; the skills were removed on 2026-12-08 (unused by the shipped skill) | `PHASE0.md` (notes kept) |
| Auto-filter by person and shape | Built, tested on sample clips and a phone camera folder | `sorter/`, skill `media-autofilter` |
| Sort into platform folders | Built and tested on 9 sample clips. **Not yet tested on a real 200+ video folder.** | `sorter/cli.py sort` |
| Desktop app (Tk) | Working; shares the same library as the skill | `Video AutoFilter.cmd`, `sorter/app.py` |
| Live sorting web page | Dropped (2026-12-07): it didn't make sorting any better | Mockups only, in `.superpowers/brainstorm/` |
| Edit for posting: captions, hook text, music, platform shape, post caption | Built and tested on 3 sample clips. **Not yet tested on real client footage.** | `sorter/edit.py`, skill `media-autofilter` |
| Client package: install the skill on a client's computer, with setup and self-repair | Built for Windows and tested with a clean install from the zip. Mac steps are written but untested. | `build_skill.py`, `dist/` |
| Client approval of finished videos | Not planned: clients run the skill themselves | |

## Project layout

```
video automation/
  RESEARCH.md        research on existing tools and repos, plus the overall architecture
  PHASE0.md          how the 35 video skills were installed and fixed for Windows (the skills are removed; notes kept)
  PROGRESS.md        this file
  build_skill.py     packs sorter/ into dist/media-autofilter/ and dist/media-autofilter-<version>.zip
  .claude/skills/media-autofilter/SKILL.md   the skill Claude uses for filtering and sorting
  sorter/            the filter engine (Python)
    library.py       scanning, face grouping, shape rules, filters, copying, platform sort
    cli.py           command line Claude runs; every command prints JSON
    edit.py          transcribe + render one post (captions, text, music, shape); prints JSON
    app.py           desktop app
    doctor.py        setup check: a real scan + sort + render of a generated clip; JSON "ready"
    test_library.py  self-checks: .venv/Scripts/python sorter/test_library.py
    SKILL.md         the skill as shipped to clients (commands via uv, setup, "When something fails")
    pyproject.toml, uv.lock, .python-version   the client's Python and package versions, pinned
    models/          face models: YuNet detector (MIT) and SFace matcher (Apache-2.0)
    README.md        user documentation for the sorter
  .venv/             Python 3.12 for this project: the dev skill and the desktop app
  dist/              the package to share: media-autofilter/ and media-autofilter-<version>.zip
  raw/               test footage (Pexels clips)
```

## Auto-filter: how it works

- **Scan.** Indexes every video and photo in the folder and its subfolders, including iPhone HEIC. A re-scan only analyzes new or changed files. Speed: about 6 s per minute of video on the CPU.
- **Library.** One SQLite file per source folder, in `%LOCALAPPDATA%\Video AutoFilter\`. The skill and the desktop app share it.
- **Shape.** Uses the display ratio, after phone rotation and non-square pixels are applied. A file within 3% of a standard shape snaps to it. Other files keep their exact ratio and are listed as "needs a crop".
- **People.** YuNet finds faces (MIT license) and SFace matches them (Apache-2.0), so both are fine for commercial use. Every clear face is stored once (fingerprint, size, small picture) in the `face` table. At the end of a scan all faces are grouped together (`library.cluster`): a face joins the group whose average face is closest (0.50), then groups closer than 0.62 are folded. Side views only join existing groups. Groups start as `Person 01` ... Groups that are named, merged or matched are "pinned": a re-scan keeps them and adds new matching files. `people` hides one-file groups unless `--min-files 1`.
- **Find by photo (`match`).** `match <folder> <photo> <name> [--also photo ...] [--threshold 0.5]` compares the reference face(s) with every stored face and files every matching file under that name. Runs locally, so it costs no tokens, and a search takes under a second after the scan. Photos are searched at up to 2400 px, decoded at reduced size, 8 at a time.
- **Filters.** Person (several people means all of them in the shot), preset or ratio, orientation, photo or video, resolution, length, audio, number of people, date range, and file name.
- **Commands.** `scan`, `people`, `name`, `match`, `merge`, `find`, `export`, `sort`. The full list of options is in `.claude/skills/media-autofilter/SKILL.md`.

## Platform sort (`sort`)

- The user makes folders such as `instagram`, `facebook` and `youtube` inside the raw folder. Names match in any case, and `insta`, `ig`, `fb`, `yt` and `tt` also count.
- Each video is **copied** once, never moved, into exactly one folder:
  - the platform's own folder, when it fits only that platform;
  - a combined folder such as `instagram + facebook`, when it fits several;
  - `all platforms`, when it fits every one of 3 or more.
- Videos that fit no platform are not copied. They are listed as "needs a crop".
- Default shapes:

  | Platform | Shapes |
  |---|---|
  | instagram | 9:16, 4:5, 1:1 |
  | facebook | 9:16, 4:5, 1:1, 16:9 |
  | youtube | 16:9, 9:16 (Shorts) |
  | tiktok | 9:16 |
  | linkedin | 1:1, 4:5, 16:9 |

- Rules from chat:
  - `--rule facebook=16:9` replaces Facebook's shapes.
  - `--also instagram=3:4` adds a shape.
  - `--rule snapchat=9:16` adds a new platform.
  - `--platforms a,b` sorts for only those platforms.
  - Any filter, such as `--person Priya`, also works.
- Safety:
  - `--dry-run` shows the plan without copying anything.
  - A re-run skips files already copied (same name and size).
  - Platform and combined folders are never scanned as originals.
  - Nothing is copied if the drive lacks space.

## Edit for posting (`edit.py`)

- **`transcribe`** uses faster-whisper (GPU, CPU fallback) and writes `words.json` with a time for every word. The default model is `base`; `small` or `medium` are better for Hindi.
- **Claude writes the script:** the hook text, on-screen points for silent clips, and the post caption with hashtags (`post.txt`). It works from the transcript and does not invent claims.
- **`render`** follows `plan.json`:
  - output shape, filled by a crop aimed at the main face (YuNet) or by a blurred background;
  - trim;
  - captions: `bold` (word-by-word yellow highlight) or `clean` (white on a dark box);
  - hook or title text at the top, center or bottom;
  - music the user supplies: ducked under speech, faded, looped;
  - loudness normalized to about -14 LUFS.
- After rendering it checks the output's size and length, and writes a 4-frame preview image for Claude to look at.
- Outputs go to `<raw>/edited/<platform>/`. Scans and sorts skip `edited`.
- Tested on 3 clips:
  - vertical talk clip to 4:5 with bold captions, hook and music;
  - landscape to 9:16 with blur fill and clean captions;
  - silent clip to 9:16 with face crop, center text and music.
- Speed: transcription takes about 7 s for 15 s of speech; a render takes 6-9 s for 10-15 s clips.

## Client package (`build_skill.py`)

- Run `.venv/Scripts/python build_skill.py`. It writes `dist/media-autofilter/` and `dist/media-autofilter-1.1.0.zip` (39 MB, mostly the face model).
- Contents:
  - `SKILL.md` and `INSTALL.md` (install steps for you);
  - the code: library, cli, edit, doctor, test_library;
  - both face models with their licenses;
  - `pyproject.toml`, `uv.lock` and `.python-version`.
- Not included: test footage, notes, the desktop app, the other 35 skills.
- Install: copy the folder to `C:/Users/<name>/.claude/skills/`, open Claude Code and say "set up media-autofilter". Claude then:
  1. checks for uv and FFmpeg, asks once, and installs any that are missing with winget;
  2. runs `uv sync` to install Python 3.12 and the pinned packages inside the skill folder;
  3. runs `doctor.py`, which does a real audio decode, scan, sort and render, and reports `"ready": true`.
- Self-repair: the "When something fails" section of SKILL.md covers normal fallbacks, known errors with fixes, and rules (never touch the client's videos; fix inside the skill folder only; no package upgrades; run the self-checks after any fix). Each fix is logged in `CHANGES.md` inside the skill folder, so you can merge it back.
- `sorter/SKILL.md` is the shipped copy; `.claude/skills/media-autofilter/SKILL.md` is this project's dev copy, which runs on `.venv`. **Edit both** when commands change.
- Windows portability fixes:
  - the YuNet model moved into `sorter/models`;
  - the library folder is chosen per OS;
  - output is UTF-8, so Hindi names don't crash the Windows console;
  - FFmpeg is found after a fresh winget install even when it is not yet on PATH;
  - `av` is pinned below 16 (faster-whisper breaks with 16+);
  - an unexpected error prints JSON, not a traceback.
- Tested with a clean install from the zip, using its own `.venv`, without `env.sh` and with FFmpeg removed from PATH:
  - doctor: ready;
  - self-checks: pass;
  - sort: dry run and real run;
  - people and find, including a Hindi file name;
  - transcribe and render to 4:5 with captions and music;
  - a bad plan returns a clean JSON error.

## Known limits

- Rules from chat are not saved; they must be given again on every run.
- Client package: Mac is untested. The `winget install` of uv was not tried here (this PC's uv came from its own installer), so SKILL.md also covers finding uv by hand or restarting Claude Code. Speech runs on the CPU on clients: GPU libraries are not packaged.
- If the rules change, copies made by earlier runs are not moved to the new folders.
- Shape is the only check: platform limits on length, file size and codec are not checked.
- There is no command to split a face group that mixes two people.
- Group numbers change when a re-scan finds new files, unless the group was named, merged or matched.
- `match` quality depends on the reference photo: a stylised or AI-made picture matches real photos badly. Faces under 24 px and backs of heads are not stored.
- Google Drive: only through Drive for Desktop (stream mode); first scan of ~1750 x 19 MB photos took ~25 min.
- Other agent tools (Codex, Cursor, Antigravity) get `AGENTS.md` in the package: same text, not tested on those tools.
- Typical phone photo shapes (20:9, 9:20) are not in any default platform list.
- Editing:
  - one fixed crop per clip; it does not follow a moving person;
  - no jump cuts or filler removal;
  - no voiceover;
  - no music library: the user must supply licensed tracks;
  - single-pass loudness lands at -14 to -16 LUFS on short clips.

## Next

1. Test `sort` and `edit.py` on the user's real videos.
2. Install the package on a real client PC and run "set up media-autofilter" end to end, including the winget installs.
3. Test the Mac setup on a Mac.
4. Possible upgrades: jump cuts and filler removal, a crop that follows a moving person, voiceover, brand presets per client (fonts and colours).

## Log

- **2026-12-04** Research written (`RESEARCH.md`). Phase 0: 35 video skills copied into `skills/`, 12 Windows fixes, 3 main skills tested (`PHASE0.md`).
- **2026-12-05** Auto-filter rebuilt on the user's `sorter/`:
  - photos and HEIC support, shape snapping, capture dates, a stricter face-quality gate with example faces;
  - `cli.py` with JSON output, and the `media-autofilter` skill;
  - self-checks added.
- **2026-12-06** Tested on the user's phone camera folder (43 files, 8 people). Fixes: video times converted from UTC to local time, a longer ffprobe timeout for network files, and no more black thumbnails.
- **2026-12-07** Live web page mocked up, then dropped. Added the `sort` command: platform folders, combined folders, rules from chat, dry run, skip on re-run, and a disk-space check. Tested on 9 clips.
- **2026-12-07** Added `sorter/edit.py`: transcribe, then render with face-aimed crop or blur fill, bold or clean captions, hook text, ducked music and loudness normalization; output check and preview image. Added to the `media-autofilter` skill. Tested on 3 sample clips.
- **2026-12-07** Client package: `build_skill.py` creates `dist/media-autofilter` and a zip, with a uv-based setup, a `doctor.py` self-test, and a "When something fails" self-repair section in SKILL.md. Portability fixes listed under Client package. A clean install test passed. Client approval of finished videos was dropped (clients use the skill themselves).
- **2026-12-07** Cleanup: work/ (test outputs, phone portraits), sorter/__pycache__ and the client_test library moved to the Recycle Bin.
- **2026-12-08** Removed the Phase 0 skills (`skills/`, `tools/`, `bin/`, `env.sh`; moved to the Recycle Bin), the old mockups (`.superpowers/`) and the empty `work/`. The shipped skill and sorter never used them. To get a Phase 0 skill back for future upgrades (jump cuts, Remotion titles), restore it from the Recycle Bin or re-copy it from `~/.claude/skills/`; `PHASE0.md` lists the Windows fixes each one needs.
- **2026-12-14** Added `cli.py match <folder> <photo> <name>` (`library.match_reference`): finds every face group matching the face in a reference photo, merges them, names the result; then `export --person <name>`. Local, no tokens. Photos work like videos (`sort` needs `--type photo`). Google Drive: use Drive for Desktop (stream mode); shortcut folders live under `G:\.shortcut-targets-by-id\<id>\<name>`. First scan of ~1750 x 19 MB Drive photos runs ~16 files/min.
- **2026-12-15** Face search rebuilt after the 214-photo false result (incremental grouping drifted). Faces are stored per file, grouped at scan end by average-face clustering (`cluster`), pinned groups survive re-scans; `match` takes several reference photos and a threshold; photo scan runs 8 files in parallel with reduced-size JPEG decode (about 4x faster); `people --min-files`; `AGENTS.md` generated in the package for other coding agents; SKILL.md got the long-scan, Drive and `match` instructions; version 1.1.0. Old libraries migrate on first open (faces re-analysed once). `test_library.py` has `check_cluster`.
- **2026-12-15 (later)** Verified on the 1751-photo Drive folder: scan 1751 photos in ~25 min, 6018 faces, 260 groups; biggest group (470 files) checked on a contact sheet: one man. `match` for two reference photos: 55 files and 13 files, best-face contact sheets show one consistent person each (weakest 0.46 to 0.52). Added `CENTROID_FACES` (a group's average face comes from its first 8 faces only). doctor ready, tests pass, package rebuilt as 1.1.0.
- **2026-12-15 (app)** Desktop window (`sorter/app.py`, launcher `Video AutoFilter.cmd`; in the package as `Video AutoFilter.cmd` using uv): People list (one-off faces hidden), **Find by photo…** (runs `match`, selects the person), **Sort into platforms…** (tick platforms, extra `Name = 9:16` rules, Videos/Photos, Preview then Sort now), browse/filter/copy as before. The window calls `cli.main` in-process through `run_cli`, so it can never differ from the skill. Tested by driving the real window from a script on the sample clips (scan, match score 0.89, sort copied 2 files); the client package starts `app.py` under a clean uv install. Not done: installer `.exe`, screenshots of the window (not looked at by eye yet), Mac, editing tab. On this PC uv failed to copy its Python out of an encrypted folder until `UV_PYTHON_INSTALL_DIR` pointed at a plain folder.
- **2026-12-15 (v1.2.0)** Added: (1) **duplicate skip**: each file gets a fingerprint (size + 3 x 64 KB), `sort` copies one of identical files (shortest name) and reports `duplicates`; `--keep-duplicates` turns it off. (2) **video quality**: per clip median sharpness (Laplacian variance on the picture area) and brightness stored at scan; `sort` skips `dark` (<25) / `blurry` (<40) clips and reports `low_quality`; `--keep-low-quality`; `find` shows `problem`, `find --best` = sharpest first; photos never flagged; thresholds checked only on 9 clips + synthetic blur/dark clips. (3) `sort --type all` (photos + videos), `sort --watch SECONDS` (loops, skips files younger than 10 s, prints one JSON per round, now flushed). (4) App: duplicate / low-quality / watch ticks in the Sort window, 'Scan and sort now', 'Stop watching' button, FFmpeg-missing message. (5) **Windows app build**: `build_app.py` (PyInstaller) -> `dist/Video-AutoFilter-windows.zip` (131 MB, unzip and run `Video AutoFilter.exe`; `--selftest FILE` proves both face models load in the packaged app, passed). Old libraries: videos re-read once, photos not.
  Not done / not true: GPU (pip OpenCV has no CUDA; your RTX 2050 would need a different runtime, skipped), proper installer with Start-menu entry (no Inno Setup here; zip only), Mac build (cannot test on Windows), exe not signed (Windows SmartScreen will warn), FFmpeg not bundled (licence; app shows the winget command), packaged app not clicked through by hand, watch mode tested on the CLI and one dialog run only.
- **2026-12-18 (Android v0.1)** New `android/` project (Kotlin, no Compose, one dependency: OpenCV 4.11 for the same YuNet+SFace models). Files: `Engine.kt` (faces, same rules as the PC app), `Drive.kt` (lists a link-shared folder with an API key, downloads Drive's 2400 px preview, falls back to the original), `Store.kt` (per-folder SQLite: thumbnail + face vectors, photos not kept), `MainActivity.kt` (link box, scan with 4 threads and resume, selfie / pick photos, match 0.50 or 0.42 'less certain', grid, tap opens Drive, save all to Pictures/Find My Photos). Output: `dist/FindMyPhotos-0.1.0-debug.apk` (123 MB). Steps for phone install and the Drive key: `android/README.md`; rebuild with `android/build.cmd`.
  Checked: builds; screen renders in the emulator (status-bar overlap fixed in the rebuild, not re-viewed). NOT checked: face detection or matching on any device, any Drive call (no key yet), the 16 KB notice, speed. Emulator then failed (out of memory) because drive C is full (0.13 GB free): the Gradle cache on C could not download OpenCV 4.13 (would remove the 16 KB notice) and my relocated cache hit an SSL error, so the build stays on 4.11. Needs from user: free space on C, a Google Drive API key, a phone to test on.
- **2026-12-19 (client documents)** Wrote the Installation Guide (21 pages) and User Manual (30 pages) for clients and seniors, as Word and PDF, in `docs/`: `Video-AutoFilter-Installation-Guide.docx/.pdf`, `Video-AutoFilter-User-Manual.docx/.pdf`. Text lives in `docs/content_install.py` and `docs/content_manual.py`; `python docs/build_docs.py` rebuilds all four files (PDF needs Edge or Chrome). Covers: 4 install routes (Windows app, Claude skill, other agents, Android preview), requirements, FFmpeg, SmartScreen, checks, update/uninstall, troubleshooting, security and licences, handover checklist; and the whole app, sort rules, finding people, filters, export, Claude use, editing, command line, Drive, Android, privacy, limits, FAQ, glossary. Facts come from SKILL.md, cli.py, app.py, library.py, doctor.py and this file. NOT in them: screenshots (none taken), page numbers in the Word contents list, any test on a second PC. Found while writing: in the Sort window an existing platform folder is included even if unticked (cli `platforms()` scans folders; the app never passes `--platforms`). Documented as a limit, not fixed.
- **2026-12-19 (Android v0.2, redesign)** Rebuilt the phone app UI, still plain Android views with no extra libraries. Dark graphite theme with an amber accent. Four tabs: Library (photo grid, scan card with a progress ring and thumbnails flying in), People (round face avatars, tap a person to see their photos and press "This is me"), Find me (selfie or chosen photos, Strict / Balanced / Loose, save matches), Sources (This phone, Drive links, add and remove). New: scan this phone through MediaStore (needs the photo permission), several Drive links, full-screen viewer, face-crop avatars (database version 2), line icons and an app icon. Files: `Ui.kt`, `Sources.kt`, rewritten `MainActivity.kt` and `Store.kt`.
  Checked on the V2142 phone: builds, installs, all four tabs render, the old Drive scan (178 photos) shows in Library and People, and a local scan started with the permission granted and reached 81 of 809 photos in 25 s. NOT checked: selfie match, Save all, the add-link dialog, remove source, the viewer, person detail, a Drive scan with the new code, a light screen. Known gaps: no background scan (the screen is kept on while scanning), People avatars of the old 178-photo scan show whole photos until that folder is rescanned (face crops were not stored then).

## Android v0.3.0 (Find My Photos): small, accurate, background scanning

- Size: release APK 20.2 MB (was 123 MB debug). Done by arm64-only, INT8 SFace model (9.9 MB, was 38.7 MB), compressed native library, R8 shrinking. File: android/dist/FindMyPhotos-0.3.0.apk. Still fully offline.
- Accuracy check (PC, 373 faces from the raw clips): FP32 and INT8 embeddings correlate 0.995; AUC 0.938 vs 0.942; same hit and false-hit rates at threshold 0.5. INT8 loses nothing measurable on this set. Labels were by video, so some noise remains in both.
- Face matching: strong matches (0.55 and up) are shown first, weaker ones in a "Maybe you" section; strictness sets the floor. Pick-your-face sheet for group photos. "This is me" and "Not me" in the viewer; rejections are remembered per source. Two faces in one photo are never grouped as one person.
- Scanning: foreground service with notification, wake lock, pause and resume, progress ETA. Deleted photos are pruned from results. Shared engine, model copy removed after load.
- Saving: skips names already in Pictures/Find My Photos, correct file type per photo.
- UX: three-page onboarding, empty states with illustration plus one button, haptics on taps and key moments, warmer copy.
- Tested on phone (V2142, Android 14): install, onboarding, local scan of 809 photos (1,163 faces), screen-off scan kept running, People grouping (42 people, checked by eye), This is me, strong/maybe results (68 strong), Save twice (second run: 0 saved, 68 already there), no crash in logcat.
- Not tested: Not me button, multi-face picker sheet, Drive rescan with INT8, pause/resume mid-scan, notification look, low-RAM phones.
- Skipped: video scanning on Android, private Drive sign-in, scan modes, rename/merge/split people, pinch zoom, light theme, Windows size work and the Windows sort-folder bug.
- **2026-12-19 (Windows sort-folder bug fixed)** `sorter/app.py` Sort window now always passes `--platforms` with only the ticked platforms (plus names from the extra rules box), so an existing unticked platform folder no longer receives files. Also applies to "Keep watching". Checked: CLI dry-run on a temp folder with `instagram` and `youtube` folders gave `instagram + youtube` without the flag and `instagram` with it; app.py parses. NOT checked: clicking through the real Sort window. Client docs still list this as a limit: remove that line in `docs/content_manual.py` and rebuild.
- **2026-12-19 (review follow-ups)** Done: (1) Rule shapes are simplified: `library.norm_shape` makes `1080:1920` equal `9:16`, `10:14` equal `5:7`; rules with a zero height are refused. (2) `sort` puts a `.framedori-output` marker in each folder it creates, and scans skip marked folders, so a custom folder such as `Portrait` is never indexed as originals after the rules change. A folder that already existed is never marked (it may hold originals). Folders made by older versions have no marker. (3) Android: OpenCV 4.11 to 4.13; both native libraries are now 16 KB aligned (0x4000); APK 20.8 MB; `android/build.cmd` now builds the release APK and names it by version. (4) Rebuilt `dist/Video-AutoFilter-windows.zip` and `dist/media-autofilter-1.2.0.zip` with the sort fix; docs updated (sort-window limit removed, Android 0.3.0 facts) and rebuilt. (5) Root `README.md` added.
  Checked: `sorter/test_library.py` passes; two CLI runs on a temp folder (1080:1920 rule matched the 9:16 photo; second run with other rules did not rescan `Portrait`). Android 4.13 build installs and scans on the phone, people appear, no crash (scan was mid-way when I stopped looking, so the final people count was not compared). NOT checked: the rebuilt EXE itself was not run; the repo is still public; Android "Not me", picker, Drive rescan.
  Not done (bigger features from the review): shared JSON presets and preset manager, client workspaces, MCP server, photo editing, Android video scanning, permanent face profiles, rename/merge/split, multi-person search, GitHub releases and automated builds, a real signing key, private Drive sign-in.
- **2026-12-19 (sort fixes 2)** `library.norm_shape` now reduces with exact fractions: `1.25:1` equals `5:4`. A shape of zero (`0:1`) is refused with a message instead of crashing. Sort window: the "Sort: Videos/Photos" dropdown was created in the wrong parent and sat hidden behind its row; it is now inside the row. Checked: `test_library.py` passes (new asserts); CLI with `--rule P=1.25:1` and `P=5:4` both match a 1000x800 photo; `P=0:1` gives a clear error. Rebuilt the Windows ZIP and skill zip. NOT checked: the dropdown on screen (fix is by code reading), the rebuilt EXE run. `docs/FrameDori/` (illustrated guides, not made by me) is left uncommitted because I have not read it.
- **2026-12-19 (saved sort presets)** New `sorter/presets.py`: named sets of platforms, shapes and media type, kept in `~/.framedori/presets.json` (override: `FRAMEDORI_PRESETS`); shapes are simplified like sort rules; file is written whole then swapped. CLI: `cli.py presets` (list), `presets save NAME --rule P=SHAPES [--type]`, `presets delete NAME`, and `sort --saved NAME` (its rules, platforms and type; `--rule`, `--also`, `--type` given on the command still win). Sort window: "Saved rules" box with "Save these…" and "Delete"; picking one ticks the platforms, fills the extra-rules box and sets the media type. Added to the skill package, SKILL.md and the manual. Checked: `test_library.py` (new presets test) passes; CLI save, bad input, `sort --saved` dry run, unknown name, delete; the Sort window opens with both dropdowns visible and picking a saved preset sets the media type (driven from a script, not by hand). NOT checked: a real click-through of Save/Delete in the window, the rebuilt EXE, presets shared between two PCs (the file is per user, no import/export yet). Not built: client workspaces (separate folders, branding per client).
- **2026-12-19 (Android shape filter and names)** Android app: shape filter in Library, in each person's screen and in Find me. Chips: All shapes, Instagram, Facebook, YouTube, TikTok, LinkedIn (same shapes as the PC Sort), plain shapes 9:16 4:5 1:1 3:4 2:3 16:9 3:2 4:3 1.91:1, and Custom (width and height, decimals allowed, zero refused). 3% tolerance like the PC. One choice is shared by all three screens. A person's screen has "Save N to my phone" that saves only the photos that fit the shape; Find me's Save button also follows the filter. People can be named (Add a name / Rename on the person's screen); the name follows the face, not the list position, and is stored in the source's database. Database version 4: `file.ratio` (old rows filled from the thumbnail size when the app updates) and `person_name`. Checked on the phone (update kept the 809 scanned photos): 9:16 gave 105 photos and 4:5 gave 23, both equal to a count from the phone's own photo sizes; Instagram gave 152 against 154 from that count (two photos sit on the 3% edge, probably old thumbnail rounding); a person's screen filtered to Instagram showed 7 of 165 and Save added 6 new files (1 already existed); Find me followed the filter; a zero custom size is refused; a naming round trip worked and I removed my test name. NOT checked: Drive sources, EXIF-rotated Drive photos, naming with several similar faces, low-RAM phones. Not built: saved shape presets on the phone and sharing them with the PC (JSON), video, merge or split people. Note: People now lists 116 faces after a fresh scan on OpenCV 4.13, against 42 on 4.11 earlier; not yet understood, it may be more small groups or an accuracy change.
- **2026-12-19 (duplicates and ratio, Android 0.4.0)** Windows: `library.already_copied` no longer treats same name and size as a copy; it compares SHA-256 and also looks for the ` (2)` names `export_file` gives. A different photo with the same name is now copied once as `IMG_001 (2).jpg`, and a second run copies nothing. `sort` JSON per folder gained `renamed` and `failed`; the Sort window shows them. Android: Save compares file contents (size first, then SHA-256) against `Pictures/Find My Photos`, names a different photo `name (2).jpg`, and the status line reports saved, already there, renamed and failed. Ratio is now read from the original (local: image bounds plus EXIF turn; Drive: `imageMediaMetadata` width, height, rotation) instead of the scaled copy. Version 0.4.0 (code 4); docs and README name `FindMyPhotos-0.4.0.apk`. Checked: `test_library.py` passes (new same-name test); CLI test with two different `IMG_001.jpg` files: first run copied 2 and renamed 1, second run copied 0 and 2 already there; Android release build succeeds, copied to `dist/FindMyPhotos-0.4.0.apk`. NOT checked: the Android build on a phone (phone was not connected), Drive metadata path, photos already scanned keep their old thumbnail-based ratio until rescanned, rebuilt Windows ZIP and docs PDFs not regenerated.
- **2026-12-21 (Android 0.4.1, shape refresh and one ratio rule)** Android: on opening a source the app refreshes the shape of photos scanned before 0.4.1 from the original (local: image bounds plus EXIF turn; Drive: `imageMediaMetadata`), in a background thread, once per run; faces, names and matches are untouched (database version 5, new `file.exact` flag, `setRatios` only updates `ratio` and `exact`). If a source is missing or a photo could not be read, the source is tried again next time it is opened; sources already done are not repeated. Windows: `bucket` and custom rule shapes now use the same rule as Android, `abs((w/h) / target - 1) <= 0.03` (photo over target; the old standard-over-photo formula was reciprocal and differed near the edge, e.g. 10305x10000 matches on Windows and 9705x10000 now matches 1:1 on both). Windows custom shapes also match within 3% (before: exact reduced ratio only). Version 0.4.1 (code 5); docs and README name `FindMyPhotos-0.4.1.apk`.
  Checked: `test_library.py` passes (new boundary asserts for 10305x10000, 9705x10000, 1080x192, 1100x192, 1200x192, zero size). Phone V2142 (wireless): 0.4.0 to 0.4.1 update kept 809 photos and 1,163 faces; name "Yogesh" and a test name set on 0.4.0 both survived, test name then removed; People still 116; DB version 5; 808 of 809 rows `exact=1` after the refresh, 1 row left unrefreshed (that photo no longer exists on the phone, MediaStore returns nothing for it; it is dropped at the next scan); Instagram 152 before to 154 after (independent count from the phone's own photo sizes: 154), 9:16 105 and 4:5 23 unchanged; no crash in logcat. NOT checked: the refresh on a Drive source, that the one unrefreshed row is retried (by code reading only), the rebuilt Windows EXE run, the Windows photo sort end to end with the new matching. Deferred by request: streaming SHA-256, a release signing key, photo and video editing, Claude integration.
- **2026-12-21 (Android 0.4.2, Phase 1 — full photo viewer)** Branch `feature/android-gallery-v0.4.2` from `main` (`aa32d5a`). Version 0.4.2 (code 6). New components: `PhotoViewer.kt`, `ZoomImageView.kt`, `ShareProvider.kt` (read-only scoped `ContentProvider` under `cacheDir/shared/`, no AndroidX), `PhotoLogic.kt`, and vector icons (`ic_share`, `ic_info`, `ic_more`, `ic_prev`). Features: swipe left/right inside exact visible filtered list (Library, Person details, Find me strong, Find me Maybe you) without wrapping; `X / N` counter; pinch around focus, double-tap zoom, bounded pan, higher-res local load on deep zoom; single tap toggles chrome; swipe down dismisses at fit scale; swipe up or Info opens Details sheet (filename, format, size, dimensions, MP, ratio, orientation, capture date, camera, source/folder, detected named people, compatible platform shapes with eligibility note); Share via Android chooser with MIME & temporary read grant; duplicate-safe single Save with Drive download progress/cancel/retry; nearby local preview preloading & stale-load cancellation; review buttons (`Not me`/`This is me`) bound to displayed ID; grid reveals last viewed item on close; fixed stale filtered counts after background dimension refresh on Library, open Person dialog, and Find me; replaced hardcoded view IDs with `View.generateViewId()` / references (baseline lint dropped from 8 errors to 0).
  Checked: `gradlew testDebugUnitTest` (9/9 passed: `ShapesTest` 5, `PhotoLogicTest` 4), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` succeeded -> `dist/FindMyPhotos-0.4.2.apk` (20,855,236 bytes, +49,640 B vs 0.4.1; SHA-256 `C0A5DF3BE45B3E2049F976518A275072FB33B1CE868C2A689BCDC6216FB90BAA`). NOT checked: on a physical device or emulator (no device attached via `adb devices`); Drive share/download, HEIC zoom, large-text TalkBack, and process-recreation restore need device testing.
- **2026-12-21 (Android 0.4.3, Phase 2 — gallery management and filters)** Version 0.4.3 (code 7). Additive DB v6 migration in `Store.kt` (tables: `favorite`, `collection`, `collection_item`, `activity_log`, `filter_preset`; metadata columns on `file`: `size_bytes`, `date_ms`, `width`, `height`, `folder`, `mime`, `media_type`, `duration_ms`, `fps`, `has_audio`). New `GalleryModels.kt` (`Tab` enum replacing numeric indices, `SortOrder`, `OrientationFilter`, `FormatFilter`, `GalleryFilterState`, `GalleryLogic`), vector icons (`ic_heart`, `ic_heart_fill`, `ic_collections`, `ic_search`, `ic_filter`), and `GalleryModelsTest.kt`. Added 5-tab bar (`Library`, `People`, `Find me`, `Collections`, `Sources`), long-press multi-select with `All`/`Invert`/`Clear`/`Save`/`Share`/`+ List` and size estimate (marking unknown sizes), automatic selection pruning on source/filter change, search + Sort & Filters sheet (Newest/Oldest/Name/Size/Resolution, 2/3/4 grid columns, Orientation, Format, Folder, screenshot inclusion toggle default OFF, Reset, named saved presets), Collections screen (Favourites, named virtual collections, recently viewed & exported with Clear controls), and working Favourite heart toggle inside `PhotoViewer.kt`.
  Checked: `gradlew testDebugUnitTest` (12/12 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.4.3.apk` (20,892,340 bytes, +86,744 B vs 0.4.1; SHA-256 `CBC45099ACDE109F2F472EFF79DFF6BCD38B68986C1A67125CE872127EEA886E`). NOT checked on device (no device attached).
- **2026-12-21 (Android 0.5.0, Phase 3 — video filtering and playback)** Version 0.5.0 (code 8). Added `READ_MEDIA_VIDEO` and `READ_MEDIA_VISUAL_USER_SELECTED` permissions; photo-only use remains functional if video permission is denied. New `VideoLogic.kt` (`MediaTypeFilter`, `DurationPreset`, `ResolutionPreset`, `AudioFilter`, `VideoScanMode`, rotation-aware display ratio, duration formatting; unknown metadata distinct from false/zero), `VideoPlayer.kt` (`VideoPlayerDialog` built on platform `VideoView`/`MediaPlayer` for zero APK bloat: play/pause, scrub, elapsed/total time, mute, playback speed, frame capture to JPEG, share, streaming chunked export to `Movies/Find My Photos`), and `VideoLogicTest.kt`. Added `localVideos()` and `localVideoMetaAndThumb()` in `Sources.kt` (metadata-only indexing by default, no bulk download). Wired `All / Photos / Videos` segmented toggle, duration badges, and duration/resolution/audio filters in `MainActivity.kt`.
  Checked: `gradlew testDebugUnitTest` (15/15 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.5.0.apk` (20,907,132 bytes, +101,536 B vs 0.4.1; SHA-256 `7B14AFF8872AECA3D1BE59CE0763BD6868C062DF18865B783DA48129C1480437`). NOT checked on device (no device attached).
- **2026-12-21 (Android 0.6.0, Phase 4 — lightweight photo editor)** Version 0.6.0 (code 9). New `EditRecipe.kt` (`EditState`, `CropPreset`, `FitMode`, `ExportFormat`, bounded undo/redo `EditHistory`, `EditMath`), `PhotoEditor.kt` (`PhotoEditorDialog`, copy-only non-destructive editor on Android Canvas + ColorMatrix: rotate 90°, flip H/V, crop presets, brightness/contrast/saturation/quality sliders, optional watermark text, tap-for Before/After, undo/redo/reset, saves new file to `Pictures/Find My Photos`), `ic_edit.xml`, and `EditRecipeTest.kt`. Enabled working **Edit** action inside `PhotoViewer.kt`.
  Checked: `gradlew testDebugUnitTest` (17/17 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.6.0.apk` (20,919,592 bytes, +113,996 B vs 0.4.1; SHA-256 `E50127415A2B9DC014FC19AD96FFA2EC82CC5293CCFCAFC5ED773275C05F57F7`). NOT checked on device (no device attached).
- **2026-12-21 (Android 0.7.0, Phase 5 — basic video editor)** Version 0.7.0 (code 10). New `VideoEditSpec.kt` (`VideoEditSpec`, `VideoEditLogic`), `VideoEditor.kt` (`VideoEditorDialog`, lossless `MediaExtractor` + `MediaMuxer` trim, mute audio, rotation hint override, exporting new MP4 copies to `Movies/Find My Photos` with cancellation and temp-file cleanup), and `VideoEditSpecTest.kt`. Wired **Edit** button inside `VideoPlayerDialog`.
  Checked: `gradlew testDebugUnitTest` (18/18 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.7.0.apk` (20,926,728 bytes, +121,132 B vs 0.4.1; SHA-256 `D4398EE40BBDCAEC0D8DCF0F0870B5484DEC10DF312493C72233BA59626A4FC4`). NOT checked on device (no device attached).
- **2026-12-21 (Android 0.8.0, Phase 6 — optional AI/desktop contract)** Version 0.8.0 (code 11). Added `CommandContract.kt` (versioned schema v1, allowlisted verbs `filter`/`sort`/`edit_photo`/`edit_video`/`apply_preset`, strict parameter & shell-token validation, portable preset JSON encoder; zero API secrets in APK; offline manual workflows unchanged) and `CommandContractTest.kt`. Updated `android/README.md` with release history, build/test commands, and device verification checklist.
  Checked: `gradlew testDebugUnitTest` (21/21 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.8.0.apk` (20,926,728 bytes, +121,132 B vs 0.4.1; SHA-256 `FEC9AF8D88A4FEDF2FFFC5CD6F0C3729143FADA33A65B74054A1071504078CB0`). All 6 Android release APKs (`0.4.2` through `0.8.0`) are preserved in `dist/` alongside baseline `0.4.1`. NOT checked on device (no physical device attached via `adb devices`); in-app AI backend remains disabled until configured with server-side credentials.
- **2026-12-21 (Android 0.8.1 — critical stability fixes from emulator review)** Version 0.8.1 (code 12). Fixes all three critical bugs reproduced on emulator:
  1. **Bug 1 (batch save crash)**: `MainActivity.toast()` now always dispatches on the main thread; `savingBatch` prevents overlapping duplicate exports; progress updates are throttled on the UI thread.
  2. **Bug 2 (video permissions, pruning & counter)**: requests `READ_MEDIA_IMAGES` + `READ_MEDIA_VIDEO` (+ `READ_MEDIA_VISUAL_USER_SELECTED` on API 34+) appropriately; adds an inline **Enable video access** card when missing; `Store.pruneByType()` protects existing photos/videos when one permission is denied; `PhotoLogic.mediaCountText()` fixes `"13 photos"` -> `"1 video of 13 media files"` and `"1 of 13 videos fit 9:16"`.
  3. **Bug 3 (video export `.mp4.jpg` & zero-duration trim)**: `saveAll()` now routes videos to `MediaStore.Video.Media` at `Movies/Find My Photos` using 64 KB streaming copy and streaming SHA-256 duplicate checking (preserving exact extension and MIME); `shareBatch()` sets `image/*`, `video/*`, or `*/*` accurately; `VideoEditorDialog` now seeks with `SEEK_TO_PREVIOUS_SYNC`, starts at the first real video sync keyframe, normalizes PTS monotonically via `VideoEditLogic.normalizePtsUs()`, and validates positive duration + a decodable frame before publishing.
  4. **Metadata backfill**: `refreshDimensions()` now also calls `Store.missingMeta()` to backfill `size_bytes`, `date_ms`, `width`, `height`, `folder`, and `mime` for upgraded v0.4.1 libraries without touching faces or names.
  Checked: `gradlew testDebugUnitTest` (22/22 passed, including new regression tests in `PhotoLogicTest` and `VideoEditSpecTest`), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.8.1.apk` (20,933,324 bytes, +6,596 B vs 0.8.0; SHA-256 `B2FCE0ED991843464A47F381B366DD49B8E36F048030F5B3677E0B27AF2C11D6`). NOT yet re-tested on the emulator/physical phone after these fixes; verify save/trim/permissions end-to-end before distributing to clients.
- **2026-12-21 (Android 0.8.3 — fast trim timestamps, restricted media privacy, compact scan card, mixed-media viewer, full presets & upgraded video editor)** Version 0.8.3 (code 14). Built on top of `v0.8.2` (`2b28444`):
  1. **Fast trim timestamps & cancellation**: `VideoEditLogic.normalizePtsUs()` now preserves true relative video PTS offsets (B-frame safe) while keeping audio strictly monotonic and cut-aligned to the leading keyframe. `VideoEditorDialog` checks `cancelFlag` during every stage including MediaStore copying, deleting partial outputs on cancel.
  2. **Upgraded video editor UI**: live `VideoView` preview, 7-frame thumbnail timeline strip (decoded off UI thread), millisecond-level start/end labels (`0:01.250`), selected duration, proportional estimated output size, and **Play selected** preview button that auto-pauses at `endMs`.
  3. **Restricted media privacy**: `MainActivity.probeInaccessibleMedia()` checks accessibility of local `content://` URIs on open/resume; preserves DB records and names; hides inaccessible thumbnails/items from Library; excludes them from active exports; displays a **Limited media access** card with **Manage media access** (system permission prompt or App Settings) and explicit **Clear cache** confirmation (`Store.clearCachedMediaData()`).
  4. **Compact scan card & media-aware wording**: single-row summary card (`photos · videos · faces` + `Scan`) once indexed; `"Scan for new media"`, `"Looking through media"` (`ScanService.kt`).
  5. **Mixed photo & video swipe navigation**: Library opens `PhotoViewer` with the full filtered mixed-media list; video items show thumbnail, duration badge, and a centered **Play video** button without triggering bitmap prefetch.
  6. **Complete saved filter presets**: saves and restores `q`, `ori`, `fmt`, `sort`, `folder`, `shape`, custom ratios, `mediaType`, `duration`, `resolution`, `audio`, and `minFps`.
  Checked: `gradlew testDebugUnitTest` (22/22 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.8.3.apk` (20,949,512 bytes, +11,192 B vs 0.8.2; SHA-256 `C84E5EC2CE35F11C699611898A3F3212BD3D0F73D60F8CF2202CA4C1B5014DB2`). NOT yet tested on a physical Android phone or emulator after these changes.
- **2026-12-21 (Android 0.8.5 — FPS filter UI, Filters badge count & cleaner video count wording)** Version 0.8.5 (code 16), built on top of `v0.8.4` (`a662280`). Added **Video FPS** chip row (`Any FPS`, `24+`, `30+`, `50+`, `60+`, `120`) inside the Sort & Filters sheet, added `VideoFilterState.sheetActiveCount()` so the `Filters (N)` badge includes active duration/resolution/audio/FPS filters, and cleaned up `PhotoLogic.mediaCountText()` so filtered Videos/Photos read `"90 of 168 videos"` instead of `"90 videos of 168 media files"`.
  Checked: `gradlew testDebugUnitTest` (22/22 passed), `gradlew lintDebug` (0 errors), `gradlew assembleRelease` -> `dist/FindMyPhotos-0.8.5.apk` (20,951,648 bytes, +680 B vs 0.8.4; SHA-256 `3795B928094EEB4174ACC861A227204C1483001CEA87405CC386EE83956370BC`). Installed in-place on `V2142` (`137103864200026`), 0 crashes/errors in logcat. Found during `0.8.4` adb test: revoking `READ_MEDIA_VIDEO` alone via `pm revoke` left `READ_MEDIA_VISUAL_USER_SELECTED=true` on Android 14+, so `hasVideoPermission()` still returned true. Still open for hands-on phone testing: Precise & Fast video trim verified with `ffprobe`, single/batch save with duplicate names, photo editor Save copy on `0.8.4`/`0.8.5`, full preset round-trip, and Android 14+ partial-revoke handling.
- **2026-12-21 (Android 0.8.2, review of 0.8.1)** Fixes from the verification report. (1) **Precise trim** (new `VideoTranscode.kt`, default on): video is decoded onto an encoder surface and only frames inside the chosen range are kept (H.264, source size, frame rate and bitrate); audio is copied untouched from the same start, so both tracks begin together. The export refuses a result that is more than 0.7 s off the chosen length and shows live percent. A switch in the editor turns it off for the old fast lossless trim. (2) **Fast trim** now finds the keyframe first and cuts every track there, which fixes audio starting late (the report's 1.27 s); it still starts at the keyframe before your start point, and says so in the dialog. (3) **Counters**: "2 of 2 videos fit 9:16" (total is of the chosen media type); scan card and source card read "12 photos • 2 videos • 9 faces". (4) **Limited media access**: deleted-item pruning now runs only with full photo/video permission, never under "selected photos only", so indexed records are kept. Version 0.8.2 (code 13), `dist/FindMyPhotos-0.8.2.apk`.
  Checked: unit tests pass (new: duration check using the report's 4 s and 5 s cases, counter text, scan summary); release build succeeds. NOT checked: any of it on a phone or emulator (no device connected), so Precise trim itself, the audio sync fix and the limited-access case are untested; devices whose decoder cannot render to an encoder surface will show the error and the hint to switch Precise off; HDR/10-bit video not handled; progress for Fast trim not shown; mixed-media swipe, saved presets and the other roadmap items untouched.
- **2026-12-21 (Android 0.8.4, editing lag fix)** Version 0.8.4 (code 15). (1) **Photo editor lag**: the preview was rebuilt on the UI thread for every slider tick and every typed letter, from a 1600 px source, creating up to three new bitmaps each time. It now renders on one background worker, drops stale renders so only the newest shows, uses a 1000 px preview source (the saved copy is still full size), and the undo history gets one entry when the slider is released instead of one per tick. Watermark text is debounced by 300 ms. (2) **Tools appear only when called**: the editor opens with just Rotate, Flip and Reset plus three buttons, Crop, Adjust and Watermark. Each panel is built the first time it is tapped, and only one shows at a time. (3) **Video editor**: scrubbing the start or end slider now asks for a new preview frame at most every 120 ms.
  Checked: `testDebugUnitTest` and `assembleRelease` pass -> `dist/FindMyPhotos-0.8.4.apk`. On the vivo V2142: installed, opened a photo, Edit shows only the quick tools, Adjust opens the sliders, a brightness drag changed the preview, Crop opened its presets, no crash in logcat. NOT checked: no frame-time comparison against 0.8.3 (the 7.8% janky-frame figure covers a short session including launch); video editor scrubbing and Precise trim not exercised; large photos not tried.
