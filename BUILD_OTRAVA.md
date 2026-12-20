# Otrava fork of OpenTracks: how to build

Branch `otrava-live` = upstream OpenTracks + Otrava patches:

- live upload of GPS points + heart rate to an own server (`otrava/LiveSender.java`, `server/server.js` in the otrava repo);
- GitHub repository as data sink, no server needed (`otrava/GitHubSink.java`);
- built-in OpenStreetMap map (osmdroid) instead of the external OSMDashboard app;
- fixes for Huawei / Android 10 (foreground service start, NPE on start, map tile cache).

## Requirements

| What | Version | Notes |
|---|---|---|
| JDK | 17 or 21 | Temurin/OpenJDK. Android Studio's bundled JBR also works. `JAVA_HOME` must point to it. |
| Android SDK | platform `android-36`, build-tools `35.0.0` | Command-line tools are enough; Gradle installs missing build-tools itself if licenses are accepted. |
| Gradle | 9.0 | Downloaded by `./gradlew`, nothing to install. |
| Git | any | |
| Internet | | First build downloads ~1 GB of Gradle/Maven dependencies. |

No Google Play Services, no signing keys needed for a debug build.

## Steps (Linux / macOS / Git Bash)

```bash
git clone -b otrava-live https://github.com/danilovmy/opentracks.git
cd opentracks

# 1. JDK
export JAVA_HOME=/path/to/jdk-21

# 2. Android SDK (skip if already installed, e.g. by Android Studio)
#    https://developer.android.com/studio#command-line-tools-only -> unpack to $ANDROID_HOME/cmdline-tools/latest
export ANDROID_HOME=$HOME/Android/Sdk
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-36" "build-tools;35.0.0" "platform-tools"
echo "sdk.dir=$ANDROID_HOME" > local.properties

# 3. Build
./gradlew assembleNightlyDebug
```

Windows PowerShell:

```powershell
$env:JAVA_HOME = "C:\Users\<you>\.jdks\jdk-21"
"sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk" | Out-File -Encoding ascii local.properties
.\gradlew.bat assembleNightlyDebug
```

Result: `build/outputs/apk/nightly/debug/de.dennisguse.opentracks.nightly.debug_<versionCode>.apk`
(package `de.dennisguse.opentracks.nightly.debug`, installs next to an official OpenTracks).

Install on a phone: `adb install -r <apk>` or copy the file and open it (allow "install unknown apps").

### Troubleshooting

- `SDK location not found` -> `local.properties` with `sdk.dir=...` is missing.
- `Unsupported class file major version` -> wrong JDK; use 17 or 21.
- Sandboxed agents without access to the system temp folder: set
  `JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=<writable dir> -Djdk.net.unixdomain.tmpdir=<writable dir>"`.

## Your own live pages on GitHub Pages

Step-by-step (fork, Pages, token, app settings): https://github.com/danilovmy/otrava/blob/main/SETUP.md

## Using the app

Settings -> Public API:

- **Otrava live server**: URL of `server.js` + token (`INGEST_TOKEN`).
- **Otrava GitHub sink**: repository `owner/name`, branch (default `data`, created automatically from the default branch if missing), token, interval (s, min. 10).
  Token: GitHub -> Settings -> Developer settings -> Fine-grained tokens -> only this repository -> *Contents: Read and write*.
- **Otrava sync -> Sync saved tracks now**: uploads saved and imported tracks that are missing on the server and/or in the GitHub repo (whatever is enabled). The track being recorded is skipped. Server needs the `check`/`replace` support of `server.js` from 2026-12-07.

Settings -> Voice announcements (Sprachansagen):

- **Announcement volume (pip and voice)**: one slider for the pip and the voice (10–100 %, default 90; share of the media volume).
- **Test announcements**: plays the pip (if on) and then a sample voice announcement (1 km in 5:30) with the items switched on, at the current volume and speech rate.
- **Pip every X km** (switch) + **every X km**: "pip – pip – piip", the third one a bit longer and louder. Changes apply at once, also during a recording. If a voice announcement falls on the same mark, the voice follows right after the pip. Music/radio is ducked while pip and voice play.
- The OpenTracks switch **"Use the device's speaker" was removed**: sound always goes to the headphones if connected, otherwise to the phone speaker.
- The rest is OpenTracks: speech rate, idle announcement, how often (every N minutes / every N km) and which items to say (time, distance, moving time, average pace/speed, current/average heart rate, lap pace/heart rate/power).
- The voice needs a text-to-speech engine on the phone; without one only a short tone is played instead of the voice.

### GitHub data layout (branch `data`)

| File | Content |
|---|---|
| `live/active.json` | `{id, name, status: "recording"\|"finished", start, updated, interval, file?}` — the current track |
| `live/<id>/<n>.json` | chunk n = 0,1,2… with the points of one interval, never changed: `{id, n, points:[{t, lat, lon, alt, acc, spd, hr, cad}]}` |
| `tracks/<id>.json` | finished track: summary + all points |
| `tracks/index.json` | list of finished tracks (summary only), newest first |

`id` = OpenTracks track UUID. The viewer `active_tracks.html` (https://github.com/danilovmy/otrava) asks the GitHub API once a minute for the latest commit SHA of the branch (conditional request, 304 does not count against the 60 req/h limit) and then reads `live/active.json` and the chunks from `raw.githubusercontent.com/<repo>/<sha>/...`. Reading by branch name does not work: raw.githubusercontent.com caches a path (also a 404) for minutes and ignores query strings.

GitHub limits: about 500 content-creating requests per hour per token, so one commit every 15 s (240/h) is safe; below 10 s is not allowed by the app.
