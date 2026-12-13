# aaa-daemon

The Python runner's step loop (`aaa/walk.py` + `aaa/minigames/zone.py`), running **on the phone** as the
`shell` user through `app_process`, the same way `scrcpy-server` runs:

- **Screen:** mirrors display 0 into an `ImageReader` (RGBA_8888) with `DisplayManager.createVirtualDisplay`
  (or `SurfaceControl` on older Android), the shell-user path scrcpy uses. Pixels are read in memory; there is no
  H.264 encode or decode, no USB hop, no MediaProjection prompt, no installed APK and no Accessibility Service.
- **Touch:** `InputManager.injectInputEvent()`, the call scrcpy and `input tap` both end in. One finger at a
  time: a tap asked for while a press is down is skipped and logged (`press still down`). Press length is picked
  from `pressDuration` (`{min, max}`, or a number with `pressJitter`). Zone taps are scheduled to the
  millisecond (sub-frame), not sent on the next frame.
- **Config:** the same app `config.json` (`screen` scaling, `modes`, `steps`, `zone` with
  `timing`/`aim`/`margin`/`cooldown`/`window`, `miss` + `autoTune`, `tap` steps with
  `stepIdentifier`/`tapX`/`tapY`/`jitter`, `idle` with `gap`/`repeat`/`condition`, `maxY`).
  It reloads when the file changes (not mid-minigame). Image paths are relative to the config's folder, as when
  Python runs from the app folder. Step modes only: rules/pace modes still run from Python.

## Build and test (Mac)

```
./build.sh            # JVM unit tests, then build/aaa-daemon.jar (dex)
./build.sh --test     # tests only
```

Needs a JDK 17 (Android Studio's is used), the Android SDK platform + build-tools (`d8`), and the JUnit 4.13 /
hamcrest jars from the Gradle cache. The core (`com.aaa.daemon.core`) is plain Java with no Android imports.

## Run on the phone

```
./run_on_device.sh --probe        # first time: capture 3 s, print size + fps, tap nothing
./run_on_device.sh --dry-run      # play along and log every tap it would make, without tapping
./run_on_device.sh                # run in this terminal; Ctrl-C stops it on the phone too
./run_on_device.sh --detach       # untethered: keeps running after the cable comes out
./run_on_device.sh --status | --log | --stop | --restart
./run_on_device.sh --push-config  # tweak timing etc.; the running daemon reloads it
```

Everything lives in `/data/local/tmp/aaa/` (`aaa-daemon.jar`, `config.json`, `output/...png`, `daemon.log`).
By hand: `adb shell CLASSPATH=/data/local/tmp/aaa/aaa-daemon.jar app_process / --nice-name=aaa-daemon com.aaa.daemon.Main --config /data/local/tmp/aaa/config.json --mode f`.

**Remote restart:** with Wireless debugging on (or `adb tcpip 5555` once over USB), `adb connect PHONE_IP:5555`
then `./run_on_device.sh -s PHONE_IP:5555 --restart`. A phone reboot kills the daemon; start it again the same way.

## Updating without a cable

Once the daemon is on the phone you can update it from the web toggle page. The Mac serves the new jar over HTTP, the
phone fetches it, checks it, swaps it in and restarts itself. The first install (and any change to the keys below) still
needs ADB once; after that, no cable.

**One-time setup**

1. In `config.json` add the Mac's address (top level or per mode; `./serve_update.sh` lists the Mac's addresses):
   `"updateUrl": "http://192.168.1.20:8800"`. Origin only, no path. Unset or empty = updates off (the default).
   Optional: `"updateTokenFile": "update-token"` (relative to config.json's folder; that is also the default).
2. `./serve_update.sh` once, so it makes the shared token in `daemon/.update-token` (gitignored, mode 600, never printed).
3. `./run_on_device.sh --push-update-token` sends it to `/data/local/tmp/aaa/update-token` (mode 600) and prints only a
   fingerprint. `serve_update.sh` prints the same fingerprint, so you can confirm they match.
4. `./run_on_device.sh --detach` (this install carries the new feature).

**Every update**

1. Change the code, then on the Mac run `./serve_update.sh` (it runs `./build.sh --no-test` if the sources are newer than the jar,
   and keeps serving until Ctrl-C). Each build gets a version from the build time, e.g. `20261213.164100`; set your own with
   `AAA_VERSION=1.4.0 ./build.sh`. Numbers compare as numbers, so 1.10 is newer than 1.9.
2. On the phone open the web toggle page (`http://127.0.0.1:8765/` in the phone's browser, or via `adb forward` from the Mac).
   It shows **Version**, an **Update** line, **Check for update** and, when something newer exists, **Update to X**.
3. Press it. Tapping pauses while it downloads, installs and restarts; the page comes back in a few seconds on the new version
   (it starts running again by itself unless you had paused it).

From a shell: `curl -X POST 127.0.0.1:8765/update/check` (what is on offer), `curl -X POST 127.0.0.1:8765/update`
(install if newer; `/update?force=1` installs even an older or equal version). `GET /status` has `version` and an `update` object. There is
no automatic polling: nothing contacts the Mac unless you press the button.

**What it does, in order**

1. GET `/manifest.json` (version, sha256, size, optional config hash, HMAC signature). It refuses a manifest whose signature is not
   HMAC-SHA256 of its fields with the shared token, so someone else on the Wi-Fi cannot offer a jar.
2. Newer version than the running one? Download to `aaa-daemon.jar.new` in the same folder (size capped at 64 MB), check size and
   sha256, check it is a zip.
3. Copy the running jar to `aaa-daemon.jar.bak`, then rename the new one over it (atomic).
4. Write `relaunch.sh` and start it detached (`setsid nohup`), then exit. The script waits for the old process to go, starts the
   new jar exactly like `--detach` does, and waits up to 30 s for `ready` (the new daemon writes it only after its own
   `/status` answers). If the new process dies or never reports, it kills it, keeps the bad jar as `aaa-daemon.jar.failed`, puts
   `.bak` back and starts that. The outcome is in `update-result` (also in `daemon.log`, on the page, and in `--status`).
5. A failed download or check changes nothing and tapping resumes.

Every request carries `X-AAA-Time` and `X-AAA-Auth` = HMAC-SHA256(token, `GET\n<path>\n<time>`); the token itself is never sent, and
requests more than 5 minutes off the server's clock are refused. This is authentication and tamper-proofing, not
encryption (plain HTTP on your LAN). The jar and the manifest are not secret.

**Serving the config too.** `./serve_update.sh --config FILE` also offers FILE as the phone's `config.json`. A new config is
applied only if it parses, passes the same checks as at start-up, and keeps the same `updateUrl`; the old one is kept as
`config.json.bak` (and restored if the jar update rolls back). A config-only change needs no restart (the daemon reloads it).
Images named in the config are not part of this: push new ones with `./run_on_device.sh --push-config`.

**Away from the LAN.** Any address the phone can reach works. With Tailscale or WireGuard on both, use the Mac's tailnet address as
`updateUrl`, and `./serve_update.sh --bind THAT-ADDRESS` if you want to listen on it only.
If the phone cannot reach the Mac (guest Wi-Fi, firewall prompt not accepted), `adb reverse tcp:8800 tcp:8800` plus
`"updateUrl": "http://127.0.0.1:8800"` works while the cable is in.

**Messages you may see:** `cannot reach the update server` (address, Wi-Fi or Mac firewall), `the server refused the token (HTTP 401)`
(re-run `--push-update-token`; or the clocks differ by over 5 minutes), `the manifest's signature is wrong` (token mismatch),
`does not match its sha256` (the jar changed while downloading; try again).

## Timing

`timing` here is only touch-inject-to-game latency (frames come straight from the compositor), so it should
settle well below the Python value (start around `0.02`–`0.04` and let `autoTune` move it). The learned value
is logged on every miss (`zone miss (late): timing 0.030 -> 0.040`); copy it into `config.json` once it settles.
Since Python and the daemon share `config.json`, consider a separate mode (e.g. `f_device`) with its own timing.

## Web toggle (pause / resume / stop)

The daemon listens on **127.0.0.1 only** (default port 8765; `--port N` or `"port": N` in config.json; `0` turns it
off). It prints `control: http://127.0.0.1:8765/` at start, and `./run_on_device.sh --status` shows it.

- On the phone: open `http://127.0.0.1:8765/` in Chrome (bookmark it, or use `/toggle` as a bookmark). A page shows
  RUNNING / PAUSED / WAITING FOR APP / SCREEN OFF / STOPPING, the mode, target app, live `timing`, and big Pause/Resume and Stop buttons.
- From the Mac: `adb forward tcp:8765 tcp:8765`, then open the same URL.
- Endpoints (GET or POST): `/status` (JSON), `/pause`, `/resume`, `/toggle`, `/stop`. Browsers (Accept: text/html) are
  redirected back to the page; anything else (HTTP Shortcuts, curl) gets the status JSON. Add `?json=1` to force JSON.
- Requests need a loopback `Host` and no foreign `Origin`, so a web page elsewhere cannot press the buttons.
- `port` is read at start; changing it needs a restart. A manual pause always wins over the app guard.

## App guard

Add the game's package name to config.json, top level or per mode (`"package"` works as an alias):

```json
{ "app": "com.example.game", "modes": { "f": { } } }
```

A background thread asks `dumpsys` every ~0.5 s which app has focus (`mCurrentFocus`, then `topResumedActivity` /
`ResumedActivity`, then `mFocusedApp`) and whether the screen is on (`mWakefulness`, `Display Power`). Whenever the app is not
in front, or the screen is off, frames are dropped, no tap is sent, and any half-seen zone/step state is cleared; it
carries on by itself when the app is back (unless you paused it from the web page). With no `app`, it plays as before
(still pausing while the screen is off). A system window with focus (notification shade, a permission dialog) counts as
"not the app". Find the package with the game open: `adb shell dumpsys window | grep mCurrentFocus`
(or `adb shell pm list packages -3`). Edits to `app` apply on the next config reload.

## Battery

- **Capture only while RUNNING.** On PAUSED, WAITING_FOR_APP, SCREEN_OFF and STOPPING the VirtualDisplay and ImageReader are
  released completely (so SurfaceFlinger stops mirroring), and the supervisor thread sleeps on the control state. It reopens
  when the state goes back to RUNNING. The log shows `capture: on via ...` / `capture: off (PAUSED)`.
- **Monitor:** the screen state is read in process (IPowerManager.isInteractive) when the phone allows it, else from
  `dumpsys power`. With the screen off, or no `app`, the window/activity dumpsys is not run at all, and with no app and an in-process
  screen check no subprocess is spawned. Polls every ~1.25 s running, 2.5 s paused or waiting for the app, 4.5 s with the screen
  off; Pause/Resume/Toggle on the web page wakes it at once. Turning the screen on can take up to 4.5 s to be noticed.
- **Between rounds:** frames are dropped unread unless something is due. The zone is checked every `idleProbe` seconds
  (default 0.05, top level or per mode), buttons every `interval`, and every frame once the minigame shows.
- **Button search:** a step (or `idle`) may set `"searchBox": [x1, y1, x2, y2]` (scaled with `screen`); the picture is looked for only there. Without
  one, a window of +-160 px (scaled) around where it was last found, or around its tap point, is tried before the whole screen.
  A button that is not on screen still costs a whole-screen search unless it has a searchBox, so give buttons one, e.g. for the example app's step mode:
  `start`/`reel`/`reward`: [150, 1650, 810, 2040]`, `idle`: [200, 1500, 780, 1700] (check against your screens).

## Volume Down x3 (pause / resume)

Press **Volume Down three times within 1.2 s** on the phone to pause or resume, the same as the web page's toggle
(a manual pause wins over the app guard). Presses closer than 40 ms count once, and presses for 0.8 s after it fires
are ignored, so a fourth press cannot flip it back. Releases and key repeat are not counted.

It reads `getevent -lp` once to find the input device with a Volume Down key (usually `gpio-keys`), then blocks on
`getevent -l <device>` in the kernel, so it uses no CPU between presses. If no device is listed it listens to all devices; if
getevent is denied (SELinux / permissions) it logs `volume-toggle: getevent unavailable (...)` and turns itself off; the daemon
and the web page keep working. Turn it off with `"volumeToggle": false` (top level or per mode; read at start) or `--no-volume-toggle`.

Check it with the phone plugged in: `./run_on_device.sh --probe-keys`, then press Volume Down on the phone. It prints each
Volume Up/Down event and, after 3 quick presses, `volume-toggle: 3x Vol Down -> PAUSED`. `--probe` also says whether a Volume Down
device is visible. Caveat: the presses still reach Android, so the media volume goes down three steps each time.
