"""Command line for Video AutoFilter, made for Claude: every command prints JSON.

python sorter/cli.py scan   <folder>
python sorter/cli.py people <folder> [--portraits DIR]
python sorter/cli.py name   <folder> <person> <new name>
python sorter/cli.py match  <folder> <photo> <name>   (name the person whose face is in <photo>)
python sorter/cli.py merge  <folder> <person> --into <person>
python sorter/cli.py find   <folder> [filters] [--limit N]
python sorter/cli.py export <folder> --to DIR [filters] [--by ratio|person|person/ratio] [--link]
python sorter/cli.py sort   <folder> [filters] [--rule P=SHAPES] [--also P=SHAPES] [--platforms a,b] [--dry-run]
                                   [--type video|photo|all] [--keep-duplicates] [--keep-low-quality] [--watch SECONDS]
<person> is an id (3) or a name ("Priya"). Run any command with -h for its filters.
"""
import argparse
from contextlib import closing
import json
import re
import shutil
from pathlib import Path
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import library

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
    f.add_argument("--name", help="text the file path contains")

def query(db, a):
    people = [person_id(db, p) for p in a.person]
    clause, args = library.where(
        people=people, preset=a.preset, ratio=a.ratio, orientation=a.orientation,
        kind=None if a.kind == "all" else a.kind,
        min_res=a.min_res, min_len=a.min_len, max_len=a.max_len,
        audio=None if a.audio is None else a.audio == "yes", count=a.count,
        since=a.since, until=a.until, name=a.name)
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
    for name in ("scan", "people", "name", "merge", "find", "export", "sort", "match"):
        s = sub.add_parser(name)
        s.add_argument("folder", type=Path, help="the source folder (its library is kept per folder)")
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
        if name in ("find", "export", "sort"):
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
            s.add_argument("--by", choices=["ratio", "person", "person/ratio"],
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
