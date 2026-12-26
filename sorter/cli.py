"""Command line for Video AutoFilter, made for Claude: every command prints JSON.

python sorter/cli.py scan   <folder>
python sorter/cli.py people <folder> [--portraits DIR]
python sorter/cli.py name   <folder> <person> <new name>
python sorter/cli.py match  <folder> <photo> <name>   (name the person whose face is in <photo>)
python sorter/cli.py merge  <folder> <person> --into <person>
python sorter/cli.py find   <folder> [filters] [--limit N]
python sorter/cli.py feelings <folder> [--no-energy]   (find happy / sad / surprised / angry faces; excited / calm by sound and motion)
python sorter/cli.py export <folder> --to DIR [filters] [--by ratio|person|feeling, joined with /, e.g. person/feeling/ratio] [--link]
python sorter/cli.py sort   <folder> [filters] [--rule P=SHAPES] [--also P=SHAPES] [--platforms a,b] [--dry-run]
                                   [--type video|photo|all] [--keep-duplicates] [--keep-low-quality] [--watch SECONDS]
python sorter/cli.py tag    <folder> <file> [--add NAME] [--remove NAME] [--group theme|mood|expression|custom] [--start S --end S]
python sorter/cli.py moment <folder> [<file>] [--start S --end S [--label TEXT]] [--delete ID]   (no flags: list)
python sorter/cli.py shots  <folder> [filters] [--dest 9:16,16:9] [--seconds 30] [--theme N] [--mood N] [--expression N] [--tag N]
                                   [--json plan.json] [--csv plan.csv] [--overwrite]   (a shot plan from marked moments and tags)
python sorter/cli.py shots-check <folder> <plan.json>   (does this plan still fit the files here? missing media is reported)
python sorter/cli.py shots-render <folder> <plan.json> --out file.mp4 [--dest 9:16] [--fit crop|blur] [--overwrite]
                                   (cut the plan's shots, frame them for the destination, join them into one video)
python sorter/cli.py reel   <folder> --music FILE|FOLDER [filters] [--video FILE] [--seconds 30] [--dest 9:16] [--style bold]
                                   [--captions none|speech] [--language auto|en|hi] [--keep-sound] [--title TEXT]
                                   [--out FILE.mp4 | --plan-only FILE.json]   (one video from clips + a song: cuts on the beat, captions)
python sorter/cli.py reel-brief  <folder> --music FILE|FOLDER --out DIR [filters]   (a brief for Claude, who sends back an edit)
python sorter/cli.py reel-render <folder> <edit.json> --music FILE|FOLDER --out FILE.mp4   (make the video from Claude's edit)
python sorter/cli.py smiles <folder> <video> [--sensitivity strict|balanced|loose] [--apply]   (suggest Smiling ranges; prototype)
python sorter/cli.py trips  <folder> [add TITLE --start YYYY-MM-DD --end YYYY-MM-DD [--notes TEXT]] [delete TITLE|ID]
                                   (a named run of days; then any filtered command takes --trip TITLE)
<person> is an id (3) or a name ("Priya"). Run any command with -h for its filters.
"""
import argparse
from contextlib import closing
import json
import os
import re
import shutil
from pathlib import Path
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import compose
import feelings
import edit
import library
import reel
import shotplan

def out(data):
    print(json.dumps(data, indent=1, ensure_ascii=False), flush=True)  # flush: --watch rounds must show up at once

def fail(message):
    out({"error": message})
    sys.exit(1)

def person_id(db, ref):
    if str(ref).isdigit():
        row = db.execute("SELECT id FROM person WHERE id=?", (int(ref),)).fetchone()
    else:
        rows = db.execute("SELECT id FROM person WHERE lower(name)=lower(?)", (ref,)).fetchall()
        if len(rows) > 1:
            fail(f"More than one person is named {ref!r}; use the id from `people`.")
        row = rows[0] if rows else None
    if not row:
        fail(f"No person {ref!r} in this library. Run `people` to list them.")
    return row["id"]

def indexed_file(db, folder, ref):
    path = Path(ref)
    path = (path if path.is_absolute() else folder / path).resolve()
    row = db.execute("SELECT path, duration, kind FROM video WHERE path=?", (str(path),)).fetchone()
    if not row:
        fail(f"{ref} is not in this folder's library. Run `scan` first, and give the path as `find` shows it.")
    return row

def write_text(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="")

def filter_args(parser):
    f = parser.add_argument_group("filters (all optional, combined with AND)")
    f.add_argument("--person", action="append", default=[], help="repeat for files with ALL these people")
    f.add_argument("--preset", choices=list(library.PRESETS), default="all",
                   help="reels=9:16, feed=1:1/4:5, youtube=16:9, facebook=1:1/4:5/16:9/9:16")
    f.add_argument("--ratio", help="one shape, e.g. 9:16, 4:5, 1:1, 16:9, 1.91:1")
    f.add_argument("--orientation", choices=["portrait", "landscape", "square"])
    f.add_argument("--type", dest="kind", choices=["video", "photo", "all"], help="default for sort: video")
    f.add_argument("--min-res", type=int, help="shortest side in pixels: 1080 = Full HD or better")
    f.add_argument("--min-len", type=float, help="seconds (videos)")
    f.add_argument("--max-len", type=float, help="seconds (videos)")
    f.add_argument("--audio", choices=["yes", "no"], help="videos with / without a sound track")
    f.add_argument("--people", dest="count", choices=["none", "solo", "group"], help="number of faces found")
    f.add_argument("--since", help="capture date YYYY-MM-DD")
    f.add_argument("--until", help="capture date YYYY-MM-DD (inclusive)")
    f.add_argument("--trip", help="a trip saved with `trips add` (its days; --since/--until given here win)")
    f.add_argument("--name", help="text the file path contains")
    f.add_argument("--feeling", choices=list(library.FEELINGS), help="files marked with this feeling (run `feelings` first)")

def query(db, a):
    people = [person_id(db, p) for p in a.person]
    if a.trip:
        try:
            first, last = shotplan.trip_range(db, a.trip)
        except ValueError as bad:
            fail(str(bad))
        a.since, a.until = a.since or first, a.until or last
    clause, args = library.where(
        people=people, preset=a.preset, ratio=a.ratio, orientation=a.orientation,
        kind=None if a.kind == "all" else a.kind,
        min_res=a.min_res, min_len=a.min_len, max_len=a.max_len,
        audio=None if a.audio is None else a.audio == "yes", count=a.count,
        since=a.since, until=a.until, name=a.name, feeling=a.feeling)
    return people, clause, args

def presets_cmd(argv):
    """presets | presets save NAME --rule P=SHAPES [--type T] | presets delete NAME  (no folder needed)"""
    import presets
    p = argparse.ArgumentParser(prog="cli.py presets")
    p.add_argument("action", nargs="?", choices=["list", "save", "delete"], default="list")
    p.add_argument("name", nargs="?")
    p.add_argument("--rule", action="append", default=[], metavar="PLATFORM=SHAPES")
    p.add_argument("--type", dest="kind", choices=["video", "photo", "all"], default="video")
    a = p.parse_args(argv)
    if a.action == "list":
        return out({"file": str(presets.path()), "presets": presets.load()})
    if not a.name:
        fail(f"presets {a.action} needs a name.")
    if a.action == "delete":
        if not presets.delete(a.name):
            fail(f"No preset {a.name!r}.")
        return out({"deleted": a.name})
    rules = {}
    for text in a.rule:
        platform, _, shapes = text.partition("=")
        shapes = [x.strip() for x in shapes.split(",") if x.strip()]
        if not all(re.fullmatch(r"\d+(\.\d+)?:[1-9]\d*", x) for x in shapes):
            fail(f"--rule {text!r}: write it as platform=9:16,4:5")
        rules[platform] = shapes
    try:
        presets.save(a.name, rules, a.kind)
    except ValueError as exc:
        fail(str(exc))
    return out({"saved": a.name, "preset": presets.load()[a.name.strip()]})

def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if argv[:1] == ["presets"]:
        return presets_cmd(argv[1:])
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    for name in ("scan", "people", "name", "merge", "find", "export", "sort", "match", "tag", "moment", "shots", "shots-check",
                 "shots-render", "trips", "smiles", "feelings", "reel", "reel-brief", "reel-render"):
        s = sub.add_parser(name)
        s.add_argument("folder", type=Path, help="the source folder (its library is kept per folder)")
        if name.startswith("reel"):
            s.add_argument("--music", type=Path, required=True, metavar="FILE|FOLDER", help="a song, or a folder of songs")
            s.add_argument("--out", type=Path, required=name != "reel", metavar="FILE.mp4" if name != "reel-brief" else "DIR",
                           help="reel-brief: the folder for the brief; otherwise the video (reel: default <folder>/edited/reel-<time>.mp4)")
            s.add_argument("--overwrite", action="store_true", help="replace --out if it exists")
        if name in ("reel", "reel-brief"):
            s.add_argument("--video", action="append", default=[], metavar="FILE",
                           help="use exactly this indexed video (repeat); filters are then ignored")
            s.add_argument("--track", metavar="NAME", help="with a folder of songs: use this one (default: the best fit for the length)")
            s.add_argument("--dest", default="9:16", help="one of " + ", ".join(shotplan.DESTINATIONS) + " (default 9:16)")
            s.add_argument("--seconds", type=float, help="length of the video (default: as long as the song allows, up to 90)")
            s.add_argument("--language", choices=list(reel.LANGUAGES), default="auto", help="spoken language, for captions from speech")
            filter_args(s)
        if name == "reel":
            s.add_argument("--style", choices=list(edit.THEME_NAMES), default="bold", help="caption look (default bold)")
            s.add_argument("--captions", choices=["none", "speech"], default="none",
                           help="speech = words from what people say (keeps their voices under the song)")
            s.add_argument("--keep-sound", action="store_true", help="keep the clips' own sound under the song")
            s.add_argument("--title", default="", help="a heading shown for the first 3 seconds")
            s.add_argument("--fit", choices=["crop", "blur"], default="crop")
            s.add_argument("--plan-only", type=Path, metavar="FILE.json", help="write the edit and stop: render it later with reel-render")
        if name == "reel-brief":
            s.add_argument("--listen", action="store_true", help="also write what is said in each clip's first 30 s (slow the first time)")
        if name == "reel-render":
            s.add_argument("plan", type=Path, help="an edit: a framedori.shotplan file with an \"edit\" block")
            s.add_argument("--no-snap", action="store_true", help="keep the cut times as written instead of moving them onto the beat")
        if name == "feelings":
            s.add_argument("--no-energy", action="store_true",
                           help="only read faces; skip the sound and motion pass that finds Excited and Calm")
        if name == "people":
            s.add_argument("--portraits", type=Path, help="also save each person's face as DIR/person_<id>.jpg")
            s.add_argument("--min-files", type=int, default=2,
                           help="hide people seen in fewer files than this (default 2: one-off faces in crowds)")
        if name == "name":
            s.add_argument("person")
            s.add_argument("new_name")
        if name == "match":
            s.add_argument("image", type=Path, help="a photo with the person's face")
            s.add_argument("new_name", help="name given to the matching person")
            s.add_argument("--also", type=Path, action="append", default=[], metavar="PHOTO",
                           help="another photo of the same person (repeat); more angles = better matches")
            s.add_argument("--threshold", type=float, default=library.MATCH_FACE,
                           help="0.36 loose (more files, some wrong) ... 0.6 strict; default %(default)s")
        if name == "merge":
            s.add_argument("person")
            s.add_argument("--into", required=True)
        if name == "tag":
            s.add_argument("file", help="an indexed file: its path, or a path relative to the folder")
            s.add_argument("--add", action="append", default=[], metavar="NAME")
            s.add_argument("--remove", action="append", default=[], metavar="NAME")
            s.add_argument("--group", choices=list(shotplan.CATALOG), help="default: the built-in group of the name, else custom")
            s.add_argument("--start", type=float, help="seconds: tag only part of a video (needs --end)")
            s.add_argument("--end", type=float, help="seconds")
        if name == "moment":
            s.add_argument("file", nargs="?", help="an indexed video")
            s.add_argument("--start", type=float, help="seconds")
            s.add_argument("--end", type=float, help="seconds")
            s.add_argument("--label", default="")
            s.add_argument("--delete", type=int, metavar="ID")
        if name == "shots":
            s.add_argument("--dest", default="9:16", help="comma list of " + ", ".join(shotplan.DESTINATIONS) + " (default 9:16)")
            s.add_argument("--seconds", type=float, default=30, help="target length of each plan (default 30)")
            for group in ("theme", "mood", "expression"):
                s.add_argument(f"--{group}", action="append", default=[], metavar="NAME", help=f"only videos tagged with this {group} (repeat = OR)")
            s.add_argument("--tag", action="append", default=[], metavar="NAME", help="only videos with this custom tag (repeat = OR)")
            s.add_argument("--title", help="title stored in the plan (default: the folder name)")
            s.add_argument("--json", type=Path, dest="json_out", metavar="FILE.json", help="also write the plan as JSON")
            s.add_argument("--csv", type=Path, dest="csv_out", metavar="FILE.csv", help="also write the plan as CSV")
            s.add_argument("--overwrite", action="store_true", help="replace --json/--csv files that already exist")
        if name in ("shots-check", "shots-render"):
            s.add_argument("plan", type=Path, help="a framedori.shotplan JSON file")
        if name == "shots-render":
            s.add_argument("--out", type=Path, required=True, metavar="FILE.mp4", help="the video to write (never one of the sources)")
            s.add_argument("--dest", help="which plan in the file: " + ", ".join(shotplan.DESTINATIONS) + " (needed when it has several)")
            s.add_argument("--fit", choices=["crop", "blur"], default="crop",
                           help="crop = fill the frame, aimed at faces; blur = whole picture on a blurred copy")
            s.add_argument("--overwrite", action="store_true", help="replace --out if it exists")
        if name == "smiles":
            s.add_argument("file", help="an indexed video: its path, or a path relative to the folder")
            s.add_argument("--sensitivity", choices=list(shotplan.SMILE_DELTAS), default="balanced")
            s.add_argument("--apply", action="store_true", help="save the result as suggested Smiling tags (default: only show it)")
        if name == "trips":
            s.add_argument("action", nargs="?", choices=["list", "add", "delete"], default="list")
            s.add_argument("ref", nargs="?", help="add: the title; delete: the title or id")
            s.add_argument("--start", help="first day, YYYY-MM-DD")
            s.add_argument("--end", help="last day (inclusive), YYYY-MM-DD")
            s.add_argument("--notes", default="")
        if name in ("find", "export", "sort", "shots"):
            filter_args(s)
        if name == "sort":
            s.add_argument("--rule", action="append", default=[], metavar="PLATFORM=SHAPES",
                           help="replace a platform's shapes, e.g. facebook=16:9 (also makes a new platform folder)")
            s.add_argument("--also", action="append", default=[], metavar="PLATFORM=SHAPES",
                           help="add shapes to a platform, e.g. instagram=3:4")
            s.add_argument("--platforms", help="comma list: sort only for these platforms")
            s.add_argument("--saved", metavar="NAME", help="use a saved preset (see `presets`): its platforms and type; "
                           "--rule/--also/--type given here still win")
            s.add_argument("--dry-run", action="store_true", help="show where files would go; copy nothing")
            s.add_argument("--keep-duplicates", action="store_true", help="also copy identical duplicate files")
            s.add_argument("--keep-low-quality", action="store_true", help="also copy black or out-of-focus videos")
            s.add_argument("--watch", type=int, metavar="SECONDS",
                           help="keep running: every SECONDS sort whatever is new (stop with Ctrl+C)")
        if name == "find":
            s.add_argument("--limit", type=int, default=200)
            s.add_argument("--best", action="store_true", help="sharpest videos first")
        if name == "export":
            s.add_argument("--to", type=Path, required=True)
            s.add_argument("--by", choices=["ratio", "person", "person/ratio", "feeling", "feeling/ratio", "person/feeling",
                                            "person/feeling/ratio"],
                           help="folder layout (default: person/ratio with --person, else ratio)")
            s.add_argument("--link", action="store_true",
                           help="hard links instead of copies: no extra disk space, but edits change the original")
    a = p.parse_args(argv)
    if not a.folder.is_dir():
        fail(f"Not a folder: {a.folder}")
    folder = a.folder.resolve()

    if a.cmd == "scan":
        issues = library.scan(folder, lambda msg: print(msg, file=sys.stderr), threading.Event())
        with closing(library.connect(folder)) as db:
            row = db.execute("SELECT count(*) files, sum(kind='video') videos, sum(kind='photo') photos, "
                             "(SELECT count(*) FROM person) people FROM video").fetchone()
        return out({**dict(row), "issues": issues})

    if a.cmd == "sort":
        if a.saved:
            import presets
            saved = presets.load().get(a.saved)
            if not saved:
                fail(f"No saved preset {a.saved!r}. Run `presets` to list them.")
            a.rule = [f"{n}={','.join(s)}" for n, s in saved["rules"].items()] + a.rule
            a.platforms = a.platforms or ",".join(saved["rules"])
            a.kind = a.kind or saved["type"]
        if not a.watch:
            return sort(folder, a)
        while True:  # each round prints one JSON answer; files still being copied in are left for the next round
            sort(folder, a, settle=10)
            time.sleep(a.watch)

    with closing(library.connect(folder)) as db:
        if a.cmd == "people":
            rows = db.execute("SELECT p.id, p.name, p.portrait, count(a.video) files FROM person p "
                              "JOIN appearance a ON p.id=a.person GROUP BY p.id HAVING files>=? OR p.pinned=1 "
                              "ORDER BY files DESC, p.id", (a.min_files,)).fetchall()
            result = []
            for r in rows:
                item = {"id": r["id"], "name": r["name"], "files": r["files"]}
                if a.portraits:
                    a.portraits.mkdir(parents=True, exist_ok=True)
                    item["portrait"] = str((a.portraits / f"person_{r['id']}.jpg").resolve())
                    Path(item["portrait"]).write_bytes(r["portrait"])
                result.append(item)
            return out(result)

        if a.cmd == "feelings":
            return out(feelings.analyse(db, lambda msg: print(msg, file=sys.stderr, flush=True), threading.Event(),
                                        energy=not a.no_energy))

        if a.cmd == "name":
            pid = person_id(db, a.person)
            with db:
                db.execute("UPDATE person SET name=?, pinned=1 WHERE id=?", (a.new_name.strip(), pid))
            return out({"id": pid, "name": a.new_name.strip()})

        if a.cmd == "match":
            photos = [a.image, *a.also]
            for photo in photos:
                if not photo.is_file():
                    fail(f"Not a file: {photo}")
            try:
                res = library.match_reference(db, photos, a.new_name.strip(), a.threshold)
            except ValueError as bad:
                fail(f"No face found in {bad}; use a clear, front-facing photo.")
            if "person" not in res:
                fail(f"No one in this library matches that face (best score {res['best']}, needs {library.MATCH_FACE}). Scan the folder first.")
            return out(res)

        if a.cmd == "merge":
            source, target = person_id(db, a.person), person_id(db, a.into)
            if source == target:
                fail("A person cannot be merged into itself.")
            library.merge(db, source, target)
            return out({"merged": source, "into": target})

        if a.cmd == "tag":
            row = indexed_file(db, folder, a.file)
            start = -1 if a.start is None else round(a.start * 1000)
            end = -1 if a.end is None else round(a.end * 1000)
            added, removed = [], 0
            try:
                for n in a.remove:
                    removed += shotplan.remove_tag(db, row["path"], n)
                for n in a.add:
                    added.append(dict(zip(("group", "name"), shotplan.add_tag(db, row["path"], n, a.group, start, end))))
            except ValueError as bad:
                fail(str(bad))
            return out({"file": row["path"], "added": added, "removed": removed, "tags": shotplan.tags_of(db, row["path"])})

        if a.cmd == "moment":
            if a.delete is not None:
                return out({"deleted": shotplan.delete_moment(db, a.delete)})
            if a.start is not None or a.end is not None:
                if not (a.file and a.start is not None and a.end is not None):
                    fail("A moment needs a file, --start and --end (seconds).")
                row = indexed_file(db, folder, a.file)
                try:
                    made = shotplan.add_moment(db, row["path"], round(a.start * 1000), round(a.end * 1000), a.label,
                                               round(row["duration"] * 1000) if row["duration"] else None)
                except ValueError as bad:
                    fail(str(bad))
                return out({"id": made, "moments": shotplan.moments_of(db, row["path"])})
            rows = [indexed_file(db, folder, a.file)] if a.file else db.execute(
                "SELECT path FROM video WHERE kind='video' ORDER BY path").fetchall()
            return out([{"file": r["path"], "moments": m} for r in rows if (m := shotplan.moments_of(db, r["path"]))])

        if a.cmd in ("shots-check", "shots-render"):
            try:
                doc = json.loads(a.plan.read_text(encoding="utf-8-sig"))
            except (OSError, ValueError) as bad:
                fail(f"Cannot read {a.plan}: {bad}")
            if a.cmd == "shots-check":
                return out(shotplan.check(doc, folder, db))
            try:
                return out(compose.render_plan(doc, folder, db, a.out, a.dest, a.fit, a.overwrite,
                                               lambda msg: print(msg, file=sys.stderr, flush=True)))
            except (OSError, ValueError, RuntimeError) as bad:
                fail(str(bad))

        if a.cmd in ("reel", "reel-brief"):
            a.kind = "video"   # a video is made of videos
            if a.seconds is not None and not a.seconds > 0:
                fail("--seconds must be above zero.")
            if a.video:
                rows = [db.execute("SELECT * FROM video WHERE path=?", (indexed_file(db, folder, v)["path"],)).fetchone() for v in a.video]
                rows = [r for r in rows if r["kind"] == "video"]
            else:
                _, clause, args = query(db, a)
                rows = db.execute("SELECT * FROM video" + clause + " ORDER BY path", args).fetchall()
            say = lambda msg: print(msg, file=sys.stderr, flush=True)
            try:
                doc, track, grid = reel.prepare(
                    db, folder, rows, a.music, a.dest, a.seconds, a.track, getattr(a, "style", "bold"), getattr(a, "captions", "none"),
                    reel.LANGUAGES[a.language], getattr(a, "keep_sound", False), getattr(a, "title", ""), getattr(a, "fit", "crop"))
                shots = doc["plans"][0]
                if a.cmd == "reel-brief":
                    return out({**reel.brief(rows, folder, db, track, grid, a.dest, a.seconds, a.out, doc, a.listen,
                                             reel.LANGUAGES[a.language], say), "track": track.name, "bpm": grid["bpm"]})
                if a.plan_only:
                    write_text(a.plan_only, json.dumps(doc, indent=1, ensure_ascii=False) + "\n")
                    return out({"plan": str(a.plan_only.resolve()), "track": track.name, "bpm": grid["bpm"],
                                "shots": len(shots["shots"]), "seconds": shots["total_ms"] / 1000, "notes": shots["notes"]})
                target = a.out or folder / "edited" / f"reel-{time.strftime('%Y%m%d-%H%M%S')}-{a.dest.replace(':', 'x')}.mp4"
                return out({**reel.render(doc, folder, db, target, a.music, None, a.overwrite, say), "notes": shots["notes"]})
            except (OSError, ValueError, RuntimeError) as bad:
                fail(str(bad))

        if a.cmd == "reel-render":
            try:
                doc = json.loads(a.plan.read_text(encoding="utf-8-sig"))
            except (OSError, ValueError) as bad:
                fail(f"Cannot read {a.plan}: {bad}")
            try:
                moved = 0 if a.no_snap else reel.snap(doc, folder, db)
                return out({**reel.render(doc, folder, db, a.out, a.music, None, a.overwrite,
                                          lambda msg: print(msg, file=sys.stderr, flush=True)), "cuts_moved_onto_the_beat": moved})
            except (OSError, ValueError, RuntimeError) as bad:
                fail(str(bad))

        if a.cmd == "smiles":
            row = indexed_file(db, folder, a.file)
            if row["kind"] != "video" or not os.path.exists(row["path"]):
                fail(f"{a.file} is not a video that is still on disk.")
            return out(shotplan.suggest_smiles(db, Path(row["path"]), round(row["duration"] * 1000) if row["duration"] else None,
                                               a.sensitivity, library.Matcher(), a.apply))

        if a.cmd == "trips":
            try:
                if a.action in ("add", "delete") and not a.ref:
                    fail(f"trips {a.action} needs a title" + (" or id." if a.action == "delete" else "."))
                if a.action == "add":
                    made = shotplan.add_trip(db, a.ref, a.start, a.end, a.notes)
                    return out({"added": made, "trips": shotplan.trips(db)})
                if a.action == "delete":
                    return out({"deleted": shotplan.delete_trip(db, a.ref), "trips": shotplan.trips(db)})
            except ValueError as bad:
                fail(str(bad))
            return out(shotplan.trips(db))

        if a.cmd == "shots":
            a.kind = "video"   # plans are for videos
            dests = [d.strip() for d in a.dest.split(",") if d.strip()]
            if not dests or any(d not in shotplan.DESTINATIONS for d in dests):
                fail(f"--dest takes a comma list of {', '.join(shotplan.DESTINATIONS)}.")
            if not a.seconds > 0:
                fail("--seconds must be above zero.")
            for target, suffix in ((a.json_out, ".json"), (a.csv_out, ".csv")):
                if target and target.suffix.lower() != suffix:
                    fail(f"{target}: the file name must end in {suffix}.")
                if target and target.exists() and not a.overwrite:
                    fail(f"{target} already exists; add --overwrite to replace it.")
            _, clause, args = query(db, a)
            wanted = {"theme": a.theme, "mood": a.mood, "expression": a.expression, "custom": a.tag}
            clips = shotplan.load_clips(db, folder, db.execute("SELECT * FROM video" + clause + " ORDER BY path", args).fetchall(), wanted)
            plans = [shotplan.build(clips, d, round(a.seconds * 1000)) for d in dests]
            doc = shotplan.to_document(plans, a.title or folder.name)
            written = []
            if a.json_out:
                write_text(a.json_out, json.dumps(doc, indent=1, ensure_ascii=False) + "\n")
                written.append(str(a.json_out.resolve()))
            if a.csv_out:
                write_text(a.csv_out, shotplan.to_csv(plans))
                written.append(str(a.csv_out.resolve()))
            return out({"clips_considered": len(clips), "written": written, "plan": doc})

        people, clause, args = query(db, a)
        if a.cmd == "find":
            total = db.execute("SELECT count(*) FROM video" + clause, args).fetchone()[0]
            order = "sharp IS NULL, sharp DESC, path" if a.best else "path"
            rows = db.execute(f"SELECT video.*, {library.NAMES} FROM video{clause} ORDER BY {order} LIMIT ?",
                              [*args, a.limit]).fetchall()
            return out({"total": total, "shown": len(rows), "files": [
                {"path": r["path"], "type": r["kind"], "ratio": r["bucket"], "exact_ratio": r["ratio"],
                 "pixels": f"{r['width']}x{r['height']}", "seconds": r["duration"] and round(r["duration"], 1),
                 "audio": None if r["has_audio"] is None else bool(r["has_audio"]),
                 "problem": library.quality_issue(r["sharp"], r["bright"]),
                 "date": r["created"], "people": r["names"].split(", ") if r["names"] else []}
                for r in rows]})

        ids = [r[0] for r in db.execute("SELECT id FROM video" + clause + " ORDER BY path", args)]
        if not ids:
            fail("No files match these filters; nothing exported.")
        by = a.by or ("person/ratio" if people else "ratio")
        done, issues = library.export(db, ids, a.to, by=by, only=set(people), link=a.link,
                                      report=lambda msg: print(msg, file=sys.stderr))
        return out({"exported": len(done), "matched": len(ids), "to": str(a.to.resolve()), "by": by,
                    "mode": "link" if a.link else "copy", "issues": issues})

def platforms(folder, a):
    """{folder path: shapes} for the platform folders in `folder`, changed by --rule/--also/--platforms."""
    found = {}  # key -> [folder, shapes]
    for d in sorted(folder.iterdir()):
        key = d.is_dir() and library.platform_key(d.name)
        if key and key not in found:
            found[key] = [d, list(library.PLATFORMS[key][1])]
    for opt, replace in (("rule", True), ("also", False)):
        for text in getattr(a, opt):
            name, _, shapes = text.partition("=")
            shapes = [x.strip() for x in shapes.split(",") if x.strip()]
            if not name.strip() or not shapes or not all(re.fullmatch(r"\d+(\.\d+)?:[1-9]\d*", x) for x in shapes):
                fail(f"--{opt} {text!r}: write it as platform=9:16,4:5")
            try:
                shapes = [library.norm_shape(x) for x in shapes]  # 1080:1920 means 9:16
            except ValueError:
                fail(f"--{opt} {text!r}: a shape cannot be zero")
            key = library.platform_key(name) or name.strip().lower()
            if key not in found:  # a platform asked for in chat with no folder yet: make one on first copy
                found[key] = [folder / name.strip(), []]
            found[key][1] = shapes if replace else found[key][1] + shapes
    if a.platforms:
        want = [library.platform_key(n) or n.strip().lower() for n in a.platforms.split(",") if n.strip()]
        missing = [w for w in want if w not in found]
        if missing:
            fail(f"No folder or rule for {', '.join(missing)} in {folder}.")
        found = {k: found[k] for k in want}
    if not found:
        fail(f"No platform folders in {folder}. Create folders named instagram, facebook, youtube ... "
             "inside it, or give a --rule.")
    order = [k for k in library.PLATFORMS if k in found] + [k for k in found if k not in library.PLATFORMS]
    return {found[k][0]: found[k][1] for k in order}

def sort(folder, a, settle=0):
    plat = platforms(folder, a)
    custom = {p.name.strip().lower() for p in plat}
    issues = library.scan(folder, lambda msg: print(msg, file=sys.stderr), threading.Event(),
                          skip=lambda name: library.is_sort_output(name, custom), settle=settle)
    if a.kind is None:
        a.kind = "video"
    with closing(library.connect(folder)) as db:
        _, clause, args = query(db, a)
        ids = [r[0] for r in db.execute("SELECT id FROM video" + clause + " ORDER BY path", args)]
        dups, bad = [], []
        if not a.keep_duplicates:
            ids, dups = library.drop_duplicates(db, ids)
        if not a.keep_low_quality:
            ids, bad = library.drop_low_quality(db, ids)
        groups, misfits = library.sort_plan(db, ids, {p.name: shapes for p, shapes in plat.items()})
        path = {r["id"]: Path(r["path"]) for r in db.execute("SELECT id,path FROM video")}
        crop = [{"path": str(path[v]), "ratio": db.execute("SELECT bucket FROM video WHERE id=?", (v,)).fetchone()[0]}
                for v in misfits]
    todo = {name: [path[v] for v in vids if not library.already_copied(path[v], folder / name)]
            for name, vids in groups.items()}
    if not a.dry_run:
        need = sum(f.stat().st_size for files in todo.values() for f in files)
        free = shutil.disk_usage(folder).free
        if need > free:
            fail(f"Copies need {need / 1e9:.1f} GB but the drive has {free / 1e9:.1f} GB free; nothing copied.")
    result = []
    for name, vids in groups.items():
        target = folder / name
        fresh = not target.exists()   # a folder that was already there may hold originals: never mark it
        copied = renamed = failed = 0
        for f in todo[name]:
            if a.dry_run:
                continue
            print(f"Copying {f.name} -> {name}", file=sys.stderr)
            try:
                made = library.export_file(f, target)
                copied += 1
                renamed += made.name != f.name   # a different file already used the name
            except OSError as exc:
                failed += 1
                issues.append(f"{f} — {exc}")
        if fresh and target.is_dir() and not a.dry_run:
            (target / library.OUTPUT_MARK).write_bytes(b"")
        result.append({"folder": name, "path": str(target), "matched": len(vids),
                       ("would_copy" if a.dry_run else "copied"): len(todo[name]) if a.dry_run else copied,
                       "already_there": len(vids) - len(todo[name]),
                       **({} if a.dry_run else {"renamed": renamed, "failed": failed})})
    return out({"source": str(folder), "dry_run": a.dry_run, "type": a.kind,
                "platforms": {p.name: shapes for p, shapes in plat.items()},
                "folders": result, "needs_crop": crop,
                "duplicates": [{"path": p, "same_as": k} for p, k in dups],
                "low_quality": [{"path": p, "problem": why} for p, why in bad], "issues": issues})

if __name__ == "__main__":
    try:
        main()
    except Exception as exc:   # anything unexpected still reaches Claude as JSON, with where it happened
        import traceback
        where = traceback.extract_tb(exc.__traceback__)[-1]
        fail(f"{type(exc).__name__}: {exc} (in {Path(where.filename).name}, line {where.lineno})")
