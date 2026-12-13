"""Walk a mode's steps in order. The first one on screen runs.

Idle taps when no step matched and idle.condition holds. A zone step is
played from the live stream and does not wait on the image search.
"""

import copy
import json
import os
import random
import subprocess
import sys
import time

from PIL import Image

from aaa.device import DeviceError
from aaa.match import load_template, locate_bgr, on_screen
from aaa.minigames.zone import Zone
from aaa.rules import load
from aaa.stream import Screen, press_range

_idle_line = False


def _flatten(config, activity):
    modes = config.get("modes")
    if not isinstance(modes, dict) or activity not in modes or not isinstance(modes[activity], dict):
        names = ", ".join(modes) if isinstance(modes, dict) and modes else "none"
        raise ValueError(f"No mode {activity!r}. Modes: {names}.")
    flat = dict(modes[activity])
    for key in ("interval", "match", "jitter", "pace", "min_confidence"):
        if key in config:
            flat[key] = config[key]
    if "screen" in config:
        flat.setdefault("screen", config["screen"])
    return flat


def screen_scale(config, live):
    """(sx, sy) from the config's reference screen to the live (width, height). (1, 1) when there is none or they match."""
    ref = config.get("screen")
    if ref is None:
        return 1.0, 1.0
    if (
        not isinstance(ref, (list, tuple))
        or len(ref) != 2
        or not all(isinstance(v, (int, float)) and not isinstance(v, bool) and v > 0 for v in ref)
    ):
        raise ValueError("screen must be [width, height], two numbers above 0.")
    if not live or tuple(int(v) for v in live) == (int(ref[0]), int(ref[1])):
        return 1.0, 1.0
    return live[0] / ref[0], live[1] / ref[1]


def scale_to_screen(config, live):
    """A copy of a flattened mode config with its positions moved from screen to the live size."""
    sx, sy = screen_scale(config, live)
    if (sx, sy) == (1.0, 1.0):
        return config
    out = copy.deepcopy(config)
    for key, s in (("defaultTapX", sx), ("defaultTapY", sy), ("maxY", sy)):
        if isinstance(out.get(key), (int, float)):
            out[key] = round(out[key] * s)
    for key in ("idle", "spot"):
        point = out.get(key)
        if isinstance(point, dict):
            for axis, s in (("x", sx), ("y", sy)):
                if isinstance(point.get(axis), (int, float)):
                    point[axis] = round(point[axis] * s)
    if "jitter" in out:
        out["jitter"] = _scale_jitter(out["jitter"], sx, sy)
    if isinstance(out.get("torches"), (list, tuple)) and len(out["torches"]) == 4:
        out["torches"] = list(_scale_box(out["torches"], sx, sy))
    for step in out.get("steps") or []:
        for key, s in (("tapX", sx), ("tapY", sy)):
            if isinstance(step.get(key), (int, float)):
                step[key] = round(step[key] * s)
        if "jitter" in step:
            step["jitter"] = _scale_jitter(step["jitter"], sx, sy)
        if step.get("type") == "zone":
            if isinstance(step.get("bbox"), (list, tuple)) and len(step["bbox"]) == 4:
                step["bbox"] = list(_scale_box(step["bbox"], sx, sy))
            miss = step.get("miss")
            if isinstance(miss, dict):
                if isinstance(miss.get("bbox"), (list, tuple)) and len(miss["bbox"]) == 4:
                    miss["bbox"] = list(_scale_box(miss["bbox"], sx, sy))
                if "minPixels" in miss:
                    miss["minPixels"] = max(1, round(miss["minPixels"] * sx * sy))
            step["_scale_x"] = sx
    return out


def _scale_box(box, sx, sy):
    x1, y1, x2, y2 = box
    return round(x1 * sx), round(y1 * sy), round(x2 * sx), round(y2 * sy)


def _scale_jitter(jitter, sx, sy):
    if isinstance(jitter, (list, tuple)):
        jx = jitter[0] if jitter else 0
        jy = jitter[1] if len(jitter) > 1 else jx
        return [round(jx * sx), round(jy * sy)]
    if isinstance(jitter, (int, float)) and not isinstance(jitter, bool):
        return jitter if sx == sy else [round(jitter * sx), round(jitter * sy)]
    return jitter


def _live_size(stream, device):
    """The frame size positions are measured in: the stream's, or the phone's screen."""
    if stream is not None:
        frame = stream.bgr()
        if frame is not None:
            return frame.shape[1], frame.shape[0]
    try:
        return tuple(device.screen_size())
    except (OSError, DeviceError, AttributeError):
        return None


_scaled_note = None


def _note_scale(config, live, sx, sy):
    """Say once when positions are scaled, and again only when that changes."""
    global _scaled_note
    ref = config.get("screen")
    if (sx, sy) == (1.0, 1.0) or not live:
        note = None
    else:
        note = f"screen: scaling {int(ref[0])}x{int(ref[1])} -> {live[0]}x{live[1]}"
    if note != _scaled_note:
        _scaled_note = note
        if note:
            _log(note)


def _mtime(path):
    try:
        return os.path.getmtime(path)
    except OSError:
        return None


def _reload(path):
    try:
        return load(path)
    except (FileNotFoundError, json.JSONDecodeError, ValueError):
        return None


def check_condition(condition, label):
    """Reject a condition that is not one of the two supported shapes."""
    if condition is None:
        return
    if (
        isinstance(condition, list)
        and len(condition) == 3
        and condition[0] == "state"
        and condition[1] == "="
    ):
        return
    if (
        isinstance(condition, list)
        and len(condition) == 2
        and condition[0] in ("onScreen", "notOnScreen")
        and isinstance(condition[1], str)
        and condition[1]
    ):
        return
    raise ValueError(
        f'{label} condition must be ["state", "=", "running"] or ["notOnScreen", "image.png"].'
    )


def allows_idle(idle, state, screen, images, minimum):
    """True when this idle tap is allowed. No condition means it is allowed."""
    if not idle:
        return False
    condition = idle.get("condition")
    if not condition:
        return True
    kind = condition[0]
    if kind in ("onScreen", "notOnScreen"):
        shown = _shown(screen, (images or {}).get(condition[1]), minimum)
        if shown is None:
            return False
        return shown if kind == "onScreen" else not shown
    if kind == "state" and len(condition) == 3 and condition[1] == "=":
        return state == condition[2]
    return False


def condition_images(idle):
    """Templates named by an onScreen or notOnScreen condition."""
    condition = (idle or {}).get("condition")
    if (
        not isinstance(condition, list)
        or len(condition) != 2
        or condition[0] not in ("onScreen", "notOnScreen")
    ):
        return {}
    return {condition[1]: load_template(condition[1])}


def run_steps(device, args, activity):
    try:
        config = _flatten(load(args.config), activity)
    except ValueError as exc:
        sys.exit(str(exc))
    if args.pace:
        config["pace"] = args.pace
    steps = config.get("steps") or []
    try:
        _check_steps(activity, config, steps)
        images = _images(config, steps)
    except (ValueError, SystemExit) as exc:
        sys.exit(str(exc) if str(exc) else f"{activity} config is not usable.")
    state = config.get("state", "stopped")
    stream = None
    if config.get("stream"):
        stream = Screen()
        try:
            stream.start()
        except (OSError, DeviceError, subprocess.SubprocessError) as exc:
            sys.exit(str(exc))
        _log("stream: on")
    raw_config = config
    live = _live_size(stream, device)
    try:
        sx, sy = screen_scale(raw_config, live)
        config = scale_to_screen(raw_config, live)
    except ValueError as exc:
        if stream is not None:
            stream.stop()
        sys.exit(str(exc))
    _note_scale(raw_config, live, sx, sy)
    steps = config.get("steps") or []
    zone_step = _one_zone(steps)
    try:
        zone = Zone(zone_step, zone_step.get("_scale_x", 1.0)) if zone_step else None
    except ValueError as exc:
        if stream is not None:
            stream.stop()
        sys.exit(str(exc))
    if zone is not None and not config.get("stream"):
        sys.exit(f"{activity} needs stream: true.")
    playing = False
    seen_seq = -1
    reading = {"active": False, "entered": False, "score": 0.0, "span": None}
    held = None
    idle_ok = False
    next_scan = 0.0
    next_idle = 0.0
    next_check = 0.0
    config_mtime = _mtime(args.config)
    rhythm = {"gap": 0.25, "gap_left": 0, "dx": 0, "dy": 0, "axis": "x", "hold_left": 0}
    zone_key = _zone_key(zone_step, sx)
    try:
        while True:
            if not playing and time.monotonic() >= next_check:
                next_check = time.monotonic() + 0.5
                mtime = _mtime(args.config)
                fresh = _reload(args.config) if mtime != config_mtime else None
                if fresh is not None:
                    config_mtime = mtime
                    try:
                        fresh = _flatten(fresh, activity)
                        live = _live_size(stream, device)
                        sx, sy = screen_scale(fresh, live)
                    except ValueError:
                        fresh = None
                    if fresh is not None:
                        _note_scale(fresh, live, sx, sy)
                        fresh = scale_to_screen(fresh, live)
                        config, steps, images, state, zone, zone_step, zone_key, playing = _apply_reload(
                            fresh, args, activity, config, steps, images, state, zone, zone_step, zone_key, playing
                        )
            if stream is not None and stream.dead():
                _log("stream: stopped")
                return
            if stream is not None:
                age = stream.age()
                if age is None or age > 1:
                    if zone is not None and zone.seen:
                        zone.drop()
                    if playing:
                        playing = False
                        _log(f"{zone_step['name']}: left")
                    time.sleep(0.05)
                    continue
            seen_seq, reading, new = _pull(stream, zone, seen_seq, reading)
            ready = _zone_ready(steps, reading)
            if ready is not None:
                if not playing:
                    playing = True
                    held = None
                    _log(f"{ready['name']}: on ({reading['score']:.2f})")
                if new and reading["entered"]:
                    _tap_zone(device, stream, ready, config, reading)
                elif not new:
                    time.sleep(0.004)
                continue
            if playing:
                playing = False
                _log(f"{zone_step['name']}: left ({reading['score']:.2f})")
            now = time.monotonic()
            if now >= next_scan:
                frame = _frame(stream, device)
                matched, score, seen_seq, reading = _scan(
                    steps, frame, reading, seen_seq, stream, zone, images, config.get("match", 0.9)
                )
                next_scan = time.monotonic() + float(config.get("interval", 0.25))
                idle_ok = allows_idle(
                    config.get("idle"), state, frame, images, config.get("match", 0.9)
                )
                if matched is not None and matched.get("type") == "zone":
                    playing = True
                    held = None
                    _log(f"{matched['name']}: on ({reading['score']:.2f})")
                    if reading["entered"]:
                        _tap_zone(device, stream, matched, config, reading)
                    continue
                if matched is None:
                    held = None
                elif matched["name"] != held:
                    if _tap_step(device, matched, config, score):
                        held = matched["name"]
                        if args.once:
                            return
            if held is None and idle_ok:
                next_idle, tapped = _maybe_idle(device, config, rhythm, next_idle)
                if tapped:
                    continue
            time.sleep(0.01)
    finally:
        _break_idle()
        if stream is not None:
            stream.stop()


def _apply_reload(fresh, args, activity, config, steps, images, state, zone, zone_step, zone_key, playing):
    flat = fresh
    if args.pace:
        flat["pace"] = args.pace
    new_steps = flat.get("steps") or []
    try:
        _check_steps(activity, flat, new_steps)
        new_images = _images(flat, new_steps)
    except (ValueError, SystemExit):
        return config, steps, images, state, zone, zone_step, zone_key, playing
    new_zone = _one_zone(new_steps)
    key = _zone_key(new_zone, sx)
    if key != zone_key:
        try:
            zone = Zone(new_zone, new_zone.get("_scale_x", 1.0)) if new_zone else None
        except ValueError:
            return config, steps, images, state, zone, zone_step, zone_key, playing
        zone_step = new_zone
        zone_key = key
        playing = False
    return flat, new_steps, new_images, flat.get("state", state), zone, zone_step, zone_key, playing


def _check_steps(activity, config, steps):
    if not steps:
        raise ValueError(f"{activity} has no steps.")
    names = []
    zones = 0
    for step in steps:
        if not isinstance(step, dict):
            raise ValueError(f"{activity} steps must be objects.")
        name = step.get("name")
        if not isinstance(name, str) or not name:
            raise ValueError(f"{activity} has a step with no name.")
        names.append(name)
        kind = step.get("type")
        if kind == "zone":
            zones += 1
        elif kind == "tap":
            if not step.get("stepIdentifier"):
                raise ValueError(f"{name} needs a stepIdentifier.")
        else:
            raise ValueError(f"{name} has unknown type {kind!r}.")
        if ("tapX" in step) != ("tapY" in step):
            raise ValueError(f"{name} needs both tapX and tapY.")
    if len(set(names)) != len(names):
        raise ValueError(f"{activity} step names must be unique.")
    if zones > 1:
        raise ValueError(f"{activity} can have one zone step.")
    if "defaultTapX" not in config or "defaultTapY" not in config:
        for step in steps:
            if "tapX" not in step or "tapY" not in step:
                raise ValueError(f"{activity} needs defaultTapX and defaultTapY.")
    idle = config.get("idle") or {}
    check_condition(idle.get("condition"), f"{activity} idle")
    if idle and "x" not in idle and "defaultTapX" not in config:
        raise ValueError(f"{activity} idle needs x and y, or defaultTapX and defaultTapY.")


def _one_zone(steps):
    for step in steps:
        if step.get("type") == "zone":
            return step
    return None


def _zone_key(step, sx=1.0):
    if not step:
        return None
    return json.dumps(step, sort_keys=True) if sx == 1.0 else json.dumps([step, sx], sort_keys=True)


def _images(config, steps):
    found = condition_images(config.get("idle"))
    for step in steps:
        ident = step.get("stepIdentifier")
        if ident and ident not in found:
            found[ident] = load_template(ident)
    return found


def _zone_ready(steps, reading):
    """The zone step when it is active and no identifier is listed ahead of it."""
    if not reading.get("active"):
        return None
    for step in steps:
        if step.get("type") == "zone":
            return step
        if step.get("stepIdentifier"):
            return None
    return None


def _scan(steps, frame, reading, seen_seq, stream, zone, templates, minimum):
    """First matching step. The zone is checked again between image searches."""
    for step in steps:
        if step.get("type") == "zone":
            if reading.get("active"):
                return step, None, seen_seq, reading
            continue
        template = templates.get(step.get("stepIdentifier"))
        found = _find(frame, template, minimum)
        if found:
            seen_seq, reading, _new = _pull(stream, zone, seen_seq, reading)
            ready = _zone_ready(steps, reading)
            if ready is not None:
                return ready, None, seen_seq, reading
            return step, found["score"], seen_seq, reading
        seen_seq, reading, _new = _pull(stream, zone, seen_seq, reading)
        ready = _zone_ready(steps, reading)
        if ready is not None:
            return ready, None, seen_seq, reading
        if stream is not None:
            fresh = stream.bgr()
            if fresh is not None:
                frame = fresh
    return None, None, seen_seq, reading


def _pull(stream, zone, seen_seq, last):
    if stream is None or zone is None:
        return seen_seq, last, False
    age = stream.age()
    if age is None or age > 1:
        if zone.seen:
            zone.drop()
        inactive = {"active": False, "entered": False, "score": last["score"], "span": None}
        return seen_seq, inactive, last["active"]
    seq, frame, when = stream.latest_timed()
    if frame is None or seq == seen_seq:
        return seen_seq, last, False
    reading = zone.update(frame, now=when)
    _log_outcome(reading)
    return seq, reading, True


def _log_outcome(reading):
    """One line for each hit or miss the zone settles, and for a miss it could not blame on a tap."""
    outcome = reading.get("outcome")
    if outcome == "hit":
        _log(f"zone hit (timing {reading['timing']:.3f})")
    elif outcome == "miss":
        was, now = reading["timing_was"], reading["timing"]
        change = f"timing {was:.3f} -> {now:.3f}" if was != now else f"timing {now:.3f}"
        _log(f"zone miss ({reading['miss_reason']}): {change}")
    elif reading.get("miss"):
        _log("zone miss (no tap to blame)")


def _frame(stream, device):
    if stream is not None:
        return stream.bgr()
    try:
        return device.screenshot()
    except (OSError, DeviceError):
        return None


def _tap_zone(device, stream, step, config, reading):
    x, y = _tap_point(step, config)
    try:
        hold = press_range(step.get("pressDuration"), step.get("pressJitter"))
    except ValueError as exc:
        _log(f"{step['name']}: {exc}")
        hold = press_range(None)
    if not _tap(
        device,
        x,
        y,
        step["name"],
        config.get("maxY"),
        async_=True,
        spread=_spread(step),
        stream=stream,
        hold=hold,
        delay=reading.get("delay", 0.0),
    ):
        return
    span = reading["span"]
    if span is None:
        where = "covered"
    else:
        where = f"{span[0]}-{span[1]} ({span[1] - span[0]}px)"
    line = f"  {reading['score']:.2f} zone {where}"
    if reading.get("delay", 0.0) > 0:
        line += f" tap +{reading['delay'] * 1000:.0f}ms"
    if reading.get("vx") is not None:
        line += f" vx {reading['vx']:+.0f}px/s"
    if reading.get("t_center") is not None:
        line += f" center in {reading['t_center'] * 1000:.0f}ms, exit in {reading['t_exit'] * 1000:.0f}ms"
    print(line, flush=True)


def _tap_step(device, step, config, score):
    x, y = _tap_point(step, config)
    return _tap(device, x, y, step["name"], config.get("maxY"), score=score, spread=_spread(step))


def _tap_point(step, config):
    if "tapX" in step and "tapY" in step:
        return int(step["tapX"]), int(step["tapY"])
    return int(config["defaultTapX"]), int(config["defaultTapY"])


def _maybe_idle(device, config, rhythm, next_idle):
    if time.monotonic() < next_idle:
        return next_idle, False
    point = _idle_point(config)
    if point is None:
        return next_idle, False
    gap = _tap_idle(device, point, config, rhythm)
    return time.monotonic() + gap, True


def _idle_point(config):
    idle = config.get("idle") or {}
    if "x" in idle and "y" in idle:
        return int(idle["x"]), int(idle["y"])
    if "defaultTapX" in config and "defaultTapY" in config:
        return int(config["defaultTapX"]), int(config["defaultTapY"])
    return None


def _tap_idle(device, point, config, rhythm):
    dx, dy, gap = _rhythm_step(config, rhythm)
    _tap(device, point[0] + dx, point[1] + dy, "idle", config.get("maxY"), async_=True)
    return gap


def _rhythm_step(config, rhythm):
    idle = config.get("idle") or {}
    repeat = idle.get("repeat")
    jitter = int(config.get("jitter", 0))
    if rhythm["gap_left"] <= 0:
        rhythm["gap"] = _gap_span(idle.get("gap"))
        rhythm["gap_left"] = _count(repeat, 1, 5)
    rhythm["gap_left"] -= 1
    if rhythm["hold_left"] <= 0:
        if jitter:
            if rhythm["axis"] == "x":
                rhythm["dx"] = random.randint(-jitter, jitter)
                rhythm["axis"] = "y"
            else:
                rhythm["dy"] = random.randint(-jitter, jitter)
                rhythm["axis"] = "x"
        rhythm["hold_left"] = _count(repeat, 1, 5)
    rhythm["hold_left"] -= 1
    return rhythm["dx"], rhythm["dy"], rhythm["gap"]


def _count(spec, default_min, default_max):
    lo, hi = default_min, default_max
    if isinstance(spec, dict):
        lo = spec.get("min", default_min)
        hi = spec.get("max", default_max)
    lo, hi = int(lo), int(hi)
    if lo > hi:
        lo, hi = hi, lo
    return random.randint(max(1, lo), max(1, hi))


def _gap_span(spec):
    lo, hi = 0.15, 0.7
    if isinstance(spec, dict):
        lo = float(spec.get("min", lo))
        hi = float(spec.get("max", hi))
    if lo > hi:
        lo, hi = hi, lo
    return random.uniform(lo, hi)


def _spread(step):
    jitter = step.get("jitter", 0)
    if not jitter:
        return 0, 0
    if isinstance(jitter, (int, float)):
        return abs(int(jitter)), abs(int(jitter))
    if isinstance(jitter, (list, tuple)) and jitter:
        x = abs(int(jitter[0]))
        y = abs(int(jitter[1] if len(jitter) > 1 else jitter[0]))
        return x, y
    return 0, 0


def _find(frame, template, minimum):
    if frame is None or template is None:
        return None
    if isinstance(frame, Image.Image):
        from aaa.match import locate

        return locate(frame, template, minimum)
    return locate_bgr(frame, template, minimum)


def _shown(screen, template, minimum):
    if screen is None or template is None:
        return None
    if isinstance(screen, Image.Image):
        return on_screen(screen, template, minimum)
    return locate_bgr(screen, template, minimum) is not None


def _tap(device, x, y, label, max_y, score=None, async_=False, spread=(0, 0), stream=None, hold=None, delay=0.0):
    global _idle_line
    x, y = int(x), int(y)
    if spread[0]:
        x += random.randint(-spread[0], spread[0])
    if spread[1]:
        y += random.randint(-spread[1], spread[1])
    if max_y is not None and y > max_y:
        _log(f"{label}: skipped {x},{y}")
        return False
    if async_ and stream is not None and stream.has_control():
        if not stream.tap_async(x, y, hold, delay):
            _log(f"{label}: skipped {x},{y} (press still down)")
            return False
    elif async_:
        device.tap_async(x, y)
    else:
        device.tap(x, y)
    if label == "idle":
        if not _idle_line:
            print(f"{time.strftime('%H:%M:%S')} idle", end="", flush=True)
            _idle_line = True
        return True
    if score is None:
        _log(f"{label}: tapped at {x},{y}")
    else:
        _log(f"{label}: clicked at {x},{y} ({score:.2f})")
    return True


def _break_idle():
    global _idle_line
    if _idle_line:
        print(flush=True)
        _idle_line = False


def _log(text):
    _break_idle()
    print(f"{time.strftime('%H:%M:%S')} {text}", flush=True)
