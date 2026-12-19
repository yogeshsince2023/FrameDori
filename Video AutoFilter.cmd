@echo off
cd /d "%~dp0"
".venv\Scripts\python.exe" "sorter\app.py"
if errorlevel 1 pause
