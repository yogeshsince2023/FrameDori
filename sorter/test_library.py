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

if __name__ == "__main__":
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
