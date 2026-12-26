"""Feelings: what the faces in a photo or clip seem to show, and how lively a clip is. Found on this PC, nothing is uploaded.

python sorter/cli.py feelings <folder> [--no-energy]

Two sources, both written as ordinary mood tags (origin "auto") that the filters, the sort and the planner already read:
  * Happy, Surprised, Sad, Angry: the FER+ model looks at the face pictures the scan already stored (no file is re-read).
    A file gets a feeling when that feeling is at least FACE_MIN of what its faces show on average.
  * Excited, Calm: how loud and how busy a clip is, compared with the OTHER clips in this folder. Clips with no clear
    face still get these. It needs MIN_COMPARE videos to compare, so a small folder gets none.
A tag you added yourself is never replaced, and a tag you removed by hand comes back at the next run.
Feelings are a best guess from faces and sound, not a measurement of how anyone felt.
"""
import hashlib
import subprocess

import cv2
import numpy as np

import library

MODEL = library.HERE / "models" / "emotion-ferplus-8.onnx"   # onnx/models, Apache-2.0
MODEL_SIZE = 35_040_571
MODEL_SHA256 = "a2a2ba6a335a3b29c21acb6272f962bd3d47f84952aaffa03b60986e04efa61c"
CLASSES = ("neutral", "happiness", "surprise", "sadness", "anger", "disgust", "fear", "contempt")   # the model's output order
FROM_FACE = {"happiness": "Happy", "surprise": "Surprised", "sadness": "Sad", "anger": "Angry"}
FEELINGS = library.FEELINGS
FACE_MIN = 0.35        # average share of a feeling over a file's faces
MAX_FACES = 24         # per file: enough to be steady, keeps a thousand-file folder quick
MIN_COMPARE = 8        # Excited and Calm are relative: compare at least this many videos
BUSY, QUIET = 0.75, 0.25
SECONDS = 90           # of each video: the start is enough to tell a lively clip from a quiet one

def ready():
    """The model file is there and is the one this code was written for."""
    if not MODEL.is_file() or MODEL.stat().st_size != MODEL_SIZE:
        return False
    return hashlib.sha256(MODEL.read_bytes()).hexdigest() == MODEL_SHA256

def softmax(row):
    e = np.exp(row - np.max(row))
    return e / e.sum()

def face_probs(net, jpeg_bytes):
    """The 8 feeling shares (they add to 1) for one stored face picture, or None if it cannot be read."""
    gray = cv2.imdecode(np.frombuffer(jpeg_bytes, np.uint8), cv2.IMREAD_GRAYSCALE)
    if gray is None:
        return None
    net.setInput(cv2.resize(gray, (64, 64), interpolation=cv2.INTER_AREA).astype(np.float32).reshape(1, 1, 64, 64))
    return softmax(net.forward().flatten())

def face_feelings(mean_probs):
    """Names to tag a file with, from the average of its faces' shares (a sequence in CLASSES order)."""
    return [name for cls, name in FROM_FACE.items() if mean_probs[CLASSES.index(cls)] >= FACE_MIN]

def clip_energy(path, seconds=SECONDS):
    """(loudness in dBFS of the loud parts, how much the picture changes 0-1). Either is None when it cannot be measured."""
    flags = library.FLAGS
    pcm = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-t", str(seconds), "-i", str(path), "-vn", "-ac", "1",
                          "-ar", "8000", "-f", "s16le", "pipe:1"], capture_output=True, creationflags=flags).stdout
    loud = None
    win = 4000   # half a second
    if len(pcm) // 2 >= 2 * win:
        x = np.frombuffer(pcm[: len(pcm) // 2 * 2], np.int16).astype(np.float32) / 32768
        n = len(x) // win
        rms = np.sqrt((x[: n * win].reshape(n, win) ** 2).mean(axis=1))
        loud = float(20 * np.log10(max(np.percentile(rms, 90), 1e-5)))   # the loud part: pauses between words do not count
    w, h = 64, 36
    raw = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-t", str(seconds), "-i", str(path), "-an",
                          "-vf", f"fps=2,scale={w}:{h},format=gray", "-f", "rawvideo", "pipe:1"],
                         capture_output=True, creationflags=flags).stdout
    frames = len(raw) // (w * h)
    motion = None
    if frames >= 3:
        f = np.frombuffer(raw[: frames * w * h], np.uint8).reshape(frames, w * h).astype(np.float32)
        motion = float(np.abs(np.diff(f, axis=0)).mean() / 255)
    return loud, motion

def _rank(values, v):
    """Share of the measured values below v (0 = lowest, 1 = highest)."""
    return sum(x < v for x in values) / max(len(values) - 1, 1)

def energy_tags(measures):
    """measures: {key: (loud, motion)}. Returns {key: 'Excited' | 'Calm'} for the clips at the busy and quiet ends."""
    usable = {k: m for k, m in measures.items() if m[0] is not None or m[1] is not None}
    if len(usable) < MIN_COMPARE:
        return {}
    louds = [m[0] for m in usable.values() if m[0] is not None]
    moves = [m[1] for m in usable.values() if m[1] is not None]
    tags = {}
    for k, (loud, move) in usable.items():
        ranks = ([_rank(louds, loud)] if loud is not None and len(louds) >= MIN_COMPARE else []) + \
                ([_rank(moves, move)] if move is not None and len(moves) >= MIN_COMPARE else [])
        if not ranks:
            continue
        score = sum(ranks) / len(ranks)
        if score >= BUSY:
            tags[k] = "Excited"
        elif score <= QUIET:
            tags[k] = "Calm"
    return tags

def analyse(db, report=lambda msg: None, stop=None, energy=True):
    """Tag every file in this library. Returns counts. Raises ValueError when the model is missing."""
    rows = db.execute("SELECT id,path,kind FROM video").fetchall()
    result = {"files": len(rows), "with_faces": 0, "tagged": 0, "by_feeling": {}, "videos_compared": 0, "notes": []}
    found = {}   # path -> set of feelings
    if ready():
        net = cv2.dnn.readNetFromONNX(str(MODEL))
        for n, r in enumerate(rows, 1):
            if stop is not None and stop.is_set():
                raise InterruptedError("Stopped")
            report(f"Reading faces: {n} of {len(rows)}")
            crops = [c[0] for c in db.execute("SELECT crop FROM face WHERE video=? LIMIT ?", (r["id"], MAX_FACES))]
            probs = [p for p in (face_probs(net, c) for c in crops) if p is not None]
            if probs:
                result["with_faces"] += 1
                names = face_feelings(np.mean(probs, axis=0))
                if names:
                    found[r["path"]] = set(names)
    else:
        result["notes"].append("The face-emotion model is missing (sorter/models/emotion-ferplus-8.onnx), "
                               "so only Excited and Calm were worked out.")
    if energy:
        videos = [r for r in rows if r["kind"] == "video"]
        with db:
            for n, r in enumerate(videos, 1):
                if db.execute("SELECT loud IS NOT NULL OR motion IS NOT NULL FROM video WHERE id=?", (r["id"],)).fetchone()[0]:
                    continue
                if stop is not None and stop.is_set():
                    raise InterruptedError("Stopped")
                report(f"Listening and watching: {n} of {len(videos)}")
                try:
                    loud, move = clip_energy(r["path"])
                except OSError:
                    continue
                # -200 marks "measured, nothing to hear": the clip is not measured again next time
                db.execute("UPDATE video SET loud=?, motion=? WHERE id=?", (loud if loud is not None else -200.0, move, r["id"]))
        measures = {r["path"]: ((None if m["loud"] == -200.0 else m["loud"]), m["motion"])
                    for r in videos
                    for m in [db.execute("SELECT loud,motion FROM video WHERE id=?", (r["id"],)).fetchone()]
                    if m["loud"] is not None or m["motion"] is not None}
        result["videos_compared"] = len(measures)
        for path, name in energy_tags(measures).items():
            found.setdefault(path, set()).add(name)
        if len(videos) and len(measures) < MIN_COMPARE:
            result["notes"].append(f"Excited and Calm compare clips with each other and need at least {MIN_COMPARE} videos.")
    with db:
        db.execute("DELETE FROM media_tag WHERE origin='auto' AND kind='mood' AND name IN (%s)" % ",".join("?" * len(FEELINGS)), FEELINGS)
        for path, names in found.items():
            for name in sorted(names):
                db.execute("INSERT OR IGNORE INTO media_tag(path,kind,name,start_ms,end_ms,state,origin) "
                           "VALUES(?, 'mood', ?, -1, -1, 'confirmed', 'auto')", (path, name))
    for names in found.values():
        for name in names:
            result["by_feeling"][name] = result["by_feeling"].get(name, 0) + 1
    result["tagged"] = len(found)
    return result
