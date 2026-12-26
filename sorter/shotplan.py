"""Tags, marked moments and shot plans: the Windows twin of the Android app's Moments.kt.

The rules and the file format match the phone app (schema "framedori.shotplan", version 1), so a plan written
here and one written there read the same. Nothing here opens, changes or moves a media file: it reads the library
index and writes only the small text files the user asks for.

A plan is explainable bookkeeping, not an editor's opinion: rows are ranked by marks the user made (moments, tags)
and by file facts (shape, audio, resolution). Windows has no favourites, so that point is simply absent here.
"""
from dataclasses import dataclass, field
import datetime
import math
import os
from pathlib import Path, PurePosixPath, PureWindowsPath
import re
import subprocess
import unicodedata

import numpy as np

import library

SCHEMA = "framedori.shotplan"
VERSION = 1
MAX_NAME = 40
DEFAULT_SHOT_MS = 5_000
MIN_SHOT_MS = 1_500
MIN_MOMENT_MS = 500

THEMES = ("Mountains", "Beach", "Street food", "City", "Forest", "Sunset", "Temple", "Market", "Road trip", "Water",
          "Snow", "Night", "Family", "Food", "Wildlife", "Architecture")
MOODS = ("Happy", "Funny", "Emotional", "Calm", "Energetic", "Nostalgic", "Cinematic", "Adventurous", "Dramatic",
         "Excited", "Surprised", "Sad", "Angry")   # the last four: the feelings feelings.py finds (the phone app lists the first nine)
EXPRESSIONS = ("Smiling", "Broad smile", "Surprised-looking", "Neutral-looking", "Frowning")
CATALOG = {"theme": THEMES, "mood": MOODS, "expression": EXPRESSIONS, "custom": ()}
DESTINATIONS = {"9:16": ("Reels / Shorts 9:16", 9 / 16), "16:9": ("YouTube 16:9", 16 / 9),
                "4:5": ("Feed 4:5", 4 / 5), "1:1": ("Square 1:1", 1.0)}
CSV_HEADER = ("plan", "shot", "role", "source_id", "source_name", "in_s", "out_s", "length_s", "cumulative_s", "crop",
              "reason", "themes", "moods", "audio", "caption")

# ---- tags and moments (SQLite tables media_tag and moment, keyed by file path) ----------------------------------------

def clean_name(raw):
    """Trimmed, single spaces, no control characters, capped. None when nothing is left."""
    text = "".join(c for c in raw if unicodedata.category(c) != "Cc")
    return re.sub(r"\s+", " ", text.strip())[:MAX_NAME].strip() or None

def kind_for(name):
    """A built-in name keeps its built-in group; anything else is custom."""
    key = name.strip().lower()
    return next((k for k, names in CATALOG.items() if any(n.lower() == key for n in names)), "custom")

def add_tag(db, path, name, kind=None, start_ms=-1, end_ms=-1):
    """A manual tag is always confirmed. Returns the stored (kind, name)."""
    name = clean_name(name)
    if not name:
        raise ValueError("A tag needs a name.")
    kind = kind or kind_for(name)
    if kind not in CATALOG:
        raise ValueError(f"Tag group must be one of {', '.join(CATALOG)}.")
    if (start_ms < 0) != (end_ms < 0) or (start_ms >= 0 and end_ms <= start_ms):
        raise ValueError("A time-range tag needs a start before its end (or neither, for the whole clip).")
    with db:
        db.execute("INSERT OR REPLACE INTO media_tag(path,kind,name,start_ms,end_ms,state,origin) "
                   "VALUES(?,?,?,?,?, 'confirmed','manual')", (str(path), kind, name, start_ms, end_ms))
    return kind, name

def remove_tag(db, path, name):
    with db:
        return db.execute("DELETE FROM media_tag WHERE path=? AND name=?", (str(path), name.strip())).rowcount

def tags_of(db, path):
    return [dict(r) for r in db.execute(
        "SELECT kind,name,start_ms,end_ms,state,origin FROM media_tag WHERE path=? ORDER BY kind,name", (str(path),))]

def add_moment(db, path, start_ms, end_ms, label="", duration_ms=None):
    if start_ms < 0 or end_ms - start_ms < MIN_MOMENT_MS:
        raise ValueError(f"A moment must start at 0 or later and last at least {MIN_MOMENT_MS} ms.")
    if duration_ms is not None and start_ms >= duration_ms:
        raise ValueError("That moment starts after the clip ends.")
    with db:
        return db.execute("INSERT INTO moment(path,start_ms,end_ms,label) VALUES(?,?,?,?)",
                          (str(path), start_ms, end_ms, (clean_name(label) or ""))).lastrowid

def delete_moment(db, moment_id):
    with db:
        return db.execute("DELETE FROM moment WHERE id=?", (moment_id,)).rowcount

def moments_of(db, path):
    return [dict(r) for r in db.execute("SELECT id,start_ms,end_ms,label FROM moment WHERE path=? ORDER BY start_ms", (str(path),))]

def tag_filter_ok(tags, wanted):
    """OR inside a group, AND across groups, confirmed tags only. `wanted` maps group -> names; empty = no filter."""
    own = [t for t in tags if t["state"] == "confirmed"]
    for kind, names in wanted.items():
        keys = {n.strip().lower() for n in names}
        if keys and not any(t["kind"] == kind and t["name"].lower() in keys for t in own):
            return False
    return True

# ---- planning ------------------------------------------------------------------------------------------------------

@dataclass
class Clip:
    """What the planner knows about one video."""
    id: str                      # stable per source: the relative path
    name: str
    ratio: float = None
    duration_ms: int = None
    captured: str = None         # "YYYY-MM-DD HH:MM:SS", only used for ordering
    width: int = None
    height: int = None
    has_audio: bool = None
    tags: list = field(default_factory=list)      # dicts as tags_of() returns
    moments: list = field(default_factory=list)   # dicts as moments_of() returns
    path: str = ""               # relative, forward slashes

@dataclass(eq=False)
class _Seg:
    clip: Clip
    start: int
    end: int
    from_moment: bool
    label: str
    score: int
    why: str

def _fits(ratio, dest_ratio):
    return abs(ratio / dest_ratio - 1) <= library.TOLERANCE

def _kept_share(ratio, dest_ratio):
    return 1.0 if _fits(ratio, dest_ratio) else (ratio / dest_ratio if ratio < dest_ratio else dest_ratio / ratio)

def _captured_key(clip):
    return (clip.captured is None, clip.captured or "")

def _score(clip, dest, from_moment, seg_tags):
    points, why = 0, []
    if from_moment:
        points += 3
        why.append("marked moment")
    seen, confirmed = set(), []
    for t in clip.tags + seg_tags:
        key = (t["kind"], t["name"].lower())
        if t["state"] == "confirmed" and key not in seen:
            seen.add(key)
            confirmed.append(t)
    if confirmed:
        points += min(len(confirmed), 3)
        why.append("tagged " + "/".join(t["name"] for t in confirmed[:3]))
    if clip.ratio is not None and _fits(clip.ratio, DESTINATIONS[dest][1]):
        points += 2
        why.append(f"fits {dest} natively")
    if clip.has_audio:
        points += 1
        why.append("has audio")
    if min(clip.width or 0, clip.height or 0) >= 1080:
        points += 1
        why.append("1080p+")
    return points, (", ".join(why) or "no marks yet, default window")

def build(clips, dest, target_ms):
    """One plan for one destination. Deterministic: the same clips give the same rows in any input order."""
    if dest not in DESTINATIONS:
        raise ValueError(f"Destination must be one of {', '.join(DESTINATIONS)}.")
    label, dest_ratio = DESTINATIONS[dest]
    notes, segs = [], []
    for c in clips:
        dur = c.duration_ms
        if not dur or dur <= 0:
            notes.append(f"{c.name}: no duration, skipped")
            continue
        usable = [m for m in c.moments if 0 <= m["start_ms"] < dur and min(m["end_ms"], dur) - m["start_ms"] >= MIN_MOMENT_MS]
        if usable:
            for m in usable:
                a, b = m["start_ms"], min(m["end_ms"], dur)
                inside = [t for t in c.tags if t["start_ms"] >= 0 and t["start_ms"] < b and t["end_ms"] > a]
                points, why = _score(c, dest, True, inside)
                segs.append(_Seg(c, a, b, True, m["label"] or "", points, why))
        else:
            points, why = _score(c, dest, False, [])
            segs.append(_Seg(c, 0, min(dur, DEFAULT_SHOT_MS), False, "", points, why))
    ranked = sorted(segs, key=lambda s: (-s.score, _captured_key(s.clip), s.clip.id, s.start))
    chosen, total = [], 0
    for s in ranked:
        if total >= target_ms:
            break
        room, end = target_ms - total, s.end
        length = s.end - s.start
        if length > room:
            if room < MIN_SHOT_MS:
                break
            end, length = s.start + room, room
        chosen.append(_Seg(s.clip, s.start, end, s.from_moment, s.label, s.score, s.why))
        total += length
    shortfall = max(target_ms - total, 0)
    if shortfall > 1000:
        notes.append(f"Short by {shortfall // 1000} s: not enough marked or eligible footage for {target_ms // 1000} s")
    plan = {"destination": dest, "label": label, "target_ms": target_ms, "total_ms": 0, "shortfall_ms": shortfall,
            "notes": notes, "rows": []}
    if not chosen:
        return plan
    chrono = sorted(chosen, key=lambda s: (_captured_key(s.clip), s.clip.id, s.start))
    hook = min(chosen, key=lambda s: (-s.score, _captured_key(s.clip), s.clip.id))
    rest = [s for s in chrono if s is not hook]
    highlight = min(rest, key=lambda s: (-s.score, s.start)) if rest else None
    detail = min((s for s in rest if s is not highlight and s is not rest[0] and s is not rest[-1]),
                 key=lambda s: s.end - s.start, default=None)
    cumulative = 0
    for no, s in enumerate([hook] + rest, 1):
        role = ("Hook" if s is hook else "Establishing" if s is rest[0] else "Ending" if s is rest[-1]
                else "Highlight" if s is highlight else "Detail" if s is detail else "Progression")
        cumulative += s.end - s.start
        c, r = s.clip, s.clip.ratio
        crop = ("ratio unknown: check framing" if r is None else "fits" if _fits(r, dest_ratio)
                else f"crop to {dest} keeps {int(_kept_share(r, dest_ratio) * 100)}% of the frame")
        named = lambda kind: "/".join(t["name"] for t in c.tags if t["kind"] == kind and t["state"] == "confirmed")
        plan["rows"].append({
            "no": no, "role": role, "source_id": source_key(c.id), "source_name": c.name, "source_path": c.path,
            "in_ms": s.start, "out_ms": s.end, "crop": crop, "reason": s.why, "themes": named("theme"),
            "moods": named("mood"), "audio": "keep" if c.has_audio else "silent" if c.has_audio is False else "unknown",
            "caption": s.label, "cumulative_ms": cumulative})
    plan["total_ms"] = cumulative
    return plan

def load_clips(db, folder, rows, wanted=None):
    """Planner clips for these `video` rows, with their tags and moments. `wanted` is the tag filter (see tag_filter_ok)."""
    clips = []
    for r in rows:
        tags = tags_of(db, r["path"])
        if wanted and not tag_filter_ok(tags, wanted):
            continue
        try:
            rel = Path(r["path"]).relative_to(folder).as_posix()
        except ValueError:
            rel = Path(r["path"]).name
        clips.append(Clip(
            id=rel, name=Path(r["path"]).name, path=rel, tags=tags, moments=moments_of(db, r["path"]),
            ratio=r["width"] / r["height"] if r["width"] and r["height"] else None,
            duration_ms=round(r["duration"] * 1000) if r["duration"] else None, captured=r["created"],
            width=r["width"], height=r["height"], has_audio=None if r["has_audio"] is None else bool(r["has_audio"])))
    return clips

# ---- export --------------------------------------------------------------------------------------------------------

def source_key(source):
    """12 hex digits from a string hash, the same recipe as the phone app, so no path leaves the plan."""
    h = 1125899906842597
    units = source.encode("utf-16-le")
    for i in range(0, len(units), 2):
        h = (31 * h + int.from_bytes(units[i:i + 2], "little")) & 0xFFFFFFFFFFFFFFFF
    return format(h, "x").rjust(12, "0")[-12:]

def _secs(ms):
    tenths = (ms + 50) // 100   # round half up, like the phone app
    return f"{tenths // 10}.{tenths % 10}"

def csv_cell(raw):
    """A spreadsheet runs a cell that starts with = + - @ as a formula, so those get a leading apostrophe."""
    text = raw.replace("\r", " ").replace("\n", " ")
    if text[:1] in ("=", "+", "-", "@", "\t"):
        text = "'" + text
    return '"' + text.replace('"', '""') + '"' if ("," in text or '"' in text) else text

def to_csv(plans):
    """UTF-8 with a BOM so Excel reads Hindi names correctly; CRLF line ends."""
    lines = [",".join(CSV_HEADER)]
    for p in plans:
        for r in p["rows"]:
            length = r["out_ms"] - r["in_ms"]
            cells = (p["destination"], str(r["no"]), r["role"], r["source_id"], r["source_name"], _secs(r["in_ms"]),
                     _secs(r["out_ms"]), _secs(length), _secs(r["cumulative_ms"]), r["crop"], r["reason"], r["themes"],
                     r["moods"], r["audio"], r["caption"])
            lines.append(",".join(csv_cell(c) for c in cells))
    return "\ufeff" + "\r\n".join(lines) + "\r\n"

def to_document(plans, title):
    """The versioned JSON. Millisecond times; relative portable paths only; no GPS, no absolute paths, no face data."""
    shot_keys = ("no", "role", "source_id", "source_name", "source_path", "in_ms", "out_ms", "crop", "reason", "themes",
                 "moods", "audio", "caption")
    return {"schema": SCHEMA, "version": VERSION, "title": title, "plans": [
        {"destination": p["destination"], "target_ms": p["target_ms"], "total_ms": p["total_ms"],
         "shortfall_ms": p["shortfall_ms"], "notes": p["notes"],
         "shots": [{k: r[k] for k in shot_keys} for r in p["rows"]]} for p in plans]}

# ---- reading a plan back -------------------------------------------------------------------------------------------

def _safe_relative(text):
    """A relative path from a file we did not write: never absolute, never leaving the folder."""
    if not isinstance(text, str) or not text or "\\" in text or PureWindowsPath(text).drive or PurePosixPath(text).is_absolute():
        return None
    parts = PurePosixPath(text).parts
    return None if ".." in parts else "/".join(parts)

def check(doc, folder, db):
    """Compare a plan with this library. Missing or moved media is reported, never an exception."""
    if not isinstance(doc, dict) or doc.get("schema") != SCHEMA:
        return {"ok": False, "error": f"Not a {SCHEMA} file."}
    version = doc.get("version")
    if not isinstance(version, int) or version < 1:
        return {"ok": False, "error": "The plan has no valid version number."}
    if version > VERSION:
        return {"ok": False, "error": f"This plan is version {version}; this tool reads up to version {VERSION}. Update Video AutoFilter."}
    by_path, by_name = video_index(folder, db)
    report = {"ok": True, "version": version, "plans": 0, "shots": 0, "found": 0,
              "missing": [], "ambiguous": [], "out_of_range": [], "invalid": []}
    for plan in doc.get("plans") if isinstance(doc.get("plans"), list) else []:
        report["plans"] += 1
        for shot in plan.get("shots", []) if isinstance(plan, dict) and isinstance(plan.get("shots"), list) else []:
            report["shots"] += 1
            label = f"{plan.get('destination')} #{shot.get('no')}" if isinstance(shot, dict) else "?"
            state, detail, duration, _ = locate(shot, by_path, by_name)
            if state != "ok":
                report[state].append(f"{label}: {detail}")   # state is one of the report's list names
                continue
            report["found"] += 1
            if duration is not None and shot["out_ms"] > duration + 250:
                report["out_of_range"].append(f"{label}: ends at {shot['out_ms']} ms but {shot['source_name']} is {duration} ms long")
    report["ok"] = not (report["missing"] or report["ambiguous"] or report["out_of_range"] or report["invalid"])
    return report

def video_index(folder, db):
    """The videos this library still has on disk under `folder`: {relative path, lower case: (ms, path)} and {name: [(rel, ms, path)]}."""
    by_path, by_name = {}, {}
    for r in db.execute("SELECT path, duration FROM video WHERE kind='video'"):
        if not os.path.exists(r["path"]):
            continue   # the index can be older than the disk: a file that is gone counts as missing
        try:
            rel = PurePosixPath(*PureWindowsPath(r["path"]).relative_to(folder).parts).as_posix().lower()
        except ValueError:
            continue   # indexed from somewhere else: not part of this folder
        ms = round(r["duration"] * 1000) if r["duration"] is not None else None
        by_path[rel] = (ms, r["path"])
        by_name.setdefault(PurePosixPath(rel).name, []).append((rel, ms, r["path"]))
    return by_path, by_name

def locate(shot, by_path, by_name):
    """Find one plan shot among the indexed files: (state, detail, duration_ms, path). state: ok | invalid | ambiguous | missing."""
    if not isinstance(shot, dict) or not isinstance(shot.get("source_name"), str):
        return "invalid", "not a shot with a source_name", None, None
    a, b = shot.get("in_ms"), shot.get("out_ms")
    if not (isinstance(a, int) and isinstance(b, int)) or a < 0 or b <= a:
        return "invalid", "needs whole-number in_ms >= 0 and out_ms > in_ms", None, None
    rel = _safe_relative(shot.get("source_path")) if shot.get("source_path") else None
    if shot.get("source_path") and rel is None:
        return "invalid", f"source_path {shot['source_path']!r} is not a safe relative path", None, None
    if rel and rel.lower() in by_path:
        return ("ok", "", *by_path[rel.lower()])
    hits = by_name.get(shot["source_name"].lower(), [])
    if len(hits) > 1:
        return "ambiguous", f"{len(hits)} files are named {shot['source_name']}", None, None
    if hits:
        return "ok", "", hits[0][1], hits[0][2]
    return "missing", shot["source_name"], None, None

# ---- trips: a named run of days, so "Manali 2026" is one filter -------------------------------------------------------

def _day(text):
    try:
        return datetime.date.fromisoformat(str(text).strip()).isoformat()
    except ValueError:
        raise ValueError(f"{text!r} is not a date: write it as YYYY-MM-DD.") from None

def add_trip(db, title, start=None, end=None, notes=""):
    """A trip is a title and a first and/or last day (inclusive). Returns its id."""
    title = clean_name(title)
    if not title:
        raise ValueError("A trip needs a title.")
    start, end = (_day(x) if x else None for x in (start, end))
    if not (start or end):
        raise ValueError("A trip needs a start day, an end day, or both.")
    if start and end and end < start:
        raise ValueError("The trip ends before it starts.")
    with db:
        return db.execute("INSERT INTO trip(title,start_day,end_day,notes) VALUES(?,?,?,?)",
                          (title, start, end, " ".join(str(notes).split())[:500])).lastrowid

def trips(db):
    return [dict(r) for r in db.execute("SELECT id,title,start_day,end_day,notes FROM trip ORDER BY COALESCE(start_day,end_day) DESC, id")]

def find_trip(db, ref):
    """The one trip with this id or title, or ValueError."""
    rows = db.execute("SELECT id, start_day, end_day FROM trip WHERE id=?" if str(ref).isdigit()
                      else "SELECT id, start_day, end_day FROM trip WHERE title=?", (ref,)).fetchall()
    if len(rows) != 1:
        raise ValueError(f"No trip {ref!r}. Run `trips` to list them." if not rows else f"More than one trip is named {ref!r}; use its id.")
    return rows[0]

def delete_trip(db, ref):
    """By id or by title. Only the trip entry goes; no media file is touched."""
    with db:
        return db.execute("DELETE FROM trip WHERE id=?", (find_trip(db, ref)["id"],)).rowcount

def trip_range(db, ref):
    """(since, until) for a trip, for the capture-date filters; either end can be None (open)."""
    row = find_trip(db, ref)
    return row["start_day"], row["end_day"]

# ---- smile suggestions: the Windows twin of SmileLogic in the phone app's Moments.kt ----------------------------------
# A prototype, like the phone's: no expression model. A mouth clearly wider than this clip's own median (mouth corners
# over eye distance, from YuNet landmarks) becomes a *suggested* "Smiling" range. Suggestions never change a result:
# filters and plans read confirmed tags only. Keep one by tagging the same range yourself (`tag ... --add Smiling`).
# smile_ranges is checked against the same vectors as MomentsTest.kt; the frame sampling below is this platform's own.

SMILE_MODEL = "yunet-landmarks-mouth-ratio-v1"
SMILE_DELTAS = {"strict": 0.14, "balanced": 0.10, "loose": 0.06}   # placeholders, as on the phone; not calibrated
MIN_SMILE_SAMPLES = 4

def mouth_ratio(erx, ery, elx, ely, mrx, mry, mlx, mly):
    """Mouth width over eye distance (right eye, left eye, right mouth corner, left mouth corner); -1 if the eyes coincide."""
    eyes = math.hypot(elx - erx, ely - ery)
    return -1.0 if eyes < 1e-3 else math.hypot(mlx - mrx, mly - mry) / eyes

def median(values):
    s = sorted(values)
    if not s:
        return 0.0
    return s[len(s) // 2] if len(s) % 2 else (s[len(s) // 2 - 1] + s[len(s) // 2]) / 2

def smile_ranges(obs, sensitivity, duration_ms, gap_ms):
    """obs: (t_ms, mouth_ratio, front_facing) per sampled frame. Returns [(start_ms, end_ms)].
    Too few usable samples return nothing: the answer is "unclear", never "neutral"."""
    usable = [o for o in obs if o[2] and o[1] > 0]
    if len(usable) < MIN_SMILE_SAMPLES:
        return []
    base = median([o[1] for o in usable])
    hits = sorted(o[0] for o in usable if o[1] >= base + SMILE_DELTAS[sensitivity])
    if not hits:
        return []
    pad = max(gap_ms // 2, 500)
    merged, start, end = [], hits[0], hits[0]
    for t in hits[1:]:
        if t - end <= gap_ms * 3 // 2:
            end = t
        else:
            merged.append((start, end))
            start = end = t
    merged.append((start, end))
    limit = float("inf") if duration_ms is None else duration_ms
    return [(a, b) for a, b in ((max(0, s - pad), min(limit, e + pad)) for s, e in merged) if b > a]

def smile_gap_ms(duration_ms, interval_ms=2000, max_frames=90):
    """Time between sampled frames: every 2 s, or wider so a long clip is read at most 90 times."""
    return interval_ms if not duration_ms else max(interval_ms, -(-duration_ms // max_frames))

def smile_observations(path, matcher, gap_ms, stop=None):
    """((t_ms, mouth_ratio, front) per frame with a usable face, frames read), sampled every gap_ms, biggest face wins.
    Reads the file, changes nothing."""
    size = library.FRAME_SIZE
    info = library.probe(path)
    filters = (f"fps=1000/{gap_ms},scale={size}:{size}:force_original_aspect_ratio=decrease:reset_sar=1,"
               f"pad={size}:{size}:(ow-iw)/2:(oh-ih)/2")
    cmd = ["ffmpeg", "-nostdin", "-v", "error", "-i", str(path), "-map", f"0:{info['stream']}", "-vf", filters,
           "-pix_fmt", "bgr24", "-f", "rawvideo", "pipe:1"]
    obs = []
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, creationflags=library.FLAGS) as proc:
        try:
            while not (stop and stop.is_set()):
                data = proc.stdout.read(size * size * 3)
                if len(data) < size * size * 3:
                    break
                frame = np.frombuffer(data, np.uint8).reshape(size, size, 3)
                matcher.detector.setInputSize((size, size))
                _, faces = matcher.detector.detect(frame)
                good = [f for f in (faces if faces is not None else [])
                        if min(f[2:4]) >= 24 and f[-1] >= 0.9 and library.frontal(f, True)]
                if good:
                    f = max(good, key=lambda f: min(f[2:4]))
                    obs.append((mouth_ratio(f[4], f[5], f[6], f[7], f[10], f[11], f[12], f[13]), library.frontal(f)))
                else:
                    obs.append(None)   # keeps the clock: a frame with no face still takes its turn
        finally:
            proc.kill()
    return [(i * gap_ms, *o) for i, o in enumerate(obs) if o], len(obs)

def suggest_smiles(db, path, duration_ms, sensitivity, matcher, apply=False):
    """Find smile ranges in one indexed video. With apply, replace that file's earlier suggestions with the new ones;
    confirmed tags are never touched and a range the user already confirmed is not suggested again."""
    gap = smile_gap_ms(duration_ms)
    obs, frames = smile_observations(path, matcher, gap)
    ranges = smile_ranges(obs, sensitivity, duration_ms, gap)
    usable = sum(1 for o in obs if o[2] and o[1] > 0)
    kept = [(r["start_ms"], r["end_ms"]) for r in tags_of(db, path)
            if r["name"].lower() == "smiling" and r["state"] == "confirmed" and r["start_ms"] >= 0]
    fresh = [r for r in ranges if not any(k[0] <= r[1] and r[0] <= k[1] for k in kept)]
    if apply:
        with db:
            db.execute("DELETE FROM media_tag WHERE path=? AND kind='expression' AND name='Smiling' "
                       "AND state='suggested' AND origin='model'", (str(path),))
            for a, b in fresh:
                db.execute("INSERT OR IGNORE INTO media_tag(path,kind,name,start_ms,end_ms,state,origin) "
                           "VALUES(?, 'expression','Smiling',?,?, 'suggested','model')", (str(path), a, b))
    return {"file": str(path), "model": SMILE_MODEL, "sensitivity": sensitivity, "frames_read": frames, "clear_faces": usable,
            "suggestions": [{"start_ms": a, "end_ms": b} for a, b in fresh], "saved": bool(apply),
            "note": ("Too few clear front-facing faces to tell; nothing is suggested." if usable < MIN_SMILE_SAMPLES else
                     "Suggestions only (a prototype, not an expression model). They change no filter or plan until you confirm one: "
                     "tag FILE --add Smiling --group expression --start S --end S.")}
