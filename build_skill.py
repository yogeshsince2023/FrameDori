"""Package the media-autofilter skill for a client computer.

python build_skill.py   ->  dist/media-autofilter/  and  dist/media-autofilter-<version>.zip

Source of truth is sorter/. Only what the skill needs is copied: no test footage, notes,
desktop app or virtual environment. Install on the client: see dist/media-autofilter/INSTALL.md.
"""
from pathlib import Path
import shutil
import tomllib
import zipfile

ROOT = Path(__file__).resolve().parent
SRC = ROOT / "sorter"
FILES = ["SKILL.md", "pyproject.toml", "uv.lock", ".python-version",
         "library.py", "cli.py", "edit.py", "compose.py", "app.py", "doctor.py", "presets.py", "shotplan.py", "feelings.py", "reel.py",
         "test_library.py",
         "models/yunet.onnx", "models/YuNet-LICENSE.md", "models/sface.onnx", "models/SFace-LICENSE",
         "models/emotion-ferplus-8.onnx", "models/FERPlus-LICENSE"]
INSTALL = """# Installing media-autofilter on a client computer (Windows)

1. Install Claude Code on the computer and sign in.
2. Copy this whole `media-autofilter` folder to `C:\\Users\\<name>\\.claude\\skills\\`
   (create the `skills` folder if it is not there). The result is
   `C:\\Users\\<name>\\.claude\\skills\\media-autofilter\\SKILL.md`.
3. Open Claude Code in any folder and type: **set up media-autofilter**
   Claude checks the computer, asks once before installing uv and FFmpeg (with winget),
   installs Python and the packages inside this folder, and runs a full self-test.
   It is ready when the self-test reports "ready": true. Takes about 5 minutes.
4. Use it: give Claude a folder path and ask, for example
   "sort D:\\Shoots\\Client A into my instagram and youtube folders".

Window version (no Claude needed): double-click `Video AutoFilter.cmd` in this folder. It opens the
app: choose a folder, scan, find a person by photo, sort into platform folders, copy picks. Same
engine and same face library as the skill. Needs uv (step 3 installs it) and works the same way.

Other tools (Codex, Cursor, Antigravity): copy the folder anywhere, then tell the agent
"read <that folder>/AGENTS.md and follow it". Setup and use are the same; only the place the
instructions are read from differs. Not tested on those tools yet.

Updating: replace this folder with the new version and say "set up media-autofilter" again.
Sorted folders and face names are kept (they live in the video folders and in
%LOCALAPPDATA%\\Video AutoFilter). Fixes Claude makes on the client computer are logged in
CHANGES.md inside this folder: copy that file back before replacing the folder.
"""

LAUNCHER = """@echo off
rem Opens the Video AutoFilter window. Needs uv (see INSTALL.md); the first start installs the packages.
cd /d "%~dp0"
uv run -q --project "%~dp0." python "%~dp0app.py"
if errorlevel 1 pause
"""

AGENTS_HEADER = """# Media AutoFilter: instructions for coding agents (Codex, Cursor, Antigravity, ...)

This file is the same instruction set Claude Code reads from SKILL.md. Any agent that can run shell
commands can use it. `<skill>` below means THIS folder (the one holding this file, cli.py and library.py):
write its full path, in quotes, with forward slashes. Put this file's content where your tool reads
project rules (Codex: AGENTS.md, Cursor: .cursor/rules, Antigravity: its rules file), or just tell the
agent "read <skill>/AGENTS.md and follow it".

"""

def agents_md(skill_md):
    body = skill_md.split("---", 2)[2].lstrip("\n")  # drop the Claude Code front matter
    return AGENTS_HEADER + body

def main():
    version = tomllib.loads((SRC / "pyproject.toml").read_text(encoding="utf-8"))["project"]["version"]
    out = ROOT / "dist" / "media-autofilter"
    if out.exists():
        shutil.rmtree(out)
    for name in FILES:
        target = out / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SRC / name, target)
    (out / "Video AutoFilter.cmd").write_text(LAUNCHER, encoding="utf-8")
    (out / "INSTALL.md").write_text(INSTALL, encoding="utf-8")
    (out / "AGENTS.md").write_text(agents_md((SRC / "SKILL.md").read_text(encoding="utf-8")), encoding="utf-8")
    archive = ROOT / "dist" / f"media-autofilter-{version}.zip"
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(out.rglob("*")):
            if f.is_file():
                z.write(f, Path("media-autofilter") / f.relative_to(out))
    size = sum(f.stat().st_size for f in out.rglob("*") if f.is_file())
    print(f"{out}  ({len(FILES) + 3} files, {size / 1e6:.1f} MB)\n{archive}")

if __name__ == "__main__":
    main()
