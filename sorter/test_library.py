"""Self-checks for the parts that need no face model. Run: .venv\\Scripts\\python sorter\\test_library.py"""
import os
from pathlib import Path
import sqlite3
import tempfile

import library

def check_bucket():
    assert library.bucket(1080, 1920, "9:16") == "9:16"
    assert library.bucket(1920, 1088, "30:17") == "16:9"          # camera padding snaps
    assert library.bucket(1080, 1350, "4:5") == "4:5"
    assert library.bucket(2160, 4096, "135:256") == "135:256"     # 6% off 9:16: needs a crop, stays exact
    assert library.bucket(1080, 2400, "9:20") == "9:20"           # tall phone screens are not 9:16
    assert library.bucket(1200, 628, "300:157") == "1.91:1"
    # boundary, photo / target: 3.05% off square is out, 2.95% off is in (the Android app gives the same)
    assert library.bucket(10305, 10000, "2061:2000") == "2061:2000" and library.bucket(9705, 10000, "x") == "1:1"
    assert library.fits_shape(1080, 192, "45:8") and library.fits_shape(1100, 192, "45:8") and not library.fits_shape(1200, 192, "45:8")
    assert not library.fits_shape(0, 0, "1:1")

def check_dates():
    assert library.capture_date("2024:05:01 10:00:00", 0) == "2024-05-01 10:00:00"
    from datetime import datetime, timezone
    local = datetime(2024, 5, 1, 10, tzinfo=timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S")
    assert library.capture_date("2024-05-01T10:00:00.000000Z", 0) == local   # UTC video time -> local
    assert library.capture_date("2024-05-01T10:00:00", 0) == "2024-05-01 10:00:00"  # no zone: as written
    assert library.capture_date("0000:00:00 00:00:00", 0).startswith("1970")  # junk EXIF -> file time

def check_filters():
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.executescript(library.SCHEMA)
    for name, kind in library.NEW_COLUMNS:
        db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
    rows = [  # id, path, w, h, bucket, kind, seconds, audio, date
        (1, "a.mp4", 1080, 1920, "9:16", "video", 20, 1, "2024-05-01 10:00:00"),
        (2, "b.mp4", 1920, 1080, "16:9", "video", 90, 0, "2024-06-01 10:00:00"),
        (3, "c.jpg", 1080, 1350, "4:5", "photo", None, None, "2024-05-01 23:59:00"),
        (4, "d.jpg", 720, 720, "1:1", "photo", None, None, "2023-01-01 00:00:00"),
    ]
    db.executemany("INSERT INTO video(id,path,width,height,bucket,kind,duration,has_audio,created) "
                   "VALUES(?,?,?,?,?,?,?,?,?)", rows)
    db.executemany("INSERT INTO person(id,name) VALUES(?,?)", [(1, "Ann"), (2, "Bo")])
    db.executemany("INSERT INTO appearance VALUES(?,?)", [(1, 1), (1, 2), (2, 1), (3, 2)])

    def ids(**f):
        clause, args = library.where(**f)
        return [r[0] for r in db.execute("SELECT id FROM video" + clause + " ORDER BY id", args)]
    assert ids() == [1, 2, 3, 4]
    assert ids(people=[1]) == [1, 2]
    assert ids(people=[1, 2]) == [1]                      # AND, not OR
    assert ids(preset="reels") == [1]
    assert ids(preset="feed") == [3, 4]
    assert ids(orientation="portrait") == [1, 3]
    assert ids(kind="photo", min_res=1000) == [3]
    assert ids(min_len=30) == [2]
    assert ids(audio=False) == [2]                        # photos are neither
    assert ids(count="solo") == [2, 3] and ids(count="group") == [1] and ids(count="none") == [4]
    assert ids(since="2024-05-01", until="2024-05-01") == [1, 3]
    assert ids(name="d.") == [4]

    library.merge(db, 2, 1)
    assert ids(people=[1]) == [1, 2, 3]
    assert db.execute("SELECT count(*) FROM person").fetchone()[0] == 1

def check_cluster():
    import numpy as np
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA foreign_keys=ON")
    db.executescript(library.SCHEMA)
    rng = np.random.default_rng(1)
    unit = lambda v: (v / np.linalg.norm(v)).astype(np.float32)
    ident = [unit(rng.normal(size=128)) for _ in range(3)]
    def face(video, who, size=80, front=1, noise=0.25):
        f = unit(ident[who] + rng.normal(size=128) * noise / 11)
        db.execute("INSERT INTO face VALUES(?,?,?,?,?)", (video, f.tobytes(), size, front, b"jpg"))
    for v in range(1, 10):
        db.execute("INSERT INTO video(id,path) VALUES(?,?)", (v, f"{v}.jpg"))
    for v in (1, 2, 3, 4):
        face(v, 0)
    for v in (4, 5, 6):
        face(v, 1)
    face(7, 2); face(8, 2)
    face(9, 0, size=10)                       # too small to build groups from
    face(5, 0, front=0)                       # side view of person 0: joins their group
    library.cluster(db)
    groups = {r["id"]: {x[0] for x in db.execute("SELECT video FROM appearance WHERE person=?", (r["id"],))}
              for r in db.execute("SELECT id FROM person")}
    assert sorted(map(sorted, groups.values())) == [[1, 2, 3, 4, 5], [4, 5, 6], [7, 8]], groups
    # a group the user named survives a re-cluster, keeps its name and takes the new faces that match it
    keep = next(pid for pid, vids in groups.items() if 1 in vids)
    db.execute("UPDATE person SET name='Ann', pinned=1 WHERE id=?", (keep,))
    face(9, 0)
    library.cluster(db)
    assert db.execute("SELECT name FROM person WHERE id=?", (keep,)).fetchone()[0] == "Ann"
    assert {x[0] for x in db.execute("SELECT video FROM appearance WHERE person=?", (keep,))} == {1, 2, 3, 4, 5, 9}
    assert db.execute("SELECT count(*) FROM person").fetchone()[0] == 3   # no duplicate group for Ann

def check_export():
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        src = tmp / "clip.mp4"
        src.write_bytes(b"x")
        out = tmp / "out"
        first = library.export_file(src, out)
        second = library.export_file(src, out)
        assert first.name == "clip.mp4" and second.name == "clip (2).mp4"  # never overwrites
        linked = library.export_file(src, out, link=True)
        assert linked.name == "clip (3).mp4" and os.path.samefile(linked, src)

def check_presets():
    import os, presets
    with tempfile.TemporaryDirectory() as tmp:
        os.environ["FRAMEDORI_PRESETS"] = str(Path(tmp) / "sub" / "p.json")
        assert presets.load() == {}
        presets.save("A", {"Instagram": ["1080:1920", "1.25:1"]}, "photo")
        assert presets.load()["A"] == {"rules": {"Instagram": ["9:16", "5:4"]}, "type": "photo"}
        for bad in (("", {"x": ["9:16"]}), ("B", {}), ("B", {"x": []}), ("B", {"x": ["0:1"]})):
            try:
                presets.save(*bad); assert False, bad
            except ValueError:
                pass
        assert presets.delete("A") and not presets.delete("A") and presets.load() == {}
        del os.environ["FRAMEDORI_PRESETS"]

def check_platforms():
    assert library.platform_key("Instagram") == library.platform_key("insta") == "instagram"
    assert library.platform_key("YT") == "youtube" and library.platform_key("holiday") is None
    assert library.is_sort_output("Instagram + Facebook") and library.is_sort_output("all platforms")
    assert library.is_sort_output("snapchat", {"snapchat"}) and not library.is_sort_output("raw clips")
    assert library.norm_shape("1080:1920") == library.norm_shape("9:16") == "9:16"   # equal ratios are one shape
    assert library.norm_shape("1.25:1") == library.norm_shape("5:4") == "5:4"       # decimals name the same shape
    try:
        library.norm_shape("0:1"); assert False, "0:1 must be refused"
    except ValueError:
        pass
    assert library.norm_shape("10:14") == "5:7" and library.norm_shape("1200:628") == "1.91:1"

    db = sqlite3.connect(":memory:")
    db.executescript(library.SCHEMA)
    for name, kind in library.NEW_COLUMNS:
        db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
    for vid, shape in enumerate(["9:16", "4:5", "16:9", "135:256", "3:4"], 1):
        db.execute("INSERT INTO video(id,path,bucket) VALUES(?,?,?)", (vid, f"{vid}.mp4", shape))
    three = {"instagram": ("9:16", "4:5", "1:1"), "facebook": ("9:16", "4:5", "1:1", "16:9"), "youtube": ("16:9", "9:16")}
    groups, misfits = library.sort_plan(db, [1, 2, 3, 4, 5], three)
    assert groups == {"all platforms": [1], "instagram + facebook": [2], "facebook + youtube": [3]}
    assert misfits == [4, 5]
    two = {"instagram": ("9:16",), "youtube": ("16:9", "9:16")}
    assert library.sort_plan(db, [1], two)[0] == {"instagram + youtube": [1]}  # 2 platforms: named, not "all"

    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        src = tmp / "clip.mp4"
        src.write_bytes(b"xy")
        out = tmp / "instagram"
        assert not library.already_copied(src, out)
        library.export_file(src, out)
        assert library.already_copied(src, out)
        # a different photo with the same name and size is not a copy: it is saved as 'clip (2).mp4' once
        other = tmp / "other" / "clip.mp4"
        other.parent.mkdir()
        other.write_bytes(b"zz")
        assert not library.already_copied(other, out)
        assert library.export_file(other, out).name == "clip (2).mp4"
        assert library.already_copied(other, out) and library.already_copied(src, out)

def check_edit():
    import edit
    assert edit.size_for("9:16") == (1080, 1920) and edit.size_for("4:5") == (1080, 1350)
    assert edit.size_for("16:9") == (1920, 1080) and edit.size_for("1:1") == (1080, 1080)
    w = lambda word, s, e: {"word": word, "start": s, "end": e}
    words = [w("one", 0, .3), w("two", .3, .6), w("three", .6, .9), w("four.", .9, 1.2), w("five", 3, 3.3)]
    assert [len(g) for g in edit.lines(words, 3)] == [3, 1, 1]           # max 3, break at "." and at the pause
    ass = edit.build_ass(1080, 1920, words, "bold", 3, [{"text": "Hook {x}", "start": 0, "end": 2}])
    assert ass.count("Dialogue:") == 4 and r"{\k30}ONE" in ass and "Hook (x)" in ass  # braces can't inject tags
    for bad in ({"source": "a", "colour": 1}, {}, {"source": "a", "fit": "zoom"},
                {"source": "a", "texts": [{"text": "x", "start": 0}]}, {"source": "a", "music": {}}):
        try:
            edit.check_plan(bad)
            raise AssertionError(bad)
        except ValueError:
            pass
    assert library.is_sort_output("Edited")

def check_quality():
    assert library.quality_issue(200, 10) == "dark" and library.quality_issue(5, 100) == "blurry"
    assert library.quality_issue(200, 100) is None and library.quality_issue(None, None) is None
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "a.bin").write_bytes(b"x" * 300000)
        (tmp / "a (1).bin").write_bytes(b"x" * 300000)
        (tmp / "b.bin").write_bytes(b"y" * 300000)
        assert library.fingerprint(tmp / "a.bin") == library.fingerprint(tmp / "a (1).bin") != library.fingerprint(tmp / "b.bin")
        db = sqlite3.connect(":memory:")
        db.row_factory = sqlite3.Row
        db.execute("CREATE TABLE video(id INTEGER, path TEXT, fingerprint TEXT, sharp REAL, bright REAL)")
        for i, name in enumerate(("a (1).bin", "a.bin", "b.bin"), 1):
            db.execute("INSERT INTO video VALUES(?,?,?,?,?)", (i, str(tmp / name), library.fingerprint(tmp / name), 100, 100))
        kept, dropped = library.drop_duplicates(db, [1, 2, 3])
        assert kept == [2, 3] and len(dropped) == 1 and dropped[0][0].endswith("a (1).bin")

def check_shotplan():
    import json
    import random
    import shotplan as sp
    # same hash recipe as the phone app (MomentsTest asserts the same two values)
    assert sp.source_key("x") == "fffffffffd33" and sp.source_key("content://media/external/video/media/42") == "0645f56c08d0"
    assert sp.source_key("मुस्कान") == "0148f5830ed2" and sp.source_key("clips/a.mp4") == "7d122f536cf3"
    assert sp.source_key("VID_\U0001F600.mp4") == "b0d314a6e999"   # outside the BMP: two UTF-16 units, as on the phone
    assert sp.clean_name("  Street   food \n") == "Street food" and sp.clean_name(" \t ") is None and len(sp.clean_name("x" * 99)) == 40
    assert sp.kind_for("calm") == "mood" and sp.kind_for("MOUNTAINS") == "theme" and sp.kind_for("Manali 2026") == "custom"
    assert sp.csv_cell("=SUM(A1)") == "'=SUM(A1)" and sp.csv_cell("a,b") == '"a,b"' and sp.csv_cell("a\nb") == "a b"
    assert sp.csv_cell("मुस्कान") == "मुस्कान" and sp._secs(1250) == "1.3" and sp._secs(0) == "0.0"

    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp).resolve()
        db = sqlite3.connect(":memory:")
        db.row_factory = sqlite3.Row
        db.executescript(library.SCHEMA)
        for name, kind in library.NEW_COLUMNS:
            db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")

        def add(rel, w, h, seconds, audio, created):
            p = folder / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"")
            db.execute("DELETE FROM video WHERE path=?", (str(p),))   # what a re-scan does
            db.execute("INSERT INTO video(path,width,height,duration,kind,has_audio,created) VALUES(?,?,?,?,'video',?,?)",
                       (str(p), w, h, seconds, audio, created))
            return str(p)
        a = add("a.mp4", 1080, 1920, 20.0, 1, "2024-05-01 10:00:00")
        b = add("sub/b.mp4", 1080, 1920, 20.0, 0, "2024-05-02 10:00:00")
        c = add("c.mp4", 1920, 1080, 20.0, 1, "2024-05-03 10:00:00")
        add("nodur.mp4", 1080, 1920, 0, 1, "2024-05-04 10:00:00")

        # tags and moments: keyed by path, so a re-scan of the file keeps them
        assert sp.add_tag(db, b, "calm") == ("mood", "calm") and sp.add_tag(db, b, "CALM")[1] == "CALM"
        assert [t["name"] for t in sp.tags_of(db, b)] == ["CALM"]                      # one tag, not two
        sp.add_tag(db, b, "Beach", start_ms=2000, end_ms=6000)
        for bad in (dict(name=" "), dict(name="x", kind="nope"), dict(name="x", start_ms=5, end_ms=5), dict(name="x", start_ms=5)):
            try:
                sp.add_tag(db, b, **bad)
                raise AssertionError(bad)
            except ValueError:
                pass
        mid = sp.add_moment(db, b, 8000, 11000, "waves")
        for bad in ((-1, 2000), (1000, 1200), (30000, 33000)):
            try:
                sp.add_moment(db, b, *bad, duration_ms=20000)
                raise AssertionError(bad)
            except ValueError:
                pass
        b = add("sub/b.mp4", 1080, 1920, 20.0, 0, "2024-05-02 10:00:00")                 # re-scan: new video id
        assert len(sp.tags_of(db, b)) == 2 and sp.moments_of(db, b)[0]["label"] == "waves"
        assert sp.tag_filter_ok(sp.tags_of(db, b), {"mood": ["calm"], "theme": ["beach", "snow"]})
        assert not sp.tag_filter_ok(sp.tags_of(db, b), {"mood": ["calm"], "theme": ["snow"]})   # AND across groups
        assert sp.remove_tag(db, b, "beach") == 1 and sp.delete_moment(db, mid) == 1 and sp.delete_moment(db, mid) == 0
        sp.add_moment(db, b, 8000, 11000, "waves")
        sp.add_tag(db, b, "Beach", start_ms=9000, end_ms=10000)

        # planning: explained, bounded by the clip, deterministic, honest about a shortfall
        clips = sp.load_clips(db, folder, db.execute("SELECT * FROM video ORDER BY path").fetchall())
        plan = sp.build(clips, "9:16", 12_000)
        rows = plan["rows"]
        assert rows[0]["role"] == "Hook" and rows[0]["source_name"] == "b.mp4" and "marked moment" in rows[0]["reason"]
        assert (rows[0]["in_ms"], rows[0]["out_ms"], rows[0]["caption"]) == (8000, 11000, "waves")
        assert plan["total_ms"] == 12_000 and plan["shortfall_ms"] == 0
        assert [r["no"] for r in rows] == list(range(1, len(rows) + 1))
        assert all(y["cumulative_ms"] == x["cumulative_ms"] + y["out_ms"] - y["in_ms"] for x, y in zip(rows, rows[1:]))
        assert all(0 <= r["in_ms"] < r["out_ms"] <= 20_000 for r in rows) and not any(r["source_name"] == "nodur.mp4" for r in rows)
        assert any("nodur.mp4: no duration" in n for n in plan["notes"])
        land = next(r for r in sp.build(clips, "9:16", 30_000)["rows"] if r["source_name"] == "c.mp4")
        assert land["crop"] == "crop to 9:16 keeps 31% of the frame"
        short = sp.build(clips[:1], "9:16", 60_000)
        assert short["shortfall_ms"] > 0 and short["notes"][-1].startswith("Short by")
        shuffled = list(clips)
        random.Random(4).shuffle(shuffled)
        assert sp.build(shuffled, "9:16", 12_000) == plan and sp.build([], "16:9", 30_000)["rows"] == []

        # export carries no absolute path and no spreadsheet formula; the JSON is versioned
        doc = sp.to_document([plan], 'Trip "2026"')
        text = json.dumps(doc, ensure_ascii=False)
        assert doc["schema"] == "framedori.shotplan" and doc["version"] == 1 and "Trip" in text
        csv = sp.to_csv([plan])
        assert csv.startswith("\ufeffplan,shot,role,source_id") and csv.endswith("\r\n")
        assert str(folder) not in csv and str(folder) not in text and str(folder).replace("\\", "\\\\") not in text

        # reading it back: nothing is trusted, nothing crashes, missing media is reported
        round_trip = json.loads(text)
        ok = sp.check(round_trip, folder, db)
        assert ok["ok"] and ok["found"] == ok["shots"] == len(rows), ok
        (folder / "c.mp4").unlink()                                                   # gone from disk, still indexed
        gone = sp.check(round_trip, folder, db)
        assert not gone["ok"] and any("c.mp4" in m for m in gone["missing"]) and gone["found"] == gone["shots"] - len(gone["missing"])
        (folder / "elsewhere").mkdir()
        (folder / "sub" / "b.mp4").rename(folder / "elsewhere" / "b.mp4")             # moved: found again by its name
        db.execute("UPDATE video SET path=? WHERE path=?", (str(folder / "elsewhere" / "b.mp4"), b))
        moved = sp.check({**round_trip, "plans": [{"shots": [dict(s) for s in round_trip["plans"][0]["shots"] if s["source_name"] == "b.mp4"]}]}, folder, db)
        assert moved["found"] == 1 and not moved["missing"], moved
        short_doc = json.loads(text)
        short_doc["plans"][0]["shots"][0]["out_ms"] = 99_000
        assert any("ends at 99000" in m for m in sp.check(short_doc, folder, db)["out_of_range"])
        add("other/a.mp4", 1080, 1920, 20.0, 1, "2024-06-01 10:00:00")
        names_only = {"schema": sp.SCHEMA, "version": 1, "plans": [{"destination": "9:16", "shots": [
            {"no": 1, "source_name": "a.mp4", "in_ms": 0, "out_ms": 1000}]}]}
        assert sp.check(names_only, folder, db)["ambiguous"]                           # two a.mp4, no source_path to tell them apart
        names_only["plans"][0]["shots"][0]["source_path"] = "other/a.mp4"
        assert sp.check(names_only, folder, db)["found"] == 1
        for evil in ("../a.mp4", "C:/a.mp4", "/etc/a.mp4", "\\\\server\\share\\a.mp4", "sub\\..\\a.mp4"):
            names_only["plans"][0]["shots"][0]["source_path"] = evil
            assert sp.check(names_only, folder, db)["invalid"], evil
        for junk in ({"schema": sp.SCHEMA, "version": 2, "plans": []}, {"schema": "other"}, [], "x", {"schema": sp.SCHEMA, "version": "1"}):
            assert sp.check(junk, folder, db)["ok"] is False and "error" in sp.check(junk, folder, db)
        weird = {"schema": sp.SCHEMA, "version": 1, "plans": [5, {"shots": 3}, {"shots": [None, {"source_name": 4}, {"source_name": "a.mp4", "in_ms": "0", "out_ms": 5}]}]}
        assert len(sp.check(weird, folder, db)["invalid"]) == 3                          # reported, never raised

def check_subs():
    import edit
    w = lambda word, s, e: {"word": word, "start": s, "end": e}
    words = [w("Hello", 0, .4), w("there", .4, .8), w("friend.", .8, 1.2), w("Next", 3, 3.4), w("line", 3.4, 3.8)]
    assert edit.cue_time(3661.5, ",") == "01:01:01,500" and edit.cue_time(-1, ".") == "00:00:00.000"
    srt, n = edit.subtitles(words, "srt")
    assert n == 2 and srt == ("1\n00:00:00,000 --> 00:00:01,200\nHello there friend.\n\n"
                              "2\n00:00:03,000 --> 00:00:03,800\nNext line\n\n")
    vtt, _ = edit.subtitles(words, "vtt")
    assert vtt.startswith("WEBVTT\n\n00:00:00.000 --> 00:00:01.200\nHello there friend.\n\n") and "\n2\n" not in vtt
    part, n = edit.subtitles(words, "srt", t0=3.0, t1=4.0)                       # a trimmed clip: times start at 0
    assert n == 1 and "00:00:00,000 --> 00:00:00,800\nNext line" in part
    clipped, _ = edit.subtitles(words, "srt", t0=0, t1=1.0)
    assert "00:00:00,000 --> 00:00:01,000" in clipped                            # a cue never runs past the kept range
    assert "a -> b" in edit.subtitles([w("a --> b", 0, 1)], "srt")[0]            # a word cannot fake a cue line
    assert edit.subtitles([], "srt") == ("", 0)
    try:
        edit.subtitles(words, "ass")
        raise AssertionError("unknown format")
    except ValueError:
        pass

def check_smiles():
    import shotplan as sp
    obs = lambda *r: [(i * 2000, v, True) for i, v in enumerate(r)]
    # the same vectors as MomentsTest.kt (smile prototype): the phone and the PC must give the same ranges
    assert sp.smile_ranges(obs(0.7, 0.95, 0.7), "balanced", 20_000, 2000) == []                  # three samples: unclear
    r = sp.smile_ranges(obs(0.9, 0.9, 0.9, 0.9, 1.05, 0.9), "balanced", 20_000, 2000)
    assert len(r) == 1 and r[0][0] <= 8000 <= r[0][1]
    assert len(sp.smile_ranges(obs(0.6, 0.6, 0.6, 0.6, 0.75, 0.6), "balanced", 20_000, 2000)) == 1   # relative to the clip's median
    assert sp.smile_ranges(obs(0.8, 0.8, 0.8, 0.8, 0.8), "loose", 20_000, 2000) == []
    two = [(i * 2000, v, True) for i, v in enumerate((.8, .8, .8, .8, .8, .95, .95, .8, .8, .8, .8, .8, .95))]
    assert sp.smile_ranges(two, "balanced", 25_000, 2000) == [(9000, 13000), (23000, 25000)]       # merged, clipped to the clip
    assert sp.smile_ranges([(t, v, False) for t, v, _ in obs(.8, .8, .8, .8, 1.1)], "loose", 20_000, 2000) == []   # sideways faces
    assert abs(sp.mouth_ratio(0, 0, 10, 0, 2.5, 5, 7.5, 5) - 0.5) < 1e-9 and sp.mouth_ratio(1, 1, 1, 1, 0, 0, 1, 0) == -1
    assert sp.smile_gap_ms(20_000) == 2000 and sp.smile_gap_ms(900_000) == 10_000 and sp.smile_gap_ms(None) == 2000
    # saving: suggestions are replaced, confirmed tags and ranges stay, nothing else is touched
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.executescript(library.SCHEMA)
    sp.add_tag(db, "a.mp4", "Smiling", "expression", 9000, 13000)
    sp.add_tag(db, "a.mp4", "Beach")
    db.execute("INSERT INTO media_tag(path,kind,name,start_ms,end_ms,state,origin) VALUES('a.mp4','expression','Smiling',100,900,'suggested','model')")
    real = sp.smile_observations
    sp.smile_observations = lambda *a, **k: (two, 13)
    try:
        shown = sp.suggest_smiles(db, "a.mp4", 25_000, "balanced", None, apply=False)
        assert shown["suggestions"] == [{"start_ms": 23000, "end_ms": 25000}] and not shown["saved"]   # 9-13 s is already confirmed
        assert [t["start_ms"] for t in sp.tags_of(db, "a.mp4") if t["state"] == "suggested"] == [100]      # a dry run changes nothing
        sp.suggest_smiles(db, "a.mp4", 25_000, "balanced", None, apply=True)
    finally:
        sp.smile_observations = real
    got = {(t["name"], t["start_ms"], t["state"]) for t in sp.tags_of(db, "a.mp4")}
    assert got == {("Smiling", 9000, "confirmed"), ("Beach", -1, "confirmed"), ("Smiling", 23000, "suggested")}, got
    assert sp.tag_filter_ok(sp.tags_of(db, "a.mp4"), {"expression": ["Smiling"]})                     # the confirmed one counts
    only = [t for t in sp.tags_of(db, "a.mp4") if t["state"] == "suggested"]
    assert not sp.tag_filter_ok(only, {"expression": ["Smiling"]})                                     # a suggestion never does

def check_trips():
    import shotplan as sp
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.executescript(library.SCHEMA)
    first = sp.add_trip(db, "  Manali   2026 ", "2026-05-02", "2026-05-09", "snow \n and food")
    assert sp.trips(db) == [{"id": first, "title": "Manali 2026", "start_day": "2026-05-02", "end_day": "2026-05-09", "notes": "snow and food"}]
    assert sp.trip_range(db, "manali 2026") == ("2026-05-02", "2026-05-09") == sp.trip_range(db, str(first))   # by title (any case) or id
    open_end = sp.add_trip(db, "Goa", "2026-12-20", None)
    assert sp.trip_range(db, "Goa") == ("2026-12-20", None)
    assert [t["title"] for t in sp.trips(db)] == ["Goa", "Manali 2026"]          # newest first
    for bad in (dict(title=" "), dict(title="x"), dict(title="x", start="2026-13-01"), dict(title="x", start="05/02/2026"),
                dict(title="x", start="2026-05-09", end="2026-05-02")):
        try:
            sp.add_trip(db, **bad)
            raise AssertionError(bad)
        except ValueError:
            pass
    sp.add_trip(db, "Goa", "2027-01-01", "2027-01-05")
    try:
        sp.trip_range(db, "Goa")
        raise AssertionError("two trips called Goa must not pick one silently")
    except ValueError as bad:
        assert "more than one" in str(bad).lower()
    try:
        sp.trip_range(db, "nowhere")
        raise AssertionError("unknown trip")
    except ValueError:
        pass
    # a trip is just a capture-date filter: both ends inclusive, an open end is open
    for name, kind in library.NEW_COLUMNS:
        db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
    for i, day in enumerate(("2026-05-01 23:59:59", "2026-05-02 00:00:00", "2026-05-09 23:59:59", "2026-05-10 00:00:00")):
        db.execute("INSERT INTO video(path,kind,created) VALUES(?,?,?)", (f"p{i}", "video", day))
    clause, args = library.where(since="2026-05-02", until="2026-05-09")
    assert [r["path"] for r in db.execute("SELECT path FROM video" + clause + " ORDER BY path", args)] == ["p1", "p2"]
    assert sp.delete_trip(db, "manali 2026") == 1 and [t["title"] for t in sp.trips(db)] == ["Goa", "Goa"]
    assert open_end in {t["id"] for t in sp.trips(db)}

def check_render():
    """Cut and join real (synthetic) clips: sizes, length, sound, and that nothing but the output is left behind."""
    import shutil
    import subprocess
    import compose
    import shotplan as sp
    if not shutil.which("ffmpeg"):
        print("check_render skipped: ffmpeg is not installed")
        return
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp).resolve() / "shoot"
        folder.mkdir()
        def clip(name, size, tone):
            cmd = ["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", f"testsrc2=size={size}:rate=30:duration=4"]
            cmd += ["-f", "lavfi", "-i", "sine=frequency=440:duration=4", "-c:a", "aac"] if tone else []
            subprocess.run(cmd + ["-c:v", "libx264", "-pix_fmt", "yuv420p", str(folder / name)], check=True, creationflags=library.FLAGS)
        clip("wide.mp4", "1920x1080", True)
        clip("tall.mp4", "1080x1920", False)
        db = sqlite3.connect(":memory:")
        db.row_factory = sqlite3.Row
        db.executescript(library.SCHEMA)
        for name, kind in library.NEW_COLUMNS:
            db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
        for name, w, h, audio in (("wide.mp4", 1920, 1080, 1), ("tall.mp4", 1080, 1920, 0)):
            db.execute("INSERT INTO video(path,width,height,duration,kind,has_audio) VALUES(?,?,?,4.0,'video',?)",
                       (str(folder / name), w, h, audio))
        def doc(*shots, dest="9:16"):
            return {"schema": sp.SCHEMA, "version": 1, "plans": [{"destination": dest, "shots": [
                {"no": i, "source_name": n, "source_path": n, "in_ms": a, "out_ms": b} for i, (n, a, b) in enumerate(shots, 1)]}]}
        before = {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in folder.iterdir()}
        out = Path(tmp) / "out" / "reel.mp4"
        res = compose.render_plan(doc(("wide.mp4", 500, 2500), ("tall.mp4", 0, 1500)), folder, db, out, fit="blur")
        got = library.probe(out)
        assert (got["width"], got["height"]) == (1080, 1920) and abs(got["duration"] - 3.5) < 0.5 and got["has_audio"], res
        assert res["shots"] == 2 and res["silent_sources"] == ["tall.mp4"] and Path(res["preview"]).is_file()
        assert sorted(p.name for p in out.parent.iterdir()) == ["reel.mp4", "reel_preview.jpg"]   # no temp folder, no .part file
        crop = compose.render_plan(doc(("wide.mp4", 0, 1000), ("tall.mp4", 1000, 2000)), folder, db, Path(tmp) / "out" / "crop.mp4")
        assert library.probe(Path(crop["output"]))["duration"] > 1.5
        mute = compose.render_plan(doc(("tall.mp4", 0, 1000)), folder, db, Path(tmp) / "out" / "mute.mp4", fit="blur")
        assert mute["audio"] == "none" and not library.probe(Path(mute["output"]))["has_audio"]
        wide = compose.render_plan(doc(("wide.mp4", 0, 1000), dest="16:9"), folder, db, Path(tmp) / "out" / "wide.mp4", fit="blur")
        assert wide["pixels"] == "1920x1080"
        assert {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in folder.iterdir()} == before   # sources untouched
        # refusals leave nothing behind
        for bad, expect in ((dict(target=out), "already exists"), (dict(target=folder / "wide.mp4", overwrite=True), "overwrite one of the source"),
                            (dict(target=Path(tmp) / "x.mov"), ".mp4")):
            try:
                compose.render_plan(doc(("wide.mp4", 0, 1000)), folder, db, **bad)
                raise AssertionError(bad)
            except ValueError as err:
                assert expect in str(err), err
        for broken, expect in ((doc(("gone.mp4", 0, 1000)), "missing"), (doc(("wide.mp4", 0, 9000)), "out_of_range"),
                               (doc(("wide.mp4", 3900, 4100)), "only"), ({"schema": "other"}, "Not a")):
            try:
                compose.render_plan(broken, folder, db, Path(tmp) / "out" / "never.mp4")
                raise AssertionError(broken)
            except ValueError as err:
                assert expect in str(err), err
        assert not (Path(tmp) / "out" / "never.mp4").exists() and not list((Path(tmp) / "out").glob(".framedori-render-*"))
        two = doc(("wide.mp4", 0, 1000))
        two["plans"].append({"destination": "16:9", "shots": []})
        try:
            compose.pick_plan(two, None)
            raise AssertionError("two plans need --dest")
        except ValueError:
            pass

def check_feelings():
    """Feeling tags: the face model's shares, the relative sound-and-motion pass, and the filter and folders that read them."""
    import shutil
    import subprocess
    import cv2
    import numpy as np
    import feelings
    p = feelings.softmax(np.array([2.0, 0.0, -1.0]))
    assert abs(p.sum() - 1) < 1e-6 and p.argmax() == 0
    shares = lambda **kw: [kw.get(c, 0.0) for c in feelings.CLASSES]
    assert feelings.face_feelings(shares(happiness=0.6, neutral=0.4)) == ["Happy"]
    assert feelings.face_feelings(shares(neutral=0.9, sadness=0.1)) == []          # mostly neutral faces earn no tag
    assert feelings.face_feelings(shares(happiness=0.4, surprise=0.4, neutral=0.2)) == ["Happy", "Surprised"]
    # Excited / Calm are relative to the other clips: the busiest are Excited, the quietest Calm, the middle neither
    measures = {f"c{i}": (-40.0 + 3 * i, 0.01 * (i + 1)) for i in range(10)}
    tags = feelings.energy_tags(measures)
    assert tags["c9"] == "Excited" and tags["c0"] == "Calm" and "c5" not in tags
    assert feelings.energy_tags({k: measures[k] for k in list(measures)[:5]}) == {}       # too few to compare
    assert "silent" not in feelings.energy_tags({**measures, "silent": (None, None)})
    if feelings.ready():   # the real model loads in OpenCV and answers for any picture
        net = cv2.dnn.readNetFromONNX(str(feelings.MODEL))
        ok, jpg = cv2.imencode(".jpg", np.random.default_rng(0).integers(0, 255, (80, 80, 3), dtype=np.uint8))
        shares_out = feelings.face_probs(net, jpg.tobytes())
        assert len(shares_out) == len(feelings.CLASSES) and abs(shares_out.sum() - 1) < 1e-4
        assert feelings.face_probs(net, b"not a picture") is None
    else:
        print("check_feelings: the face model file is missing, so the model part was skipped")
    if shutil.which("ffmpeg"):   # a loud, moving clip measures higher than a silent still one
        with tempfile.TemporaryDirectory() as tmp:
            def clip(name, video, audio):
                subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", video, "-f", "lavfi", "-i", audio,
                                "-t", "4", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", str(Path(tmp) / name)],
                               check=True, creationflags=library.FLAGS)
            clip("busy.mp4", "testsrc2=size=320x240:rate=30", "sine=frequency=440")
            clip("still.mp4", "color=c=gray:size=320x240:rate=30", "anullsrc=r=44100:cl=mono")
            busy, still = (feelings.clip_energy(Path(tmp) / n) for n in ("busy.mp4", "still.mp4"))
            assert busy[0] > still[0] + 20 and busy[1] > still[1] + 0.01, (busy, still)
    # the filter and the folders read the same tags
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.executescript(library.SCHEMA)
    for name, kind in library.NEW_COLUMNS + library.EXTRA_COLUMNS:
        db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp).resolve()
        for i, (name, bucket) in enumerate((("a.mp4", "9:16"), ("b.mp4", "16:9"), ("c.mp4", "9:16")), 1):
            (base / "src").mkdir(exist_ok=True)
            (base / "src" / name).write_bytes(b"x" * 10)
            db.execute("INSERT INTO video(id,path,bucket,kind) VALUES(?,?,?,'video')", (i, str(base / "src" / name), bucket))
        def tag(name, mood, state="confirmed"):
            db.execute("INSERT INTO media_tag(path,kind,name,state,origin) VALUES(?, 'mood', ?, ?, 'auto')",
                       (str(base / "src" / name), mood, state))
        tag("a.mp4", "Happy"); tag("a.mp4", "Excited"); tag("b.mp4", "Sad"); tag("c.mp4", "Happy", "suggested")
        ids = lambda **f: [r[0] for r in db.execute("SELECT id FROM video" + library.where(**f)[0] + " ORDER BY id", library.where(**f)[1])]
        assert ids(feeling="Happy") == [1] and ids(feeling="Sad") == [2] and ids(feeling="Calm") == []   # a suggestion is not a tag yet
        assert ids(feeling="Happy", ratio="9:16") == [1] and ids(feeling="Sad", ratio="9:16") == []         # with the ratio filter
        done, issues = library.export(db, [1, 2, 3], base / "out", by="feeling/ratio")
        tree = sorted(Path(x).relative_to(base / "out").as_posix() for x in done)
        assert tree == ["Excited/9x16/a.mp4", "Happy/9x16/a.mp4", "No feeling found/9x16/c.mp4", "Sad/16x9/b.mp4"] and not issues, tree
        assert all((base / "src" / n).read_bytes() == b"x" * 10 for n in ("a.mp4", "b.mp4", "c.mp4"))   # originals untouched
        # a manual mood tag survives a new run; an old automatic one is replaced
        db.execute("INSERT INTO media_tag(path,kind,name,origin) VALUES(?, 'mood', 'Calm', 'manual')", (str(base / "src" / "b.mp4"),))
        res = feelings.analyse(db, energy=False)
        left = {(Path(r["path"]).name, r["name"]) for r in db.execute("SELECT path,name FROM media_tag WHERE kind='mood'")}
        assert ("b.mp4", "Calm") in left and ("b.mp4", "Sad") not in left and res["files"] == 3, left

def check_reel():
    """A video from clips and a song: caption themes, the beat, cuts on the beat, the plan's checks, and the render."""
    import json
    import shutil
    import subprocess
    import wave
    import numpy as np
    import compose
    import edit
    import reel
    import shotplan as sp
    # every caption theme makes captions; Hindi letters and their vowel marks stay together in the typewriter theme
    words = [{"word": w, "start": i * 0.4, "end": i * 0.4 + 0.35} for i, w in enumerate("best day ever with you".split())]
    for name in edit.THEME_NAMES:
        ass = edit.build_ass(1080, 1920, words, name, 3, [])
        assert f"Style: {name}," in ass and ass.count("Dialogue:") >= 2, name
    typed = edit.build_ass(1080, 1920, [{"word": "नमस्ते", "start": 0.0, "end": 1.2}], "type", 3, [])
    assert typed.count("Dialogue:") == 4 and "Nirmala UI" in typed, typed
    # words for hand-written captions: spread by length, and each caption ends its own line
    cw = reel.cue_words([{"text": "ab cdef", "start_ms": 1000, "end_ms": 4000}, {"text": "xy", "start_ms": 4000, "end_ms": 5000}])
    assert [(w["word"], w["start"], w["end"]) for w in cw] == [("ab", 1.0, 2.0), ("cdef", 2.0, 4.0), ("xy", 4.0, 5.0)]
    assert [bool(w.get("br")) for w in cw] == [False, True, True] and [len(g) for g in edit.lines(cw, 3)] == [2, 1]
    # the edit block of a plan from outside is checked
    good = {"music": {"track": "s.wav", "start_s": 0.2}, "sound": "mix", "captions": {
        "theme": "pop", "source": "cues", "cues": [{"text": "hi", "start_ms": 0, "end_ms": 500}]}}
    reel.check_edit(good)
    for bad in ({"music": {"track": "../x.wav"}}, {"captions": {"theme": "neon"}}, {"captions": {"source": "cues"}}, {"surprise": 1},
                {"sound": "mix"}, {"title": "x" * 200}, {"fit": "zoom"}, {"texts": [{"text": "a", "start": 0, "end": 1, "at": "left"}]}):
        try:
            reel.check_edit(bad)
            raise AssertionError(bad)
        except ValueError:
            pass
    # planning cuts on the beat (no files needed)
    grid = {"bpm": 100.0, "period": 0.6, "first_beat": 0.17, "seconds": 40.0, "confident": True}
    clip = lambda i, secs, moments=(): sp.Clip(id=f"c{i}.mp4", name=f"c{i}.mp4", ratio=9 / 16, duration_ms=round(secs * 1000), width=1080,
                                               height=1920, has_audio=True, captured=f"2026-05-0{i} 10:00:00", path=f"c{i}.mp4",
                                               moments=list(moments))
    shots = reel.plan([clip(i, 9) for i in (3, 1, 2, 5, 4)], grid, "9:16", 30)
    rows = shots["rows"]
    assert shots["total_ms"] == 30000 and len(rows) == 8 and not shots["notes"], (shots["total_ms"], len(rows), shots["notes"])
    names = [r["source_name"] for r in rows]
    assert names == ["c1.mp4", "c1.mp4", "c2.mp4", "c2.mp4", "c3.mp4", "c3.mp4", "c4.mp4", "c5.mp4"] and rows[0]["role"] == "Hook"   # filmed order
    cum = 0
    for r in rows:
        cum += r["out_ms"] - r["in_ms"]
        assert r["cumulative_ms"] == cum and abs(cum / 600 - round(cum / 600)) * 600 < 34, r   # every cut within a frame of a beat
        assert 0 <= r["in_ms"] and r["out_ms"] <= 9000 - 100, r
    assert reel.shot_beats(0.5) == 6 and reel.shot_beats(1.0) == 4 and reel.shot_beats(0.3) == 12
    many = reel.plan([clip(i, 9) for i in range(1, 10)], grid, "9:16", 8)
    assert len(many["rows"]) == 2 and "best 2" in many["notes"][0]
    tiny = reel.plan([clip(1, 9), clip(2, 0.4)], grid, "9:16", 6)
    assert {r["source_name"] for r in tiny["rows"]} == {"c1.mp4"} and "c2.mp4: shorter than one beat" in tiny["notes"][0]
    one = reel.plan([clip(1, 30)], grid, "9:16", 20)["rows"]   # one long clip: several windows that do not overlap
    assert len(one) == 5 or len(one) == 6
    spans = sorted((r["in_ms"], r["out_ms"]) for r in one)
    assert all(b[0] >= a[1] - (a[1] - a[0]) * 0.3 for a, b in zip(spans, spans[1:])), spans
    marked = reel.plan([clip(1, 20, [{"start_ms": 5000, "end_ms": 9000, "label": "toast"}])], grid, "9:16", 4)["rows"][0]
    assert marked["in_ms"] == 5000 and "marked moment" in marked["reason"], marked
    try:
        reel.plan([clip(1, 0.4)], grid, "9:16", 6)
        raise AssertionError("nothing usable")
    except ValueError:
        pass
    # the beat of a click track, found from the sound alone
    def click_wav(path, bpm, offset, seconds=30, sr=22050):
        t = np.arange(int(seconds * sr)) / sr
        x = 0.05 * np.sin(2 * np.pi * 220 * t)
        k, burst = offset, np.exp(-np.arange(int(0.05 * sr)) / (0.01 * sr)) * np.sin(2 * np.pi * 1500 * np.arange(int(0.05 * sr)) / sr)
        while k < seconds - 0.1:
            i = int(k * sr)
            x[i:i + len(burst)] += burst
            k += 60 / bpm
        with wave.open(str(path), "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(sr)
            w.writeframes((np.clip(x, -1, 1) * 30000).astype("<i2").tobytes())
    if not shutil.which("ffmpeg"):
        print("check_reel: sound and render parts skipped: ffmpeg is not installed")
        return
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp).resolve()
        song = tmp / "songs"
        song.mkdir()
        for bpm, off in ((120, 0.3), (90, 0.41)):
            click_wav(song / f"click{bpm}.wav", bpm, off)
            found = reel.beats(song / f"click{bpm}.wav")
            err = ((found["first_beat"] - off + 30 / bpm) % (60 / bpm)) - 30 / bpm
            assert abs(found["bpm"] - bpm) < 0.3 and abs(err) < 0.03 and found["confident"], (bpm, off, found)
        assert [t.name for t in reel.tracks(song)] == ["click120.wav", "click90.wav"]
        assert reel.pick_track(reel.tracks(song), 10).name == "click120.wav"   # equally long: the first by name
        try:
            reel.tracks(tmp / "nothing")
            raise AssertionError("no tracks")
        except ValueError:
            pass
        # the render: three synthetic clips (the middle one has no sound) and a song
        folder = tmp / "shoot"
        folder.mkdir()
        for name, tone in (("a.mp4", True), ("b.mp4", False), ("c.mp4", True)):
            cmd = ["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=1080x1920:rate=30:duration=6"]
            cmd += ["-f", "lavfi", "-i", "sine=frequency=330:duration=6", "-c:a", "aac"] if tone else []
            subprocess.run(cmd + ["-c:v", "libx264", "-pix_fmt", "yuv420p", str(folder / name)], check=True, creationflags=library.FLAGS)
        db = sqlite3.connect(":memory:")
        db.row_factory = sqlite3.Row
        db.executescript(library.SCHEMA)
        for name, kind in library.NEW_COLUMNS:
            db.execute(f"ALTER TABLE video ADD COLUMN {name} {kind}")
        for i, (name, audio) in enumerate((("a.mp4", 1), ("b.mp4", 0), ("c.mp4", 1)), 1):
            db.execute("INSERT INTO video(path,width,height,duration,kind,has_audio,created) VALUES(?,1080,1920,6.0,'video',?,?)",
                       (str(folder / name), audio, f"2026-05-0{i} 10:00:00"))
        rows = db.execute("SELECT * FROM video ORDER BY path").fetchall()
        before = {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in folder.iterdir()}
        doc, track, found = reel.prepare(db, folder, rows, song, seconds=9, track="click120.wav", style="pop", title="Hello")
        assert track.name == "click120.wav" and abs(found["bpm"] - 120) < 0.3 and doc["edit"]["sound"] == "music"
        assert sp.check(doc, folder, db)["ok"]   # it is an ordinary shot plan too
        res = reel.render(doc, folder, db, tmp / "out" / "r.mp4", song)
        got = library.probe(Path(res["output"]))
        assert (got["width"], got["height"]) == (1080, 1920) and abs(got["duration"] - 9.0) < 0.2 and got["has_audio"], (res, got)
        assert res["audio"] == "music only" and res["captions_burned_in"] and res["captions"]["texts"] == 1 and res["bpm"] == 120
        # speech captions: each shot's words land on the output's timeline, after the shots before it
        seen, heard = [], []
        real_ass, real_speech = edit.build_ass, reel.speech_words
        edit.build_ass = lambda w, h, ws, *rest: (seen.append(ws), real_ass(w, h, ws, *rest))[1]
        reel.speech_words = lambda path, start, length, language=None: (
            heard.append((Path(path).name, language)), ([{"word": "hello", "start": 0.2, "end": 0.6}, {"word": "brave", "start": 0.7, "end": 1.0}, {"word": "world", "start": 1.1, "end": 1.5}], "en"))[1]
        try:
            talk, _, _ = reel.prepare(db, folder, rows, song, seconds=9, track="click120.wav", style="karaoke", captions="speech")
            assert talk["edit"]["sound"] == "mix"   # speech captions keep the voices
            res2 = reel.render(talk, folder, db, tmp / "out" / "t.mp4", song)
        finally:
            edit.build_ass, reel.speech_words = real_ass, real_speech
        assert res2["audio"] == "music, with the shots' sound under it" and res2["captions"] == {"words": 6, "language": "en", "texts": 0}, res2
        assert [h[0] for h in heard] == ["a.mp4", "c.mp4"] and heard[1][1] == "en"   # the silent clip is not listened to; the language is kept
        lengths = [(s["out_ms"] - s["in_ms"]) / 1000 for s in talk["plans"][0]["shots"]]
        assert abs(seen[0][3]["start"] - (lengths[0] + lengths[1] + 0.2)) < 1e-6, (seen[0], lengths)
        # a plan from elsewhere with cuts off the beat is moved onto it
        loose = json.loads(json.dumps(doc))
        loose["plans"][0]["shots"][0]["out_ms"] += 170
        loose["plans"][0]["shots"][1]["out_ms"] -= 230
        assert reel.snap(loose, folder, db) == 2
        total = 0
        for s in loose["plans"][0]["shots"]:
            total += s["out_ms"] - s["in_ms"]
            assert abs(total / 500 - round(total / 500)) * 500 < 34, loose["plans"][0]["shots"]
        assert reel.snap(loose, folder, db) == 0 and reel.snap({"plans": []}, folder, db) == 0   # already on the beat; no tempo = nothing to do
        # the brief for Claude, and an answer that comes back
        made = reel.brief(rows, folder, db, track, found, "9:16", 9, tmp / "brief", doc)
        assert made["clips_listed"] == 3 and Path(made["draft"]).is_file()
        text = (tmp / "brief" / "brief.md").read_text(encoding="utf-8")
        assert "click120.wav" in text and "reel-render" in text and "120 beats per minute" in text
        assert [c["name"] for c in json.loads((tmp / "brief" / "clips.json").read_text(encoding="utf-8"))["clips"]] == ["a.mp4", "b.mp4", "c.mp4"]
        answer = json.loads(Path(made["draft"]).read_text(encoding="utf-8"))
        answer["edit"]["captions"] = {"theme": "label", "source": "cues", "cues": [{"text": "हम साथ", "start_ms": 200, "end_ms": 2200}]}
        res3 = reel.render(answer, folder, db, tmp / "out" / "c.mp4", song / "click120.wav")   # a single file works as the music too
        assert res3["captions"]["words"] == 2 and res3["captions_burned_in"]
        for broken, expect in (({**doc, "edit": None}, "no \"edit\""), ({**doc, "edit": {"music": {"track": "nope.wav", "start_s": 0}}}, "not in")):
            try:
                reel.render(broken, folder, db, tmp / "out" / "never.mp4", song)
                raise AssertionError(broken)
            except ValueError as err:
                assert expect in str(err), err
        assert not (tmp / "out" / "never.mp4").exists() and not list((tmp / "out").glob(".framedori-render-*"))
        assert {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in folder.iterdir()} == before   # the clips are only read

if __name__ == "__main__":
    check_reel()
    check_feelings()
    check_subs()
    check_smiles()
    check_trips()
    check_render()
    check_shotplan()
    check_quality()
    check_bucket()
    check_dates()
    check_filters()
    check_cluster()
    check_export()
    check_platforms()
    check_presets()
    check_edit()
    print("all checks passed")
