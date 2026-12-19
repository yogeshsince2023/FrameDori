"""Setup check for the media-autofilter skill. Prints JSON; exit code 0 = ready, 1 = something to fix.

python scripts/doctor.py

Checks Python, FFmpeg (and the filters the skill uses), the face models, the speech package,
the library folder, then runs a real scan + sort plan + render on a generated 3-second clip.
"""
import json
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import threading

sys.path.insert(0, str(Path(__file__).resolve().parent))

checks = []

def check(name, fix):
    """Decorator: run the check now, record ok/detail; on failure keep the fix hint."""
    def run(fn):
        try:
            detail = fn()
            checks.append({"check": name, "ok": True, "detail": detail})
        except Exception as exc:
            checks.append({"check": name, "ok": False, "detail": f"{type(exc).__name__}: {exc}", "fix": fix})
    return run

@check("python", "Run setup again: uv installs Python 3.12 by itself.")
def _():
    if sys.version_info < (3, 10):
        raise RuntimeError(f"Python {platform.python_version()} is too old")
    return f"{platform.python_version()} at {sys.executable}"

@check("packages", "Run: uv sync --project <skill folder> --reinstall")
def _():
    import cv2, numpy, PIL, pillow_heif, faster_whisper
    return (f"opencv {cv2.__version__}, numpy {numpy.__version__}, pillow {PIL.__version__}, "
            f"pillow-heif {pillow_heif.__version__}, faster-whisper {faster_whisper.__version__}")

import library  # after the packages check, so a missing package is reported, not a crash

@check("ffmpeg", "Windows: winget install --id Gyan.FFmpeg -e, then open a new terminal. Mac: brew install ffmpeg")
def _():
    for tool in ("ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            raise RuntimeError(f"{tool} not found on PATH")
    version = subprocess.run(["ffmpeg", "-hide_banner", "-version"], capture_output=True, text=True,
                             creationflags=library.FLAGS).stdout.split("\n")[0]
    filters = subprocess.run(["ffmpeg", "-hide_banner", "-filters"], capture_output=True, text=True,
                             creationflags=library.FLAGS).stdout
    missing = [f for f in ("ass", "gblur", "loudnorm", "sidechaincompress", "amix")
               if f" {f} " not in filters]
    if missing:
        raise RuntimeError(f"{version} lacks filters: {', '.join(missing)}. Install a full build (Gyan.FFmpeg).")
    return f"{version} at {shutil.which('ffmpeg')}"

@check("face models", "The models/ folder inside scripts/ is missing or damaged: copy the skill folder again.")
def _():
    library.Matcher()
    return f"{library.YUNET.name}, {library.SFACE.name}"

@check("library folder", "Check that this user can write to the folder shown.")
def _():
    library.DATA.mkdir(parents=True, exist_ok=True)
    probe = library.DATA / ".write-test"
    probe.write_text("ok")
    probe.unlink()
    return str(library.DATA)

@check("speech model", "Not an error: the model downloads (about 150 MB) the first time captions are made.")
def _():
    cache = Path.home() / ".cache" / "huggingface" / "hub" / "models--Systran--faster-whisper-base"
    return "downloaded" if cache.is_dir() else "will download on first use"

@check("end-to-end", "Read the detail: it names the step that failed (speech, scan, sort or render).")
def _():
    import edit
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        raw = tmp / "raw"
        (raw / "instagram").mkdir(parents=True)
        (raw / "youtube").mkdir()
        clip = raw / "test clip.mp4"   # a space in the name, as real folders have
        made = subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=25:duration=3",
                               "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:v", "libx264",
                               "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", str(clip)],
                              capture_output=True, text=True, creationflags=library.FLAGS)
        if made.returncode:
            raise RuntimeError(f"making the test clip: {made.stderr.strip()[-300:]}")
        from faster_whisper import decode_audio
        if len(decode_audio(str(clip))) < 16000:   # the step captions use before the speech model
            raise RuntimeError("speech: audio decode returned too little sound")
        library.DATA = tmp / "data"   # keep the test library out of the real one
        issues = library.scan(raw, lambda msg: None, threading.Event())
        if issues:
            raise RuntimeError(f"scan: {issues}")
        from contextlib import closing
        with closing(library.connect(raw)) as db:
            rows = db.execute("SELECT id, bucket FROM video").fetchall()
            if [r["bucket"] for r in rows] != ["16:9"]:
                raise RuntimeError(f"scan: expected one 16:9 video, got {[tuple(r) for r in rows]}")
            groups, _ = library.sort_plan(db, [rows[0]["id"]], {"instagram": ("9:16",), "youtube": ("16:9",)})
            if groups != {"youtube": [rows[0]["id"]]}:
                raise RuntimeError(f"sort: wrong plan {groups}")
        job = tmp / "job"
        job.mkdir()
        (job / "plan.json").write_text(json.dumps({
            "source": str(clip), "shape": "9:16", "fit": "crop",
            "texts": [{"text": "Setup check", "start": 0, "end": 2, "at": "top"}],
            "music": {"file": str(clip), "volume": 0.2}}), encoding="utf-8")
        result = edit.render(job / "plan.json", raw / "edited" / "check.mp4")
        return f"audio decode, scan, sort and render OK ({result['pixels']}, {result['seconds']} s)"

ready = all(c["ok"] for c in checks)
print(json.dumps({"ready": ready, "system": f"{platform.system()} {platform.release()}", "checks": checks},
                 indent=1, ensure_ascii=False))
sys.exit(0 if ready else 1)
