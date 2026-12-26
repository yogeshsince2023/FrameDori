"""Join the shots of a shot plan into one video: what the plan from `shots` (or from the phone app) describes, made real.

python sorter/cli.py shots-render <folder> <plan.json> --out <file.mp4> [--dest 9:16] [--fit crop|blur] [--overwrite]

Every source video is only read. Each shot is cut and framed like edit.py render (crop aimed at the face, or the whole frame
on a blurred copy), the shots are joined in the plan's order, and the sound is levelled to -14 LUFS. The output is written
under a temporary name beside the target and renamed only after it passes its checks, so a failed or stopped render never
leaves a half-written file under the real name.
"""
from dataclasses import dataclass
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

import edit
import library
import shotplan

FPS = 30
MIN_SHOT_S = 0.5
NORM = "loudnorm=I=-14:TP=-1.5:LRA=11"   # streaming loudness, as Instagram/YouTube/TikTok expect (same as edit.py render)

@dataclass
class Cut:
    path: str
    name: str
    start: float
    length: float
    has_audio: bool
    fx: float = 0.5
    fy: float = 0.45
    aimed: bool = False

def pick_plan(doc, dest):
    """The one plan to render. With several plans in the file, --dest must say which."""
    plans = [p for p in doc.get("plans", []) if isinstance(p, dict)] if isinstance(doc, dict) else []
    names = [str(p.get("destination")) for p in plans]
    if dest is None:
        if len(plans) != 1:
            raise ValueError(f"This file has {len(plans)} plans ({', '.join(names)}); choose one with --dest.")
        plan = plans[0]
    else:
        plan = next((p for p in plans if p.get("destination") == dest), None)
        if plan is None:
            raise ValueError(f"No {dest} plan in this file (it has: {', '.join(names) or 'none'}).")
    if plan.get("destination") not in shotplan.DESTINATIONS:
        raise ValueError(f"Destination must be one of {', '.join(shotplan.DESTINATIONS)}.")
    if not isinstance(plan.get("shots"), list) or not plan["shots"]:
        raise ValueError("That plan has no shots.")
    return plan

def _problems(rep):
    found = [f"{kind}: {m}" for kind in ("missing", "ambiguous", "out_of_range", "invalid") for m in rep[kind]]
    return "; ".join(found[:5]) + (f"; and {len(found) - 5} more" if len(found) > 5 else "")

def plan_cuts(doc, folder, db, dest, fit, report):
    """Check the plan against this library, find every shot's file and cut times. Raises ValueError, never guesses."""
    if not isinstance(doc, dict) or doc.get("schema") != shotplan.SCHEMA:
        raise ValueError(f"Not a {shotplan.SCHEMA} file.")
    plan = pick_plan(doc, dest)
    one = {**doc, "plans": [plan]}   # a problem in another destination's plan must not stop this one
    rep = shotplan.check(one, folder, db)
    if "error" in rep:
        raise ValueError(rep["error"])
    if not rep["ok"]:
        raise ValueError("The plan does not fit the files in this folder (run shots-check for the full list): " + _problems(rep))
    by_path, by_name = shotplan.video_index(folder, db)
    probes, cuts = {}, []
    for n, shot in enumerate(plan["shots"], 1):
        _, _, duration_ms, path = shotplan.locate(shot, by_path, by_name)
        if path not in probes:
            probes[path] = library.probe(path)
        info = probes[path]
        end_ms = min(shot["out_ms"], duration_ms) if duration_ms else shot["out_ms"]
        length = (end_ms - shot["in_ms"]) / 1000
        if length < MIN_SHOT_S:
            raise ValueError(f"Shot {n} ({shot['source_name']}) is only {length:.1f} s once cut to the clip's length; "
                             f"fix the plan (shots-check shows where).")
        cut = Cut(path, shot["source_name"], shot["in_ms"] / 1000, length, bool(info["has_audio"]))
        if fit == "crop":
            report(f"looking for the face in shot {n} of {len(plan['shots'])}")
            try:
                face = edit.face_center(path, cut.start, cut.start + cut.length)
            except Exception:   # no OpenCV or no face model here: the crop is simply centred
                face = None
            if face:
                cut.fx, cut.fy, cut.aimed = float(face[0]), float(face[1]), True
        cuts.append(cut)
    return plan, cuts

def _cut_command(c, w, h, fit, dst):
    video = edit.frame_graph("0:v", "v", w, h, fit, c.fx, c.fy, f",fps={FPS},format=yuv420p")
    if c.has_audio:   # apad + atrim: every shot's sound is exactly as long as its picture, so the joins stay in sync
        audio = (f"[0:a]aresample=48000,aformat=channel_layouts=stereo,apad=whole_dur={c.length:.3f},"
                 f"atrim=0:{c.length:.3f},asetpts=PTS-STARTPTS[a]")
    else:
        audio = f"anullsrc=r=48000:cl=stereo,atrim=0:{c.length:.3f},asetpts=PTS-STARTPTS[a]"
    return ["ffmpeg", "-y", "-v", "error", "-ss", f"{c.start:.3f}", "-t", f"{c.length:.3f}", "-i", c.path,
            "-filter_complex", video + ";" + audio, "-map", "[v]", "-map", "[a]",
            "-c:v", "libx264", "-crf", "18", "-preset", "fast", "-pix_fmt", "yuv420p",
            "-c:a", "pcm_s16le", "-t", f"{c.length:.3f}", str(dst)]   # PCM: no AAC priming gap where shots meet

def _run(cmd, cwd=None):
    done = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace",
                          creationflags=library.FLAGS)
    if done.returncode:
        raise RuntimeError(f"ffmpeg failed: {done.stderr.strip()[-600:]}")

def render_plan(doc, folder, db, target, dest=None, fit="crop", overwrite=False, report=lambda msg: None, extras=None):
    """extras (reel.py uses it; None = join the shots as they are): {"music": {"file", "start" (seconds into the track),
    "volume" or None}, "sound": "music" | "mix", "captions_for": function(cuts, width, height) -> ASS text or None}.
    "music" drops the shots' own sound; "mix" keeps it and ducks the music under speech. Captions are burned in."""
    extras = extras or {}
    if fit not in ("crop", "blur"):
        raise ValueError("fit must be crop or blur")
    target = Path(target).resolve()
    if target.suffix.lower() != ".mp4":
        raise ValueError("The output file name must end in .mp4.")
    if target.exists() and not overwrite:
        raise ValueError(f"{target} already exists; add --overwrite to replace it.")
    plan, cuts = plan_cuts(doc, folder, db, dest, fit, report)
    if any(os.path.normcase(c.path) == os.path.normcase(str(target)) for c in cuts):
        raise ValueError("The output would overwrite one of the source videos; choose another --out.")
    w, h = edit.size_for(plan["destination"])
    total = sum(c.length for c in cuts)
    target.parent.mkdir(parents=True, exist_ok=True)
    need = int(total * 4e6 + 100e6)   # segments (high quality) + the joined file
    if shutil.disk_usage(target.parent).free < need:
        raise ValueError(f"Not enough free space next to {target}: this needs about {need // 1_000_000} MB.")
    any_audio = any(c.has_audio for c in cuts)
    work = Path(tempfile.mkdtemp(prefix=".framedori-render-", dir=target.parent))
    part = target.with_name(target.stem + ".part.mp4")
    try:
        names = []
        for n, c in enumerate(cuts, 1):
            report(f"cutting shot {n} of {len(cuts)}: {c.name}")
            seg = work / f"seg_{n:03}.mkv"
            _run(_cut_command(c, w, h, fit, seg))
            names.append(seg.name)
        (work / "list.txt").write_text("".join(f"file '{n}'\n" for n in names), encoding="utf-8")
        music, ass = extras.get("music"), None
        if extras.get("captions_for"):
            ass = extras["captions_for"](cuts, w, h)
            if ass:
                (work / "captions.ass").write_text(ass, encoding="utf-8")   # `ass=captions.ass` is read from `work`: no path to escape
        mixed = bool(music) and extras.get("sound") == "mix" and any_audio
        report("joining" + (", adding the music" if music else "") + (" and the captions" if ass else "")
               + (" and levelling the sound" if any_audio or music else ""))
        join = ["ffmpeg", "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", "list.txt"]
        graph = []
        if music:
            join += ["-ss", f"{music['start']:.3f}", "-i", music["file"]]
            vol = music.get("volume") or (0.18 if mixed else 0.8)
            bed = (f"[1:a]aresample=48000,aformat=channel_layouts=stereo,atrim=0:{total:.3f},asetpts=PTS-STARTPTS,volume={vol},"
                   f"afade=t=in:d=0.5,afade=t=out:st={max(total - 2, 0):.3f}:d={min(2, total):.3f}")
            graph.append(f"[0:a]asplit[o][k];{bed}[m];[m][k]sidechaincompress=threshold=0.03:ratio=8:attack=20:release=400[md];"
                         f"[o][md]amix=inputs=2:duration=first:normalize=0,{NORM}[a]" if mixed else f"{bed},{NORM}[a]")
        elif any_audio:
            graph.append(f"[0:a]{NORM}[a]")
        if ass:
            graph.append("[0:v]ass=captions.ass[v]")
        join += ["-filter_complex", ";".join(graph)] if graph else []
        join += ["-map", "[v]" if ass else "0:v", "-c:v", *(["libx264", "-crf", "18", "-preset", "fast", "-pix_fmt", "yuv420p"] if ass else ["copy"])]
        join += ["-map", "[a]", "-c:a", "aac", "-b:a", "192k"] if (music or any_audio) else ["-an"]
        _run(join + ["-movflags", "+faststart", str(part)], cwd=work)
        # a render that "succeeds" with a wrong or empty file must not pass silently
        got = library.probe(part)
        has_sound = bool(music) or any_audio
        if (got["width"], got["height"]) != (w, h) or abs(got["duration"] - total) > 0.5 + 0.05 * len(cuts) \
                or bool(got["has_audio"]) != has_sound:
            raise RuntimeError(f"Output check failed: {got['width']}x{got['height']}, {got['duration']:.1f} s, "
                               f"audio {bool(got['has_audio'])}; expected {w}x{h}, {total:.1f} s, audio {has_sound}")
        os.replace(part, target)
    finally:
        shutil.rmtree(work, ignore_errors=True)
        part.unlink(missing_ok=True)
    preview = target.with_name(target.stem + "_preview.jpg")
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", str(target), "-vf",
                    f"fps=4/{total:.3f},scale=-2:480,tile=4x1:padding=6", "-frames:v", "1", str(preview)],
                   capture_output=True, creationflags=library.FLAGS)
    silent = [c.name for c in cuts if not c.has_audio]
    return {"output": str(target), "destination": plan["destination"], "pixels": f"{w}x{h}", "fit": fit,
            "shots": len(cuts), "seconds": round(got["duration"], 1),
            "audio": ("music, with the shots' sound under it" if mixed else "music only" if music
                      else "kept, levelled to -14 LUFS") if has_sound else "none", "captions_burned_in": bool(ass),
            "silent_sources": silent, "crop_aimed_at_face": sum(c.aimed for c in cuts),
            "preview": str(preview) if preview.is_file() else None}
