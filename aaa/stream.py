"""Live screen from scrcpy. A screenshot takes about a second; the bar does not."""

import random
import shutil
import socket
import struct
import subprocess
import threading
import time
from pathlib import Path

import av
from PIL import Image

from aaa.device import DeviceError

_PORT = 27183
_SCID = "aaa0001"

# scrcpy control message INJECT_TOUCH_EVENT: type, action, pointer id, x, y,
# screen width, screen height, pressure (u16 fixed point), action button, buttons.
_TOUCH = struct.Struct(">BBqiiHHHii")
_TYPE_TOUCH = 2
_DOWN = 0
_UP = 1
_FINGER = -2
_HOLD = (0.025, 0.040)  # seconds a tap stays down, picked at random each time


class Screen:
    def __init__(self):
        self._proc = None
        self._sock = None
        self._ctrl_sock = None
        self._ctrl_lock = threading.Lock()
        self._pressing = threading.Lock()
        self._width = 0
        self._height = 0
        self._thread = None
        self._lock = threading.Lock()
        self._bgr = None
        self._seq = 0
        self._when = None
        self._pil = None
        self._pil_seq = -1
        self._stopped = False
        self._error = None

    def start(self):
        jar, version = _scrcpy()
        name = f"scrcpy_{int(_SCID, 16):08x}"
        _kill_server()
        subprocess.run(["adb", "push", str(jar), "/data/local/tmp/scrcpy-server.jar"], check=True, capture_output=True)
        subprocess.run(["adb", "forward", "--remove", f"tcp:{_PORT}"], capture_output=True)
        subprocess.run(
            ["adb", "forward", f"tcp:{_PORT}", f"localabstract:{name}"],
            check=True,
            capture_output=True,
        )
        cmd = (
            "CLASSPATH=/data/local/tmp/scrcpy-server.jar "
            f"app_process / com.genymobile.scrcpy.Server {version} "
            f"scid={_SCID} log_level=error audio=false control=true video_codec=h264 "
            "max_fps=60 video_bit_rate=8000000 max_size=0 tunnel_forward=true "
            "send_device_meta=false send_dummy_byte=true cleanup=false"
        )
        self._proc = subprocess.Popen(
            ["adb", "exec-out", "sh", "-c", cmd],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        self._log = []
        threading.Thread(target=self._drain, daemon=True).start()
        try:
            self._sock, self._ctrl_sock, width, height = _handshake(self._proc)
            if width < 100 or height < 100:
                raise DeviceError("Screen stream has no picture.")
            self._width = width
            self._height = height
            threading.Thread(target=self._watch_control, daemon=True).start()
            self._thread = threading.Thread(target=self._decode, daemon=True)
            self._thread.start()
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                if self.bgr() is not None:
                    return
                if self._error or self._proc.poll() is not None:
                    break
                time.sleep(0.02)
            detail = self._error or "The screen stream did not start."
            if self._log:
                detail = f"{detail} {self._log[-1]}"
            raise DeviceError(detail)
        except Exception:
            self.stop()
            raise

    def stop(self):
        self._stopped = True
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        ctrl = self._ctrl_sock
        self._ctrl_sock = None
        if ctrl is not None:
            try:
                ctrl.close()
            except OSError:
                pass
        proc = self._proc
        self._proc = None
        if proc is not None:
            proc.kill()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                pass
        _kill_server()
        subprocess.run(["adb", "forward", "--remove", f"tcp:{_PORT}"], capture_output=True)

    def bgr(self):
        with self._lock:
            return self._bgr

    def latest(self):
        """Frame number and pixels. The number stays put until a new frame arrives."""
        with self._lock:
            return self._seq, self._bgr

    def latest_timed(self):
        """Like latest(), plus when the frame arrived (time.monotonic())."""
        with self._lock:
            return self._seq, self._bgr, self._when

    def has_control(self):
        return self._ctrl_sock is not None and not self._stopped

    def tap_async(self, x, y, duration=_HOLD, delay=0.0):
        """Press and release without blocking. True when the press started.

        duration is seconds, or a (min, max) pair to pick from. delay is seconds to
        wait before the press, and the press counts as held from this call, so a
        second one in that time is skipped. False means the press did not start:
        has_control() tells a closed socket, where the caller should use adb, from
        a press still held down, which is skipped so two presses never overlap.
        """
        if not self.has_control() or not self._pressing.acquire(blocking=False):
            return False
        x = min(max(int(x), 0), self._width - 1)
        y = min(max(int(y), 0), self._height - 1)
        low, high = (duration, duration) if isinstance(duration, (int, float)) else duration
        due = time.perf_counter() + max(float(delay), 0.0)
        threading.Thread(target=self._press, args=(x, y, random.uniform(low, high), due), daemon=True).start()
        return True

    def age(self):
        """Seconds since the last frame. None before the first one."""
        with self._lock:
            when = self._when
        if when is None:
            return None
        return time.monotonic() - when

    def image(self):
        with self._lock:
            bgr = self._bgr
            seq = self._seq
        if bgr is None:
            return None
        if seq == self._pil_seq:
            return self._pil
        self._pil = Image.fromarray(bgr[:, :, ::-1])
        self._pil_seq = seq
        return self._pil

    def dead(self):
        return self._error is not None or self._stopped

    def _press(self, x, y, hold, due):
        sock = self._ctrl_sock
        try:
            _wait_until(due)
            with self._ctrl_lock:
                sock.sendall(_touch(_DOWN, x, y, self._width, self._height))
            time.sleep(hold)
            with self._ctrl_lock:
                sock.sendall(_touch(_UP, x, y, self._width, self._height))
        except (OSError, AttributeError):
            self._ctrl_sock = None
        finally:
            self._pressing.release()

    def _watch_control(self):
        """The server answers on the control socket (clipboard). Read it so it never fills."""
        sock = self._ctrl_sock
        try:
            while sock.recv(4096):
                pass
        except (OSError, AttributeError):
            pass
        if self._ctrl_sock is sock:
            self._ctrl_sock = None

    def _drain(self):
        try:
            for line in self._proc.stdout:
                text = line.decode(errors="replace").rstrip()
                if text:
                    self._log.append(text)
        except Exception:
            pass

    def _decode(self):
        ctx = av.codec.CodecContext.create("h264", "r")
        config = b""
        try:
            while not self._stopped:
                header = _read_exact(self._sock, 12)
                if struct.unpack(">I", header[:4])[0] & 0x80000000:
                    continue
                pts, size = struct.unpack(">QI", header)
                payload = _read_exact(self._sock, size)
                if pts & (1 << 62):
                    config = payload
                    continue
                frames = ctx.decode(av.Packet(config + payload))
                config = b""
                for frame in frames:
                    bgr = frame.to_ndarray(format="bgr24")
                    with self._lock:
                        self._bgr = bgr
                        self._height, self._width = bgr.shape[:2]
                        self._seq += 1
                        self._when = time.monotonic()
        except Exception as exc:
            if not self._stopped:
                self._error = exc


def _scrcpy():
    exe = shutil.which("scrcpy")
    if not exe:
        raise DeviceError("scrcpy is not installed.")
    jar = Path(exe).resolve().parents[1] / "share" / "scrcpy" / "scrcpy-server"
    if not jar.is_file():
        raise DeviceError("Could not find the scrcpy server.")
    result = subprocess.run([exe, "--version"], capture_output=True, text=True)
    words = (result.stdout or result.stderr).split()
    if len(words) < 2:
        raise DeviceError("Could not read the scrcpy version.")
    return jar, words[1]


def _handshake(proc):
    """Video socket, then control. The server sends the stream header once it has both."""
    deadline = time.monotonic() + 8
    sock = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise DeviceError("The screen stream stopped.")
        try:
            sock = socket.create_connection(("127.0.0.1", _PORT), timeout=0.3)
            sock.settimeout(2)
            if _read_exact(sock, 1) != b"\x00":
                raise DeviceError("Unexpected screen stream header.")
            break
        except (OSError, EOFError):
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
                sock = None
            time.sleep(0.1)
    if sock is None:
        raise DeviceError("Could not connect to the screen stream.")
    ctrl = None
    try:
        ctrl = socket.create_connection(("127.0.0.1", _PORT), timeout=2)
        ctrl.settimeout(None)
        codec = struct.unpack(">I", _read_exact(sock, 4))[0]
        flags, width, height = struct.unpack(">III", _read_exact(sock, 12))
        if codec != 0x68323634 or not (flags & 0x80000000):
            raise DeviceError("Unexpected screen stream header.")
        sock.settimeout(None)
        return sock, ctrl, width, height
    except (OSError, EOFError, DeviceError) as exc:
        for opened in (sock, ctrl):
            if opened is not None:
                opened.close()
        if isinstance(exc, DeviceError):
            raise
        raise DeviceError("Could not open the screen stream.") from exc


def _wait_until(due):
    """Sleep to just before due, then spin, since sleep alone can be a millisecond or two late."""
    left = due - time.perf_counter()
    if left > 0.003:
        time.sleep(left - 0.002)
    while time.perf_counter() < due:
        pass


def press_range(spec, jitter=None):
    """(min, max) seconds for a press. spec is {min, max}, or a number with optional jitter +/-."""
    if spec is None:
        return _HOLD
    try:
        if isinstance(spec, dict):
            low = float(spec.get("min", _HOLD[0]))
            high = float(spec.get("max", _HOLD[1]))
        else:
            center, spread = float(spec), abs(float(jitter or 0))
            low, high = center - spread, center + spread
    except (TypeError, ValueError):
        raise ValueError("pressDuration must be seconds or {min, max}.") from None
    if low > high:
        low, high = high, low
    if low <= 0:
        raise ValueError("pressDuration must be more than 0 seconds.")
    return low, high


def _touch(action, x, y, width, height):
    """One 32-byte INJECT_TOUCH_EVENT. A finger is fully pressed on down, not at all on up."""
    pressure = 0xFFFF if action == _DOWN else 0
    return _TOUCH.pack(_TYPE_TOUCH, action, _FINGER, x, y, width, height, pressure, 0, 0)


def _read_exact(sock, size):
    buf = bytearray()
    while len(buf) < size:
        chunk = sock.recv(size - len(buf))
        if not chunk:
            raise EOFError("Screen stream closed.")
        buf += chunk
    return bytes(buf)


def _kill_server():
    script = (
        "for p in $(pidof app_process); do "
        f"tr '\\0' ' ' < /proc/$p/cmdline | grep -q scid={_SCID} && kill $p; "
        "done"
    )
    subprocess.run(["adb", "shell", script], capture_output=True)
