@echo off
rem Builds android\app\build\outputs\apk\debug\app-debug.apk and copies it to ..\dist\FindMyPhotos-0.1.0-debug.apk
set JAVA_HOME=C:\Users\yoges\.gradle\jdks\eclipse_adoptium-17-amd64-windows.2
set ANDROID_HOME=E:\Android\Sdk
cd /d "%~dp0"
call gradlew.bat assembleDebug --console=plain
if errorlevel 1 exit /b 1
if not exist ..\dist mkdir ..\dist
copy /y app\build\outputs\apk\debug\app-debug.apk ..\dist\FindMyPhotos-0.1.0-debug.apk
