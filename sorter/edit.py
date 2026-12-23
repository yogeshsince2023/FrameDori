"""Edit one video for posting: platform shape, captions, on-screen text, music. Made for Claude; prints JSON.

python sorter/edit.py transcribe <video> --job DIR [--model base] [--language en]
python sorter/edit.py render <plan.json> --out <file.mp4>
python sorter/edit.py subs <words.json> --out <file.srt|file.vtt> [--format srt|vtt] [--trim START END]

transcribe writes DIR/words.json (word timings). Claude reads the text, fixes misheard words in
words.json if needed (keep the times), writes DIR/plan.json, then runs render.

plan.json (only "source" is required):
{
  "source": "D:/Shoots/A/instagram/IMG_1.mov",
  "shape": "9:16",              # output shape; 9:16 4:5 1:1 3:4 16:9 ... (default: the source's)
  "fit": "crop",                # crop = fill and cut the edges; blur = whole frame on a blurred copy
  "trim": [2.5, 31],            # seconds to keep (optional)
  "captions": "bold",           # bold (word-by-word highlight) | clean | none. Needs words.json beside the plan
  "words_per_line": 3,
  "texts": [{"text": "3 mistakes killing your sales", "start": 0, "end": 3, "at": "top"}],   # at: top|center|bottom
  "music": {"file": "D:/Music/track.mp3", "volume": 0.18},   # ducked under speech, faded out at the end
  "original_audio": true        # false mutes the clip's own sound
}
Times in "texts" are on the trimmed clip (0 = first kept second). Sources are only read, never changed.
"""
import argparse
import json
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import library

PLAN_KEYS = {"source", "shape", "fit", "trim", "captions", "words_per_line", "texts", "music", "original_audio"}
YELLOW, WHITE, BLACK, SHADE = "&H0000D7FF", "&H00FFFFFF", "&H00000000", "&H80000000"  # ASS colours are &HAABBGGRR

def out(data):
    print(json.dumps(data, indent=1, ensure_ascii=False))

def fail(message):
    out({"error": message})
    sys.exit(1)

# ---------- transcribe

def transcribe(video, job, model_name="base", language=None):
    from faster_whisper import WhisperModel
    info = library.probe(video)
    words, lang = [], None
    if info["has_audio"]:
        def run(device, compute):
            model = WhisperModel(model_name, device=device, compute_type=compute)
            segments, meta = model.transcribe(str(video), word_timestamps=True, language=language, vad_filter=True)
            return [{"word": w.word.strip(), "start": round(w.start, 3), "end": round(w.end, 3)}
                    for s in segments for w in (s.words or []) if w.word.strip()], meta.language
        try:
            words, lang = run("cuda", "float16")
        except Exception:  # no usable GPU (or its libraries): CPU is slower but always works
            words, lang = run("cpu", "int8")
    job.mkdir(parents=True, exist_ok=True)
    data = {"source": str(video), "language": lang, "words": words}
    (job / "words.json").write_text(json.dumps(data, indent=1, ensure_ascii=False), encoding="utf-8")
    return {"words_file": str(job / "words.json"), "language": lang, "has_audio": info["has_audio"],
            "seconds": info["duration"], "shape": library.bucket(info["width"], info["height"], info["ratio"]),
            "words": len(words),
            "text": " ".join(w["word"] for w in words)}

# ---------- captions and text as one ASS subtitle file

def size_for(shape):
    """Output pixels: 1080 on the short side, even numbers."""
    a, b = (float(x) for x in shape.split(":"))
    r = a / b
    if r <= 1:
        return 1080, int(round(1080 / r / 2)) * 2
    return int(round(1080 * r / 2)) * 2, 1080

def ass_time(t):
    t = max(t, 0)
    return f"{int(t // 3600)}:{int(t % 3600 // 60):02}:{t % 60:05.2f}"

def ass_text(s):
    return s.replace("\\", "/").replace("{", "(").replace("}", ")").replace("\n", "\\N")

def lines(words, per_line):
    """Group words into caption lines: at most per_line words, broken early at pauses and sentence ends."""
    group = []
    for i, w in enumerate(words):
        group.append(w)
        nxt = words[i + 1] if i + 1 < len(words) else None
        if (len(group) >= per_line or nxt is None or nxt["start"] - w["end"] > 0.6
                or w["word"][-1:] in ".?!,"):
            yield group
            group = []

def build_ass(w, h, words, style, per_line, texts):
    short = min(w, h)
    portrait = h > w
    cap_size = int(short * (0.075 if style == "bold" else 0.06))
    margin = int(h * (0.22 if portrait else 0.08))   # above the Reels/Shorts buttons and description
    title = int(short * 0.1)
    head = f"""[Script Info]
ScriptType: v4.00+
PlayResX: {w}
PlayResY: {h}
WrapStyle: 0
ScaledBorderAndShadow: yes

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: bold,Arial Black,{cap_size},{YELLOW},{WHITE},{BLACK},{SHADE},-1,0,0,0,100,100,0,0,1,{max(3, cap_size // 14)},2,2,60,60,{margin},1
Style: clean,Arial,{cap_size},{WHITE},{WHITE},{SHADE},{SHADE},-1,0,0,0,100,100,0,0,3,{max(2, cap_size // 5)},0,2,80,80,{margin},1
Style: title,Arial Black,{title},{WHITE},{WHITE},{BLACK},{SHADE},-1,0,0,0,100,100,0,0,1,{max(3, title // 12)},3,8,70,70,{int(h * 0.12)},1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""
    events = []
    if style != "none":
        groups = list(lines(words, per_line))
        for n, g in enumerate(groups):
            start, end = g[0]["start"], g[-1]["end"]
            if n + 1 < len(groups) and groups[n + 1][0]["start"] - end < 1.0:
                end = groups[n + 1][0]["start"]   # no flicker between lines spoken back to back
            if style == "bold":   # \k: each word turns yellow as it is spoken
                body = " ".join(
                    f"{{\\k{max(1, round(((g[i + 1]['start'] if i + 1 < len(g) else end) - x['start']) * 100))}}}"
                    f"{ass_text(x['word'].upper())}" for i, x in enumerate(g))
            else:
                body = ass_text(" ".join(x["word"] for x in g))
            events.append(f"Dialogue: 0,{ass_time(start)},{ass_time(end)},{style},,0,0,0,,{body}")
    for t in texts:
        align = {"top": 8, "center": 5, "bottom": 2}[t.get("at", "top")]
        events.append(f"Dialogue: 1,{ass_time(t['start'])},{ass_time(t['end'])},title,,0,0,0,,"
                      f"{{\\an{align}\\fad(200,200)}}{ass_text(t['text'])}")
    return head + "\n".join(events) + "\n"

# ---------- subtitles for any video editor (SRT / WebVTT)

def cue_time(t, sep):
    ms = round(max(t, 0) * 1000)
    return f"{ms // 3600000:02}:{ms // 60000 % 60:02}:{ms // 1000 % 60:02}{sep}{ms % 1000:03}"

def subtitles(words, fmt, per_line=7, t0=0.0, t1=None):
    """SRT or WebVTT text from word timings: cues of up to per_line words, broken at pauses and sentence ends.
    With t0/t1 only that part is kept, and times start at 0 there. Returns (text, number of cues)."""
    if fmt not in ("srt", "vtt"):
        raise ValueError("format must be srt or vtt")
    kept = [dict(x, start=x["start"] - t0, end=x["end"] - t0) for x in words
            if x["start"] >= t0 and (t1 is None or x["start"] < t1)]
    cues = [[g[0]["start"], max(g[-1]["end"], g[0]["start"] + 0.05),
             " ".join(" ".join(x["word"].replace("-->", "->").split()) for x in g)] for g in lines(kept, per_line)]
    for cue, nxt in zip(cues, cues[1:] + [None]):
        if nxt and cue[1] > nxt[0]:
            cue[1] = nxt[0]   # cues never overlap
        if t1 is not None:
            cue[1] = min(cue[1], t1 - t0)
    sep = "," if fmt == "srt" else "."
    body = "".join(f"{f'{n}{chr(10)}' if fmt == 'srt' else ''}{cue_time(a, sep)} --> {cue_time(b, sep)}\n{text}\n\n"
                   for n, (a, b, text) in enumerate(cues, 1))
    return ("WEBVTT\n\n" if fmt == "vtt" else "") + body, len(cues)

def write_subs(words_file, target, fmt, per_line, trim, overwrite):
    data = json.loads(words_file.read_text(encoding="utf-8-sig"))
    if not isinstance(data, dict) or not isinstance(data.get("words"), list):
        raise ValueError(f"{words_file} is not a words file (words.json from the transcriber).")
    t0, t1 = trim if trim else (0.0, None)
    text, count = subtitles(data["words"], fmt, per_line, t0, t1)
    if not count:
        raise ValueError("There are no words in that range, so there is nothing to write.")
    if target.exists() and not overwrite:
        raise ValueError(f"{target} already exists; add --overwrite to replace it.")
    if target.suffix.lower() != "." + fmt:
        raise ValueError(f"The file name must end in .{fmt}.")
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(text, encoding="utf-8", newline="")
    return {"output": str(target.resolve()), "format": fmt, "cues": count, "language": data.get("language")}

# ---------- render

def face_center(src, t0, t1, samples=8):
    """Median face centre (0-1, 0-1) over the kept part of the clip, or None. Aims the crop."""
    import cv2
    import numpy as np
    detector = cv2.FaceDetectorYN.create(str(library.YUNET),
                                         "", (320, 320), 0.85)
    cap = cv2.VideoCapture(str(src))
    points = []
    for i in range(samples):
        cap.set(cv2.CAP_PROP_POS_MSEC, (t0 + (t1 - t0) * (i + .5) / samples) * 1000)
        ok, frame = cap.read()
        if not ok:
            continue
        fh, fw = frame.shape[:2]
        k = 640 / max(fw, fh)
        small = cv2.resize(frame, (int(fw * k), int(fh * k)))
        detector.setInputSize((small.shape[1], small.shape[0]))
        _, faces = detector.detect(small)
        if faces is not None:
            x, y, w, h = max(faces, key=lambda f: f[2] * f[3])[:4]   # biggest face = the subject
            points.append(((x + w / 2) / small.shape[1], (y + h / 2) / small.shape[0]))
    cap.release()
    return tuple(np.median(points, axis=0)) if points else None

def frame_graph(src, dst, w, h, fit, fx, fy, tail=""):
    """Filter text that turns input [src] into a w x h picture [dst]. crop fills the frame and cuts the edges, keeping the
    face (fx, fy: 0-1) in view; blur keeps the whole frame on a blurred copy of itself. `tail` adds filters at the end."""
    # keep the face in frame: centred across, about 40% down (headroom); clamped to the picture
    fill = (f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h}:"
            f"x=min(max(in_w*{fx:.3f}-out_w/2\\,0)\\,in_w-out_w):y=min(max(in_h*{fy:.3f}-out_h*0.4\\,0)\\,in_h-out_h)")
    if fit == "blur":
        return (f"[{src}]scale=iw*sar:ih,setsar=1,split[{dst}a][{dst}b];[{dst}a]{fill},gblur=sigma=40[{dst}bg];"
                f"[{dst}b]scale={w}:{h}:force_original_aspect_ratio=decrease[{dst}fg];"
                f"[{dst}bg][{dst}fg]overlay=(W-w)/2:(H-h)/2,setsar=1{tail}[{dst}]")
    return f"[{src}]scale=iw*sar:ih,setsar=1,{fill},setsar=1{tail}[{dst}]"

def check_plan(plan):
    unknown = set(plan) - PLAN_KEYS
    if unknown:
        raise ValueError(f"Unknown plan keys: {', '.join(sorted(unknown))}. Allowed: {', '.join(sorted(PLAN_KEYS))}")
    if "source" not in plan:
        raise ValueError("The plan needs a \"source\" video.")
    if plan.get("fit", "crop") not in ("crop", "blur"):
        raise ValueError("fit must be crop or blur")
    if plan.get("captions", "none") not in ("bold", "clean", "none"):
        raise ValueError("captions must be bold, clean or none")
    for t in plan.get("texts", []):
        if not {"text", "start", "end"} <= set(t) or t.get("at", "top") not in ("top", "center", "bottom"):
            raise ValueError(f"Each text needs text, start, end and at top|center|bottom: {t}")
    if "music" in plan and "file" not in plan["music"]:
        raise ValueError("music needs a \"file\"")

def render(plan_path, target):
    plan = json.loads(plan_path.read_text(encoding="utf-8"))
    check_plan(plan)
    job = plan_path.parent.resolve()
    src = Path(plan["source"])
    info = library.probe(src)
    shape = plan.get("shape") or library.bucket(info["width"], info["height"], info["ratio"])
    w, h = size_for(shape)
    t0, t1 = plan.get("trim", [0, info["duration"]])
    t1 = min(t1, info["duration"])
    dur = t1 - t0
    if dur <= 0.5:
        raise ValueError(f"Trim {t0}-{t1} leaves nothing (clip is {info['duration']:.1f} s)")

    captions = plan.get("captions", "none")
    words = []
    if captions != "none":
        wf = job / "words.json"
        if not wf.is_file():
            raise ValueError(f"Captions need {wf}: run transcribe with --job {job} first")
        words = [dict(x, start=x["start"] - t0, end=x["end"] - t0)
                 for x in json.loads(wf.read_text(encoding="utf-8"))["words"] if t0 <= x["start"] < t1]
    texts = plan.get("texts", [])
    (job / "captions.ass").write_text(build_ass(w, h, words, captions, plan.get("words_per_line", 3), texts),
                                      encoding="utf-8")

    face = face_center(src, t0, t1) if plan.get("fit", "crop") == "crop" else None
    fx, fy = face or (0.5, 0.45)
    video = frame_graph("0:v", "v", w, h, plan.get("fit", "crop"), fx, fy, ",ass=captions.ass")

    cmd = ["ffmpeg", "-y", "-v", "error", "-ss", str(t0), "-t", str(dur), "-i", str(src.resolve())]
    speech = info["has_audio"] and plan.get("original_audio", True)
    music = plan.get("music")
    fmt = "aresample=48000,aformat=channel_layouts=stereo"
    norm = "loudnorm=I=-14:TP=-1.5:LRA=11"   # streaming loudness, as Instagram/YouTube/TikTok expect
    audio = None
    if music:
        cmd += ["-stream_loop", "-1", "-i", str(Path(music["file"]).resolve())]
        vol = music.get("volume", 0.18 if speech else 0.8)
        fade = max(dur - 2, 0)
        m = f"[1:a]{fmt},atrim=0:{dur},volume={vol},afade=t=in:d=0.5,afade=t=out:st={fade}:d={min(2, dur)}"
        if speech:
            audio = (f"[0:a]{fmt},asplit[s1][s2];{m}[m];"
                     f"[m][s2]sidechaincompress=threshold=0.03:ratio=8:attack=20:release=400[md];"
                     f"[s1][md]amix=inputs=2:duration=first:normalize=0,{norm}[aout]")
        else:
            audio = f"{m},{norm}[aout]"
    elif speech:
        audio = f"[0:a]{fmt},{norm}[aout]"

    target = target.resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    cmd += ["-filter_complex", video + (";" + audio if audio else ""), "-map", "[v]"]
    cmd += ["-map", "[aout]", "-c:a", "aac", "-b:a", "192k"] if audio else ["-an"]
    cmd += ["-c:v", "libx264", "-crf", "20", "-preset", "medium", "-pix_fmt", "yuv420p",
            "-movflags", "+faststart", "-t", str(dur), str(target)]
    done = subprocess.run(cmd, cwd=job, capture_output=True, text=True, encoding="utf-8", errors="replace",
                          creationflags=library.FLAGS)
    if done.returncode:
        raise RuntimeError(f"ffmpeg failed: {done.stderr.strip()[-600:]}")

    # a render that "succeeds" with a wrong or empty file must not pass silently
    got = library.probe(target)
    if (got["width"], got["height"]) != (w, h) or abs(got["duration"] - dur) > 0.6:
        raise RuntimeError(f"Output check failed: {got['width']}x{got['height']}, {got['duration']:.1f} s; "
                           f"expected {w}x{h}, {dur:.1f} s")
    preview = target.with_name(target.stem + "_preview.jpg")
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", str(target), "-vf",
                    f"fps=4/{dur:.3f},scale=-2:480,tile=4x1:padding=6", "-frames:v", "1", str(preview)],
                   capture_output=True, creationflags=library.FLAGS)
    return {"output": str(target), "pixels": f"{w}x{h}", "shape": shape, "seconds": round(got["duration"], 1),
            "audio": "speech + music" if speech and music else "music" if music else "speech" if speech else "none",
            "crop_aimed_at_face": bool(face), "captions": captions, "caption_lines": len(list(lines(words, plan.get("words_per_line", 3)))) if words else 0,
            "preview": str(preview) if preview.is_file() else None}

def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("transcribe")
    t.add_argument("video", type=Path)
    t.add_argument("--job", type=Path, required=True, help="job folder for words.json, plan.json, captions")
    t.add_argument("--model", default="base", help="faster-whisper model: base (fast), small, medium (better, Hindi)")
    t.add_argument("--language", help="e.g. en, hi; default: detect")
    r = sub.add_parser("render")
    r.add_argument("plan", type=Path)
    r.add_argument("--out", type=Path, required=True)
    s = sub.add_parser("subs", help="write words.json as an .srt or .vtt subtitle file for any video editor")
    s.add_argument("words", type=Path, help="words.json from transcribe")
    s.add_argument("--out", type=Path, required=True)
    s.add_argument("--format", choices=["srt", "vtt"], default="srt")
    s.add_argument("--trim", type=float, nargs=2, metavar=("START", "END"), help="seconds to keep; times then start at 0")
    s.add_argument("--words-per-line", type=int, default=7)
    s.add_argument("--overwrite", action="store_true")
    a = p.parse_args(argv)
    try:
        if a.cmd == "subs":
            if not a.words.is_file():
                fail(f"No such words file: {a.words}")
            return out(write_subs(a.words, a.out, a.format, a.words_per_line, a.trim, a.overwrite))
        if a.cmd == "transcribe":
            if not a.video.is_file():
                fail(f"No such video: {a.video}")
            return out(transcribe(a.video.resolve(), a.job.resolve(), a.model, a.language))
        if not a.plan.is_file():
            fail(f"No such plan: {a.plan}")
        return out(render(a.plan, a.out))
    except (ValueError, RuntimeError, OSError, KeyError, json.JSONDecodeError) as exc:
        fail(str(exc))
    except Exception as exc:   # anything unexpected still reaches Claude as JSON, with where it happened
        import traceback
        where = traceback.extract_tb(exc.__traceback__)[-1]
        fail(f"{type(exc).__name__}: {exc} (in {Path(where.filename).name}, line {where.lineno})")

if __name__ == "__main__":
    main()
