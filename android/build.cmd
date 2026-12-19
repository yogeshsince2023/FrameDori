@echo off
rem Builds the release APK and copies it to ..\dist\FindMyPhotos-<versionName>.apk (version from app\build.gradle.kts)
set JAVA_HOME=C:\Users\yoges\.gradle\jdks\eclipse_adoptium-17-amd64-windows.2
set ANDROID_HOME=E:\Android\Sdk
cd /d "%~dp0"
for /f "tokens=2 delims=^"" %%v in ('findstr /c:"versionName" app\build.gradle.kts') do set VER=%%v
call gradlew.bat assembleRelease --console=plain
if errorlevel 1 exit /b 1
if not exist ..\dist mkdir ..\dist
copy /y app\build\outputs\apk\release\app-release.apk ..\dist\FindMyPhotos-%VER%.apk
