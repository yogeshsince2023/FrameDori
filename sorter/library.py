"""Local media index. Each chosen source folder has its own SQLite library."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import threading
import time
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from fractions import Fraction
from tempfile import TemporaryFile

import cv2
cv2.utils.logging.setLogLevel(cv2.utils.logging.LOG_LEVEL_ERROR)   # hide harmless backend warnings
import numpy as np
from PIL import Image, ImageOps

try:
    from pillow_heif import register_heif_opener
    register_heif_opener()
except ImportError:  # HEIC photos then show up under issues instead of being indexed
    pass

HERE = Path(__file__).resolve().parent
YUNET = HERE / "models" / "yunet.onnx"   # face detector, MIT
SFACE = HERE / "models" / "sface.onnx"   # face matcher, Apache-2.0
if sys.platform == "win32":
    DATA = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "Video AutoFilter"
elif sys.platform == "darwin":
    DATA = Path.home() / "Library" / "Application Support" / "Video AutoFilter"
else:
    DATA = Path.home() / ".local" / "share" / "Video AutoFilter"

# Windows consoles default to a legacy code page; printing a Hindi name or file name would crash.
for _stream in (sys.stdout, sys.stderr):
    if hasattr(_stream, "reconfigure"):
        _stream.reconfigure(encoding="utf-8", errors="replace")

# FFmpeg installed by winget during setup is not on this process's PATH until a new terminal opens.
if not shutil.which("ffprobe") and sys.platform == "win32":
    _winget = Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet"
    _found = [*(_winget / "Links").glob("ffprobe.exe"), *sorted((_winget / "Packages").glob("Gyan.FFmpeg*/*/bin/ffprobe.exe"))]
    if _found:
        os.environ["PATH"] = str(_found[-1].parent) + os.pathsep + os.environ.get("PATH", "")
VIDEO_TYPES = set(".mp4 .mov .mkv .avi .webm .m4v .mts .m2ts .ts .wmv .mpg .mpeg .3gp .flv .vob .mxf .ogv".split())
PHOTO_TYPES = set(".jpg .jpeg .png .webp .bmp .tif .tiff .heic .heif".split())
FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0)
FRAME_SIZE = 640
PHOTO_SIZE = 2400   # photos are searched for faces at this long side, so faces in group shots stay big enough
# Display shapes a clip snaps to when within TOLERANCE (relative), e.g. 1920x1088 counts as 16:9.
STANDARD = {"9:16": 9/16, "2:3": 2/3, "3:4": 3/4, "4:5": 4/5, "1:1": 1.0,
            "3:2": 3/2, "4:3": 4/3, "16:9": 16/9, "1.91:1": 1.91, "21:9": 21/9}
TOLERANCE = 0.03
PRESETS = {  # key: (label shown in the app, shapes that platform takes as-is)
    "all": ("All formats", ()),
    "reels": ("Reels / Shorts / TikTok", ("9:16",)),
    "feed": ("Instagram Feed", ("1:1", "4:5")),
    "youtube": ("YouTube widescreen", ("16:9",)),
    "facebook": ("Facebook common formats", ("1:1", "4:5", "16:9", "9:16")),
}
MATCH_FACE = 0.50   # one face vs the reference photo (SFace cosine score); nothing else confirms it, so strict
CLUSTER_T = 0.50    # a face joins a person group when it is this close to the group's average face
MERGE_T = 0.62      # two groups whose average faces are this close are the same person
CENTROID_FACES = 8  # only a group's first (biggest) faces define its average face
CLUSTER_MIN = 32    # smaller faces (pixels) are searchable but too blurry to build groups from
SCHEMA = """
CREATE TABLE IF NOT EXISTS video(
 id INTEGER PRIMARY KEY, path TEXT UNIQUE NOT NULL, size INTEGER, stamp INTEGER,
 width INTEGER, height INTEGER, ratio TEXT, duration REAL, thumbnail BLOB);
CREATE TABLE IF NOT EXISTS person(
 id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, portrait BLOB, feature BLOB, pinned INTEGER DEFAULT 0);
CREATE TABLE IF NOT EXISTS exemplar(
 person INTEGER REFERENCES person ON DELETE CASCADE, feature BLOB, PRIMARY KEY(person,feature));
CREATE TABLE IF NOT EXISTS face(
 video INTEGER REFERENCES video ON DELETE CASCADE, feature BLOB, size REAL, front INTEGER, crop BLOB);
CREATE INDEX IF NOT EXISTS face_video ON face(video);
CREATE TABLE IF NOT EXISTS appearance(
 video INTEGER REFERENCES video ON DELETE CASCADE, person INTEGER REFERENCES person,
 PRIMARY KEY(video,person));
CREATE TABLE IF NOT EXISTS media_tag(
 path TEXT NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE,
 start_ms INTEGER NOT NULL DEFAULT -1, end_ms INTEGER NOT NULL DEFAULT -1,
 state TEXT NOT NULL DEFAULT 'confirmed', origin TEXT NOT NULL DEFAULT 'manual',
 PRIMARY KEY(path,kind,name,start_ms,end_ms));
CREATE TABLE IF NOT EXISTS moment(
 id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
 label TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS moment_path ON moment(path);
CREATE TABLE IF NOT EXISTS trip(
 id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL COLLATE NOCASE, start_day TEXT, end_day TEXT,
 notes TEXT NOT NULL DEFAULT '');
"""
# media_tag and moment are keyed by file path, not by video.id: a re-scan of a changed file re-inserts its video row,
# and a foreign key would wipe the user's tags with it. Tags of files that no longer exist are left alone.
# Added later; filled without re-reading old photos. `sharp`/`bright` come from a video's sampled frames.
EXTRA_COLUMNS = (("fingerprint", "TEXT"), ("sharp", "REAL"), ("bright", "REAL"), ("loud", "REAL"), ("motion", "REAL"))
# The feelings feelings.py can write as mood tags; where() and export() read them back by these names.
FEELINGS = ("Happy", "Excited", "Surprised", "Sad", "Angry", "Calm")
LOW_BRIGHT = 25     # a clip whose frames average darker than this (0-255) is treated as black / unusable
LOW_SHARP = 40      # median Laplacian variance of a clip's frames below this means out of focus or smeared
NEW_COLUMNS = (("kind", "TEXT"), ("bucket", "TEXT"), ("has_audio", "INTEGER"), ("created", "TEXT"))

def connect(folder):
    DATA.mkdir(parents=True, exist_ok=True)
    key = hashlib.sha256(os.path.normcase(str(folder.resolve())).encode()).hexdigest()
    db = sqlite3.connect(DATA / (key + ".sqlite"), timeout=30)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA foreign_keys=ON")
    db.execute("PRAGMA journal_mode=WAL")
    db.executescript(SCHEMA)
    have = {r[1] for r in db.execute("PRAGMA table_info(video)")}
    missing = [c for c in NEW_COLUMNS if c[0] not in have]
    with db:
        for name, kind in missing:
            db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
        if missing:  # libraries from the first version: re-analyze so the new columns fill in
            db.execute("UPDATE video SET stamp=NULL")
            # Its auto-made groups were split by the old matcher; rebuild them. Named groups stay.
            unnamed = "SELECT id FROM person WHERE name='Person ' || printf('%02d', id)"
            db.execute(f"DELETE FROM appearance WHERE person IN ({unnamed})")
            db.execute(f"DELETE FROM person WHERE id IN ({unnamed})")
    have = {r[1] for r in db.execute("PRAGMA table_info(video)")}
    with db:
        for name, kind in EXTRA_COLUMNS:
            if name not in have:
                db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
        if "sharp" not in have:  # videos are quick to re-read; photos keep their faces
            db.execute("UPDATE video SET stamp=NULL WHERE kind='video'")
    if "crop" not in {r[1] for r in db.execute("PRAGMA table_info(face)")}:
        with db:  # library from before faces were stored with their picture: analyse everything again
            db.execute("DROP TABLE face")
            db.executescript(SCHEMA)
            db.execute("UPDATE video SET stamp=NULL")
    if "pinned" not in {r[1] for r in db.execute("PRAGMA table_info(person)")}:
        with db:  # pinned = named, merged or matched by a person: a re-scan never regroups it
            db.execute("ALTER TABLE person ADD COLUMN pinned INTEGER DEFAULT 0")
            db.execute("UPDATE person SET pinned=1 WHERE name<>'Person ' || printf('%02d', id)")
    return db

def bucket(w, h, exact):
    """Nearest standard shape within TOLERANCE, else the exact ratio string."""
    r = w / h
    name, value = min(STANDARD.items(), key=lambda kv: abs(r / kv[1] - 1))
    return name if abs(r / value - 1) <= TOLERANCE else exact   # photo / target, the same formula as the Android app

def fits_shape(w, h, shape):
    """True when a w x h picture is within TOLERANCE of a rule shape such as '9:16' or '45:8'."""
    if not w or not h:
        return False
    a, b = shape.split(":")
    return abs((w / h) / float(Fraction(a) / Fraction(b)) - 1) <= TOLERANCE

def norm_shape(text):
    """A rule shape as typed ('1080:1920', '10:14', '1.91:1') -> the name scans give that ratio ('9:16', '5:7', '1.91:1')."""
    x, y = text.split(":")
    f = Fraction(x) / Fraction(y)   # '1.25:1' -> 5/4, the name a 5:4 photo gets
    if f <= 0:
        raise ValueError(f"{text!r} is not a shape")
    return bucket(float(f), 1, f"{f.numerator}:{f.denominator}")

OUTPUT_MARK = ".framedori-output"   # sort() puts this in each folder it creates, so later scans skip it

def capture_date(text, fallback):
    """'2024:05:01 10:00:00' (EXIF) or '2024-05-01T10:00:00.000Z' (video) -> '2024-05-01 10:00:00'."""
    try:  # video creation_time is UTC ('...Z'): show it in this PC's local time, like photo EXIF
        stamp = datetime.fromisoformat(str(text))
        if stamp.tzinfo:
            return stamp.astimezone().strftime("%Y-%m-%d %H:%M:%S")
    except ValueError:
        pass
    m = re.match(r"(\d{4})[:-](\d{2})[:-](\d{2})[T ](\d{2}:\d{2}:\d{2})", str(text or ""))
    if m and m.group(1) != "0000":
        return f"{m.group(1)}-{m.group(2)}-{m.group(3)} {m.group(4)}"
    return datetime.fromtimestamp(fallback).strftime("%Y-%m-%d %H:%M:%S")

def probe(path):
    result = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-show_format",
                             "-of", "json", str(path)], capture_output=True, timeout=600, creationflags=FLAGS)
    # 600 s: phone folders (Windows CrossDevice) download the whole file over Wi-Fi before ffprobe sees it.
    if result.returncode:
        raise ValueError(result.stderr.decode(errors="replace").strip() or "Cannot read metadata")
    info = json.loads(result.stdout)
    stream = next((s for s in info["streams"] if s["codec_type"] == "video"
                   and not s.get("disposition", {}).get("attached_pic")), None)
    if not stream:
        raise ValueError("No video track")
    w, h = stream["width"], stream["height"]
    try:
        sar = Fraction(stream.get("sample_aspect_ratio", "1:1").replace(":", "/"))
    except (ZeroDivisionError, ValueError):
        sar = Fraction(1)
    ratio = Fraction(w, h) * (sar if sar > 0 else 1)
    rotation = next((s["rotation"] for s in stream.get("side_data_list", []) if "rotation" in s),
                    stream.get("tags", {}).get("rotate", 0))
    if round(float(rotation) / 90) % 2:
        w, h, ratio = h, w, 1 / ratio
    duration = stream.get("duration") or info["format"].get("duration")
    return {"stream": stream["index"], "width": w, "height": h,
            "ratio": f"{ratio.numerator}:{ratio.denominator}", "shape": float(ratio),
            "duration": float(duration) if duration and duration != "N/A" else None,
            "has_audio": int(any(s["codec_type"] == "audio" for s in info["streams"])),
            "created": info["format"].get("tags", {}).get("creation_time")}

def jpeg(frame, width):
    h, w = frame.shape[:2]
    small = cv2.resize(frame, (width, max(1, round(h * width / w))), interpolation=cv2.INTER_AREA)
    return cv2.imencode(".jpg", small)[1].tobytes()

def square(frame):
    """Letterbox to FRAME_SIZE x FRAME_SIZE, the same framing the video path gets from ffmpeg."""
    h, w = frame.shape[:2]
    s = FRAME_SIZE / max(h, w)
    small = cv2.resize(frame, (max(1, round(w * s)), max(1, round(h * s))), interpolation=cv2.INTER_AREA)
    out = np.zeros((FRAME_SIZE, FRAME_SIZE, 3), np.uint8)
    y, x = (FRAME_SIZE - small.shape[0]) // 2, (FRAME_SIZE - small.shape[1]) // 2
    out[y:y + small.shape[0], x:x + small.shape[1]] = small
    return out

def frontal(face, relaxed=False):
    """YuNet landmarks: eyes at 4-7, nose at 8-9. Side and back-of-head views fail this."""
    w = face[2]
    eyes, nose = (0.16, 0.30) if relaxed else (0.28, 0.18)
    return abs(face[6] - face[4]) / w > eyes and abs(face[8] - (face[4] + face[6]) / 2) / w < nose

class Matcher:
    def __init__(self):
        self.detector = cv2.FaceDetectorYN.create(str(YUNET),
                                                  "", (FRAME_SIZE, FRAME_SIZE), 0.85)
        self.recognizer = cv2.FaceRecognizerSF.create(str(SFACE), "")

    def faces_in(self, frame, photo=False):
        """Usable faces in a frame as (feature, aligned crop, front-facing?, size in px). Heavy; safe to run in threads."""
        self.detector.setInputSize((frame.shape[1], frame.shape[0]))
        _, faces = self.detector.detect(frame)
        found = []
        for face in sorted(faces if faces is not None else [], key=lambda f: -f[-1]):
            # Low-confidence and non-frontal faces split one person into many groups.
            if min(face[2:4]) < 24 or face[-1] < 0.9 or not frontal(face, photo):
                continue
            crop = self.recognizer.alignCrop(frame, face)
            feature = self.recognizer.feature(crop).flatten()
            feature /= max(np.linalg.norm(feature), 1e-8)
            found.append((feature, crop, frontal(face), float(min(face[2:4]))))
        return found

    def index_frame(self, frame, db, video_id, photo=False, found=None):
        """Store every usable face of this frame. Grouping into people happens later, in cluster()."""
        for feature, crop, front, size in self.faces_in(frame, photo) if found is None else found:
            db.execute("INSERT INTO face VALUES(?,?,?,?,?)",
                       (video_id, feature.tobytes(), size, int(front), jpeg(crop, 80)))

def add_row(db, path, stat, kind, w, h, ratio, shape, duration, has_audio, created):
    db.execute("DELETE FROM video WHERE path=?", (str(path),))
    return db.execute(
        "INSERT INTO video(path,size,stamp,width,height,ratio,duration,kind,bucket,has_audio,created)"
        " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        (str(path), stat.st_size, stat.st_mtime_ns, w, h, ratio, duration, kind,
         bucket(shape, 1, ratio), has_audio, capture_date(created, stat.st_mtime))).lastrowid

_local = threading.local()

def load_photo(path):
    """Everything slow about a photo (decode, thumbnail, face search). No database access: runs in worker threads."""
    if not hasattr(_local, "matcher"):
        _local.matcher = Matcher()
    with Image.open(path) as im:
        exif = im.getexif()
        created = exif.get_ifd(0x8769).get(36867) or exif.get(306)  # DateTimeOriginal, else DateTime
        w, h = im.size
        if exif.get(274, 1) in (5, 6, 7, 8):
            w, h = h, w  # phone photos store rotation in EXIF
        im.draft("RGB", (PHOTO_SIZE, PHOTO_SIZE))  # JPEG: decode at reduced size, several times faster
        im = ImageOps.exif_transpose(im).convert("RGB")
        frame = cv2.cvtColor(np.asarray(im), cv2.COLOR_RGB2BGR)
    thumb = jpeg(frame, 120)
    long_side = max(frame.shape[:2])
    if long_side > PHOTO_SIZE:
        frame = cv2.resize(frame, (round(frame.shape[1] * PHOTO_SIZE / long_side), round(frame.shape[0] * PHOTO_SIZE / long_side)), interpolation=cv2.INTER_AREA)
    return w, h, created, thumb, _local.matcher.faces_in(frame, photo=True)

def save_photo(db, matcher, path, stat, loaded):
    w, h, created, thumb, found = loaded
    ratio = Fraction(w, h)
    vid = add_row(db, path, stat, "photo", w, h, f"{ratio.numerator}:{ratio.denominator}", w / h, None, None, created)
    db.execute("UPDATE video SET thumbnail=? WHERE id=?", (thumb, vid))
    matcher.index_frame(None, db, vid, photo=True, found=found)

def analyze_video(db, matcher, path, stat, stop):
    info = probe(path)
    vid = add_row(db, path, stat, "video", info["width"], info["height"], info["ratio"], info["shape"],
                  info["duration"], info["has_audio"], info["created"])
    filters = (r"select=isnan(prev_selected_t)+gte(t-prev_selected_t\,2),"
               "scale=640:640:force_original_aspect_ratio=decrease:reset_sar=1,pad=640:640:(ow-iw)/2:(oh-ih)/2")
    cmd = ["ffmpeg", "-nostdin", "-v", "error", "-i", str(path), "-map", f"0:{info['stream']}",
           "-vf", filters, "-fps_mode", "vfr", "-pix_fmt", "bgr24", "-f", "rawvideo", "pipe:1"]
    count, dark = 0, False
    scale = FRAME_SIZE / max(info["width"], info["height"])   # the frame is letterboxed: measure only the picture
    cw, ch = max(1, round(info["width"] * scale)), max(1, round(info["height"] * scale))
    x0, y0 = (FRAME_SIZE - cw) // 2, (FRAME_SIZE - ch) // 2
    sharp, bright = [], []
    with TemporaryFile() as errors, subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=errors, creationflags=FLAGS) as proc:
        try:
            while not stop.is_set():
                data = proc.stdout.read(FRAME_SIZE ** 2 * 3)
                if not data:
                    break
                frame = np.frombuffer(data, np.uint8).reshape(FRAME_SIZE, FRAME_SIZE, 3)
                if count == 0 or (count == 1 and dark):  # many phone clips open on a black frame
                    db.execute("UPDATE video SET thumbnail=? WHERE id=?", (jpeg(frame, 120), vid))
                    dark = frame.mean() < 16
                gray = cv2.cvtColor(frame[y0:y0 + ch, x0:x0 + cw], cv2.COLOR_BGR2GRAY)
                sharp.append(cv2.Laplacian(gray, cv2.CV_64F).var())
                bright.append(gray.mean())
                matcher.index_frame(frame, db, vid)
                count += 1
            if stop.is_set():
                raise InterruptedError("Scan stopped")
            if proc.wait() or not count:
                errors.seek(0)
                raise ValueError(errors.read(500).decode(errors="replace") or "No readable frames")
        finally:
            proc.kill()
    db.execute("UPDATE video SET sharp=?, bright=? WHERE id=?",
               (float(np.median(sharp)), float(np.mean(bright)), vid))

def quality_issue(sharp, bright):
    """'dark', 'blurry' or None. Photos (no measurement) and unmeasured files are never flagged."""
    if bright is not None and bright < LOW_BRIGHT:
        return "dark"
    if sharp is not None and sharp < LOW_SHARP:
        return "blurry"
    return None

def fingerprint(path):
    """Same size + first, middle and last 64 KB: identical copies match, different files practically never."""
    size = path.stat().st_size
    h = hashlib.sha1(str(size).encode())
    with open(path, "rb") as f:
        for at in (0, max(0, size // 2 - 32768), max(0, size - 65536)):
            f.seek(at)
            h.update(f.read(65536))
    return h.hexdigest()

def fingerprint_new(db, report, stop):
    rows = db.execute("SELECT id,path FROM video WHERE fingerprint IS NULL").fetchall()
    if not rows:
        return
    report(f"Checking {len(rows)} files for duplicates")
    def one(row):
        try:
            return row["id"], fingerprint(Path(row["path"]))
        except OSError:
            return row["id"], None
    with ThreadPoolExecutor(min(8, os.cpu_count() or 2)) as pool, db:
        for vid, fp in pool.map(one, rows):
            if stop.is_set():
                break
            db.execute("UPDATE video SET fingerprint=? WHERE id=?", (fp, vid))

def drop_duplicates(db, ids):
    """(kept ids, [(dropped path, kept path)]). Of identical files the one with the shortest name stays
    ('DSC001.JPG' over 'DSC001 (1).JPG'); ties go to the first path."""
    rows = {r["id"]: r for r in db.execute("SELECT id,path,fingerprint FROM video WHERE id IN (%s)" % ",".join("?" * len(ids)), ids)} if ids else {}
    best = {}
    for vid in ids:
        fp = rows[vid]["fingerprint"]
        if fp and (fp not in best or (len(Path(rows[vid]["path"]).name), rows[vid]["path"]) < (len(Path(rows[best[fp]]["path"]).name), rows[best[fp]]["path"])):
            best[fp] = vid
    kept, dropped = [], []
    for vid in ids:
        fp = rows[vid]["fingerprint"]
        if fp and best[fp] != vid:
            dropped.append((rows[vid]["path"], rows[best[fp]]["path"]))
        else:
            kept.append(vid)
    return kept, dropped

def drop_low_quality(db, ids):
    """(kept ids, [(path, 'dark'|'blurry')])."""
    rows = {r["id"]: r for r in db.execute("SELECT id,path,sharp,bright FROM video WHERE id IN (%s)" % ",".join("?" * len(ids)), ids)} if ids else {}
    kept, bad = [], []
    for vid in ids:
        why = quality_issue(rows[vid]["sharp"], rows[vid]["bright"])
        (bad.append((rows[vid]["path"], why)) if why else kept.append(vid))
    return kept, bad

def scan(folder, report, stop, skip=None, settle=0):
    """Index new and changed files. Top-level folders where skip(name) is true are left out:
    by default the platform folders sort() copies into, so copies are never indexed as originals."""
    from contextlib import closing
    skip = skip or is_sort_output
    matcher = Matcher()
    issues = []
    paths = []
    def walk_error(error):
        issues.append(str(error))
    for root, dirs, files in os.walk(folder, onerror=walk_error):
        if Path(root) == Path(folder):
            dirs[:] = [d for d in dirs if not skip(d) and not (Path(root) / d / OUTPUT_MARK).exists()]
        dirs.sort()
        paths.extend(Path(root) / f for f in sorted(files) if Path(f).suffix.lower() in VIDEO_TYPES | PHOTO_TYPES)
    if settle:  # a file still being copied in is left for the next round
        paths = [p for p in paths if time.time() - p.stat().st_mtime > settle]
    with closing(connect(folder)) as db:
        old = {r["path"]: (r["size"], r["stamp"]) for r in db.execute("SELECT path,size,stamp FROM video")}
        changed = False
        if not issues:
            gone = old.keys() - set(map(str, paths))
            changed = bool(gone)
            with db:
                db.executemany("DELETE FROM video WHERE path=?", ((p,) for p in gone))
        # Photos are decoded and searched for faces in worker threads a few steps ahead of the database writes.
        pool, ahead = ThreadPoolExecutor(min(8, os.cpu_count() or 2)), {}
        for i, path in enumerate(paths, 1):
            if stop.is_set():
                break
            for later in paths[i - 1:i + 15]:
                if later not in ahead and later.suffix.lower() in PHOTO_TYPES:
                    try:
                        st = later.stat()
                    except OSError:
                        continue
                    if old.get(str(later)) != (st.st_size, st.st_mtime_ns):
                        ahead[later] = pool.submit(load_photo, later)
            report(f"Scanning {i} of {len(paths)}    {path.name}")
            try:
                st = path.stat()
                if old.get(str(path)) != (st.st_size, st.st_mtime_ns):
                    changed = True
                    with db:
                        if path.suffix.lower() in PHOTO_TYPES:
                            save_photo(db, matcher, path, st, ahead.pop(path).result())
                        else:
                            analyze_video(db, matcher, path, st, stop)
            except InterruptedError:
                break
            except Exception as exc:
                with db:
                    db.execute("DELETE FROM video WHERE path=?", (str(path),))
                issues.append(f"{path.name} — {exc}")
        pool.shutdown(wait=False, cancel_futures=True)
        if not stop.is_set():
            if changed or not db.execute("SELECT count(*) FROM person").fetchone()[0]:
                report("Grouping faces into people")
                cluster(db)
            with db:
                db.execute("DELETE FROM person WHERE pinned=0 AND id NOT IN (SELECT person FROM appearance)")
            fingerprint_new(db, report, stop)
    return issues

def cluster(db):
    """Group every stored face into people, all at once. A face joins the group whose AVERAGE face is closest
    (at least CLUSTER_T); that cannot drift the way chaining from one face to the next does. Groups made by
    the user (pinned) are left alone and absorb new faces that match them."""
    rows = db.execute("SELECT rowid, video, feature, size, front FROM face WHERE size>=?", (CLUSTER_MIN,)).fetchall()
    pinned = {r["id"]: [np.frombuffer(r["feature"], np.float32)] for r in
              db.execute("SELECT id, feature FROM person WHERE pinned=1 AND feature IS NOT NULL")}
    for r in db.execute("SELECT person, feature FROM exemplar WHERE person IN (SELECT id FROM person WHERE pinned=1)"):
        pinned[r["person"]].append(np.frombuffer(r["feature"], np.float32))
    members, sums, centroids = [], [], np.zeros((0, 128), np.float32)
    if rows:
        feats = np.frombuffer(b"".join(r["feature"] for r in rows), np.float32).reshape(len(rows), -1)
        sizes = np.array([r["size"] for r in rows])
        front = np.array([bool(r["front"]) for r in rows])
        centroids = np.zeros((len(rows), feats.shape[1]), np.float32)
        count = 0
        def unit(v):
            return v / max(float(np.linalg.norm(v)), 1e-8)
        for i in np.argsort(-sizes):                          # biggest, clearest faces start the groups
            if not front[i]:
                continue
            k = int(np.argmax(centroids[:count] @ feats[i])) if count else -1
            if k >= 0 and float(centroids[k] @ feats[i]) >= CLUSTER_T:
                members[k].append(i)
                if len(members[k]) <= CENTROID_FACES:  # later, blurrier faces join but must not pull the average
                    sums[k] += feats[i]; centroids[k] = unit(sums[k])
            else:
                sums.append(feats[i].copy()); members.append([i]); centroids[count] = feats[i]; count += 1
        while count > 1:                                      # fold groups that are really one person
            sim = centroids[:count] @ centroids[:count].T
            np.fill_diagonal(sim, -1)
            a, b = np.unravel_index(int(np.argmax(sim)), sim.shape)
            if sim[a, b] < MERGE_T:
                break
            a, b = min(a, b), max(a, b)
            sums[a] += sums[b]; members[a] += members[b]; centroids[a] = unit(sums[a])
            del sums[b], members[b]
            centroids[b:count - 1] = centroids[b + 1:count]; count -= 1
        for i in np.argsort(-sizes):                          # side views only join a group that already exists
            if front[i] or not count:
                continue
            k = int(np.argmax(centroids[:count] @ feats[i]))
            if float(centroids[k] @ feats[i]) >= CLUSTER_T:
                members[k].append(i)
    with db:
        auto = "SELECT id FROM person WHERE pinned=0"
        db.execute(f"DELETE FROM appearance WHERE person IN ({auto})")
        db.execute(f"DELETE FROM person WHERE id IN ({auto})")
        for k, group in enumerate(members):
            videos = {rows[i]["video"] for i in group}
            centroid = unit(sums[k])
            owner = next((pid for pid, refs in pinned.items() if max(float(r @ centroid) for r in refs) >= CLUSTER_T), None)
            if owner is None:
                best = max((i for i in group if front[i]), key=lambda i: sizes[i])
                crop = db.execute("SELECT crop FROM face WHERE rowid=?", (rows[best]["rowid"],)).fetchone()[0]
                owner = db.execute("INSERT INTO person(portrait,feature,pinned) VALUES(?,?,0)",
                                   (crop, centroid.astype(np.float32).tobytes())).lastrowid
                db.execute("UPDATE person SET name=? WHERE id=?", (f"Person {owner:02}", owner))
            db.executemany("INSERT OR IGNORE INTO appearance VALUES(?,?)", ((v, owner) for v in videos))

def where(people=(), preset="all", ratio=None, orientation=None, kind=None, min_res=None,
          min_len=None, max_len=None, audio=None, count=None, since=None, until=None, name=None, feeling=None):
    """SQL WHERE clause over table `video` for the filters given. People are AND-ed."""
    terms, args = [], []
    def add(term, *values):
        terms.append(term)
        args.extend(values)
    for pid in people:
        add("video.id IN (SELECT video FROM appearance WHERE person=?)", pid)
    shapes = PRESETS[preset][1]
    if shapes:
        add("bucket IN (" + ",".join("?" * len(shapes)) + ")", *shapes)
    if ratio:
        add("bucket=?", ratio)
    if orientation:
        add({"portrait": "width<height", "landscape": "width>height", "square": "width=height"}[orientation])
    if kind:
        add("kind=?", kind)
    if min_res:
        add("min(width,height)>=?", min_res)
    if min_len is not None:
        add("duration>=?", min_len)
    if max_len is not None:
        add("duration<=?", max_len)
    if audio is not None:
        add("has_audio=?", int(audio))
    if count:
        n = "(SELECT count(*) FROM appearance WHERE video=video.id)"
        add({"none": f"{n}=0", "solo": f"{n}=1", "group": f"{n}>=2"}[count])
    if since:
        add("created>=?", since)
    if until:
        add("created<=?", until + " 99")  # a bare date includes that whole day
    if name:
        add("path LIKE ?", f"%{name}%")
    if feeling:   # a confirmed mood tag of that name: found by feelings.py or added by hand
        add("video.path IN (SELECT path FROM media_tag WHERE kind='mood' AND state='confirmed' AND name=?)", feeling)
    return (" WHERE " + " AND ".join(terms)) if terms else "", args

NAMES = "(SELECT group_concat(p.name, ', ') FROM person p JOIN appearance a ON p.id=a.person WHERE a.video=video.id) names"

def merge(db, source, target):
    """Fold person `source` into `target`, keeping its faces as examples for future matches."""
    with db:
        db.execute("INSERT OR IGNORE INTO exemplar SELECT ?,feature FROM person WHERE id=?", (target, source))
        db.execute("INSERT OR IGNORE INTO exemplar SELECT ?,feature FROM exemplar WHERE person=?", (target, source))
        db.execute("INSERT OR IGNORE INTO appearance SELECT video,? FROM appearance WHERE person=?", (target, source))
        db.execute("DELETE FROM appearance WHERE person=?", (source,))
        db.execute("DELETE FROM person WHERE id=?", (source,))
        db.execute("UPDATE person SET pinned=1 WHERE id=?", (target,))

def reference_feature(matcher, image):
    """Face fingerprint and aligned crop of the biggest face in a photo, or None when there is no face."""
    with Image.open(image) as im:
        frame = cv2.cvtColor(np.asarray(ImageOps.exif_transpose(im).convert("RGB")), cv2.COLOR_RGB2BGR)
    sq = square(frame)
    _, faces = matcher.detector.detect(sq)
    if faces is None:
        return None
    face = max(faces, key=lambda f: f[2] * f[3])
    crop = matcher.recognizer.alignCrop(sq, face)
    feature = matcher.recognizer.feature(crop).flatten()
    return feature / max(np.linalg.norm(feature), 1e-8), crop

def match_reference(db, images, name, threshold=MATCH_FACE):
    """Compare the face in each reference photo with every stored face; every file with a close face goes to
    person `name`. Raises ValueError(photo) when a reference photo has no usable face."""
    m = Matcher()
    refs = []
    for image in images:
        got = reference_feature(m, image)
        if got is None:
            raise ValueError(str(image))
        refs.append(got)
    rows = db.execute("SELECT video, feature FROM face").fetchall()
    if not rows:
        return {"best": None}
    stored = np.frombuffer(b"".join(r["feature"] for r in rows), np.float32).reshape(len(rows), -1)
    scores = (stored @ np.stack([f for f, _ in refs]).T).max(axis=1)
    best = {}
    for r, sc in zip(rows, scores):
        best[r["video"]] = max(best.get(r["video"], -1.0), float(sc))
    hits = [v for v, sc in best.items() if sc >= threshold]
    if not hits:
        return {"best": round(max(best.values()), 2)}
    with db:
        for r in db.execute("SELECT id FROM person WHERE lower(name)=lower(?)", (name,)).fetchall():
            db.execute("DELETE FROM appearance WHERE person=?", (r["id"],))
            db.execute("DELETE FROM person WHERE id=?", (r["id"],))
        pid = db.execute("INSERT INTO person(name,portrait,feature,pinned) VALUES(?,?,?,1)",
                         (name, jpeg(refs[0][1], 80), refs[0][0].tobytes())).lastrowid
        for feature, _ in refs[1:]:
            db.execute("INSERT OR IGNORE INTO exemplar VALUES(?,?)", (pid, feature.tobytes()))
        db.executemany("INSERT INTO appearance VALUES(?,?)", ((v, pid) for v in hits))
    return {"person": pid, "files": len(hits), "threshold": threshold, "weakest": round(min(best[v] for v in hits), 2)}

def person_folder(pid, name):
    safe = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name or "").strip(" .")[:72]
    default = f"Person {pid:02}"
    return default + (f" - {safe}" if safe and safe != default else "")

def export_file(source, directory, link=False):
    """Copy (or hard-link) without ever overwriting: name clashes get ' (2)', ' (3)' suffixes."""
    directory.mkdir(parents=True, exist_ok=True)
    with source.open("rb") as src:
        for n in range(1, 1000000):
            target = directory / (source.name if n == 1 else f"{source.stem} ({n}){source.suffix}")
            if link:
                try:
                    os.link(source, target)
                    return target
                except FileExistsError:
                    continue
                except OSError:  # other drive, or a filesystem without hard links: copy instead
                    link = False
            try:
                dst = target.open("xb")
            except FileExistsError:
                continue
            try:
                with dst:
                    shutil.copyfileobj(src, dst, length=1024*1024)
            except BaseException:
                target.unlink(missing_ok=True)
                raise
            return target
    raise OSError("Too many files with the same name")

def export(db, ids, base, by="ratio", only=(), link=False, report=lambda msg: None):
    """Put files under base/[person]/[feeling]/[ratio]/. `by`: any of 'person', 'feeling', 'ratio' joined with '/'.
    With `only`, person folders are limited to those people; files with nobody go to 'No people'.
    A file with two feelings is copied into both folders; one with none goes to 'No feeling found'."""
    base = base.resolve()
    done, issues = [], []
    for i, vid in enumerate(ids, 1):
        row = db.execute("SELECT path,bucket FROM video WHERE id=?", (vid,)).fetchone()
        report(f"Exporting {i} of {len(ids)}    {Path(row['path']).name}")
        folders = [None]
        if "person" in by:
            people = db.execute("SELECT p.id,p.name FROM person p JOIN appearance a ON p.id=a.person "
                                "WHERE a.video=? ORDER BY p.id", (vid,)).fetchall()
            folders = [person_folder(p["id"], p["name"]) for p in people if not only or p["id"] in only] or ["No people"]
        feelings = [None]
        if "feeling" in by:
            feelings = [t["name"] for t in db.execute(
                "SELECT DISTINCT name FROM media_tag WHERE path=? AND kind='mood' AND state='confirmed' AND name IN (%s) ORDER BY name"
                % ",".join("?" * len(FEELINGS)), (row["path"], *FEELINGS))] or ["No feeling found"]
        for folder in folders:
            for feeling in feelings:
                target_dir = base / (folder or "") / (feeling or "") / (row["bucket"].replace(":", "x") if "ratio" in by else "")
                try:
                    if not target_dir.resolve().is_relative_to(base):
                        raise OSError("Output folder points outside the chosen destination")
                    done.append(str(export_file(Path(row["path"]), target_dir, link)))
                except OSError as exc:
                    issues.append(f"{row['path']} — {exc}")
    return done, issues

# Platform folders for sort(): folder name -> (other names it goes by, shapes it takes as-is).
# Shapes are defaults; rules given in chat replace or extend them.
PLATFORMS = {
    "instagram": (("insta", "ig"), ("9:16", "4:5", "1:1")),
    "facebook": (("fb",), ("9:16", "4:5", "1:1", "16:9")),
    "youtube": (("yt",), ("16:9", "9:16")),
    "tiktok": (("tt",), ("9:16",)),
    "linkedin": ((), ("1:1", "4:5", "16:9")),
}
ALL_PLATFORMS = "all platforms"

def platform_key(name):
    """'Instagram', 'insta', 'IG' -> 'instagram'; anything else -> None."""
    n = re.sub(r"[\s_\-]+", "", name.lower())
    for key, (aliases, _) in PLATFORMS.items():
        if n == key or n in aliases:
            return key
    return None

def is_sort_output(name, custom=()):
    """A platform folder, a combined one sort() makes ('instagram + facebook', 'all platforms'), or 'edited'."""
    name = name.strip().lower()
    if name in (ALL_PLATFORMS, "edited"):   # "edited": where finished posts are rendered
        return True
    return all(platform_key(p) or p.strip() in custom for p in name.split("+"))

def sort_plan(db, ids, platforms):
    """platforms: {folder name: shapes}, in order. Each file goes to ONE folder: the platform it fits,
    'a + b' when it fits several, 'all platforms' when it fits every one of 3 or more.
    Returns ({folder name: [ids]}, [ids that fit no platform])."""
    groups, misfits = {}, []
    names = list(platforms)
    for vid in ids:
        shape, w, h = db.execute("SELECT bucket,width,height FROM video WHERE id=?", (vid,)).fetchone()
        # a custom shape such as 45:8 matches anything within TOLERANCE of it, not only the exact ratio
        fits = [n for n in names if shape in platforms[n] or any(fits_shape(w, h, s) for s in platforms[n])]
        if not fits:
            misfits.append(vid)
            continue
        if len(fits) == 1:
            target = fits[0]
        elif len(fits) == len(names) and len(names) >= 3:
            target = ALL_PLATFORMS
        else:
            target = " + ".join(fits)
        groups.setdefault(target, []).append(vid)
    return groups, misfits

def _sha256(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()

def already_copied(source, directory):
    """True when a file with the same bytes is already in `directory`, under the same name or the
    ' (2)', ' (3)' name export_file gave it. Same name with different bytes is NOT a copy."""
    if not directory.is_dir():
        return False
    size = source.stat().st_size
    pattern = re.compile(re.escape(source.stem) + r"( \(\d+\))?" + re.escape(source.suffix) + "$")
    same_size = [p for p in directory.iterdir() if pattern.match(p.name) and p.is_file() and p.stat().st_size == size]
    if not same_size:
        return False
    digest = _sha256(source)
    return any(_sha256(p) == digest for p in same_size)
