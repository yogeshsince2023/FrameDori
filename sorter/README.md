# Video AutoFilter

Sorts a folder of raw videos and photos by person and by shape, for social posting. Everything runs on this PC.

Two ways to use it, sharing one library per source folder:

- **Desktop app:** double-click **Video AutoFilter.cmd** in the project folder.
- **Claude:** ask in plain words ("all vertical clips of Priya over 1080p, copy them to picks"). The `media-autofilter` skill in `.claude/skills/` drives `sorter/cli.py`.

## Desktop app

Choose a folder to scan it and its subfolders. **Scan folder** picks up new, changed and removed files. Files that fail to decode are listed under **View issues**.

Filter by person, compatibility preset, display ratio and type (photos / videos). Double-click a file to open it. Ctrl-click or Shift-click to select several, then **Copy selected**. Copies go into ratio folders (for example `9x16`). With a person selected, they go into that person's folder first. Existing filenames get numbered suffixes; nothing is overwritten.

**Rename** labels a group. **Merge** combines duplicate groups and keeps their face examples for future matches.

**Find feelings** marks every file Happy, Surprised, Sad or Angry (from the faces) and Excited or Calm (from sound and motion); the **Feeling** box then filters the list. **Make a video…** cuts the selected videos (or every video the filters match) to the beat of a song you choose, in the caption look you pick, with a preview of each look. It can also write a brief for Claude and render the edit Claude sends back.

## Command line

```bash
.venv/Scripts/python sorter/cli.py scan   <folder>
.venv/Scripts/python sorter/cli.py people <folder> [--portraits DIR]
.venv/Scripts/python sorter/cli.py name   <folder> <person> "<name>"
.venv/Scripts/python sorter/cli.py merge  <folder> <person> --into <person>
.venv/Scripts/python sorter/cli.py find   <folder> [filters]
.venv/Scripts/python sorter/cli.py export <folder> --to <dir> [filters] [--by ratio|person|person/ratio] [--link]
.venv/Scripts/python sorter/cli.py sort   <folder> [filters] [--rule P=SHAPES] [--also P=SHAPES] [--platforms a,b] [--dry-run]
```

Filters: `--person` (repeat for AND), `--preset reels|feed|youtube|facebook`, `--ratio`, `--orientation`, `--type`, `--min-res`, `--min-len`, `--max-len`, `--audio`, `--people none|solo|group`, `--since`, `--until`, `--name`. Output is JSON. Full table in `.claude/skills/media-autofilter/SKILL.md`.

`sort` copies videos into the platform folders made inside the source folder (`instagram`, `facebook`, `youtube`, `tiktok`, `linkedin`). A video that fits several platforms goes once into a combined folder (`instagram + facebook`, or `all platforms`). Videos that fit none stay put and are listed. Platform and combined folders are never scanned as originals.

## Feelings and music videos

```bash
.venv/Scripts/python sorter/cli.py feelings    <folder> [--no-energy]
.venv/Scripts/python sorter/cli.py reel        <folder> --music <song|folder> [--video FILE] [--dest 9:16] [--seconds 30] [--style bold] [--captions none|speech] [--title TEXT]
.venv/Scripts/python sorter/cli.py reel-brief  <folder> --music <song|folder> --out <dir> [--listen]
.venv/Scripts/python sorter/cli.py reel-render <folder> <edit.json> --music <song|folder> --out <file.mp4>
```

`feelings` needs `sorter/models/emotion-ferplus-8.onnx` (FER+, Apache-2.0, license in `sorter/models/FERPlus-LICENSE`, SHA-256 `a2a2ba6a335a3b29c21acb6272f962bd3d47f84952aaffa03b60986e04efa61c`). `--feeling` then works in `find`, `export` and `sort`. `reel` finds the beat of the song, cuts the clips on it and burns in captions (looks: clean, bold, pop, karaoke, label, soft, type). The beat finder, caption looks and render are in `sorter/reel.py`, `sorter/edit.py` and `sorter/compose.py`. Tried on click tracks, synthetic speech and stock clips only.

## Editing (`edit.py`)

```bash
.venv/Scripts/python sorter/edit.py transcribe <video> --job <dir> [--model base|small|medium] [--language en]
.venv/Scripts/python sorter/edit.py render <dir>/plan.json --out <file.mp4>
```

`transcribe` writes word timings. `render` follows a `plan.json` (shape, crop or blur fill, trim, captions, hook text, music) and checks the output. It also writes a 4-frame preview image. The plan format is at the top of `edit.py`. Finished posts go in an `edited` folder, which scans skip.

## How it decides

- **Shape:** display aspect ratio, using pixel aspect ratio, video rotation metadata and photo EXIF orientation. A file within 3% of a standard shape snaps to it (1920x1088 is 16:9). Others keep their exact ratio (2160x4096 is `135:256`) and need a crop before posting. Presets check shape only, not platform length, size or codec limits.
- **People:** faces are checked at the first frame of a video and then about every 2 seconds, and once per photo. Low-confidence faces and side or back views are skipped, because they split one person into many groups. A person seen only in profile, briefly, or small in a crowd shot may be missed. Each group keeps up to 20 example faces (new angles and expressions) so later files match better.
- **Dates:** EXIF `DateTimeOriginal` for photos, container `creation_time` for videos, else the file's modified time.

Libraries made by the first version upgrade on the next scan: every file is re-analyzed, named groups are kept, and unnamed groups are rebuilt.

## Setup

Uses the project's `.venv` (Python 3.12) with OpenCV, NumPy, Pillow and pillow-heif, plus FFmpeg/FFprobe on PATH. FFmpeg must support the scale filter's `reset_sar` option. Models run on CPU and need no account or download. SQLite libraries live under `%LOCALAPPDATA%\Video AutoFilter`.

Face detection reuses YuNet from `skills/effects/models` (MIT). Face matching uses OpenCV Zoo's [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) (Apache-2.0, license in `sorter/models/SFace-LICENSE`, weights SHA-256 `0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79`). Both allow commercial use.

Self-checks: `.venv/Scripts/python sorter/test_library.py`
