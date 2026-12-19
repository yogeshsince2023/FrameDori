"""Saved sort presets: a name, the platforms with their shapes, and the media type.
Kept in one JSON file per user (override with the FRAMEDORI_PRESETS environment variable), so a client's
rules are set once and reused: `cli.py sort <folder> --saved "Client A"`, or the Saved box in the Sort window.

    {"Client A": {"rules": {"Instagram": ["9:16", "4:5"], "Snapchat": ["9:16"]}, "type": "video"}}
"""
import json
import os
from pathlib import Path

import library

def path():
    return Path(os.environ.get("FRAMEDORI_PRESETS") or Path.home() / ".framedori" / "presets.json")

def load():
    try:
        data = json.loads(path().read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}

def _write(data):
    target = path()
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_suffix(".tmp")   # write whole, then swap: a crash never leaves half a file
    tmp.write_text(json.dumps(data, indent=1, ensure_ascii=False), encoding="utf-8")
    tmp.replace(target)

def save(name, rules, kind="video"):
    """rules: {platform name: [shapes]}. Shapes are simplified the same way sort rules are."""
    name = name.strip()
    if not name:
        raise ValueError("A preset needs a name.")
    if not rules:
        raise ValueError("A preset needs at least one platform.")
    if kind not in ("video", "photo", "all"):
        raise ValueError("Type must be video, photo or all.")
    clean = {}
    for platform, shapes in rules.items():
        if not platform.strip() or not shapes:
            raise ValueError("Every platform needs a name and at least one shape.")
        clean[platform.strip()] = [library.norm_shape(s) for s in shapes]
    data = load()
    data[name] = {"rules": clean, "type": kind}
    _write(data)

def delete(name):
    data = load()
    if name not in data:
        return False
    del data[name]
    _write(data)
    return True
