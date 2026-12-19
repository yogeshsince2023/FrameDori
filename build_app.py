"""Builds the Windows app: dist/Video AutoFilter/Video AutoFilter.exe, zipped as dist/Video-AutoFilter-windows.zip.
Needs `pip install pyinstaller` in the project venv. FFmpeg is NOT bundled (the app tells the user how to install it)."""
import shutil
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parent
dist, work = root / "dist", root / "build_tmp"
subprocess.run([sys.executable, "-m", "PyInstaller", "--noconfirm", "--windowed", "--name", "Video AutoFilter",
                "--distpath", str(dist), "--workpath", str(work), "--specpath", str(work), "--paths", str(root / "sorter"),
                "--add-data", f"{root / 'sorter' / 'models'};models", "--exclude-module", "torch",
                "--exclude-module", "matplotlib", str(root / "sorter" / "app.py")], check=True)
shutil.rmtree(work, ignore_errors=True)
print(shutil.make_archive(str(dist / "Video-AutoFilter-windows"), "zip", dist, "Video AutoFilter"))
