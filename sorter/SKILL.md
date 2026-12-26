---
name: media-autofilter
description: Sort, filter and edit raw videos and photos locally. Groups people by face; sorts by platform shape (Reels, Shorts, TikTok, Instagram feed, YouTube, Facebook, LinkedIn) into the platform folders the user made (instagram, facebook, youtube...); filters by person, ratio, orientation, resolution, length, audio, people count and date; edits videos for posting with face-aimed crop, word-by-word captions, hook text, music, post caption and hashtags. Use when the user names a raw/footage folder or says: "set up media-autofilter", "sort my videos into the instagram/youtube folders", "find all clips of Priya", "videos that fit Instagram", "facebook only takes 16:9", "organize by person", "add captions and music to these reels", "make this ready for instagram", "tag the calm clips", "plan a 30-second reel from these", "mark the best moment in this video".
---


# Media AutoFilter

Sorts a folder of raw videos and photos by person and by platform shape, and edits videos for posting. Everything runs on this computer; nothing is uploaded. Face models: YuNet (detect, MIT) and SFace (match, Apache-2.0), both fine for commercial work.

## Run commands

`<skill>` is this skill's folder: the base directory shown when the skill loaded (normally `C:/Users/<name>/.claude/skills/media-autofilter`). Write it out in full, in quotes, with forward slashes. In this file, `RUN x.py` means:

```bash
uv run -q --project "<skill>" python "<skill>/x.py"
```

For example: `uv run -q --project "C:/Users/asha/.claude/skills/media-autofilter" python "C:/Users/asha/.claude/skills/media-autofilter/cli.py" scan "D:/Shoots/Client A"`.

Every command prints JSON on stdout. Progress lines go to stderr; add `2>/dev/null` (Git Bash) or `2>$null` (PowerShell) to hide them. On error it prints `{"error": "..."}` and exits 1. Tell the user the error in plain words, then follow **When something fails** below.

Each source folder has its own library (scan results, face groups, names) in `%LOCALAPPDATA%\Video AutoFilter` (Mac: `~/Library/Application Support/Video AutoFilter`). Deleting it only loses scan results and names; videos are never stored there.

Ask the user for the folder path the first time. If they mention platform folders, check that the folders exist inside it.

## First-time setup (Windows)

Do this once, the first time the skill is used on a computer, or whenever `doctor` says something is missing. Tell the user in one message what will be installed: **uv** (it manages Python and its packages), **FFmpeg** (video), Python 3.12 and about 300 MB of packages inside the skill folder. Wait for their yes. Their yes also covers winget's source and package agreement prompts.

1. Check what is there already:
   ```bash
   uv --version
   ffmpeg -version
   ```
2. Install what is missing:
   ```bash
   winget install --id astral-sh.uv -e --accept-source-agreements --accept-package-agreements
   winget install --id Gyan.FFmpeg -e --accept-source-agreements --accept-package-agreements
   ```
   New programs are not on this terminal's PATH until Claude Code restarts. The scripts find a winget FFmpeg by themselves. For uv, if `uv --version` still fails, look for it and call it by its full path for the rest of the session:
   ```bash
   ls "$LOCALAPPDATA"/Microsoft/WinGet/Links/uv.exe "$LOCALAPPDATA"/Microsoft/WinGet/Packages/astral-sh.uv*/uv.exe ~/.local/bin/uv.exe 2>/dev/null
   ```
   If none is there, ask the user to close and reopen Claude Code, then continue from step 3. If winget itself is missing (old Windows 10), ask the user to install "App Installer" from the Microsoft Store.
3. Install Python and the packages into the skill folder (uses the versions pinned in `uv.lock`):
   ```bash
   uv sync --project "<skill>"
   ```
4. Check everything with a real scan, sort and render of a generated test clip:
   ```bash
   RUN doctor.py
   ```
   `"ready": true` means done. Otherwise each failed check has a `fix`: apply it and run `doctor.py` again.
5. Tell the user it is ready, and how to use it: give a folder path and ask, for example, "sort these into my instagram and youtube folders" or "find all clips of Priya".

Mac (not tested yet): the same steps with `brew install uv ffmpeg` in place of winget. If Homebrew is missing, stop and ask the user to install it from https://brew.sh.

## When something fails

Keep the user's work safe while fixing. The rules:

- **Never** move, edit or delete the user's source videos or photos. Never delete their platform folders or earlier copies.
- Fix problems inside the skill folder only. Do not install system-wide Python packages, and do not change other programs' settings.
- Do not upgrade packages to fix a bug. `uv.lock` pins the versions that were tested.

**Normal fallbacks, not errors.** Mention them only if the user asks:

| What happens | Why |
|---|---|
| Speech runs on the CPU | No usable NVIDIA GPU. It is slower but gives the same result |
| `crop_aimed_at_face: false` | No face found; the crop is centred. Suggest `"fit": "blur"` if people get cut off |
| The first caption job pauses for a download | The speech model (about 150 MB) downloads once |
| `needs_crop` lists files | Their shape fits no platform. They stay in the raw folder. This is by design |

**Fix procedure** for anything else:

1. Read the error. Run `RUN doctor.py` and apply the `fix` of each failed check.
2. Known problems:

   | Error | Fix |
   |---|---|
   | `uv` or `ffmpeg` not found | Setup step 2, then use the full uv path or restart Claude Code |
   | `ModuleNotFoundError`, DLL load failed, broken package | `uv sync --project "<skill>" --reinstall` |
   | `ffmpeg failed` with `No such filter` | The FFmpeg build is too small: `winget install --id Gyan.FFmpeg -e`, and make sure it comes first on PATH |
   | `Output check failed` | Read the plan: trim past the end of the clip, or a broken source file. Fix the plan and render again |
   | `database is locked` | Another scan of the same folder is running (a second terminal). Wait for it, then retry |
   | Permission denied when copying | The target folder is read-only, or a file is open in another program. Tell the user |
   | A file listed in `issues` | That file is damaged or still downloading (phone or cloud folders). The other files are fine. Retry later |
   | `Copies need X GB but the drive has Y GB free` | Tell the user. Nothing was copied |

3. If it is a bug in the scripts, fix it with the smallest change in the skill folder. Then:
   - run `RUN test_library.py` (must print `all checks passed`) and `RUN doctor.py` (must print `"ready": true`);
   - retry the user's task;
   - add a dated line to `<skill>/CHANGES.md`: what failed, the error, and what you changed, so the skill's owner can merge the fix into the next version.
4. If you cannot fix it, say what failed, what you tried, and that nothing of theirs was changed.

## Sort into platform folders (the main job)

The user puts raw videos in one folder and makes empty folders inside it named after platforms: `instagram`, `facebook`, `youtube`, `tiktok`, `linkedin` (any case; `insta`, `ig`, `fb`, `yt`, `tt` also work). `sort` scans the folder, then copies each video into ONE folder:

- the platform folder, when the video fits only that platform;
- a combined folder `instagram + facebook` when it fits several (made only when needed, no duplicate copies);
- `all platforms` when it fits every platform and there are 3 or more.

Videos that fit no platform are not copied. They come back in `needs_crop`; tell the user they stay in the raw folder.

Default shapes: instagram 9:16 4:5 1:1 · facebook 9:16 4:5 1:1 16:9 · youtube 16:9 9:16 (Shorts) · tiktok 9:16 · linkedin 1:1 4:5 16:9.

```bash
RUN cli.py sort "D:/Shoots/Client A" --dry-run 2>/dev/null   # show the plan first
RUN cli.py sort "D:/Shoots/Client A" 2>/dev/null             # copy
```

Turn chat requests into options:

| User says | Option |
|---|---|
| "facebook only 16:9" | `--rule facebook=16:9` (replaces the defaults) |
| "instagram also takes 3:4" | `--also instagram=3:4` |
| "also sort for snapchat, vertical only" | `--rule snapchat=9:16` (a new platform; its folder is made on first copy) |
| "just instagram and youtube" | `--platforms instagram,youtube` |
| "only videos with Priya" / any other filter | the filters below, e.g. `--person Priya` |
| "sort the photos too" | `--type all` (photos and videos together; `--type photo` for photos only; default is videos only) |
| "include the duplicates" | `--keep-duplicates` |
| "include the dark / blurry ones" | `--keep-low-quality` |
| "save these rules for Client A" | `cli.py presets save "Client A" --rule instagram=9:16,4:5 --rule snapchat=9:16 [--type photo]` (also `presets` to list, `presets delete NAME`) |
| "sort with Client A's rules" | `--saved "Client A"` (its platforms and type; extra `--rule` or `--type` still win) |
| "keep sorting new files as they arrive" | `--watch 60` (checks every 60 s until stopped; run it in the background; each round prints one JSON answer) |

For more than ~20 files, run `--dry-run` first and show the plan (folder, count) before copying. Copies are never moved or overwritten. A re-run skips files already in their folder (same name and size), so it is safe to run again after adding videos. The platform folders and combined folders are never scanned as raw footage. Rules are not saved: pass them again on every run. A rule change between runs does not move earlier copies.

Sort skips two kinds of file by default and reports them: identical duplicates (`duplicates`: the copy dropped and the file it matches; of identical files the shortest name is kept) and videos that are black or out of focus (`low_quality`, with `dark` or `blurry`). Tell the user how many were skipped. `find` shows each video's `problem` and `find --best` lists the sharpest first. Photos are never flagged for quality.

After copying, reply with each folder as a clickable link (its `path`), its `copied` count, and the `needs_crop` list. `issues` lists files that failed. It stops before copying if the drive lacks space.

## Workflow

1. **Scan** the folder. It covers subfolders, videos and photos (including iPhone HEIC). A re-scan only analyzes new or changed files. Speed: video about 6 s per minute of footage; photos about 1 per second on a network or cloud drive and several per second on a local disk. **Run a big scan in the background and check on it**: a command that waits more than about 2 minutes can time out in some tools. Progress goes to stderr, so send it to a log file and read its last line (`Scanning 120 of 1751`). When the scan ends it prints a JSON summary, after a last "Grouping faces into people" step.
   ```bash
   RUN cli.py scan "D:/Shoots/Client A" > "D:/Shoots/scan.json" 2> "D:/Shoots/scan.log"
   ```
   Do not start a second scan of the same folder while one is running. If a scan is stopped, run it again: finished files are skipped.
   Report the counts, and any `issues` (files that could not be read).

2. **Find or name people.** Pick the way that fits:
   - **The user has a photo of the person (best: it costs no tokens):** `match` compares that face with every face in the library and files the matches under the name you give. Use a clear, real, front-facing photo (a screenshot of a stylised or AI-made picture matches real photos badly). Add more photos of the same person with `--also` for better results.
     ```bash
     RUN cli.py match "D:/Shoots/Client A" "C:/ref/priya.jpg" "Priya" --also "C:/ref/priya2.jpg" 2>/dev/null
     ```
     It prints `files` (how many files the person is in) and `weakest` (the lowest match score kept). Then use `find`/`export --person Priya`. Always look at the result before telling the user it is right: export to a folder, or look at a few matches. If the user says too many are wrong, run it again with `--threshold 0.6`. If too few, `--threshold 0.42`. The default is 0.50. A second `match` with the same name replaces the first.
   - **No photo:** list the groups, export their portraits, look at them and ask the user who each one is.
     ```bash
     RUN cli.py people "D:/Shoots/Client A" --portraits "<raw>/edited/_portraits" 2>/dev/null
     ```
     Read each `portrait` file with the Read tool so you and the user can see the face, then:
     ```bash
     RUN cli.py name  "D:/Shoots/Client A" 3 "Priya"
     RUN cli.py merge "D:/Shoots/Client A" 7 --into 3     # two groups are the same person
     ```
     `people` hides faces seen in only one file (crowd extras); add `--min-files 1` to show them. Merge only when the user confirms, or the portraits are clearly the same person. Merging cannot be undone.
   Group numbers can change after a later scan finds new files, unless the group was named, merged or matched: those are kept. Name people before relying on numbers.

3. **Find** the files that match the request. Show the user the count and a short list before exporting:
   ```bash
   RUN cli.py find "D:/Shoots/Client A" --person Priya --preset reels --min-res 1080 2>/dev/null
   ```

4. **Export** the matches. This only copies or links; the source files are never moved, changed or deleted, and existing files are never overwritten (name clashes get ` (2)`):
   ```bash
   RUN cli.py export "D:/Shoots/Client A" --to "D:/Shoots/Client A - picks" --person Priya --preset reels 2>/dev/null
   ```
   Folder layout: `--by ratio` gives `9x16/`, `4x5/`…; `--by person` gives `Person 03 - Priya/`; `--by person/ratio` gives both. The default is `person/ratio` when `--person` is given, else `ratio`. A file with several people goes into each person's folder.
   Copy is the default. `--link` makes hard links: instant and no extra disk space, but the source and the export must be on the same drive (it falls back to copying otherwise), and editing a linked file edits the original. Offer `--link` only for big footage when the user won't edit the exports in place.

## Filters

`find`, `export` and `sort` take any mix of these, combined with AND:

| Option | Meaning |
|---|---|
| `--person NAME_OR_ID` | Repeat for files containing all of them (`--person Priya --person Raj` = both in frame) |
| `--preset reels` | 9:16 (Reels, Shorts, TikTok, Stories) |
| `--preset feed` | 1:1 or 4:5 (Instagram feed) |
| `--preset youtube` | 16:9 |
| `--preset facebook` | 1:1, 4:5, 16:9 or 9:16 |
| `--ratio 4:5` | One exact shape: `9:16 2:3 3:4 4:5 1:1 3:2 4:3 16:9 1.91:1 21:9` |
| `--orientation portrait\|landscape\|square` | Any shape in that direction. Use it for "vertical" when near-9:16 files should count too |
| `--type video\|photo` | |
| `--min-res 1080` | Shortest side in pixels (720 = HD, 1080 = Full HD, 2160 = 4K) |
| `--min-len 15 --max-len 60` | Video length in seconds |
| `--audio yes\|no` | Videos with or without a sound track (photos match neither) |
| `--people none\|solo\|group` | 0, exactly 1, or 2+ faces found |
| `--feeling Happy\|Excited\|Surprised\|Sad\|Angry\|Calm` | Files marked with that feeling (run `feelings` first, see below) |
| `--since 2024-05-01 --until 2024-05-31` | Capture date from EXIF or video metadata, else the file date |
| `--name text` | Path contains text (subfolder or file name) |
| `--limit N` | `find` only. Default 200. `total` always gives the full count |

## How shapes are judged

- A file snaps to a standard shape when it is within 3% of it (1920x1088 counts as 16:9). Otherwise it keeps its exact ratio, e.g. `135:256` for 2160x4096. Those files need a crop before posting. Mention it when the user asks for a platform and such files exist: `--orientation portrait` finds them.
- Rotation from phones (video rotation metadata, photo EXIF orientation) and non-square pixels are applied. `pixels` in the output is the display size.
- Presets check shape only. Platform limits on length, file size and codec are not checked. Say so if the user is about to upload.

## Face groups: what to tell the user

- Every clear face is stored once, then all of them are grouped together at the end of the scan: a face joins the group whose average face is closest. Matching a reference photo (`match`) compares against each stored face, which is more exact than using the groups.
- Videos are checked at the first frame and then about every 2 seconds. Photos are checked at up to 2400 px on the long side. Backs of heads and faces smaller than about 24 px are not used. Side views only join a person who is also seen from the front. So someone seen only in profile, only for a moment, or tiny in a crowd shot may be missing. Say so when the user asks for "all" photos of someone.
- If one person shows up as two groups, merge them. If a group mixes two people, tell the user. There is no split command yet, so leave that group out of filters.
- Faces are personal data. Keep libraries per client. Do not copy portraits outside the project unless the user asks.

## Tags, moments and shot plans

For "plan a 30-second reel from these clips", "mark the best part of this video", "tag the calm clips", "make the reel from this plan". Nothing here edits or moves a source video. It keeps the user's own marks in the folder's library, writes a plan (which part of which clip, in what order, and why), and `shots-render` can join the plan's shots into one new video. The plan is the same file the Android app writes (`framedori.shotplan`, version 1).

```bash
RUN cli.py tag "<folder>" "<file>" --add Calm --add "Street food"          # group is picked from the name; --group to force one
RUN cli.py tag "<folder>" "<file>" --add Beach --start 4 --end 9.5         # a tag for part of the clip (seconds)
RUN cli.py tag "<folder>" "<file>" --remove Calm
RUN cli.py moment "<folder>" "<file>" --start 8 --end 11 --label "waves"   # a marked moment; no flags = list, --delete ID
RUN cli.py shots "<folder>" --dest 9:16,16:9 --seconds 30 --mood Calm      # prints the plan; also takes the filters from Filters below
RUN cli.py shots "<folder>" --dest 9:16 --json "<out>/plan.json" --csv "<out>/plan.csv"   # --overwrite to replace
RUN cli.py shots-check "<folder>" "<out>/plan.json"                         # does a plan still fit the files here?
RUN cli.py shots-render "<folder>" "<out>/plan.json" --out "<out>/reel.mp4" --dest 9:16 [--fit crop|blur] [--overwrite]
RUN cli.py trips "<folder>" add "Manali" --start 2026-06-01 --end 2026-06-07   # also: trips "<folder>" (list), trips "<folder>" delete Manali
RUN cli.py shots "<folder>" --trip Manali --dest 9:16 --seconds 30            # --trip works on every filter command
RUN cli.py smiles "<folder>" "<video>" [--sensitivity strict|balanced|loose] [--apply]
```

- Groups: `theme`, `mood`, `expression`, `custom`. Within one group a clip matches any listed name; across groups it must match all. Only confirmed tags count: the user's own, and the automatic feelings that `feelings` saves (below).
- **Tags are the user's.** Do not invent a mood, theme or facial expression for a clip. If the user asks you to suggest tags from what you can see, say they are your suggestions and add them only after the user agrees.
- A plan is bookkeeping, not an editor's taste: rows are ranked by marked moments, tags, shape fit (`fits 9:16 natively`), audio and resolution, and every row says why. It never claims a shot is "best". If the footage is too short it says `Short by N s`: tell the user, do not pad it.
- Every clip must be scanned first (`scan`), and `file` must be a path `find` shows. Plans use videos only.
- The JSON and CSV use paths relative to the folder (never `C:\...`), and no face data. They are safe to share. Open the CSV in Excel: it has a byte-order mark so Hindi names show correctly.
- `shots-check` before cutting from a plan that came from somewhere else (the phone, a colleague). It reports `missing`, `ambiguous`, `out_of_range` and `invalid` shots and never changes anything. Do not rename or move files to make it pass: tell the user which files are missing.
- **`shots-render`** cuts each shot from its source, frames it to the destination shape, joins the pieces and levels the sound once (-14 LUFS; a silent source gets silence). `--fit crop` (default) fills the frame aimed at the main face; `--fit blur` keeps the whole picture on a blurred copy: use it when a crop would cut people or text. `--dest` is needed when the plan holds several destinations. It checks the plan against the library first (missing, ambiguous or out-of-range shots stop it: tell the user which, do not rename files), refuses to overwrite `--out` without `--overwrite`, never writes over a source, writes `name.part.mp4` and renames it only when size, length and sound check out, and also writes a four-frame `name_preview.jpg`. Put the output in the job's own folder (see "Where to put plans"), not in the raw footage folder. 10-bit and HDR sources are converted to 8-bit without tone mapping, so tell the user colours may look flat.
- **`trips`** saves a named run of days (`--start` and/or `--end`, `YYYY-MM-DD`, end inclusive). `--trip NAME` on `find`, `shots` and the other filter commands applies those days as the capture-date filter; `--since`/`--until` given with it win.
- **`smiles`** is a prototype: it compares mouth width to eye distance on faces the library already found, against the same clip's own median. The thresholds are placeholders and are not validated on real footage. Without `--apply` it only shows the result; with `--apply` it saves *suggested* "Smiling" tags that no filter or plan reads until the user confirms by tagging the range. Say it is a suggestion, never a fact about the person.
- **Subtitle files:** `edit.py subs words.json --out clip.srt [--format srt|vtt] [--trim START END] [--words-per-line N] [--overwrite]` turns a transcript made by `edit.py transcribe` into SRT or WebVTT. The Android app can import that file into a video's Transcript (search, play a line, save a line as a moment).
- Not available: automatic choice of themes or scenes from the picture, expression detection beyond the smile prototype and the face feelings below, and any link to Drive, Notion, Buffer, Descript, vidIQ or a video-editing service. If the user wants the plan elsewhere, hand over the JSON or CSV file (the phone also writes a board CSV that Notion, Sheets or Airtable can import, and a plain posting checklist).
- **Where to put plans.** Write them to a folder of their own, for example `<project>/plans/<title>-<date>.json`, never inside the raw footage folder and never into a shared Google Drive folder the user did not make for it (the raw folder is the source of truth and a shared folder is not ours to write to). To share, the user copies the file. A plan from the phone is imported the same way: put it in that folder and run `shots-check` against the footage folder.
- **Interface version.** The plan file says `"schema": "framedori.shotplan", "version": 1`. `shots-check` refuses a newer version instead of guessing. If a later version adds a field, older readers must ignore fields they do not know and never drop the ones they do.

## Feelings, music videos and captions

For "sort these 1000 clips by feeling", "find the happy ones for Reels", "make a video from these clips and this song, with captions". Everything runs on this computer: no upload and no connector. The one model added for this is FER+ (`models/emotion-ferplus-8.onnx`, 35 MB, Apache-2.0). Nothing here changes or moves a source file.

```bash
RUN cli.py feelings "<folder>" [--no-energy]                                  # after scan: marks every file, prints counts
RUN cli.py find "<folder>" --feeling Happy --preset reels                     # feeling, person and shape combine like any filter
RUN cli.py export "<folder>" --to "<out>" --feeling Sad --by person/feeling/ratio
RUN cli.py reel "<folder>" --music "<song or folder of songs>" [--video FILE ...] [filters] [--dest 9:16] [--seconds 30] [--track NAME]
        [--style bold|clean|pop|karaoke|label|soft|type] [--captions none|speech] [--language auto|en|hi] [--keep-sound]
        [--title TEXT] [--fit crop|blur] [--out FILE.mp4] [--plan-only plan.json] [--overwrite]
RUN cli.py reel-brief "<folder>" --music "<song or folder>" --out "<dir>" [same selection options] [--listen]
RUN cli.py reel-render "<folder>" "<edit.json>" --music "<song or folder>" --out FILE.mp4 [--no-snap] [--overwrite]
```

- **Feelings are estimates, not facts.** Happy, Surprised, Sad and Angry come from the stored faces: a file gets a feeling when it is at least 35% of what its faces show on average (up to 24 faces per file). A neutral face, a turned-away face or a tiny face gets nothing. Excited and Calm are relative: the louder and busier videos of the folder get Excited, the quietest and stillest get Calm, and that needs at least 8 videos. They are saved as automatic tags (`mood` group) and never replace a tag the user made. Run `feelings` again after a re-scan. If the model file is missing, only Excited and Calm are worked out and the answer says so.
- **`reel`** cuts the chosen videos (`--video` repeated, or whatever the filters match; photos are not used) to the beat of the song. The beat comes from the sound alone and assumes a steady tempo: a song that speeds up or slows down drifts, and the answer carries a note when no clear beat was found. Every shot is a whole number of beats long (about 3.5 s), shots follow the order the clips were filmed, and the best-scoring clips are kept when there are too many. Frames are aimed at the main face. With a folder of songs the best fit for the length is used unless `--track` names one. The video is a new file in `<folder>/edited/` unless `--out` is given; an existing file is never replaced without `--overwrite`.
- **Captions.** Seven looks: `clean`, `bold`, `pop` (one word at a time), `karaoke`, `label`, `soft`, `type` (typewriter). `--captions speech` writes what people say in the clips (faster-whisper "base", English or Hindi, on this computer) and keeps their voices under the song; the first run of a clip takes a while and is then remembered. `--title` shows a heading for the first 3 seconds in the same look. Hindi uses Nirmala UI. There are no lyrics captions: words come from speech or from text Claude writes.
- **Claude edits it (the user's own Claude plan, no API key).** `reel-brief` writes three files to `--out`: `brief.md` (what the song is, its beat, the caption looks, the exact format to send back), `clips.json` (each clip: length, shape, sound, the user's tags, marked moments, and with `--listen` the first 30 seconds of speech) and `draft.json` (the app's own edit to start from). Read `brief.md` and `clips.json`, write `edit.json` as the brief says (which part of which clip, in what order, captions with their own text and look, a title), then run `reel-render`. It moves every cut onto the beat unless `--no-snap`, then renders. When the user asks you to edit the video yourself, do all three steps and check the preview image it writes.
- Not available: choosing shots by what the picture shows, captions from song lyrics, the larger speech model (Whisper small was not downloaded), and anything that leaves this computer. Only synthetic click tracks, synthetic speech and stock footage were tried: tell the user to check the first real result before posting it.

## Google Drive and other cloud folders

The skill reads folders on this computer. It cannot open a web link. For a Google Drive folder the user shares:
1. Install Drive for Desktop (https://www.google.com/drive/download/), sign in, and in its preferences choose **Stream files** (not Mirror), so the files are not all stored on the PC.
2. If the folder was shared with the user, open the link in a browser, click the folder name, choose Organize, then Add shortcut, My Drive.
3. The folder then appears under `G:/My Drive`. A shortcut shows up there as a `.lnk` file that cannot be opened as a folder. Its real path is under `G:/.shortcut-targets-by-id/<id>/<folder name>`: read the `.lnk` target (PowerShell `(New-Object -ComObject WScript.Shell).CreateShortcut("G:\My Drive\<name>.lnk").TargetPath`) or list `G:/.shortcut-targets-by-id`.
4. Use that path as the folder. Check the free disk space first: Drive caches what it streams, and big photos (about 20 MB each) add up. Write exports to a drive with free space, never into the shared Drive folder.
5. The first scan downloads every photo, so it is slow; later searches are instant.

## Edit for posting (captions, text, music, post caption)

Runs on this PC with FFmpeg and faster-whisper. Source videos are only read. Put finished posts in an `edited` folder inside the raw folder (`<raw>/edited/<platform>/`); scans and sorts skip that folder. Keep one job folder per video for its words, plan and captions, e.g. `<raw>/edited/_jobs/<video name>/`.

1. **Transcribe** (skip for videos with no speech; it reports `has_audio`):
   ```bash
   RUN edit.py transcribe "<video>" --job "<job>" 2>/dev/null
   ```
   It returns the full `text`, `language`, `seconds` and `shape`, and writes `<job>/words.json`. About 7 s for 15 s of speech on an NVIDIA GPU, a few times slower on CPU. The default model is `base`. For Hindi, Hinglish or noisy audio use `--model small` or `--model medium` (a one-time download of about 0.5 or 1.5 GB). Ask before the first download. Fix misheard words (names, brands) by editing the `word` values in words.json. Never change the times.

2. **Write the script.** From the transcript (or, for silent clips, from what is in the shot), write:
   - a hook for the first 2-3 s, at most 6 words, as a `texts` entry at `top`;
   - optional on-screen points for silent clips (`center`), each shown long enough to read (about 0.4 s per word, 1.5 s minimum);
   - the post caption and hashtags in `<job>/post.txt`. Match the platform: a short hook line for Instagram and TikTok, a title plus description for YouTube.
   Use the client's words and facts only. Never invent claims, prices or results.

3. **Write `<job>/plan.json`.** Every key is checked; unknown keys are an error.
   ```json
   {"source": "D:/Shoots/A/instagram/IMG_1.mov", "shape": "9:16", "fit": "crop",
    "trim": [2.5, 31], "captions": "bold", "words_per_line": 3,
    "texts": [{"text": "3 mistakes killing your sales", "start": 0, "end": 2.5, "at": "top"}],
    "music": {"file": "D:/Music/track.mp3", "volume": 0.18}, "original_audio": true}
   ```
   | Key | Use |
   |---|---|
   | `shape` | Output shape. Pick from the platform folder: instagram/tiktok reels 9:16, feed 4:5, youtube 16:9 (Shorts 9:16). Default: the source's shape |
   | `fit` | `crop` fills the frame and aims at the main face (falls back to centre). `blur` shows the whole frame on a blurred copy: use it when a crop would cut people or text, e.g. 16:9 group shots into 9:16 |
   | `trim` | Seconds to keep. `texts` times count from the start of the kept part |
   | `captions` | `bold`: big uppercase words, each turns yellow as spoken (Reels/Shorts style). `clean`: plain white on a dark box (YouTube, LinkedIn). `none` |
   | `music` | A track file the user owns or licensed. Ducked under speech, faded in and out, looped if short. `volume` default 0.18 with speech, 0.8 without |
   | `original_audio` | `false` mutes the clip's own sound (wind, crowd noise) |

4. **Render**:
   ```bash
   RUN edit.py render "<job>/plan.json" --out "<raw>/edited/instagram/IMG_1.mp4" 2>/dev/null
   ```
   It outputs H.264/AAC MP4 at 1080 on the short side, with loudness normalized to about -14 LUFS. It checks that the output's size and length match the plan. It writes `<name>_preview.jpg`, 4 frames side by side. **Read the preview** before telling the user it is done: check that faces are in frame, the captions are readable and the hook is not covering a face. If not, change the plan and render again. Rendering is about 2x faster than real time on CPU.

**Music:** never download music or use a track the user did not provide. Ask for a folder of their licensed tracks, or render without music. Pick a track by mood from its file name and tell the user which one you used.

**Batches:** for many videos, do steps 1-4 for one, show the preview to the user, and continue with the rest after they agree to the style.

Limits: one fixed crop per clip; it does not follow a person moving across the frame. Speech is not edited: there are no jump cuts and no filler removal. There is no voiceover.
