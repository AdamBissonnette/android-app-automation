# Android app automation

Vision-based tap automation for a **stock, unrooted Android phone**. It watches the screen, finds buttons and game
elements in the picture, and taps them. Nothing is installed on the phone as an app: no root, no Accessibility
Service, no MediaProjection prompt, no APK. It works like scrcpy does: a small program runs as the `shell` user
through `app_process`, started over ADB.

There are two halves:

- **Python (`aaa/`), on the computer.** Screenshots and screen recordings come over ADB, matching and OCR run on
  the computer, and taps go back over ADB. Slow for fast minigames, but quick to change and good for exploring an
  app: `screenshot`, `words` (OCR), `record` (turn a tap into a rule), `check`, `capture`, `apk`.
- **The on-device daemon (`daemon/`), on the phone.** The same step loop, ported to Java and run on the phone. It
  reads raw frames straight from the display and injects touches itself, so there is no USB round trip and it keeps
  running after the cable is pulled. It adds a web toggle, an app guard, a Volume Down shortcut, battery savings and
  cable-free updates.

Both read the same `apps/<app>/config.json` and button images, so you can try an idea in Python and then run it on the phone.

Each app lives under `apps/<app>/` with its own config and images. A small demo config for a stock Android app is
included in `apps/demo/`; start there (see [Demo config](#demo-config)).

## Demo config

`apps/demo/config.json` is the starting point. It targets the stock **Settings** app (`com.android.settings`) and has
two modes:

- `buttons`: a step mode with two `tap` steps, `search` and `clear`, each with a `searchBox`, plus an `idle` rhythm.
  The pictures in `apps/demo/images/` are **synthetic placeholders** (a drawn magnifier and a drawn cross), not crops
  from a phone, so they will not match a real screen until you replace them with your own crops.
- `zone_example`: a commented example of a zone (timing) minigame step. It shows the keys; it is not meant to run as is.

Try it without tapping anything:

```
python3 -m aaa demo screenshot
cd daemon
./run_on_device.sh --config ../apps/demo/config.json --mode buttons --dry-run
```

### Make your own config

1. Make a folder `apps/<app>/` and copy `apps/demo/config.json` into it as `config.json`.
2. Open the app on the phone and take screenshots: `python3 -m aaa screenshot` saves `output/screen.png` inside the
   app folder. Note the screen size and put it in `screen`.
3. Crop each button you want to tap out of a screenshot (any image editor) and save it as a PNG, for example
   `images/start.png`. Tight crops of just the button work best.
4. Edit the config: set `app` to the app's package name (optional, for the app guard), list the steps in the order
   they should be checked, and point each `stepIdentifier` at its image. Paths are relative to the app folder.
5. Check it: `python3 -m aaa <app> check --mode <mode>` on saved screens, then run the daemon with `--dry-run` and
   read the log before letting it tap.
6. Add `searchBox` values around each button to make searches faster and cheaper.

### Local defaults for `run_on_device.sh`

The script's defaults are the demo config and mode `buttons`. To use another config without typing `--config` and
`--mode` every time, create `daemon/.local.env` (gitignored). It is read before the command line, and `--config` and
`--mode` still override it:

```
CONFIG=../apps/<app>/config.json
MODE=<mode>
```

## Layout

```
aaa/                              Python side: phone, image match, OCR, rules, zone minigame
apps/<app>/config.json            what to tap
apps/<app>/output/<mode>/buttons/ button snippets
apps/<app>/output/<mode>/references/ full screens for `check`
daemon/                           on-device daemon: Java sources, build and run scripts, update server
daemon/README.md                  detailed daemon reference
tests/                            Python tests
```

Paths in a config are relative to that app's folder.

## Requirements and setup

**Computer (Mac or Linux)**

- `adb` (Android SDK platform-tools) on `PATH`.
- Python 3 with `pip install -r requirements.txt` (Pillow, pytesseract, opencv-python) and Tesseract
  (`brew install tesseract`), for the Python side and its OCR.
- For the Python live stream: scrcpy installed, so its server jar can be pushed to the phone.
- For the daemon: a JDK 17 (Android Studio ships one), an Android SDK platform and build-tools (for `d8`), and the
  JUnit 4.13 / hamcrest jars from a Gradle cache to run the tests. Python 3 is also used by the update server.
- Optional: `ffmpeg` to crop recordings.

**Phone**

1. Settings > About phone > tap **Build number** seven times to enable Developer options.
2. Developer options > turn on **USB debugging**. For Wi-Fi, also turn on **Wireless debugging**.
3. Plug in, unlock the phone and accept the "Allow USB debugging?" prompt. Check with `adb devices`.

The daemon runs as the `shell` user, which ADB debugging provides. **Turning USB debugging (or Wireless debugging)
off stops that access and kills the daemon.** A reboot also stops it; start it again afterwards. Keep debugging on
while it should run.

## Config

`config.json` describes what to look for and where to tap. Top-level keys apply to every mode unless the mode sets its own.

**Top level**

| Key | Meaning |
| --- | --- |
| `modes` | Named modes, each with its own steps or rules (below) |
| `interval` | Seconds between button scans (default 0.25) |
| `match` | Template match threshold, 0 to 1 (default 0.9) |
| `jitter` | Random offset in pixels added to taps |
| `pace` | `fast`, `slow` or `super`, for rules modes run from Python |
| `screen` | `[width, height]` the positions were measured on. If the live screen differs, tap points, boxes, `maxY` and jitter are scaled to it. A mode can set its own. Button images are not scaled |
| `app` (or `package`) | Daemon only: the target app's package name for the app guard |
| `port` | Daemon only: web toggle port (default 8765, `0` off) |
| `volumeToggle` | Daemon only: `false` turns off the Volume Down x3 shortcut |
| `idleProbe` | Daemon only: seconds between zone checks between rounds (default 0.05, 0 to 1) |
| `updateUrl` | Daemon only: update server origin, e.g. `http://192.168.1.20:8800`. Unset = updates off |
| `updateTokenFile` | Daemon only: file holding the shared update token (default `update-token` beside the config) |

**A mode** has either `steps` (the step loop, run by both Python and the daemon) or `rules` (button rules with
states, run from Python only):

- `start`: image that identifies the mode when `run` is called without `--mode`.
- `defaultTapX`, `defaultTapY`: tap point used by steps that do not give their own.
- `maxY`: taps below this line are refused.
- `stream`: Python only, use the live screen stream.
- `steps`: checked in order; the first whose `stepIdentifier` image is on screen acts.
  - `tap` step: `name`, `stepIdentifier` (image), optional `tapX`/`tapY`, `jitter`, `searchBox`.
  - `zone` step: a timing minigame where a moving target must be tapped while it is inside a zone. Keys:
    `bbox` (the bar), `active` (images or color that show it is running), `zone` and `targetColor` (colors),
    `score`, `timing` (seconds a tap takes to land; raise if taps land late, lower if early), `aim`
    (`center` or `edge`), `margin`, `cooldown`, `window`, `miss` and `autoTune`.
- `idle`: taps used when no step is on screen, while `condition` holds. Step modes use `gap` and
  `repeat` (each `{min, max}`); rules modes use `x`, `y`.
- `searchBox`: `[x1, y1, x2, y2]` on a step or `idle`; the picture is looked for only there. Faster and
  cheaper, and a button that is absent no longer costs a whole-screen search.
- `pressDuration`: how long a tap stays down, in seconds: `{ "min": 0.025, "max": 0.04 }` (default), or a
  number with `pressJitter` for plus or minus. A new tap is skipped while one is still down.

The full description of the zone keys (`miss`, `autoTune` and the rest) is further down in
[Config details](#config-details).

## Python side

```
python3 -m aaa <app> screenshot
python3 -m aaa <app> --mode <mode>
python3 -m aaa <app> run --mode <mode>
```

When `apps/` has one app, its name can be left off. `screenshot` and `capture` do not read the config.
`-c/--config` picks another config file inside the app.

| Command | What it does |
| --- | --- |
| `screenshot` | Save a phone screenshot to `output/screen.png`. `--bb left,top,width,height` crops it |
| `capture` | Record an mp4 (at most 180 s). Ctrl+C stops it, or `--seconds`. `--bb` crops the file |
| `words` | Print the text on screen and where it can be tapped |
| `record <name>` | Wait for the next phone tap and save it as a rule. `--mode` chooses where it goes |
| `run` | Keep matching and tapping. `--mode`, `--pace`, `--once` |
| `check` | Match each reference image and show which button would be pressed |
| `apk` | Pull an apk into `output/apk/<package>/`. No name pulls the foreground app |

`apk <text>` pulls the one installed app whose package contains that text, or asks you to pick when several match.
`apk --list <text>` only prints the matches. `--all` includes system apps.

Rules modes: each entry under `modes` has buttons and a `start` image; the first rule whose button image is on
screen wins. `state` is what a fresh launch starts in, a rule's `state` replaces it after that tap, and `idle` is
a fixed tap used while `state` matches. Run the Python tests with `python3 -m unittest discover tests`.

## Config details

`screen`, `pace`, `state`, `idle` and `rules` are described above. A zone step fits the target's speed over its last
few positions and taps so the press lands on the zone. Optional zone keys:

- `aim`: `center` (default) or `edge`.
- `margin`: seconds the target must still be inside when the tap lands (default 0.015). The target's width counts
  too: it is inside until its center is half a half-width past the zone's far edge. A tap that is a frame or two early
  is held back, up to 50 ms, so it lands on the aim point; the log shows it as `tap +12ms`. After a bounce the speed
  is kept and turned round, and the next pass can tap at once.
- `cooldown`: seconds between taps unless the zone jumps, which means a hit (default 0.18).
- `window`: positions the speed is fitted over (default 6).
- `miss`: a second box that shows when a tap missed:
  `{ "bbox": [x1, y1, x2, y2], "color": "#RRGGBB", "tolerance": 45, "minPixels": 16 }`. The color matches
  within `tolerance` of RGB distance, at least `minPixels` pixels. It is read on every frame, and one flash counts once.
- `autoTune`: needs `miss`. `{ "enabled": true, "step": 0.01, "min": 0, "max": 0.25 }`. After a tap, a zone
  jump is a hit and the miss color is a miss. A miss moves `timing` up by `step` when the target had already passed
  the zone, and down when it had not reached it. The learned `timing` lives for the run and is never written to the
  config; copy it over by hand.

## On-device daemon

Details are in [`daemon/README.md`](daemon/README.md). In short:

```
cd daemon
./build.sh                        # JVM unit tests, then build/aaa-daemon.jar
./run_on_device.sh --probe        # first time: capture 3 s, print size and fps, tap nothing
./run_on_device.sh --dry-run      # log the taps it would make, without tapping
./run_on_device.sh --detach       # untethered: keeps running after the cable comes out
```

It mirrors the display into an in-memory RGBA image (the shell-user path scrcpy uses) and injects touches with
`InputManager.injectInputEvent`. It runs step modes only; rules/pace modes still run from Python. Everything lives
in `/data/local/tmp/aaa/`.

**`run_on_device.sh` actions**

| Flag | What it does |
| --- | --- |
| (none) | Build, push, run in this terminal; Ctrl-C stops it on the phone too |
| `--detach`, `-d` | Run untethered under nohup |
| `--stop`, `--restart` | Stop it; stop and start detached again without pushing |
| `--status`, `--log` | Is it running, version, web toggle URL, last log lines; follow the log |
| `--push-config` | Push config.json and its images only; a running daemon reloads them when it is processing frames |
| `--push-update-token [FILE]` | Send the shared update token to the phone; prints only a fingerprint |
| `--probe`, `--probe-keys` | Capture test; show what getevent reports for Volume Down |

**Options:** `--mode NAME`, `--config FILE` (default: `../apps/demo/config.json`, or `CONFIG=` in `daemon/.local.env`), `--dry-run`,
`--no-volume-toggle`, `--port N`, `-s SERIAL` (e.g. `-s 192.168.1.50:5555` over Wi-Fi ADB), `--no-build`.

### Web toggle

The daemon listens on the phone's `127.0.0.1` only (port 8765 by default). Open `http://127.0.0.1:8765/` in the
phone's browser, or from the computer after `adb forward tcp:8765 tcp:8765`. The page shows the state, mode, target
app, timing and version, with Pause/Resume and Stop, and the update buttons when updates are set up.

Endpoints: `/status` (JSON), `/pause`, `/resume`, `/toggle`, `/stop`, `/update/check`, and `POST /update`
(`?force=1` installs even an older version). Requests need a loopback `Host` and no foreign `Origin`.

### Volume Down x3, app guard, battery, timing

- **Volume Down x3:** three presses within 1.2 s pause or resume, like the web toggle. The volume still changes.
- **App guard:** with `app` set, it only plays while that app is in front and the screen is on.
- **Battery:** screen capture exists only while RUNNING; between rounds frames are dropped unless something is due.
  Give buttons a `searchBox` to avoid whole-screen searches.
- **Timing:** on the phone, frames come straight from the compositor, so `timing` is smaller than in Python
  (start around 0.02 to 0.04 and let `autoTune` move it).

## Updating without a cable

After the first install over ADB, the daemon can fetch a new version from the computer over HTTP and restart itself.
See [`daemon/README.md`](daemon/README.md#updating-without-a-cable) for the full flow and messages.

1. One time: add `"updateUrl": "http://192.168.1.20:8800"` to the config, run `./serve_update.sh` once to create
   the shared token in `daemon/.update-token` (gitignored, never printed), push it with
   `./run_on_device.sh --push-update-token`, and push the config. The token is used to sign requests and the manifest;
   it is never sent over the network.
2. Each update: run `./serve_update.sh` on the computer, then on the phone press **Check for update** and
   **Update to X** on the web page.
3. The phone verifies the signature, size and sha256, backs up the old jar to `aaa-daemon.jar.bak`, swaps in the new
   one and restarts. If the new version does not become healthy within 30 s, the old one is restored automatically.

**Wi-Fi ADB.** With Wireless debugging on (or `adb tcpip 5555` once over USB), `adb connect PHONE_IP:5555` and
`./run_on_device.sh -s PHONE_IP:5555 ...` work without the cable.

**Away from home.** Any address the phone can reach works. With Tailscale or WireGuard on both devices, use the
computer's VPN address as `updateUrl`; `./serve_update.sh --bind ADDRESS` limits listening to it. If the phone cannot
reach the computer, `adb reverse tcp:8800 tcp:8800` with `"updateUrl": "http://127.0.0.1:8800"` works while
connected over ADB.

### Keeping the update server running (optional, not set up)

`serve_update.sh` runs in the foreground. To keep it running, start it in a detached session such as
`tmux new-session -d -s aaa-update ./serve_update.sh` and stop it with `tmux kill-session -t aaa-update`.
To start it at login on macOS, a launchd agent can be added by hand. Save this as
`~/Library/LaunchAgents/com.example.aaa-update.plist`, with the real path to the project, then run
`launchctl load ~/Library/LaunchAgents/com.example.aaa-update.plist`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>com.example.aaa-update</string>
  <key>ProgramArguments</key>
  <array><string>/PATH/TO/android-app-automation/daemon/serve_update.sh</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardErrorPath</key><string>/tmp/aaa-update-server.log</string>
</dict></plist>
```

Unload it with `launchctl unload` on the same file. macOS may ask to allow incoming connections for Python the
first time. Nothing here is installed by the project.

## Troubleshooting

| Symptom | What to try |
| --- | --- |
| `adb devices` is empty or `unauthorized` | Unlock the phone, accept the debugging prompt, try another cable or port |
| The daemon stops by itself | Debugging was turned off, the phone rebooted, or it was stopped. `./run_on_device.sh --status` |
| It does not tap | Check the state on the web page: PAUSED, WAITING_FOR_APP or SCREEN_OFF. Try `--dry-run` and the log |
| Buttons are missed | Lower `match` a little, recapture the button image, or check `screen` |
| Zone taps land early or late | Adjust `timing`, or enable `autoTune` |
| A pushed config has no effect | The daemon reloads it while processing frames; a paused daemon reloads after it is resumed |
| Web page does not open from the computer | `adb forward tcp:8765 tcp:8765` |
| `cannot reach the update server` | Check the address, Wi-Fi and the computer's firewall |
| `the server refused the token` | Push the token again; check the clocks are within 5 minutes |
| Update rolled back | See `update-result`, `--status` or the log; the bad jar is kept as `aaa-daemon.jar.failed` |

## Responsible use

Automating an app or game may break its terms of service, and some services detect and penalize automated play.
Use this on your own device and accounts, for apps you are allowed to automate, and check the terms first. You are
responsible for how you use it.
