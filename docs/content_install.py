"""Text of the Installation Guide. Block format is described at the top of build_docs.py."""

META = {
    "product": "Video AutoFilter",
    "doc": "Installation Guide",
    "title": "Video AutoFilter - Installation Guide",
    "tagline": "Sort photos and videos by person and by platform, on your own computer.",
    "version": "1.2.0",
    "control": [
        ("Document", "Installation Guide"),
        ("Version", "1.2.0 (matches software version 1.2.0)"),
        ("Date", "19 December 2026"),
        ("Applies to", "Video AutoFilter for Windows 1.2.0, the `media-autofilter` Claude Code skill 1.2.0, "
                       "and the Find My Photos Android 0.10.0 (preview)"),
        ("Who should read it", "Whoever installs the software: an IT person, a team lead, or the end user. "
                               "No programming knowledge is needed for Options A and B."),
        ("Companion document", "Video AutoFilter - User Manual (how to use the software once installed)"),
    ],
}

BLOCKS = [
    ("h1", "About this guide"),
    ("p", "Video AutoFilter takes a folder full of raw videos and photos and does two jobs. It **sorts** them into the right "
          "social-media folders (Instagram, Facebook, YouTube, TikTok, LinkedIn) by the shape of the picture. And it "
          "**finds people**: it recognises faces, groups each person's files together, and can find everyone who appears "
          "in a reference photo. Everything runs on your own computer. Nothing is uploaded, and your original files are "
          "never moved, changed or deleted."),
    ("p", "This guide explains how to install the software, how to check that the installation works, how to update it "
          "and remove it, and what to do when something goes wrong. How to use the software is in the separate User Manual."),
    ("h2", "How this guide is organised"),
    ("table", ["If you want to...", "Read"], [
        ["Decide which version to install", "Choose how to install"],
        ["Check your computer first", "Before you start"],
        ["Install the Windows app (most people)", "Option A"],
        ["Install it for use through Claude Code", "Option B"],
        ["Use it with Codex, Cursor or Antigravity", "Option C"],
        ["Install the Android preview", "Option D"],
        ["Confirm that it works", "Check that everything works"],
        ["Update, move or remove it", "Updating, moving and uninstalling"],
        ["Fix an installation problem", "Troubleshooting the installation"],
        ["Answer an IT or security review", "Security, privacy and licences"],
        ["Hand the software to a client", "Appendix B: handover checklist"],
    ], [3, 2]),

    ("h1", "Choose how to install"),
    ("p", "There are four ways to get the software. All of them use the same face-recognition engine and the same sorting "
          "rules, so the results are the same."),
    ("table", ["Option", "What you get", "Best for", "Needs", "Status"], [
        ["**A. Windows app**", "A normal program window with buttons: choose a folder, scan, find a person, sort, copy.",
         "Most people. No technical skill needed.", "Windows 10 or 11 (64-bit). FFmpeg for videos.",
         "Built and self-tested. Not yet clicked through by hand on a second PC."],
        ["**B. Claude Code skill**", "Ask in plain words (\"sort these into my Instagram and YouTube folders\"). "
                                     "Also includes video editing: captions, hook text, music. The window app is included too.",
         "People who already use Claude Code.", "Claude Code and a Claude account. Internet for setup.",
         "Tested with a clean install from the zip. The winget install of uv was not tried on a client PC."],
        ["**C. Other AI agents**", "The same instructions for Codex, Cursor or Antigravity.",
         "Teams that use those tools.", "The agent tool, plus everything in Option B except Claude Code.",
         "Not tested on those tools."],
        ["**D. Android app (preview)**", "Scan a shared Google Drive folder on a phone and find your own photos with a selfie.",
         "Event guests who need to find themselves in hundreds of photos.", "Android 10 or newer, a free Google Drive API key.",
         "Preview. It was tried on one phone (face matching, a Drive folder, tags, plans and joined videos) with test media only."],
    ], [2.2, 4, 2.6, 3, 3.4]),
    ("note", "Tip", "If you are not sure, install **Option A**. It is a single folder you can unzip and run."),

    ("h1", "Before you start"),
    ("h2", "System requirements"),
    ("table", ["Item", "Requirement"], [
        ["Operating system", "Windows 10 or Windows 11, 64-bit. Windows 11 is the system it was built and tested on. "
                             "Mac is not supported yet: the instructions exist but were never tested on a Mac."],
        ["Disk space for the program", "Option A: 131 MB zip, about 192 MB after unzipping.\n"
                                       "Option B: 36 MB zip. During setup about 300 MB more is installed inside the skill folder "
                                       "(Python 3.12 and its packages)."],
        ["Disk space for your work", "Sorting **copies** files. Keep free space at least equal to the size of the files that will be "
                                     "copied. The software checks this first and stops without copying anything if the space is not enough."],
        ["Processor and memory", "An ordinary modern PC. The face engine runs on the normal processor; a graphics card is not needed and "
                                 "is not used. Photos are scanned several at a time, so more processor cores means a faster scan."],
        ["Internet", "Only for installing (FFmpeg, and for Option B also uv and the Python packages). The finished app works fully offline. "
                     "Caption editing downloads a speech model once (see below)."],
        ["Accounts", "None for Option A. Option B needs a Claude account. Option D needs a Google Cloud project to get a free API key."],
        ["Administrator rights", "Not needed to unzip and run the app. Installing FFmpeg with winget may ask for approval, "
                                 "depending on your company's Windows policy."],
        ["Other software", "**FFmpeg** (free) to read videos. Photos work without it. It is not bundled in the app for licence reasons; "
                           "the app shows the install command if it is missing."],
    ], [2.6, 8]),
    ("h2", "What to prepare"),
    ("ul", [
        "The folder that holds the raw videos and photos (subfolders are fine).",
        "A place to put the sorted copies. By default the sorted folders are created **inside** the source folder.",
        "If the folder is on Google Drive, read the Google Drive section of the User Manual first.",
        "For finding a person: one or more clear, front-facing photos of that person.",
    ]),
    ("h2", "What gets installed, and where"),
    ("table", ["Item", "Where it goes", "Removing it"], [
        ["Video AutoFilter program (Option A)", "The folder you unzip to, for example `C:\\Tools\\Video AutoFilter`", "Delete the folder"],
        ["Skill (Option B)", "`C:\\Users\\<name>\\.claude\\skills\\media-autofilter`", "Delete the folder"],
        ["Python 3.12 and packages (Option B)", "Inside the skill folder", "Deleted with the skill folder"],
        ["FFmpeg", "Installed by winget (system-wide)", "`winget uninstall Gyan.FFmpeg`"],
        ["uv (Option B)", "Installed by winget", "`winget uninstall astral-sh.uv`"],
        ["Face library (scan results, names)", "`%LOCALAPPDATA%\\Video AutoFilter`", "Delete the folder. Only scan results and names are lost; your media is never stored there"],
        ["Sorted copies", "Platform folders inside your source folder", "Yours to keep or delete. The software never deletes them"],
        ["Speech model (editing only)", "Downloaded once on first caption job: about 150 MB (base), 0.5 GB (small) or 1.5 GB (medium)", "Delete the model cache if you no longer edit"],
    ], [3, 4.4, 4]),

    ("h1", "Option A: install the Windows app"),
    ("p", "This is the simplest route. You receive one zip file, unzip it, install FFmpeg once, and run the program."),
    ("h2", "Step by step"),
    ("ol", [
        "**Get the file.** You should have `Video-AutoFilter-windows.zip` (131 MB). Save it somewhere you can find it, such as the Downloads folder.",
        "**Unzip it.** Right-click the zip and choose **Extract All...**. Pick a permanent place such as `C:\\Tools` or your Documents folder, and click **Extract**. "
        "Do not run the program from inside the zip: it will not work. You will get a folder named `Video AutoFilter` that contains `Video AutoFilter.exe` and a folder called `_internal`. "
        "Keep both together; the program needs `_internal` next to it.",
        "**Install FFmpeg** (needed for videos; skip this step only if you will sort photos only). See \"Installing FFmpeg\" below.",
        "**Start the app.** Double-click `Video AutoFilter.exe`. The first start can take a few seconds. If Windows shows a blue \"Windows protected your PC\" window, see \"Windows SmartScreen\" below.",
        "**Make a shortcut (optional).** Right-click `Video AutoFilter.exe`, choose **Show more options**, then **Send to**, then **Desktop (create shortcut)**.",
        "**Check it works.** Follow \"Check that everything works\" below.",
    ]),
    ("h2", "Installing FFmpeg"),
    ("p", "FFmpeg is a free tool that reads video files. Without it, the app opens a message called **FFmpeg is missing** and videos cannot be scanned. Photos still work."),
    ("ol", [
        "Open the Start menu, type **PowerShell**, and open **Windows PowerShell**.",
        "Run this command (it installs the full build of FFmpeg):",
    ]),
    ("code", "winget install --id Gyan.FFmpeg -e --accept-source-agreements --accept-package-agreements"),
    ("ol", [
        "When it finishes, **close PowerShell and open a new one**. A program installed a moment ago is not visible to a window that was already open.",
        "Check it: run `ffmpeg -version` and then `ffprobe -version`. Each should print a version line. If both do, FFmpeg is ready.",
        "**Close and reopen Video AutoFilter** if it was already running.",
    ]),
    ("note", "Note", "If PowerShell says `winget` is not recognised, install **App Installer** from the Microsoft Store (older Windows 10 does not have it), then try again."),
    ("note", "Tip", "No winget at all? Download the \"full\" build of FFmpeg for Windows from gyan.dev, extract it to a folder such as `C:\\ffmpeg`, "
                    "and add its `bin` folder to the system PATH: Start, type \"environment variables\", **Edit the system environment variables**, "
                    "**Environment Variables**, select **Path**, **Edit**, **New**, and paste the `bin` folder path. Open a new PowerShell and run `ffmpeg -version`."),
    ("h2", "Windows SmartScreen and antivirus"),
    ("p", "The program is not yet digitally signed, so Windows may treat it as an unknown publisher the first time you run it."),
    ("ul", [
        "On the blue **Windows protected your PC** window, click **More info**, then **Run anyway**. You only do this once per copy of the program.",
        "Some antivirus products warn about programs packaged this way. If yours does and you trust the source of the zip, ask IT to allow the folder.",
        "If your company blocks unsigned programs altogether, ask IT to allow it, or use Option B.",
    ]),
    ("h2", "Optional check for IT: prove the face models load"),
    ("p", "The app contains its face models inside the folder. IT can confirm they load without opening the window. Run in PowerShell (change the paths to suit):"),
    ("code", "& \"C:\\Tools\\Video AutoFilter\\Video AutoFilter.exe\" --selftest \"C:\\Temp\\selftest.txt\"\n"
             "Get-Content \"C:\\Temp\\selftest.txt\""),
    ("p", "A file containing the words `models ok` means both face models loaded correctly. The folder `C:\\Temp` must already exist."),

    ("h1", "Option B: install the Claude Code skill"),
    ("p", "A skill is a folder of instructions and tools that Claude Code can use. After this installation you can type requests in plain words, "
          "for example \"sort D:\\Shoots\\Client A into my instagram and youtube folders\" or \"find all clips of Priya\". "
          "This option also lets Claude edit videos for posting (captions, hook text, music)."),
    ("h2", "What you need first"),
    ("ul", [
        "Claude Code installed on the computer and signed in to a Claude account.",
        "The skill folder `media-autofilter` (from `media-autofilter-1.2.0.zip`, 36 MB). Unzip it first.",
        "An internet connection for the setup.",
    ]),
    ("h2", "Step by step"),
    ("ol", [
        "Copy the whole `media-autofilter` folder into `C:\\Users\\<your name>\\.claude\\skills\\`. Create the `skills` folder if it is not there. "
        "The result must be `C:\\Users\\<your name>\\.claude\\skills\\media-autofilter\\SKILL.md`. (The `.claude` folder is hidden: type its name in the address bar of File Explorer if you cannot see it.)",
        "Open Claude Code in any folder.",
        "Type: **set up media-autofilter**",
        "Claude checks the computer and tells you in one message what it will install: **uv** (it manages Python), **FFmpeg**, Python 3.12, and about 300 MB of packages inside the skill folder. "
        "It waits for your yes. Your yes also covers the agreement prompts that winget shows.",
        "Claude installs what is missing, then runs a self-test. The test does a real speech decode, scan, sort and video render of a generated test clip.",
        "It is ready when Claude reports `\"ready\": true`. The whole setup takes about 5 minutes.",
        "Tell Claude a folder path and what you want. Example: \"sort D:\\Shoots\\Client A into my instagram and youtube folders\".",
    ]),
    ("note", "Note", "If `uv` is installed but not found straight away, close and reopen Claude Code. A freshly installed program is not on the path of a window that was already open."),
    ("h2", "The same setup by hand (for IT)"),
    ("p", "These are the commands Claude runs. Use them if you prefer to install without Claude. `<skill>` stands for the skill folder path written with forward slashes, for example `C:/Users/asha/.claude/skills/media-autofilter`."),
    ("code", "winget install --id astral-sh.uv -e --accept-source-agreements --accept-package-agreements\n"
             "winget install --id Gyan.FFmpeg -e --accept-source-agreements --accept-package-agreements\n"
             "uv sync --project \"<skill>\"\n"
             "uv run -q --project \"<skill>\" python \"<skill>/doctor.py\""),
    ("p", "`uv sync` installs the exact package versions recorded in `uv.lock`; they were tested together, so do not upgrade them. "
          "`doctor.py` prints a JSON report. Every check must be ok and the last line must say `\"ready\": true`. The checks are:"),
    ("table", ["Check", "What it proves"], [
        ["python", "Python 3.10 or newer is available (uv installs 3.12)"],
        ["packages", "OpenCV, NumPy, Pillow, pillow-heif and faster-whisper load"],
        ["ffmpeg", "ffmpeg and ffprobe are on the path and have the filters the editing uses"],
        ["face models", "The two face models are present and load"],
        ["library folder", "The face library folder can be created and written"],
        ["speech model", "Information only: reports whether the speech model is already downloaded or will download on first use (about 150 MB). Not an error"],
        ["end-to-end", "A generated test clip goes through speech, scan, sort and render; a failure names the step"],
    ], [3, 8]),
    ("h2", "Using the window version from the skill"),
    ("p", "The skill folder also contains `Video AutoFilter.cmd`. Double-click it to open the same window app as Option A. It uses the skill's own Python, so setup must have finished first. "
          "The window and Claude share one face library per folder, so a folder scanned in one is ready in the other."),
    ("h2", "Self-repair and the change log"),
    ("p", "If something breaks, the skill's instructions let Claude repair it safely: never touch your videos, fix only inside the skill folder, do not upgrade packages, and re-run the self-tests. "
          "Each fix is written as a dated line in `CHANGES.md` inside the skill folder. Keep that file: it is how the software's owner learns what failed on your computer."),

    ("h1", "Option C: use it with Codex, Cursor or Antigravity"),
    ("p", "The package includes `AGENTS.md`, which is the same instruction set as the Claude skill written for other coding assistants."),
    ("ol", [
        "Do the installation in Option B up to and including the self-test, or have the agent do it. (Claude Code itself is not needed, but uv, FFmpeg and the packages are.)",
        "Copy the `media-autofilter` folder anywhere on the computer.",
        "Tell the agent: **read <that folder>/AGENTS.md and follow it**. Or put the file's contents where your tool reads project rules (Codex: `AGENTS.md`; Cursor: `.cursor/rules`; Antigravity: its rules file).",
        "Ask for what you need in plain words, exactly as in Option B.",
    ]),
    ("note", "Not tested", "This route has not been tried on Codex, Cursor or Antigravity. The commands underneath are the same, so it should work, but confirm with a small folder first."),

    ("h1", "Option D: install the Android app (preview)"),
    ("note", "Not tested", "The Android app is version 0.10.0. Version 0.9.0 was tried on one phone (scan, people, tags, moments, plans, trimming) with test clips, and 0.4.1 on one phone with a Drive folder. The 0.10.0 additions (joined videos, reshape and cut-out, subtitle import) were also tried on one phone with test clips; a .vtt subtitle file and a Drive video in a plan were not tried. Other phone models, low-memory phones and a full Google Drive rescan are not tested. Treat it as a preview."),
    ("h2", "What it does"),
    ("p", "The person pastes the link of a Google Drive folder that has been shared with \"Anyone with the link\". The app lists the photos, downloads them one at a time, and keeps only a small thumbnail and a face fingerprint for each. "
          "It does not keep the photos, so the whole folder (for example 33 GB) never has to fit on the phone. Then the user takes a selfie, or picks photos of themselves, and the app shows every photo they appear in."),
    ("h2", "What you need"),
    ("ul", [
        "An Android phone running Android 10 or newer.",
        "The file `FindMyPhotos-0.10.0.apk` (21 MB). It is signed with a test key, not a Play Store key.",
        "A free Google Drive API key (steps below). The key is built into the app, so end users do not need their own.",
        "The Drive folder shared as **Anyone with the link, Viewer**. A private folder cannot be read with a key alone.",
    ]),
    ("h2", "Create the Google Drive API key"),
    ("ol", [
        "Go to console.cloud.google.com and sign in with a Google account. Create a project (any name).",
        "Open **APIs & Services**, then **Library**. Search for **Google Drive API** and click **Enable**.",
        "Open **APIs & Services**, then **Credentials**. Click **Create credentials**, then **API key**.",
        "Click the new key to edit it. Under **API restrictions** choose **Restrict key**, tick only **Google Drive API**, and save.",
        "Give the key to the app in one of two ways: either type it into the key box the first time the app starts (it is saved on that phone), "
        "or write it alone on one line in the file `android\\drive.key` and rebuild the app with `android\\build.cmd`, so every install already has it.",
    ]),
    ("note", "Warning", "Do not post the key publicly or send it in chat. A key built into an app can be extracted by someone who tries hard. "
                         "Restrict it to the Drive API as above, and for wider release also restrict it to the app (package `app.findmine` and its signing fingerprint) in the Google Cloud console."),
    ("h2", "Install the APK on a phone"),
    ("p", "**Simplest:** copy the APK to the phone (USB cable, Drive, or email), open it from the Files app, and allow **Install unknown apps** for that app when asked."),
    ("p", "**From a PC with Android debugging.** On the phone, turn on developer options: **Settings, About phone**, tap **Build number** seven times. Then open **Developer options** and turn on **USB debugging**. "
          "Connect the phone by USB, accept the prompt on the phone, and run:"),
    ("code", "E:\\Android\\Sdk\\platform-tools\\adb.exe install -r dist\\FindMyPhotos-0.10.0.apk"),
    ("p", "**Without a cable (wireless debugging, Android 11 or newer).** The phone and the PC must be on the same Wi-Fi."),
    ("ol", [
        "On the phone open **Settings, Developer options, Wireless debugging** and turn it on. Keep this screen open.",
        "Tap **Pair device with pairing code**. The phone shows an IP address with a port, and a six-digit code.",
        "On the PC run `adb pair <IP>:<pairing port>` and type the six-digit code when asked.",
        "Back on the **Wireless debugging** screen, read the **IP address & Port** shown at the top (this port is different from the pairing port) and run `adb connect <IP>:<port>`.",
        "Run `adb install -r dist\\FindMyPhotos-0.10.0.apk`.",
    ]),
    ("note", "Note", "The port changes every time Wireless debugging is switched off and on. If `adb connect` fails, read the current IP and port from the phone again."),
    ("h2", "Known limits of the preview"),
    ("ul", [
        "Videos in a Drive folder are skipped. Photos and videos on the phone itself are indexed.",
        "Installing over an older version keeps the index, names and tags. Do not install an older version over a newer one: the database is not downgraded.",
        "Only folders shared with \"Anyone with the link\". Signing in with Google for private folders is not built.",
        "The scan stops if the app is closed. It resumes where it left off. Keep the screen on and stay on Wi-Fi.",
        "On Android 15 and newer a one-time compatibility notice may say the app is not 16 KB compatible. The app still runs.",
        "Scan time on a phone is an estimate only (about 30 to 90 minutes for 1,751 photos if Google's resized previews work, several hours if full originals are needed). It has not been measured.",
    ]),

    ("h1", "Check that everything works"),
    ("p", "Use a small test folder (five to ten files) first. Do not test on your only copy of anything: the software never changes the originals, but a test on a copy is a good habit."),
    ("h2", "Option A and B: the window app"),
    ("table", ["#", "Do this", "You should see"], [
        ["1", "Start the app", "A window titled **Video AutoFilter**. No error message. If FFmpeg is missing you see \"FFmpeg is missing\" and install it as described above."],
        ["2", "Click **Choose folder...** and pick the test folder", "The scan starts by itself. The status line at the bottom shows progress such as \"Scanning 3 of 10\"."],
        ["3", "Wait for the scan to end", "The status line says **Scan complete**. The line above the list shows counts of videos, photos and people groups."],
        ["4", "Look at the list", "Your files appear with a small picture, their ratio, pixel size, length and the people found."],
        ["5", "Click **Sort into platforms...**, tick Instagram, click **Preview (copies nothing)**", "A summary such as \"Preview: nothing copied yet\" with a count for each folder."],
        ["6", "Click **Scan and sort now**", "The summary says **Done** with the number copied. The platform folders now exist inside the test folder with copies of the files."],
    ], [0.6, 5, 8]),
    ("p", "If all six steps behave as shown, the installation is good."),
    ("h2", "Option B: the skill"),
    ("ul", [
        "Claude reported `\"ready\": true` after the self-test.",
        "Ask Claude: \"scan <test folder> and tell me how many videos and photos it found\". It should answer with counts.",
    ]),
    ("h2", "Option D: the Android app"),
    ("ul", [
        "The app opens and shows the title, a link box and a \"Scan this folder\" button.",
        "With a test Drive folder and key: paste the link, tap **Scan this folder**, and watch the progress bar move.",
        "After the scan, tap **Take a selfie** (or **Pick my photos**) and confirm that photos of you appear.",
    ]),

    ("h1", "Updating, moving and uninstalling"),
    ("h2", "Update to a new version"),
    ("ul", [
        "**Option A:** close the app, then replace the old `Video AutoFilter` folder with the new one (or unzip the new version into a new folder and use that). Your face library is kept because it lives in `%LOCALAPPDATA%\\Video AutoFilter`, not in the program folder.",
        "**Option B:** replace the `media-autofilter` folder with the new one and say \"set up media-autofilter\" again. Before replacing, copy `CHANGES.md` out of the old folder if it exists.",
        "Libraries made by an older version upgrade on the next scan. In version 1.2.0 videos are read again once to add quality information; photos are not. Names you gave to people are kept.",
    ]),
    ("h2", "Move to another computer"),
    ("p", "Install on the new computer as above. You do not need to move anything else: scanning the folder again rebuilds its library. "
          "To keep names and groups without re-scanning, also copy `%LOCALAPPDATA%\\Video AutoFilter` from the old computer to the same place on the new one, and make sure the media folder has the same path."),
    ("h2", "Uninstall"),
    ("ol", [
        "Close the app. If it is watching a folder, click **Stop watching** first.",
        "Delete the program folder (Option A) or the `media-autofilter` folder (Option B).",
        "Optional: delete `%LOCALAPPDATA%\\Video AutoFilter`. This removes scan results and the names you gave people. It does **not** touch your photos, videos or the sorted copies.",
        "Optional: remove FFmpeg and uv with `winget uninstall Gyan.FFmpeg` and `winget uninstall astral-sh.uv`.",
        "The sorted folders (`instagram`, `facebook` and so on) inside your media folders are your files. Uninstalling never deletes them.",
    ]),
    ("p", "Android: long-press the app, choose **Uninstall**. This also removes the thumbnails and face fingerprints stored on the phone."),

    ("h1", "Troubleshooting the installation"),
    ("table", ["What you see", "Cause", "What to do"], [
        ["The program does nothing when double-clicked, or says files are missing", "Running from inside the zip, or the `_internal` folder was separated from the program", "Extract the whole zip, keep `Video AutoFilter.exe` and `_internal` together, run from the extracted folder"],
        ["Blue \"Windows protected your PC\" window", "The program is not signed", "More info, then Run anyway"],
        ["Antivirus quarantines or blocks it", "Unsigned packaged program", "Ask IT to allow the folder; check the zip came from a trusted source"],
        ["\"FFmpeg is missing\" message", "FFmpeg is not installed or the window was opened before it was installed", "Install FFmpeg, open a new PowerShell and check `ffmpeg -version`, then restart the app"],
        ["`winget` is not recognised", "Old Windows 10 without App Installer", "Install App Installer from the Microsoft Store, or install FFmpeg manually"],
        ["`ffmpeg failed` with `No such filter`", "A small FFmpeg build that lacks filters", "Install the full build: `winget install --id Gyan.FFmpeg -e`, and make sure it is first on the PATH"],
        ["`uv` not found right after installing it", "The terminal does not see new programs yet", "Close and reopen Claude Code (or the terminal)"],
        ["`ModuleNotFoundError`, DLL load failed, broken package", "Damaged package install", "Run `uv sync --project \"<skill>\" --reinstall`"],
        ["Setup says `ready: false`", "A check failed", "Read the failed check's `fix` line in the report, apply it, run the self-test again"],
        ["`Copies need X GB but the drive has Y GB free`", "Not enough room to copy", "Free space or choose another drive. Nothing was copied"],
        ["`database is locked`", "Two scans of the same folder at once", "Wait for the first to finish, or close the other window"],
        ["Permission denied while copying", "The target folder is read-only, or a file is open in another program", "Close the other program, or pick a folder you can write to"],
        ["A file is listed under issues / **View issues**", "The file is damaged or still downloading (phone or cloud folders)", "Other files are fine. Try that file again later"],
        ["A Google Drive folder is slow or fills the disk", "Drive downloads files on demand and keeps a cache", "Use Drive for Desktop in **Stream files** mode and keep free disk space; see the User Manual"],
        ["Android: `adb connect` fails", "Wireless debugging port changed or the phone is not paired", "Read the current IP and port on the phone, pair again if needed"],
        ["Android: \"app isn't 16 KB compatible\"", "A library in the preview build is not aligned", "Tap OK; the app still runs. Fixed in a later build"],
    ], [4, 3.6, 5]),
    ("p", "If a problem is not listed, run the self-test (`doctor.py` for Option B, `--selftest` for Option A) and keep its output when you ask for help."),

    ("h1", "Security, privacy and licences"),
    ("p", "This section is written so that an IT or security reviewer can approve the software."),
    ("table", ["Topic", "Answer"], [
        ["Where does it run?", "Entirely on the user's computer. Face detection and matching run locally with two small models inside the program folder."],
        ["Does it send anything over the internet?", "No, not when sorting or finding people. The internet is used only to install FFmpeg, uv and packages, to download the optional speech model, "
                                                      "and (Option B) by Claude Code itself. The Android preview talks to the Google Drive API to read the shared folder."],
        ["Does it change my files?", "No. It only reads the originals and writes **copies**. It never moves, renames, edits or deletes source files, and never overwrites an existing file (a name clash becomes \"name (2)\")."],
        ["What does it store?", "A small library per source folder in `%LOCALAPPDATA%\\Video AutoFilter`: file names and paths, shape, length, thumbnails, quality numbers, and a numeric fingerprint for each detected face with a small face picture. Media files are never copied into the library."],
        ["Is face data personal data?", "Yes. Keep one library per client, do not share the library folder, and delete it when the project ends. Face fingerprints are numbers, not photos, but they identify a person within a folder and should be handled with the same care as the photos."],
        ["Face models", "YuNet (face detector, MIT licence) and SFace (face recogniser, Apache-2.0 licence). Both allow commercial use. Licence texts are in the `models` folder."],
        ["FFmpeg", "Installed separately by the user; it has its own licence and is not bundled."],
        ["Code signing", "The Windows program is not signed, so SmartScreen warns on first run. Signing needs a paid certificate and is not done yet."],
        ["Administrator rights", "Not needed to run. Installing FFmpeg may need approval."],
        ["Android", "Reads only the Drive folder given. Stores thumbnails and face fingerprints on the phone and removes them on uninstall. The API key inside the app can be extracted, so it must be restricted to the Drive API (and later to the app)."],
    ], [3, 9]),

    ("h1", "Appendix A: what is in the packages"),
    ("table", ["Package", "Contents"], [
        ["`Video-AutoFilter-windows.zip` (131 MB)", "`Video AutoFilter.exe`, the `_internal` folder (Python runtime, OpenCV, Pillow, both face models). FFmpeg is not included."],
        ["`media-autofilter-1.2.0.zip` (36 MB)", "`SKILL.md` (instructions for Claude), `AGENTS.md` (same for other agents), `INSTALL.md`, `app.py`, `cli.py`, `library.py`, `edit.py`, `doctor.py`, `test_library.py`, `Video AutoFilter.cmd`, `pyproject.toml`, `uv.lock`, and the `models` folder (face models and licences)."],
        ["`FindMyPhotos-0.10.0.apk` (21 MB)", "The Android preview app, with the face models inside. Small because only the 64-bit phone build is included and the face model is compressed."],
        ["`android` folder", "Source code of the Android app, `README.md`, and `build.cmd` to rebuild it."],
    ], [4, 8]),

    ("h1", "Appendix B: handover checklist"),
    ("p", "Use this when you give the software to a client or install it on their computer. Tick each item."),
    ("table", ["Done", "Item"], [
        ["[  ]", "Windows 10 or 11, 64-bit, confirmed"],
        ["[  ]", "Enough free disk space for the sorted copies"],
        ["[  ]", "Zip extracted to a permanent folder (not run from inside the zip)"],
        ["[  ]", "FFmpeg installed; `ffmpeg -version` and `ffprobe -version` both work in a new PowerShell"],
        ["[  ]", "App starts; SmartScreen accepted (Run anyway) if shown"],
        ["[  ]", "Test on a small folder: scan complete, preview, sort, copies appear (the six steps in the check section)"],
        ["[  ]", "A shortcut to the app is on the desktop"],
        ["[  ]", "The client has the User Manual and knows the three folder rules: platform folder names, copies not moves, one library per client"],
        ["[  ]", "The client knows where the face library is stored and how to delete it"],
        ["[  ]", "Option B only: `\"ready\": true` seen, and the client knows to keep `CHANGES.md`"],
        ["[  ]", "Option D only: Drive API key created, restricted to the Drive API, kept private; test folder shared with \"Anyone with the link\""],
    ], [1.2, 10]),
]
