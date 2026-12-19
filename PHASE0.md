# Phase 0: Test the Installed Skills

Date: 2026-12-04
Status: **done.** Every skill with code was set up in one folder. The 3 main ones were tested on real clips. All 3 render on Windows after the fixes below.

## What was set up

All video skills now live in one folder: `skills/`. They are copies; the originals in `~/.claude/skills/` are untouched.

```
video automation/
  .venv/          # one shared Python 3.12 venv for every skill
  bin/            # python / python3 shims -> .venv
  env.sh          # source this first: PATH, TMPDIR, PYTHONUTF8
  skills/         # 35 copied video skills
  raw/            # test footage (Pexels, free license)
  work/           # outputs and temp files
```

Before running any skill script from Git Bash:

```bash
source "/o/Projects/video automation/env.sh"
```

### Skills copied (35)

- With code: `video-edit`, `video-edit-longform`, `motion-design-edit`, `video-motion-craft`, `effects`, `ai-video`, `make-video`.
- Docs only (`SKILL.md`, no scripts): `claude-video` and its 15 `claude-video-*` children, `acestep`, `elevenlabs`, `ffmpeg`, `ffmpeg-video-editor`, `moviepy`, `reel-script`, `remotion`, `remotion-captions`, `remotion-render`, `video-editing`, `video-editor`, `video_toolkit`.

### Installs

| What | Result |
|---|---|
| Shared venv `.venv` | whisperx 3.8.6, faster-whisper 1.2.1, mediapipe 1.3.0, opencv 5.1, scenedetect 0.7.3, rembg, moviepy, anthropic, openai, assemblyai, replicate, fal-client |
| Remotion `npm install` | done in `video-edit`, `video-edit-longform`, `motion-design-edit` (134 packages each) |
| torch | `2.8.0+cu126`, CUDA works on the RTX 2050. (whisperx first pulled a CPU-only build; it was replaced with `--force-reinstall --no-deps`.) |
| Headless Chrome for Remotion | Unpacked to `tools/chrome-headless-shell-win64/` |

Models downloaded on first use: faster-whisper `base` and the wav2vec2 alignment model (360 MB, `~/.cache/torch/hub`).

### Windows fixes applied

| Problem | Fix |
|---|---|
| Scripts call `python3` (Mac name). On Windows it is the Store stub. | `bin/python3` shim, first on PATH via `env.sh`. |
| `render.sh` / `setup.sh` call `$SKILL_DIR/.venv/bin/python`. | Shim at `skills/<skill>/.venv/bin/python` in `video-edit`, `video-edit-longform`, `motion-design-edit`, `effects`. |
| `av 19` breaks faster-whisper 1.2.1: `TypeError: open() got an unexpected keyword argument 'metadata_errors'` | Pinned `av==15.1.0`. Last version with Windows wheels that keeps that argument. |
| `jumpcut.sh` writes Git Bash paths (`/o/...`) into the ffmpeg concat list. Windows ffmpeg cannot read them. | Patched both lines to write `cygpath -m` paths. |
| Bare `/tmp` can resolve differently for Git Bash and native `ffmpeg.exe`. | `env.sh` sets `TMPDIR=work/tmp`. |
| `effects` had a copied `.venv` with hard-coded paths. | Removed from the copy. Shared venv used instead. |
| `render.sh` / `extract_stills.sh` hash the Git Bash path (`/o/...`). Windows Python resolves it to `O:\o\...`. The hash differs from `transcribe.py`'s, so render never finds `words.json`. | `VIDEO_PATH` uses `pwd -W` (Windows path). All 3 Remotion skills. |
| The workdir path then has backslashes. It is pasted into inline Python strings, where `C:\Users` becomes a broken `\U` escape: `SyntaxError: (unicode error) 'unicodeescape'`. | Workdir printed with `.as_posix()`. All 3 Remotion skills plus `series_pipeline.sh`. |
| Remotion downloads Chrome headless shell but never unpacks it here. `remotion render` then exits 0 with no file, and `render.sh` prints "Done" anyway. | Chrome unpacked to `tools/`. New `remotion/remotion.config.ts` in all 3 skills reads `REMOTION_BROWSER_EXECUTABLE`, which `env.sh` sets. |

## Test footage

7 free Pexels clips in `raw/`:

| File | Size | Length | Audio | People |
|---|---|---|---|---|
| pexels_5923584 | 1080x1920 portrait | 27.8 s | yes | woman |
| pexels_6617459 | 3840x2160 landscape | 10.3 s | no | man A |
| pexels_6617461 | 2560x1440 landscape | 20.5 s | no | man A (same person) |
| pexels_7857998 | 2160x3840 portrait | 10.0 s | no | elderly woman |
| pexels_8048249 | 1920x1080 landscape | 13.6 s | no | woman B |
| pexels_8048443 | 1080x1920 portrait | 14.2 s | no | woman C |
| pexels_8360267 | 2160x4096 portrait | 32.6 s | no | man |

Stock clips are mostly silent. To test captions, `talk_8048443.mp4` and `talk_8048249.mp4` add a 14.6 s Windows TTS voiceover ("3 mistakes killing your sales...").

## Results

| Skill | Test | Result |
|---|---|---|
| `effects` `fx.py` | `backdrop-word` "SALES" on vertical talk clip | **Pass.** `work/phase0/effects_backdrop.mp4`. 93 s render for 14.6 s, CPU. |
| `effects` `words.py` | Word timestamps | **Pass** after the `av` pin. 35 words, accurate. Bug: it writes `.words.json` next to the source, so it writes into `raw/`. |
| `video-motion-craft` `jumpcut.sh` | Silence cut | **Partial.** Audio correct: 14.6 s to 11.4 s. Video stream duration wrong (19.9 s). Likely because the test clip's video (14.44 s) is shorter than its audio (14.57 s), leaving a frameless last segment. Retest on real footage. |
| `video-edit` `transcribe.py` | WhisperX words + alignment | **Pass.** 4m21s on first run, mostly the one-time 360 MB model download. |
| `video-edit` `render.sh` | Hand-written plan: `title_card` hook + `progress_steps` list, 9:16 preview | **Pass** after the 3 path fixes. `work/phase0/video_edit_preview.mp4`. About 1 min at 720p once cached. Speech alignment, overlap fixes, lint and zoom plan all ran. |
| `video-edit` lint | Bad field name in plan | **Works as designed.** It caught `steps` vs `progress` before rendering. |
| `video-edit-longform`, `motion-design-edit` | Not run | Same scripts and same fixes applied. Untested. |
| `ai-video` | Not run | Needs Replicate / fal.ai keys (paid AI generation). Not part of the core flow. |
| `claude-video-shorts` | n/a | **Cannot run.** Docs only; its scripts do not exist. |

Check frames: `work/phase0/ve_frames.png` (video-edit), `work/phase0/fx_frames.png` (effects).

## Findings so far

1. **Most skills were built on macOS and assume it.** Every code skill needed shims or patches. Any combined skill must run on Windows first.
2. **There is no shared contract between skills.** `effects` uses `<video>_effects.json`, `video-edit` uses `broll_plan.json`, transcripts go to `words.json` in different places. The combined skill needs one job folder and one plan format (see `RESEARCH.md` section 7).
3. **Some skills write next to the source.** That breaks the "never modify `raw/`" rule. The combined skill must copy into a job folder first.
4. **CPU rendering is slow but workable.** About 6x real time for face-tracked effects. Remotion preview is about 4x real time at 720p.
5. **`video-edit` is built for one specific channel.** It auto-replaces "cloud" with "Claude" in every transcript. Its brand preset is "Visual OS". Its rules assume a Claude-tools creator. For client work, the combined skill needs a per-client brand kit and must turn off that word replacement.
6. **`video-edit` full-screen cards hide the speaker.** Good for a hook, too much for a whole reel. The combined skill should prefer partial overlays (`callout`, `keyword_chips`) for talking heads.
7. **No music yet.** `video-edit/music/` is empty, so the final score step has nothing to mix. Add licensed tracks before final renders.
8. **Silent failures.** Remotion exited 0 with no output, and `render.sh` still printed "Done". The combined skill must check that the output file exists and has the right duration.
9. **Not covered by any skill:** ingest, sort by person, platform-fit sorting, approval. These are still to build.

## Ready for the combined skill

Pieces to reuse:

| Need | Use |
|---|---|
| Transcript + word times | `video-edit/scripts/transcribe.py` (WhisperX, aligned) or `effects/scripts/words.py` (faster-whisper, lighter) |
| Silence cut | `video-motion-craft/scripts/jumpcut.sh` (retest on real footage) |
| Overlays, captions, zoom, score | `video-edit/scripts/render.sh` + its Remotion templates |
| Face-tracked effects | `effects/scripts/fx.py` |
| Platform export | `claude-video-export` presets (docs only: turn them into FFmpeg commands) |
| Hook and script | `reel-script` (docs only: prompt guidance) |

To build: job folder + ingest, face clustering, platform sort, one plan format that calls the pieces above, output checks, brand kit per client, approval loop.
