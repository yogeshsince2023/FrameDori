"""Make one video from chosen clips and a soundtrack: the cuts land on the beat, captions follow the speech. All on this PC.

python sorter/cli.py reel        <folder> --music FILE|FOLDER [filters] [--video FILE ...] [--seconds 30] [--dest 9:16]
                                           [--style bold] [--captions none|speech] [--language auto|en|hi] [--keep-sound]
                                           [--title TEXT] [--out FILE.mp4 | --plan-only FILE.json]
python sorter/cli.py reel-brief  <folder> --music FILE|FOLDER --out DIR [filters]   (a brief for Claude: it sends back an edit)
python sorter/cli.py reel-render <folder> <edit.json> --music FILE|FOLDER --out FILE.mp4

A "reel plan" is an ordinary framedori.shotplan file (see shotplan.py) with one extra top-level "edit" block: the soundtrack
and where in it the video starts, whether the clips' own sound is kept, and the caption theme, language and text. Because it is
the same file the phone app and `shots` write, a plan can be made here, made by Claude from the brief, or typed by hand.
Source videos and the soundtrack are only read. Captions need a speech model (faster-whisper "base") the first time.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

import numpy as np

import compose
import edit
import library
import shotplan

AUDIO = (".mp3", ".wav", ".m4a", ".aac", ".flac", ".ogg", ".opus", ".wma")
SR, WIN, HOP = 11025, 1024, 256            # beat analysis: mono audio at 11 kHz, 23 ms steps
LATENCY = -0.02                            # click tracks of 75-140 BPM were found 20 ms early; this puts them back
ANALYSE_S = 120                            # the first two minutes decide the tempo
SHOT_TARGET_S = 3.5                        # a shot is about this long, rounded to whole beats
MIN_SHOT_S = 1.5
MAX_REEL_S = 90
EDGE_S = 0.1                               # stay this far from the end of a clip
WHISPER = os.environ.get("FRAMEDORI_WHISPER", "base")
LANGUAGES = {"auto": None, "en": "en", "hi": "hi"}
SOUNDS = ("music", "mix", "original")      # music only; music under the clips' own sound; clips' own sound only
SOURCES = ("none", "speech", "cues")
EDIT_KEYS = {"music", "sound", "captions", "title", "texts", "fit"}
CAPTION_KEYS = {"theme", "source", "language", "per_line", "cues"}

# ---------- the soundtrack

def tracks(path):
    """The audio files at `path`: the file itself, or every audio file in the folder (sorted, at most 500)."""
    p = Path(path)
    if p.is_file():
        found = [p] if p.suffix.lower() in AUDIO else []
    elif p.is_dir():
        found = sorted((x for x in p.rglob("*") if x.is_file() and x.suffix.lower() in AUDIO), key=lambda x: str(x).lower())[:500]
    else:
        found = []
    if not found:
        raise ValueError(f"No sound track at {path} (looking for {', '.join(AUDIO)}).")
    return found

def track_seconds(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", str(path)],
                         capture_output=True, text=True, creationflags=library.FLAGS).stdout.strip()
    try:
        return float(out)
    except ValueError:
        raise ValueError(f"Cannot read the length of {path}.")

def find_track(music, name):
    """The soundtrack a plan names: `music` is the file itself, or the folder it is in."""
    found = tracks(music)
    if Path(music).is_file():
        return found[0]
    hit = [t for t in found if t.name.lower() == name.lower()]
    if not hit:
        raise ValueError(f"The track {name!r} is not in {music}.")
    return hit[0]

def pick_track(files, seconds):
    """With a folder of tracks and no choice made: the shortest one that is long enough, else the longest."""
    lengths = [(track_seconds(f), f) for f in files]
    long_enough = sorted((s, str(f).lower(), f) for s, f in lengths if s >= seconds)
    return long_enough[0][2] if long_enough else max(lengths, key=lambda x: x[0])[1]

def _decode(path, seconds):
    raw = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-t", str(seconds), "-i", str(path), "-vn", "-ac", "1",
                          "-ar", str(SR), "-f", "f32le", "pipe:1"], capture_output=True, creationflags=library.FLAGS).stdout
    return np.frombuffer(raw[: len(raw) // 4 * 4], np.float32)

def onset_curve(x):
    """How much new sound starts in each 23 ms step (spectral flux), with the slow background taken away."""
    n = 1 + (len(x) - WIN) // HOP
    if n < 64:
        raise ValueError("The sound track is too short to find a beat in.")
    window = np.hanning(WIN).astype(np.float32)
    mags = []
    for a in range(0, n, 1500):   # in blocks: a two-minute track would need hundreds of MB in one go
        idx = np.arange(WIN)[None, :] + HOP * np.arange(a, min(a + 1500, n))[:, None]
        mags.append(np.log1p(10 * np.abs(np.fft.rfft(x[idx] * window, axis=1))))
    flux = np.maximum(np.diff(np.concatenate(mags), axis=0), 0).sum(axis=1)
    k = 17
    return np.maximum(flux - np.convolve(flux, np.ones(k) / k, mode="same"), 0)

def tempo_and_phase(env, fps):
    """(beats per minute, first beat in seconds, confidence 0-1) from an onset curve."""
    e = env - env.mean()
    n = len(e)
    spec = np.fft.rfft(e, 2 * n)
    ac = np.fft.irfft(spec * np.conj(spec))[:n]
    ac = ac / ac[0] if ac[0] > 0 else ac
    bpms = np.arange(60, 180.01, 0.25)
    lags = np.arange(n)
    score = sum(w * np.interp(60 * fps / bpms * k, lags, ac) for k, w in ((1, 1.0), (2, 0.5), (3, 0.33), (4, 0.25)))
    prior = np.exp(-0.5 * (np.log2(bpms / 120) / 0.8) ** 2)   # most music sits near 120; stops half and double tempo winning
    best = float(bpms[int(np.argmax(np.maximum(score, 0) * prior))])
    steps = np.arange(n)
    def comb(bpm):   # how much onset energy sits on a grid of this tempo, for every start offset (in curve steps)
        period = 60 * fps / bpm
        offsets = np.arange(0, period, 0.25)
        at = offsets[:, None] + period * np.arange(int((n - 2) // period))[None, :]
        return period, offsets, np.interp(at, steps, env).sum(axis=1)
    # the autocorrelation lags are whole curve steps (0.6 % of the tempo at 100 BPM): a drift of 0.2 s over 30 s unless refined
    fine = np.arange(best - 1.5, best + 1.5001, 0.05)
    results = [comb(b) for b in fine]
    top = int(np.argmax([r[2].max() for r in results]))
    best, (period, offsets, hits) = float(fine[top]), results[top]
    first = float(offsets[int(np.argmax(hits))])
    spread = (hits.max() - hits.mean()) / (hits.max() + 1e-9)
    # curve step i is the change between audio frames i and i+1, whose centres are (i+1)*HOP + WIN/2 samples in
    return best, ((first + 1) * HOP + WIN / 2) / SR - LATENCY, float(min(max(spread, 0), 1))

def beats(path):
    """{bpm, period, first_beat, seconds, confident}: the beat grid of a sound track (steady tempo assumed)."""
    seconds = track_seconds(path)
    x = _decode(path, ANALYSE_S)
    bpm, first, confidence = tempo_and_phase(onset_curve(x), SR / HOP)
    period = 60 / bpm
    return {"bpm": round(bpm, 2), "period": period, "first_beat": round(first % period, 3), "seconds": seconds,
            "confident": confidence > 0.3}

# ---------- choosing and cutting the shots

def shot_beats(period):
    """How many beats a shot lasts so that it is about SHOT_TARGET_S, in musical steps."""
    ok = [k for k in (2, 4, 6, 8, 12, 16) if k * period >= MIN_SHOT_S] or [16]
    return min(ok, key=lambda k: abs(k * period - SHOT_TARGET_S))

def window_starts(clip, length):
    """Where in a clip a shot of `length` seconds could begin, best first: marked moments, then the clip itself."""
    dur = clip.duration_ms / 1000 - EDGE_S
    length = min(length, dur)
    starts = []
    for m in clip.moments:
        a, b = m["start_ms"] / 1000, min(m["end_ms"] / 1000, dur)
        if b - a >= shotplan.MIN_MOMENT_MS / 1000:
            starts.append(a if b - a >= length else (a + b) / 2 - length / 2)
    first = max(0.0, min(dur * 0.15, dur - length))   # the first moments of a clip are often a shaky start
    more = sorted((first + j * length for j in range(-int(first // length), int((dur - first) // length) + 1)),
                  key=lambda s: abs(s - first))
    kept = []
    for s in starts + more:   # no two windows of one clip may overlap by much
        s = max(0.0, min(s, dur - length))
        if all(abs(s - t) >= length * 0.75 for t in kept):
            kept.append(s)
    return [round(s, 3) for s in kept] or [0.0]

def plan(clips, grid, dest, seconds=None):
    """A shot plan (as shotplan.build returns one) whose cuts all fall on the beats of `grid`.
    seconds None = as long as the track allows, up to MAX_REEL_S. Clips are shown in the order they were filmed."""
    if dest not in shotplan.DESTINATIONS:
        raise ValueError(f"Destination must be one of {', '.join(shotplan.DESTINATIONS)}.")
    label, dest_ratio = shotplan.DESTINATIONS[dest]
    T, notes = grid["period"], []
    room = max(grid["seconds"] - grid["first_beat"], T * 4)
    target = min(seconds or room, room, MAX_REEL_S)
    n_beats = max(int(target / T + 1e-6), 1)   # not target // T: 30 // 0.6 is 49.0 in floating point
    if seconds is None:
        n_beats = max(n_beats - n_beats % 4, min(n_beats, 4))   # end on a whole bar
    k = min(shot_beats(T), n_beats)
    n_shots = max(1, round(n_beats / k))
    usable = []
    for c in clips:
        if not c.duration_ms or c.duration_ms / 1000 < T + EDGE_S:
            notes.append(f"{c.name}: shorter than one beat, skipped")
        else:
            usable.append(c)
    if not usable:
        raise ValueError("None of the chosen videos can be used (no length known, or shorter than one beat).")
    chrono = lambda c: (shotplan._captured_key(c), c.id)
    score = {c.id: shotplan._score(c, dest, bool(c.moments), [])[0] for c in usable}
    if len(usable) > n_shots:   # more footage than shots: the best-marked clips stay
        notes.append(f"{len(usable)} videos were chosen; the best {n_shots} fit the length asked for")
        usable = sorted(sorted(usable, key=lambda c: (-score[c.id], chrono(c)))[:n_shots], key=chrono)
    else:
        usable.sort(key=chrono)
    per = [(c, window_starts(c, k * T)) for c in usable]
    seq, rnd = [], 0
    while len(seq) < n_shots and any(rnd < len(w) for _, w in per):
        seq += [(i, rnd, c, w[rnd]) for i, (c, w) in enumerate(per) if rnd < len(w)][: n_shots - len(seq)]
        rnd += 1
    seq.sort(key=lambda s: (s[0], s[3]))   # clips in the order filmed; a clip used twice plays its earlier part first
    base, extra = divmod(n_beats, len(seq))
    rows, cumulative, frames_done, beats_done = [], 0, 0, 0
    for no, (_, _, c, start) in enumerate(seq, 1):
        dur = c.duration_ms / 1000 - EDGE_S
        count = max(1, min(base + (1 if no <= extra else 0), int(dur // T)))
        start = max(0.0, min(start, dur - count * T))
        beats_done += count
        frames = round(beats_done * T * compose.FPS) - frames_done   # cut on the frame nearest the beat: no drift
        frames_done += frames
        length_ms = int(frames * 1000 / compose.FPS + 1e-6)
        in_ms = round(start * 1000)
        cumulative += length_ms
        r = c.ratio
        crop = ("ratio unknown: check framing" if r is None else "fits" if shotplan._fits(r, dest_ratio)
                else f"crop to {dest} keeps {int(shotplan._kept_share(r, dest_ratio) * 100)}% of the frame")
        named = lambda kind: "/".join(t["name"] for t in c.tags if t["kind"] == kind and t["state"] == "confirmed")
        marked = any(abs(m["start_ms"] - in_ms) < 1000 for m in c.moments)
        rows.append({"no": no, "role": "Hook" if no == 1 else "Ending" if no == len(seq) else "Progression",
                     "source_id": shotplan.source_key(c.id), "source_name": c.name, "source_path": c.path,
                     "in_ms": in_ms, "out_ms": in_ms + length_ms, "crop": crop,
                     "reason": f"{count} beats, " + ("marked moment" if marked else "default window"),
                     "themes": named("theme"), "moods": named("mood"),
                     "audio": "keep" if c.has_audio else "silent" if c.has_audio is False else "unknown",
                     "caption": "", "cumulative_ms": cumulative})
    asked = round(target * 1000)
    if asked - cumulative > 1500:
        notes.append(f"Short by {(asked - cumulative) // 1000} s: not enough footage for {asked // 1000} s")
    return {"destination": dest, "label": label, "target_ms": asked, "total_ms": cumulative,
            "shortfall_ms": max(asked - cumulative, 0), "notes": notes, "rows": rows}

def default_edit(track, grid, theme="bold", source="none", language=None, per_line=3, sound="music", title="", fit="crop"):
    return {"music": {"track": track.name, "start_s": grid["first_beat"], "bpm": grid["bpm"]}, "sound": sound,
            "captions": {"theme": theme, "source": source, "language": language, "per_line": per_line, "cues": []},
            "title": title, "fit": fit}

def prepare(db, folder, rows, music, dest="9:16", seconds=None, track=None, style="bold", captions="none", language=None,
            keep_sound=False, title="", fit="crop"):
    """(plan document, track file, beat grid) for these `video` rows and this soundtrack. Nothing is written or rendered.
    captions "speech" needs the people's voices, so it keeps the clips' own sound under the music."""
    if style not in edit.THEME_NAMES or captions not in ("none", "speech"):
        raise ValueError(f"Caption style is one of {', '.join(edit.THEME_NAMES)}; captions is none or speech.")
    files = tracks(music)
    if track:
        hit = [t for t in files if t.name.lower() == track.lower()]
        if not hit:
            raise ValueError(f"The track {track!r} is not in {music}.")
        chosen = hit[0]
    else:
        chosen = files[0] if len(files) == 1 else pick_track(files, seconds or 30)
    clips = shotplan.load_clips(db, folder, rows)
    if not clips:
        raise ValueError("No videos to use: pick some videos (photos are not used in a video).")
    grid = beats(chosen)
    shots = plan(clips, grid, dest, seconds)
    if not grid["confident"]:
        shots["notes"].append(f"{chosen.name}: no clear beat found, so the cuts follow an estimated {grid['bpm']:g} BPM and may feel off")
    sound = "mix" if keep_sound or captions == "speech" else "music"
    e = default_edit(chosen, grid, style, captions, language, 3, sound, title, fit)
    doc = shotplan.to_document([shots], folder.name)
    doc["edit"] = e
    return doc, chosen, grid

def snap(doc, folder, db):
    """Put every cut of a plan on the beat of its soundtrack (a plan Claude wrote, say): each shot becomes a whole number of
    beats long, starting where the last one ended. Returns the number of shots changed. No bpm in the plan = nothing to do."""
    bpm = ((doc.get("edit") or {}).get("music") or {}).get("bpm")
    if not isinstance(bpm, (int, float)) or not 30 <= bpm <= 300:
        return 0
    T, changed = 60 / bpm, 0
    by_path, by_name = shotplan.video_index(folder, db)
    for p in doc.get("plans", []):
        beats_done = frames_done = 0
        for shot in p.get("shots", []):
            state, _, dur, _ = shotplan.locate(shot, by_path, by_name)
            if state != "ok":
                continue   # shots-check explains what is wrong; leave it alone
            count = max(1, round((shot["out_ms"] - shot["in_ms"]) / 1000 / T))
            if dur:
                count = max(1, min(count, int((dur / 1000 - EDGE_S) // T)))
            beats_done += count
            frames = round(beats_done * T * compose.FPS) - frames_done
            frames_done += frames
            length = int(frames * 1000 / compose.FPS + 1e-6)
            start = max(0, min(shot["in_ms"], dur - length - 100)) if dur else shot["in_ms"]
            if (start, start + length) != (shot["in_ms"], shot["out_ms"]):
                shot["in_ms"], shot["out_ms"], changed = start, start + length, changed + 1
    return changed

def brief(rows, folder, db, track, grid, dest, seconds, out_dir, draft, listen=False, language=None, report=lambda msg: None):
    """Write brief.md, clips.json and draft.json (the app's own edit, to start from) for Claude: what the footage is,
    the beat of the song, what to send back."""
    clips = shotplan.load_clips(db, folder, rows)
    items = []
    for n, c in enumerate(clips, 1):
        item = {"name": c.name, "path": c.path, "seconds": round(c.duration_ms / 1000, 1) if c.duration_ms else None,
                "ratio": round(c.ratio, 3) if c.ratio else None, "has_audio": c.has_audio,
                "tags": sorted({t["name"] for t in c.tags if t["state"] == "confirmed"}),
                "moments": [{"start_ms": m["start_ms"], "end_ms": m["end_ms"], "label": m["label"] or ""} for m in c.moments]}
        if listen and c.has_audio and c.duration_ms:
            report(f"listening to {c.name} ({n} of {len(clips)})")
            got, _ = speech_words(Path(folder) / c.path, 0.0, min(c.duration_ms / 1000, 30.0), language)
            item["speech_first_30s"] = " ".join(w["word"] for w in got)
        items.append(item)
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "clips.json").write_text(json.dumps({"clips": items}, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    (out_dir / "draft.json").write_text(json.dumps(draft, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    room = max(grid["seconds"] - grid["first_beat"], 0)
    sample = {"schema": shotplan.SCHEMA, "version": shotplan.VERSION, "title": "My video",
              "plans": [{"destination": dest, "target_ms": 30000, "shots": [
                  {"no": 1, "source_name": items[0]["name"], "source_path": items[0]["path"], "in_ms": 1000, "out_ms": 4500}]}],
              "edit": {"music": {"track": track.name, "start_s": grid["first_beat"], "bpm": grid["bpm"]}, "sound": "music",
                       "captions": {"theme": "bold", "source": "cues", "language": None, "per_line": 3,
                                    "cues": [{"text": "Best day ever", "start_ms": 500, "end_ms": 3000}]},
                       "title": "My video", "texts": [], "fit": "crop"}}
    (out_dir / "brief.md").write_text(f"""# Video brief

Please edit one short video ({dest}, about {seconds or 30} seconds) from the clips listed in clips.json, to the song {track.name}.
Send back one JSON file in the format shown at the end. Video AutoFilter will cut, join, add the song and burn in the captions.

## The song
- {track.name}: {grid['seconds']:.0f} seconds, about {grid['bpm']:g} beats per minute (one beat = {grid['period']:.3f} s).
- The first beat is {grid['first_beat']:.3f} s into the song. Put that value in edit.music.start_s so the video starts on a beat.
- There is room for about {room:.0f} seconds of video. Make every shot a whole number of beats long (usually 4 or 8 beats, 2 to 4 seconds).
  The app moves cuts onto the nearest beat anyway, so small errors do not matter.

## The clips
- clips.json has each clip's name, path (use it as source_path), length, picture shape, whether it has sound, its tags
  (feelings such as Happy or Excited, themes, people's words) and any moments the owner marked as the best parts. Marked moments are the best places to cut from.
- Use only these clips. Keep in_ms and out_ms inside each clip's length. Keep clips in a sensible story order, and open with the strongest shot.
- In {dest} the picture is cropped around faces automatically, so do not worry about framing.

## Captions
- edit.captions.theme is one of: {', '.join(edit.THEME_NAMES)}. Pick the one that suits the mood. bold and pop are loud, soft and clean are quiet,
  karaoke highlights each word, label puts words on a coloured bar, type types them out.
- edit.captions.source "cues" shows your own words: give up to 400 cues of text with start_ms and end_ms on the video's timeline (0 = the first frame). Keep each cue under 10 words.
  Use "none" for no captions. Hindi and English text both work.
- edit.title is an optional heading shown for the first three seconds. edit.texts are extra headings: text, start and end in seconds, at top, center or bottom.
- edit.sound is "music" (the song only) or "mix" (the song, with the clips' own sound under it). edit.fit is "crop" (fill the screen) or "blur" (whole picture on a blurred background).

## What to send back
draft.json is the app's own edit of these clips (cuts on the beat, no custom captions). You may start from it or write a new one.
Send only the JSON, in this format (an example with one shot):

```json
{json.dumps(sample, indent=1, ensure_ascii=False)}
```

Then save it as edit.json and run: python sorter/cli.py reel-render "<folder>" edit.json --music "<song or song folder>" --out "<video>.mp4"
""", encoding="utf-8")
    return {"brief": str(out_dir / "brief.md"), "clips": str(out_dir / "clips.json"), "draft": str(out_dir / "draft.json"),
            "clips_listed": len(items)}

def check_edit(e):
    """The \"edit\" block of a plan, from a file we did not write: refuse anything unexpected."""
    num = lambda v, lo, hi: isinstance(v, (int, float)) and not isinstance(v, bool) and lo <= v <= hi
    if not isinstance(e, dict) or set(e) - EDIT_KEYS:
        raise ValueError(f"\"edit\" must be an object with only: {', '.join(sorted(EDIT_KEYS))}.")
    music = e.get("music")
    if music is not None:
        if not isinstance(music, dict) or not isinstance(music.get("track"), str) or not music["track"] \
                or re.search(r"[\\/]", music["track"]) or not num(music.get("start_s", 0), 0, 7200):
            raise ValueError("edit.music needs a \"track\" (a file name, no folders) and \"start_s\" (seconds into the track).")
        if "volume" in music and music["volume"] is not None and not num(music["volume"], 0, 1.5):
            raise ValueError("edit.music.volume must be between 0 and 1.5.")
    if e.get("sound", "music" if music else "original") not in SOUNDS:
        raise ValueError(f"edit.sound must be one of {', '.join(SOUNDS)}.")
    if music is None and e.get("sound", "original") != "original":
        raise ValueError("edit.sound music or mix needs edit.music.")
    cap = e.get("captions", {})
    if not isinstance(cap, dict) or set(cap) - CAPTION_KEYS:
        raise ValueError(f"edit.captions may only have: {', '.join(sorted(CAPTION_KEYS))}.")
    if cap.get("theme", "bold") not in edit.THEME_NAMES or cap.get("source", "none") not in SOURCES:
        raise ValueError(f"edit.captions.theme is one of {', '.join(edit.THEME_NAMES)}; source is one of {', '.join(SOURCES)}.")
    if cap.get("language") is not None and not (isinstance(cap["language"], str) and re.fullmatch(r"[a-z]{2,3}", cap["language"])):
        raise ValueError("edit.captions.language is null (detect it) or a short code such as en or hi.")
    if not num(cap.get("per_line", 3), 1, 8):
        raise ValueError("edit.captions.per_line must be 1 to 8.")
    cues = cap.get("cues", [])
    if not isinstance(cues, list) or len(cues) > 400 or not all(
            isinstance(c, dict) and isinstance(c.get("text"), str) and len(c["text"]) <= 200 and isinstance(c.get("start_ms"), int)
            and isinstance(c.get("end_ms"), int) and 0 <= c["start_ms"] < c["end_ms"] for c in cues):
        raise ValueError("edit.captions.cues: up to 400 of {text, start_ms, end_ms} with end after start.")
    if cap.get("source") == "cues" and not cues:
        raise ValueError("edit.captions.source is cues but there are no cues.")
    if not isinstance(e.get("title", ""), str) or len(e.get("title", "")) > 120:
        raise ValueError("edit.title is text of up to 120 characters.")
    if e.get("fit", "crop") not in ("crop", "blur"):
        raise ValueError("edit.fit must be crop or blur.")
    texts = e.get("texts", [])
    if not isinstance(texts, list) or len(texts) > 40 or not all(
            isinstance(t, dict) and isinstance(t.get("text"), str) and len(t["text"]) <= 200 and num(t.get("start"), 0, 7200)
            and num(t.get("end"), 0, 7200) and t.get("at", "top") in ("top", "center", "bottom") for t in texts):
        raise ValueError("edit.texts: up to 40 of {text, start, end (seconds), at top|center|bottom}.")

# ---------- captions

def cue_words(cues):
    """Words for custom caption text that has no timing of its own: spread over the cue by how long each word is."""
    words = []
    for c in cues:
        parts = c["text"].split()
        total = sum(len(p) for p in parts) or 1
        t, span = c["start_ms"] / 1000, (c["end_ms"] - c["start_ms"]) / 1000
        for p in parts:
            d = span * len(p) / total
            words.append({"word": p, "start": round(t, 3), "end": round(t + d, 3)})
            t += d
        if words:
            words[-1]["br"] = True   # a new caption starts after this word, even when the next one follows at once
    return words

def speech_words(path, start, length, language=None):
    """(words in this part of a video, language heard). Times start at 0 at the part's start. Remembered per part."""
    stamp = Path(path).stat()
    key = hashlib.sha1(f"{path}|{stamp.st_size}|{stamp.st_mtime_ns}|{start:.3f}|{length:.3f}|{language}|{WHISPER}".encode()).hexdigest()[:24]
    cache = library.DATA / "words" / f"{key}.json"
    if cache.is_file():
        got = json.loads(cache.read_text(encoding="utf-8"))
        return got["words"], got["language"]
    with tempfile.TemporaryDirectory() as tmp:
        wav = Path(tmp) / "part.wav"
        subprocess.run(["ffmpeg", "-y", "-v", "error", "-ss", f"{start:.3f}", "-t", f"{length:.3f}", "-i", str(path), "-vn",
                        "-ac", "1", "-ar", "16000", str(wav)], capture_output=True, creationflags=library.FLAGS)
        words, lang = edit.recognise(wav, WHISPER, language) if wav.is_file() and wav.stat().st_size > 1000 else ([], language)
    cache.parent.mkdir(parents=True, exist_ok=True)
    cache.write_text(json.dumps({"words": words, "language": lang}, ensure_ascii=False), encoding="utf-8")
    return words, lang

def captions_builder(e, stats, report):
    """The function compose.render_plan calls once the shots are known: it returns the ASS captions, or None for none."""
    cap = e.get("captions", {})
    theme, source, per_line = cap.get("theme", "bold"), cap.get("source", "none"), cap.get("per_line", 3)
    def build(cuts, w, h):
        total = sum(c.length for c in cuts)
        words, lang, t = [], cap.get("language"), 0.0
        if source == "speech":
            for n, c in enumerate(cuts, 1):
                report(f"listening to shot {n} of {len(cuts)}")
                if c.has_audio:
                    got, heard = speech_words(c.path, c.start, c.length, lang)
                    lang = lang or (heard if len(got) >= 3 else None)   # decide the language once, from a shot with real speech
                    words += [{"word": x["word"], "start": t + x["start"], "end": min(t + x["end"], t + c.length)}
                              for x in got if x["start"] < c.length]
                t += c.length
        elif source == "cues":
            words = [x for x in cue_words(cap["cues"]) if x["start"] < total]
        texts = [dict(x, end=min(x["end"], total)) for x in e.get("texts", []) if x["start"] < total]
        if e.get("title"):
            texts.insert(0, {"text": e["title"], "start": 0.3, "end": min(3.3, total), "at": "top"})
        stats.update(words=len(words), language=lang, texts=len(texts))
        return edit.build_ass(w, h, words, theme if words else "none", per_line, texts) if words or texts else None
    return build

def theme_preview(name, shape="9:16"):
    """A PNG of one caption theme on a plain frame (kept for next time), or None if ffmpeg cannot make it."""
    path = library.DATA / "themes" / f"{name}-{shape.replace(':', 'x')}.png"
    if path.is_file():
        return path
    w, h = edit.size_for(shape)
    sample = [{"word": x, "start": i * 0.4, "end": (i + 1) * 0.4} for i, x in enumerate("Best day ever with you".split())]
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        (Path(tmp) / "t.ass").write_text(edit.build_ass(w, h, sample, name, 5, []), encoding="utf-8")
        done = subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", f"color=c=0x56697a:s={w}x{h}:d=3,format=yuv420p",
                               "-vf", f"ass=t.ass,scale=-2:{480 if h >= w else 270}", "-ss", "1.0", "-frames:v", "1", str(path)],
                              cwd=tmp, capture_output=True, creationflags=library.FLAGS)
    return path if done.returncode == 0 and path.is_file() else None

# ---------- render

def render(doc, folder, db, target, music, dest=None, overwrite=False, report=lambda msg: None):
    """Cut, join, add the soundtrack and the captions. Returns what compose.render_plan returns plus music and caption facts."""
    e = doc.get("edit") if isinstance(doc, dict) else None
    if e is None:
        raise ValueError("This plan has no \"edit\" block (soundtrack and captions). Make one with `reel`, or use shots-render.")
    check_edit(e)
    stats, extras, track = {}, {}, None
    if e.get("music") and e.get("sound", "music") != "original":
        track = find_track(music, e["music"]["track"])
        extras["music"] = {"file": str(track), "start": float(e["music"].get("start_s", 0)), "volume": e["music"].get("volume")}
        extras["sound"] = e.get("sound", "music")
    extras["captions_for"] = captions_builder(e, stats, report)
    res = compose.render_plan(doc, folder, db, target, dest, e.get("fit", "crop"), overwrite, report, extras)
    return {**res, "music": track.name if track else None, "bpm": (e.get("music") or {}).get("bpm"), "captions": stats}
