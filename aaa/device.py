"""Talk to the phone through adb: screenshots, taps, recorded touches, and apks."""

import re
import struct
import subprocess
import threading
import time
from io import BytesIO
from pathlib import Path

from PIL import Image


class DeviceError(RuntimeError):
    pass


class Device:
    def screenshot(self) -> Image.Image:
        result = _adb("exec-out", "screencap", "-p")
        raw = result.stdout
        if not raw:
            raise DeviceError("The phone returned an empty screenshot.")
        try:
            image = Image.open(BytesIO(raw))
            image.load()
        except Exception:
            image = Image.open(BytesIO(raw.replace(b"\r\n", b"\n")))
            image.load()
        return image

    def screen_size(self) -> tuple[int, int]:
        if getattr(self, "_screen_size", None):
            return self._screen_size
        text = _adb("shell", "wm", "size").stdout.decode()
        found = None
        for match in re.finditer(r"(\d+)x(\d+)", text):
            found = (int(match.group(1)), int(match.group(2)))
        if not found:
            raise DeviceError("Could not read the phone's screen size.")
        self._screen_size = found
        return found

    def tap(self, x: int, y: int):
        _adb("shell", "input", "tap", str(int(x)), str(int(y)))

    def tap_async(self, x: int, y: int):
        """Fire a tap without waiting. The next screenshot can start while it lands."""
        subprocess.Popen(
            ["adb", "shell", "input", "tap", str(int(x)), str(int(y))],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def warm_band(self, top: int = 1500):
        """Time raw and png capture once, before the reel needs it."""
        if getattr(self, "_band_mode", None) is None:
            self._choose_band_mode(top)

    def grab_band(self, box: tuple[int, int, int, int]) -> Image.Image:
        """The rectangle (left, top, width, height). Uses whichever capture is faster."""
        if getattr(self, "_band_mode", None) is None:
            self._choose_band_mode(box[1])
        if self._band_mode == "raw":
            try:
                return self._raw_band(box)
            except DeviceError:
                self._band_mode = "png"
        left, top, width, height = box
        image = self.screenshot()
        return image.crop((left, top, left + width, top + height))

    def _choose_band_mode(self, top: int):
        started = time.perf_counter()
        try:
            self._raw_band((0, top, 40, 20))
        except DeviceError:
            self._band_mode = "png"
            self._band_seconds = None
            return
        thread = getattr(self, "_band_drain", None)
        if thread is not None:
            thread.join(timeout=3)
        raw_s = time.perf_counter() - started
        started = time.perf_counter()
        self.screenshot()
        png_s = time.perf_counter() - started
        if raw_s <= png_s:
            self._band_mode = "raw"
            self._band_seconds = raw_s
        else:
            self._band_mode = "png"
            self._band_seconds = png_s

    def _raw_band(self, box: tuple[int, int, int, int]) -> Image.Image:
        """Read screencap rows through the rectangle, then let the rest drain."""
        left, top, width, height = box
        thread = getattr(self, "_band_drain", None)
        if thread is not None:
            thread.join(timeout=3)
        proc = subprocess.Popen(
            ["adb", "exec-out", "screencap"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
        )
        try:
            assert proc.stdout is not None
            header = _read_exact(proc.stdout, 12)
            full_w, full_h, fmt = struct.unpack("<III", header)
            if fmt != 1 or not (100 <= full_w <= 4000 and 100 <= full_h <= 5000):
                raise DeviceError("Unexpected screencap header.")
            if left < 0 or top < 0 or left + width > full_w or top + height > full_h:
                raise DeviceError("Bar is outside the screen.")
            row = full_w * 4
            _discard(proc.stdout, top * row)
            data = _read_exact(proc.stdout, height * row)
        except DeviceError:
            proc.kill()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                pass
            raise
        try:
            image = Image.frombytes("RGBA", (full_w, height), data).convert("RGB")
        except ValueError as exc:
            proc.kill()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                pass
            raise DeviceError("Could not read screencap.") from exc
        image = image.crop((left, 0, left + width, height))

        def _finish():
            try:
                proc.stdout.read()
            except Exception:
                pass
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()

        self._band_drain = threading.Thread(target=_finish, daemon=True)
        self._band_drain.start()
        return image

    def taps(self, points, gaps):
        """Tap each point in one shell. gaps[i] is the pause after points[i]."""
        parts = []
        for index, (x, y) in enumerate(points):
            parts.append(f"input tap {int(x)} {int(y)}")
            if index < len(gaps):
                parts.append(f"sleep {gaps[index]:.3f}")
        _adb("shell", " && ".join(parts))

    def wait_for_tap(self) -> tuple[int, int, Image.Image]:
        """Block until the next finger tap. Returns the point and the screen from just before it."""
        path, max_x, max_y = self._touch_device()
        width, height = self.screen_size()
        cache = _ShotCache(self)
        cache.start()
        decoder = _TouchDecoder(max_x, max_y, width, height)
        proc = subprocess.Popen(
            ["adb", "shell", "getevent", "-l", path],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
        )
        shot = None
        last = ""
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                last = line.strip()
                event = decoder.feed(line)
                if event == "down" and shot is None:
                    shot = cache.latest()
                elif isinstance(event, tuple):
                    if shot is None:
                        shot = cache.latest()
                    return event[0], event[1], shot
            if "no devices" in last or "device offline" in last or "device not found" in last:
                raise DeviceError("No phone found. Unlock it, plug it in, and allow USB debugging.")
            raise DeviceError(last or "Stopped listening before a tap arrived.")
        finally:
            cache.stop()
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()

    def _touch_device(self) -> tuple[str, int, int]:
        text = _adb("shell", "getevent", "-pl").stdout.decode(errors="replace")
        devices = []
        current = None
        for line in text.splitlines():
            if line.startswith("add device"):
                current = {"path": line.split(":", 1)[1].strip(), "max_x": None, "max_y": None, "mt": False}
                devices.append(current)
                continue
            if current is None:
                continue
            if "ABS_MT_POSITION_X" in line:
                current["max_x"] = _max_value(line)
                current["mt"] = True
            elif re.search(r"\bABS_X\b", line) and current["max_x"] is None:
                current["max_x"] = _max_value(line)
            elif "ABS_MT_POSITION_Y" in line:
                current["max_y"] = _max_value(line)
                current["mt"] = True
            elif re.search(r"\bABS_Y\b", line) and current["max_y"] is None:
                current["max_y"] = _max_value(line)
        usable = [item for item in devices if item["max_x"] and item["max_y"]]
        multitouch = [item for item in usable if item["mt"]]
        chosen = multitouch or usable
        if not chosen:
            raise DeviceError("Could not find the touchscreen. Is the phone unlocked?")
        best = max(chosen, key=lambda item: item["max_x"] * item["max_y"])
        return best["path"], best["max_x"], best["max_y"]

    def foreground_package(self) -> str:
        window = _adb("shell", "dumpsys", "window").stdout.decode(errors="replace")
        for pattern in (
            r"mCurrentFocus=Window\{[^}]*\s+([\w.]+)/",
            r"mFocusedApp=ActivityRecord\{[^}]*\s+([\w.]+)/",
        ):
            match = re.search(pattern, window)
            if match:
                return match.group(1)
        activity = _adb("shell", "dumpsys", "activity", "activities").stdout.decode(errors="replace")
        match = re.search(r"topResumedActivity=ActivityRecord\{[^}]*\s+([\w.]+)/", activity)
        if match:
            return match.group(1)
        raise DeviceError("No app is open in the foreground.")

    def packages(self, *, third_party: bool = True) -> list[str]:
        args = ["pm", "list", "packages"]
        if third_party:
            args.append("-3")
        text = _adb("shell", *args).stdout.decode(errors="replace")
        names = []
        for line in text.splitlines():
            line = line.strip()
            if line.startswith("package:"):
                names.append(line.removeprefix("package:").strip())
        return sorted(set(names), key=str.lower)

    def version_name(self, package: str) -> str | None:
        text = _adb("shell", "dumpsys", "package", package).stdout.decode(errors="replace")
        match = re.search(r"^\s*versionName=(\S+)", text, re.M)
        if not match or match.group(1) == "null":
            return None
        return match.group(1)

    def apk_paths(self, package: str) -> list[str]:
        try:
            text = _adb("shell", "pm", "path", package).stdout.decode(errors="replace")
        except DeviceError as exc:
            if str(exc) == "adb failed":
                raise DeviceError(f"No apk for {package}.") from exc
            raise
        paths = []
        for line in text.splitlines():
            line = line.strip()
            if line.startswith("package:"):
                paths.append(line.removeprefix("package:").strip())
        if not paths:
            raise DeviceError(f"No apk for {package}.")
        return paths

    def pull_apk(self, package: str, dest: Path) -> list[Path]:
        remotes = self.apk_paths(package)
        dest.mkdir(parents=True, exist_ok=True)
        saved = []
        for remote in remotes:
            local = dest / Path(remote).name
            _adb("pull", remote, str(local), timeout=600)
            if not local.is_file():
                raise DeviceError(f"adb pull did not write {local}.")
            saved.append(local)
        names = {path.name for path in saved}
        for old in dest.glob("*.apk"):
            if old.name not in names:
                old.unlink()
        return saved

    def record_screen(self, dest: Path, seconds: int | None = None) -> None:
        """Record the screen to dest. Blocks until time is up, or until Ctrl+C.

        Ctrl+C asks the phone to finish the file, then the mp4 is pulled here.
        """
        remote = "/sdcard/aaa-capture.mp4"
        _adb("shell", "rm", "-f", remote)
        limit = "180" if seconds is None else str(seconds)
        proc = subprocess.Popen(
            ["adb", "shell", "screenrecord", "--time-limit", limit, remote],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        try:
            try:
                code = proc.wait(timeout=1.2)
            except subprocess.TimeoutExpired:
                code = None
            if code not in (None, 0):
                message = _proc_text(proc) or "screenrecord failed."
                _adb("shell", "rm", "-f", remote)
                raise DeviceError(message)
            if code is None:
                proc.wait()
        except KeyboardInterrupt:
            _interrupt_screenrecord()
            try:
                proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=3)
        partial = dest.with_suffix(dest.suffix + ".part")
        dest.parent.mkdir(parents=True, exist_ok=True)
        try:
            try:
                _adb("pull", remote, str(partial), timeout=300)
            except DeviceError:
                partial.unlink(missing_ok=True)
                raise
        finally:
            try:
                _adb("shell", "rm", "-f", remote)
            except DeviceError:
                pass
        if not partial.is_file() or partial.stat().st_size < 1000:
            partial.unlink(missing_ok=True)
            raise DeviceError("The recording was empty.")
        partial.replace(dest)


class _ShotCache:
    def __init__(self, device: Device):
        self.device = device
        self.image = None
        self.error = None
        self._ready = threading.Event()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def start(self):
        self._thread.start()
        if not self._ready.wait(timeout=20):
            self.stop()
            raise DeviceError("Timed out taking a screenshot.")
        if self.image is None:
            self.stop()
            raise self.error or DeviceError("Could not take a screenshot.")

    def stop(self):
        self._stop.set()

    def latest(self) -> Image.Image:
        if self.image is None:
            raise DeviceError("No screenshot yet.")
        return self.image

    def _loop(self):
        while not self._stop.is_set():
            try:
                image = self.device.screenshot()
            except DeviceError as exc:
                self.error = exc
                if self.image is None:
                    self._ready.set()
                    return
                continue
            self.image = image
            self._ready.set()


class _TouchDecoder:
    def __init__(self, max_x: int, max_y: int, width: int, height: int):
        self.max_x = max_x
        self.max_y = max_y
        self.width = width
        self.height = height
        self.x = None
        self.y = None
        self.down = False

    def feed(self, line: str):
        token = line.split()[-1] if line.split() else ""
        if "ABS_MT_POSITION_X" in line or re.search(r"\bABS_X\b", line):
            self.x = _hex(token)
            return None
        if "ABS_MT_POSITION_Y" in line or re.search(r"\bABS_Y\b", line):
            self.y = _hex(token)
            return None
        if "BTN_TOUCH" in line and token == "DOWN":
            self.down = True
            return "down"
        if "ABS_MT_TRACKING_ID" in line and _hex(token) not in (None, 0xFFFFFFFF):
            first = not self.down
            self.down = True
            return "down" if first else None
        up = ("BTN_TOUCH" in line and token == "UP") or (
            "ABS_MT_TRACKING_ID" in line and _hex(token) == 0xFFFFFFFF
        )
        if up and self.down and self.x is not None and self.y is not None:
            point = (self._scale(self.x, self.max_x, self.width), self._scale(self.y, self.max_y, self.height))
            self.down = False
            self.x = None
            self.y = None
            return point
        if up:
            self.down = False
        return None

    def _scale(self, value: int, maximum: int, length: int) -> int:
        if maximum <= 1:
            return max(0, min(length - 1, value))
        point = round(value * (length - 1) / maximum)
        return max(0, min(length - 1, point))


def phone_ready() -> bool:
    """True when adb lists a phone that is ready for commands."""
    try:
        result = subprocess.run(
            ["adb", "devices"],
            capture_output=True,
            timeout=5,
        )
    except FileNotFoundError:
        raise DeviceError("adb is not on PATH. Install Android platform tools.")
    except subprocess.TimeoutExpired:
        return False
    for line in result.stdout.decode(errors="replace").splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            return True
    return False


def _read_exact(stream, size: int) -> bytes:
    buf = bytearray()
    while len(buf) < size:
        chunk = stream.read(size - len(buf))
        if not chunk:
            raise DeviceError("screencap ended early.")
        buf += chunk
    return bytes(buf)


def _discard(stream, size: int):
    left = size
    while left > 0:
        chunk = stream.read(min(left, 1024 * 1024))
        if not chunk:
            raise DeviceError("screencap ended early.")
        left -= len(chunk)


def _interrupt_screenrecord():
    """Ask screenrecord to close the file. Killing adb leaves an unplayable mp4."""
    try:
        subprocess.run(
            ["adb", "shell", "kill -INT $(pidof screenrecord)"],
            capture_output=True,
            timeout=5,
        )
    except (FileNotFoundError, subprocess.TimeoutExpired):
        pass


def _proc_text(proc: subprocess.Popen) -> str:
    if proc.stdout is None:
        return ""
    return proc.stdout.read().decode(errors="replace").strip()


def _adb(*args, timeout=20) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(
            ["adb", *args],
            check=True,
            capture_output=True,
            timeout=timeout,
        )
    except FileNotFoundError:
        raise DeviceError("adb is not on PATH. Install Android platform tools.")
    except subprocess.TimeoutExpired:
        raise DeviceError("adb timed out.")
    except subprocess.CalledProcessError as exc:
        err = exc.stderr.decode(errors="replace").strip()
        if "no devices" in err or "device offline" in err or "device not found" in err:
            raise DeviceError("No phone found. Unlock it, plug it in, and allow USB debugging.")
        raise DeviceError(err or "adb failed")


def _max_value(line: str) -> int | None:
    match = re.search(r"\bmax\s+(\d+)", line)
    return int(match.group(1)) if match else None


def _hex(token: str) -> int | None:
    if re.fullmatch(r"[0-9a-fA-F]+", token or ""):
        return int(token, 16)
    return None
