"""Phone tapper driven by an app config.

  python3 -m aaa screenshot
  python3 -m aaa demo --mode buttons
  python3 -m aaa demo capture
  python3 -m aaa demo check
"""

import argparse
import json
import os
import random
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

from PIL import Image

from aaa.device import Device, DeviceError, phone_ready
from aaa.match import first_match, load_buttons, load_template, locate, on_screen
from aaa.ocr import center, find_drop, find_loot, names_match, read, read_digits
from aaa.rules import apply_recording, blank, load, same_screen, save

ROOT = Path(__file__).resolve().parent.parent
COMMANDS = ("screenshot", "words", "record", "run", "check", "apk", "capture")


def main(argv=None):
    parser = argparse.ArgumentParser(
        prog="aaa",
        description="Click the first button from an app's config that is visible on the phone.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="When apps/ contains one app, its name can be omitted:\n"
        "  python3 -m aaa screenshot\n"
        "Run can be omitted when you pass --mode:\n"
        "  python3 -m aaa demo --mode buttons",
    )
    parser.add_argument("app", help="app name under apps/, for example: demo")
    parser.add_argument(
        "-c",
        "--config",
        default="config.json",
        help="config file inside the app (default: config.json)",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    shot = sub.add_parser("screenshot", help="save a screenshot from the phone")
    shot.add_argument("-o", "--out", default="output/screen.png", help="where to save the screenshot")
    shot.add_argument("--bb", help="crop to left,top,width,height in screenshot pixels")

    words = sub.add_parser("words", help="print the text on screen and where it can be tapped")
    words.add_argument("--image", help="use a saved screenshot instead of the phone")
    words.add_argument("-o", "--out", help="also save the screenshot to this path")
    words.add_argument("--confidence", type=float, help="minimum OCR confidence, 0-100")

    record = sub.add_parser("record", help="record the next phone tap into the config")
    record.add_argument("name", help="rule name, for example: torch")
    record.add_argument("--mode", default="aa", help="mode that receives the rule (default: aa)")

    run = sub.add_parser("run", help="keep looking, and click a button as soon as it appears")
    run.add_argument("--once", action="store_true", help="act a single time and exit")
    run.add_argument("--mode", help="which mode to run. Default: the mode whose start image or first step is on screen")
    run.add_argument("--pace", choices=("fast", "slow", "super"), help="override the config pace for this run")

    check = sub.add_parser("check", help="show which button would be clicked on each reference image")
    check.add_argument("--mode", default="aa", help="mode whose buttons to test (default: aa)")
    check.add_argument("--images", help="folder of full screenshots (default: output/<mode>/references)")

    capture = sub.add_parser("capture", help="record the phone screen to an mp4")
    capture.add_argument("-o", "--out", default="output/capture.mp4", help="where to save the recording")
    capture.add_argument("--seconds", type=int, help="stop after this many seconds (1-180). Default: until Ctrl+C")
    capture.add_argument("--bb", help="crop to left,top,width,height in screenshot pixels")

    apk = sub.add_parser("apk", help="pull an apk from the phone into output/apk")
    apk.add_argument("query", nargs="?", help="package name or text to match. Omit to pull the foreground app")
    apk.add_argument("-l", "--list", action="store_true", help="list matching apps instead of pulling")
    apk.add_argument("-a", "--all", action="store_true", help="include system apps")

    args = parser.parse_args(_normalize_argv(argv))
    os.chdir(_app_dir(args.app))
    try:
        if args.command == "screenshot":
            _screenshot(args)
        elif args.command == "words":
            _words(args)
        elif args.command == "record":
            _record(args)
        elif args.command == "run":
            _run(args)
        elif args.command == "check":
            _check(args)
        elif args.command == "apk":
            _apk(args)
        elif args.command == "capture":
            _capture(args)
    except DeviceError as exc:
        sys.exit(str(exc))
    except json.JSONDecodeError as exc:
        sys.exit(f"Could not read {args.config}: {exc}")
    except KeyboardInterrupt:
        print("\nStopped.")


def _screenshot(args):
    image = Device().screenshot()
    if args.bb:
        image = _crop_image(image, _parse_bb(args.bb))
    path = _output_path(args.out)
    image.save(path)
    print(f"Saved {path} ({image.width}x{image.height})")


def _capture(args):
    if args.seconds is not None and not 1 <= args.seconds <= 180:
        sys.exit("--seconds must be from 1 to 180.")
    box = _parse_bb(args.bb) if args.bb else None
    if args.seconds:
        print(f"Recording {args.seconds}s.", flush=True)
    else:
        print("Recording. Ctrl+C to stop.", flush=True)
    device = Device()
    path = _output_path(args.out)
    device.record_screen(path, args.seconds)
    if box:
        try:
            screen = device.screen_size()
        except DeviceError:
            screen = None
        _crop_video(path, box, screen)
    size = _video_size(path)
    if size:
        print(f"Saved {path} ({size[0]}x{size[1]})")
    else:
        print(f"Saved {path}")


def _words(args):
    image = _image(args)
    if args.out:
        path = _output_path(args.out)
        image.save(path)
        print(f"Saved {path}")
    confidence = args.confidence
    if confidence is None:
        confidence = _confidence(args.config)
    regions = read(image, confidence)
    if not regions:
        print("No text found.")
        return
    for region in regions:
        x, y = center(region.box)
        left, top, right, bottom = region.box
        print(f"{region.text:<28} tap {x:4},{y:<5}  box {left},{top} {right - left}x{bottom - top}  {region.conf:.0f}")
    drop = find_drop(regions, image)
    if drop:
        print(f"loot: {drop.tier} {drop.found}  {drop.gap}px")


def _record(args):
    try:
        config = load(args.config)
    except FileNotFoundError:
        config = blank(args.config)
    modes = config.setdefault("modes", {})
    block = modes.setdefault(args.mode, {})
    block.setdefault("rules", [])
    wrapper = {"min_confidence": config.get("min_confidence", 60), "rules": block["rules"]}
    device = Device()
    print(f'Tap "{args.name}" on the phone. Ctrl+C to cancel.')
    x, y, image = device.wait_for_tap()
    screen = device.screen_size()
    hit = (x, y)
    if image.size != screen:
        hit = (round(x * image.width / screen[0]), round(y * image.height / screen[1]))
    regions = read(image, wrapper["min_confidence"])
    rule = apply_recording(wrapper, args.name, x, y, regions, hit=hit)
    save(args.config, config)
    print(f"Saved {args.name} from tap {x},{y}.")
    if rule.get("tap"):
        print(f"  when: {', '.join(rule.get('when') or ['(any screen)'])}")
        print(f"  tap:  {rule['tap'][0]},{rule['tap'][1]}")
    else:
        print(f"  click: {rule['when'][0]}")
    clashes = same_screen(block["rules"], rule)
    if clashes:
        print(f"  These rules look for the same screen and the earlier one wins: {', '.join(clashes)}")


def _vary(x, y, jitter):
    if not jitter:
        return x, y
    jx, jy = jitter if isinstance(jitter, (list, tuple)) else (jitter, jitter)
    if jx:
        x += random.randint(-int(jx), int(jx))
    if jy:
        y += random.randint(-int(jy), int(jy))
    return x, y


def _ensure_phone():
    if phone_ready():
        return
    print("Waiting for a phone...", flush=True)
    while not phone_ready():
        time.sleep(1)
    print("Phone connected.", flush=True)


def _phone_lost(exc):
    if isinstance(exc, DeviceError) and "not on PATH" in str(exc):
        raise exc
    print(f"phone unavailable: {exc}", flush=True)
    time.sleep(1)
    _ensure_phone()


def _run(args):
    try:
        raw = load(args.config)
    except FileNotFoundError:
        sys.exit(f"No config at {args.config}.")
    device = Device()
    if args.mode:
        activity = args.mode
        try:
            config = _flatten(raw, activity)
        except ValueError as exc:
            sys.exit(str(exc))
    else:
        _ensure_phone()
        try:
            activity = _detect_activity(device, raw)
            config = _flatten(raw, activity)
        except ValueError as exc:
            sys.exit(str(exc))
    if args.pace:
        config["pace"] = args.pace
    if not config.get("steps"):
        from aaa.walk import _live_size, _note_scale, scale_to_screen, screen_scale

        live = _live_size(None, device)
        try:
            sx, sy = screen_scale(config, live)
        except ValueError as exc:
            sys.exit(str(exc))
        _note_scale(config, live, sx, sy)
        config = scale_to_screen(config, live)
    buttons = load_buttons(config)
    reward = load_template(config["reward"]) if config.get("reward") else None
    battle_image = load_template(config["battle"]) if config.get("battle") else None
    torch_box = _box(config.get("torches"))
    log_path = _output_path(config["log"]) if config.get("log") else None
    if log_path and not log_path.exists():
        log_path.write_text("[]\n")
    idle = config.get("idle")
    state = config.get("state", "stopped")
    jitter = config.get("jitter", 0)
    interval = config.get("interval", 0.25)
    pace = _pace(config)
    # spent: Advance was clicked and that torch is not resolved yet.
    # missed: frames since the button was last clearly visible. since: when it became clear.
    spent = False
    torches = None
    armed = None
    same = 0
    missed = 0
    since = None
    shown = None
    held = None
    reported_empty = False
    if activity == "aa":
        print(f"mode: {activity}  pace: {pace}", flush=True)
    else:
        print(f"mode: {activity}", flush=True)
    try:
        from aaa.walk import check_condition

        check_condition((config.get("idle") or {}).get("condition"), f"{activity} idle")
    except ValueError as exc:
        sys.exit(str(exc))
    if activity != "aa" and not config.get("rules") and not config.get("steps"):
        print(f"{activity} has no buttons yet.")
        return
    if log_path:
        print(f"loot log: {log_path}", flush=True)
    _ensure_phone()
    if config.get("steps"):
        from aaa.walk import run_steps
        run_steps(device, args, activity)
        return
    while True:
        fresh = _reload(args.config)
        if fresh is not None:
            try:
                flat = _flatten(fresh, activity)
            except ValueError:
                flat = None
            if flat is not None:
                try:
                    check_condition((flat.get("idle") or {}).get("condition"), f"{activity} idle")
                except ValueError:
                    flat = None
            if flat is not None:
                if args.pace:
                    flat["pace"] = args.pace
                try:
                    live = _live_size(None, device)
                    sx, sy = screen_scale(flat, live)
                except ValueError:
                    flat = None
            if flat is not None:
                _note_scale(flat, live, sx, sy)
                config = scale_to_screen(flat, live)
                idle = config.get("idle")
                jitter = config.get("jitter", 0)
                interval = config.get("interval", 0.25)
                new_pace = _pace(config)
                if new_pace != pace:
                    pace = new_pace
                    spent = False
                    armed = None
                    same = 0
                    missed = 0
                    since = None
                    print(f"pace: {pace}", flush=True)
        if activity == "aa" and pace == "super":
            try:
                _super(device, config)
            except (OSError, DeviceError) as exc:
                _phone_lost(exc)
                continue
            if args.once:
                return
            continue
        try:
            screen = device.screenshot()
        except (OSError, DeviceError) as exc:
            _phone_lost(exc)
            continue
        minimum = config.get("match", 0.9)
        hit = first_match(screen, buttons, minimum)
        reward_up = reward is not None and on_screen(screen, reward, minimum)
        battle = None
        count = None
        slow = activity == "aa" and pace == "slow"
        if slow and battle_image is not None:
            battle = locate(screen, battle_image, minimum)
        if slow and hit and hit["name"] == "advance" and torch_box:
            count = read_digits(screen.crop(torch_box))
            if count is not None and count != torches:
                torches = count
                reported_empty = False
                print(f"torches: {count}", flush=True)
        if not reward_up:
            shown = None
            held = None
        try:
            if slow:
                acted = _slow(
                    screen,
                    config,
                    log_path,
                    device,
                    hit,
                    battle,
                    reward_up,
                    count,
                    idle,
                    state,
                    jitter,
                    args,
                    spent,
                    torches,
                    armed,
                    same,
                    missed,
                    since,
                    shown,
                    held,
                    reported_empty,
                )
                spent, torches, armed, same, missed, since, shown, held, state, reported_empty = acted
            else:
                state, shown, held = _fast(
                    screen, config, log_path, device, hit, reward_up, idle, state, jitter, args, shown, held
                )
        except (OSError, DeviceError) as exc:
            _phone_lost(exc)
            continue
        if args.once:
            return
        time.sleep(interval)


def _check(args):
    try:
        config = _flatten(load(args.config), args.mode)
    except ValueError as exc:
        sys.exit(str(exc))
    buttons = load_buttons(config)
    folder = Path(args.images) if args.images else Path("output") / args.mode / "references"
    images = sorted(folder.glob("*.png"))
    if not images:
        sys.exit(f"No screenshots in {folder}")
    failed = False
    minimum = config.get("match", 0.9)
    ruled = {Path(button["image"]).stem for button in buttons}
    for path in images:
        hit = first_match(Image.open(path), buttons, minimum)
        expected = path.stem
        if hit is None:
            # A reference with no rule is dismissed by the idle tap, like the reward screen.
            if expected in ruled:
                print(f"{path.name:28} no button")
                failed = True
            else:
                print(f"{path.name:28} no button, idle")
            continue
        got = Path(hit["image"]).stem
        mark = "ok" if got == expected else "WRONG"
        if mark != "ok":
            failed = True
        print(f"{path.name:28} {hit['name']:16} {hit['score']:.2f} at {hit['x']},{hit['y']}  {mark}")
    if failed:
        sys.exit(1)


def _apk(args):
    device = Device()
    if args.list:
        names = _filter_packages(device.packages(third_party=not args.all), args.query)
        if not names:
            print("No apps match." if args.query else "No apps installed.")
            return
        for name in names:
            print(name)
        return
    if args.query:
        package = _resolve_package(device, args.query, args.all)
    else:
        package = device.foreground_package()
    version = device.version_name(package)
    label = package if not version else f"{package}  {version}"
    print(f"Pulling {label}", flush=True)
    saved = device.pull_apk(package, _output_path(f"apk/{package}"))
    for path in saved:
        print(f"  {path}  {_bytes(path.stat().st_size)}")


def _filter_packages(names, query):
    if not query:
        return names
    needle = query.lower()
    return [name for name in names if needle in name.lower()]


def _resolve_package(device, query, include_system):
    names = device.packages(third_party=not include_system)
    if query in names:
        return query
    matches = _filter_packages(names, query)
    if len(matches) == 1:
        return matches[0]
    if len(matches) > 1:
        return _pick_package(matches)
    try:
        device.apk_paths(query)
    except DeviceError as exc:
        if str(exc).startswith("No apk"):
            sys.exit(f"No installed app matches {query!r}.")
        raise
    return query


def _pick_package(matches):
    print(f"{len(matches)} apps match:")
    for index, name in enumerate(matches, start=1):
        print(f"{index:4}  {name}")
    if not sys.stdin.isatty():
        sys.exit("Pass a package name to pull one of these.")
    while True:
        choice = input("Pick a number: ").strip()
        if choice in matches:
            return choice
        if choice.isdigit() and 1 <= int(choice) <= len(matches):
            return matches[int(choice) - 1]
        print(f"Enter a number from 1 to {len(matches)}.")


def _bytes(size: int) -> str:
    if size >= 1_000_000:
        return f"{size / 1_000_000:.1f} MB"
    if size >= 1_000:
        return f"{size / 1_000:.0f} KB"
    return f"{size} B"


def _app_dir(name: str) -> Path:
    if name in ("", ".", "..") or "/" in name or "\\" in name:
        sys.exit(f"Invalid app name {name!r}.")
    path = ROOT / "apps" / name
    if not path.is_dir():
        sys.exit(f"No app named {name}. Looked for {path}.")
    return path


def _image(args):
    if getattr(args, "image", None):
        from PIL import Image
        return Image.open(args.image)
    return Device().screenshot()


def _output_path(name: str) -> Path:
    path = Path(name)
    if path.is_absolute():
        path = Path("output") / path.name
    elif not path.parts or path.parts[0] != "output":
        path = Path("output") / path
    path.parent.mkdir(parents=True, exist_ok=True)
    return path


def _pace(config):
    pace = config.get("pace", "fast")
    if pace not in ("fast", "slow", "super"):
        return "fast"
    return pace


def _normalize_argv(argv):
    if argv is None:
        argv = sys.argv[1:]
    argv = list(argv)
    if argv and argv[0] in COMMANDS:
        argv = [_only_app(), *argv]
    if not argv:
        return argv
    if argv[0].startswith("-"):
        split = _split_run_flags(argv)
        if split is None:
            return argv
        parent, run_flags = split
        return [_only_app(), *parent, "run", *run_flags]
    if len(argv) > 1 and argv[1] not in COMMANDS:
        split = _split_run_flags(argv[1:])
        if split is None:
            return argv
        parent, run_flags = split
        return [argv[0], *parent, "run", *run_flags]
    return argv


def _split_run_flags(tokens):
    """Parent flags and run flags, when the command was left off. None otherwise."""
    parent = []
    run_flags = []
    saw_run = False
    index = 0
    while index < len(tokens):
        token = tokens[index]
        if token in COMMANDS:
            return None
        if token in ("-h", "--help"):
            parent.append(token)
            index += 1
            continue
        if token in ("-c", "--config"):
            if index + 1 >= len(tokens):
                return None
            parent.extend((token, tokens[index + 1]))
            index += 2
            continue
        if token.startswith("--config="):
            parent.append(token)
            index += 1
            continue
        if token in ("--mode", "--pace"):
            if index + 1 >= len(tokens):
                return None
            run_flags.extend((token, tokens[index + 1]))
            saw_run = True
            index += 2
            continue
        if token.startswith("--mode=") or token.startswith("--pace="):
            run_flags.append(token)
            saw_run = True
            index += 1
            continue
        if token == "--once":
            run_flags.append(token)
            saw_run = True
            index += 1
            continue
        return None
    if not saw_run:
        return None
    return parent, run_flags


def _only_app():
    apps = sorted(
        path.name
        for path in (ROOT / "apps").iterdir()
        if path.is_dir() and not path.name.startswith(".")
    )
    if len(apps) == 1:
        return apps[0]
    if not apps:
        sys.exit("No apps in apps/.")
    sys.exit("Pass the app name. apps/: " + ", ".join(apps))


def _flatten(config, activity):
    """Global settings plus one mode. interval, match, jitter, and pace stay global."""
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
    flat.setdefault("rules", [])
    return flat


def _start_image(block):
    """A mode's start image, or the first stepIdentifier when start is omitted."""
    if not isinstance(block, dict):
        return None
    if block.get("start"):
        return block["start"]
    for step in block.get("steps") or []:
        if isinstance(step, dict) and step.get("stepIdentifier"):
            return step["stepIdentifier"]
    return None


def _detect_activity(device, config):
    """The mode whose start image is on screen."""
    modes = config.get("modes")
    if not isinstance(modes, dict) or not modes:
        raise ValueError("No modes in the config.")
    screen = device.screenshot()
    minimum = float(config.get("match", 0.9))
    found = []
    checked = []
    for name, block in modes.items():
        if not isinstance(block, dict):
            continue
        start = _start_image(block)
        if not start:
            checked.append(f"{name}: no start image")
            continue
        path = Path(start)
        if not path.exists():
            checked.append(f"{name}: missing {start}")
            continue
        checked.append(name)
        if on_screen(screen, load_template(path), minimum):
            found.append(name)
    if len(found) == 1:
        return found[0]
    if len(found) > 1:
        raise ValueError(f"More than one mode can start ({', '.join(found)}). Pass --mode.")
    detail = "; ".join(checked) if checked else "no modes"
    raise ValueError(f"No start image is on screen ({detail}). Pass --mode.")


def _parse_bb(text):
    parts = text.replace(" ", "").split(",")
    if len(parts) != 4:
        sys.exit("--bb needs left,top,width,height. For example: --bb 200,900,700,120")
    try:
        left, top, width, height = (int(part) for part in parts)
    except ValueError:
        sys.exit("--bb needs left,top,width,height. For example: --bb 200,900,700,120")
    if left < 0 or top < 0 or width <= 0 or height <= 0:
        sys.exit("--bb width and height must be positive.")
    return left, top, width, height


def _crop_image(image, box):
    left, top, width, height = box
    if left + width > image.width or top + height > image.height:
        sys.exit(
            f"--bb {left},{top} {width}x{height} is outside the screen ({image.width}x{image.height})."
        )
    return image.crop((left, top, left + width, top + height))


def _crop_video(path, box, screen):
    size = _video_size(path)
    if size is None:
        sys.exit(f"Could not read {path} to crop it.")
    video_w, video_h = size
    screen_w, screen_h = screen or size
    left, top, width, height = box
    left = round(left * video_w / screen_w)
    top = round(top * video_h / screen_h)
    width = round(width * video_w / screen_w)
    height = round(height * video_h / screen_h)
    left, top, width, height = _even_box(left, top, width, height, video_w, video_h)
    if width < 2 or height < 2:
        sys.exit("Bounding box is too small after scaling to the video.")
    if shutil.which("ffmpeg") is None:
        print("Saved the full video. ffmpeg is not on PATH, so --bb was not applied.")
        return
    cropped = path.with_suffix(".crop.mp4")
    try:
        subprocess.run(
            [
                "ffmpeg",
                "-y",
                "-loglevel",
                "error",
                "-i",
                str(path),
                "-vf",
                f"crop={width}:{height}:{left}:{top}",
                "-an",
                str(cropped),
            ],
            check=True,
        )
    except subprocess.CalledProcessError:
        cropped.unlink(missing_ok=True)
        sys.exit(f"Could not crop {path}. The full recording is still there.")
    cropped.replace(path)
    print(f"Cropped to {left},{top} {width}x{height}")


def _even_box(left, top, width, height, bound_w, bound_h):
    left = max(0, left - (left % 2))
    top = max(0, top - (top % 2))
    width -= width % 2
    height -= height % 2
    if left + width > bound_w:
        width = bound_w - left
        width -= width % 2
    if top + height > bound_h:
        height = bound_h - top
        height -= height % 2
    return left, top, width, height


def _video_size(path):
    import cv2

    cap = cv2.VideoCapture(str(path))
    try:
        width = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
        height = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    finally:
        cap.release()
    if width <= 0 or height <= 0:
        return None
    return width, height


def _super(device, config):
    """Tap the mid-right of Advance in a short burst, then rest.

    The cloud stays right of the button's middle. Vertical scatter is small.
    Burst length and the gaps inside it change every time, and some rests
    are long enough to read as a breath.
    """
    spot = config.get("spot") or {}
    x0 = int(spot.get("x", 540))
    y0 = int(spot.get("y", 1830))
    count = random.choice((1, 2, 3, 3, 4, 4, 5, 5, 6))
    points = []
    gaps = []
    for index in range(count):
        points.append((x0 + random.randint(-12, 30), y0 + random.randint(-22, 22)))
        if index < count - 1:
            gaps.append(random.uniform(0.09, 0.24))
    device.taps(points, gaps)
    places = "  ".join(f"{x},{y}" for x, y in points)
    print(f"super: {places}", flush=True)
    if random.random() < 0.18:
        time.sleep(random.uniform(2.0, 4.0))
    else:
        time.sleep(random.uniform(0.4, 1.2))


def _reload(path):
    try:
        return load(path)
    except (FileNotFoundError, json.JSONDecodeError, ValueError):
        return None


def _box(value):
    if isinstance(value, (list, tuple)) and len(value) == 4 and all(isinstance(item, int) for item in value):
        return tuple(value)
    return None


def _tap_button(device, hit, jitter, state):
    x, y = _vary(hit["x"], hit["y"], jitter)
    device.tap(x, y)
    if hit.get("state"):
        state = hit["state"]
        print(f"{hit['name']}: clicked at {x},{y} ({hit['score']:.2f}) -> {state}", flush=True)
    else:
        print(f"{hit['name']}: clicked at {x},{y} ({hit['score']:.2f})", flush=True)
    return state


def _tap_at(device, x, y, jitter, label):
    x, y = _vary(x, y, jitter)
    device.tap(x, y)
    print(f"{label}: clicked at {x},{y}", flush=True)


def _idle(device, idle, jitter):
    if not idle:
        return False
    _tap_at(device, idle["x"], idle["y"], jitter, "idle")
    return True


def _idle_allowed(idle, state, screen, config):
    if not idle or "x" not in idle or "y" not in idle:
        return False
    from aaa.walk import allows_idle, condition_images

    images = config.get("_condition_images")
    if images is None:
        images = condition_images(idle)
        config["_condition_images"] = images
    return allows_idle(idle, state, screen, images, float(config.get("match", 0.9)))


def _fast(screen, config, log_path, device, hit, reward_up, idle, state, jitter, args, shown, held):
    if reward_up and shown is None:
        drop, watch = _read_reward(screen, config)
        if drop:
            shown = (drop["tier"], drop["name"])
            held = watch
            _log_drop(log_path, drop)
            if held and held.get("state"):
                state = held["state"]
                print(f"loot: {drop['tier']} {drop['name']} -> {state}", flush=True)
            else:
                print(f"loot: {drop['tier']} {drop['name']}", flush=True)
    if held:
        if held.get("state"):
            state = held["state"]
        return state, shown, held
    if hit:
        return _tap_button(device, hit, jitter, state), shown, held
    if _idle_allowed(idle, state, screen, config):
        _idle(device, idle, jitter)
        return state, shown, held
    if args.once:
        print("No button found.")
    return state, shown, held


def _slow(
    screen,
    config,
    log_path,
    device,
    hit,
    battle,
    reward_up,
    count,
    idle,
    state,
    jitter,
    args,
    spent,
    torches,
    armed,
    same,
    missed,
    since,
    shown,
    held,
    reported_empty,
):
    def pack():
        return spent, torches, armed, same, missed, since, shown, held, state, reported_empty

    # Accept and the hub are rules, so they win over a locked Advance.
    if hit and hit["name"] != "advance":
        state = _tap_button(device, hit, jitter, state)
        return False, torches, None, 0, 0, None, shown, held, state, reported_empty

    if reward_up:
        if shown is None:
            drop, watch = _read_reward(screen, config)
            if drop is None:
                return pack()
            shown = (drop["tier"], drop["name"])
            held = watch
            _log_drop(log_path, drop)
            if held and held.get("state"):
                state = held["state"]
                print(f"loot: {drop['tier']} {drop['name']} -> {state}", flush=True)
                return pack()
            print(f"loot: {drop['tier']} {drop['name']}", flush=True)
        elif held:
            return pack()
        # A watched drop is the only thing that stops the run. Anything else is dismissed.
        if state != config.get("state", "running"):
            state = config.get("state", "running")
        if _idle_allowed(idle, state, screen, config):
            _idle(device, idle, jitter)
        return False, torches, None, 0, 0, None, shown, held, state, reported_empty

    # A watched drop sets this. Leave the screen alone until the run is started again.
    if state == "stopped":
        return pack()

    if battle:
        _tap_at(device, battle["x"], battle["y"], jitter, "battle")
        return pack()

    if spent:
        if torches == 0 and not reported_empty:
            print("torches: 0 -> stopped", flush=True)
            return True, torches, armed, same, missed, since, shown, held, "stopped", True
        if count is not None and armed is not None and count == armed:
            same += 1
            if same >= 3:
                print(f"advance: count still {count}", flush=True)
                return False, torches, None, 0, 0, None, shown, held, state, reported_empty
            return True, torches, armed, same, 0, None, shown, held, state, reported_empty
        clear = hit and hit["name"] == "advance"
        if not clear:
            # Overlay dims Advance. Remember that, and wait for it to come back.
            return True, torches, armed, 0, missed + 1, None, shown, held, state, reported_empty
        if count is None:
            return pack()
        delay = config.get("delay", 3)
        now = time.monotonic()
        # A chest of torches or coins never shows an item. Once Advance is clearly
        # visible again, spend the next torch. A button that never dimmed waits
        # out the delay so a late reward still has time to appear.
        if missed >= 2 or (since is not None and now - since >= delay):
            state = _tap_button(device, hit, jitter, state)
            print(f"advance: waiting on {count}", flush=True)
            return True, count, count, 0, 0, None, shown, held, state, reported_empty
        if since is None:
            since = now
        return True, torches, armed, 0, 0, since, shown, held, state, reported_empty

    if hit and hit["name"] == "advance":
        if torches == 0:
            if not reported_empty:
                print("torches: 0 -> stopped", flush=True)
            return False, torches, None, 0, 0, None, shown, held, "stopped", True
        if torches is None:
            return pack()
        state = _tap_button(device, hit, jitter, state)
        print(f"advance: waiting on {torches}", flush=True)
        return True, torches, torches, 0, 0, None, shown, held, state, reported_empty

    if _idle_allowed(idle, state, screen, config):
        _idle(device, idle, jitter)
        return pack()
    if args.once:
        print("No button found.")
    return pack()


def _read_reward(image, config):
    """Tier and item name from the middle of the reward popup."""
    width, height = image.size
    # Common names sit mid-screen. Epic and legendary banners sit higher.
    top = int(height * 0.20)
    bottom = int(height * 0.78)
    crop = image.crop((0, top, width, bottom))
    regions = read(crop, min(config.get("min_confidence", 60), 45))
    drop = find_drop(regions, crop)
    held = _hold(regions, drop, config.get("loot") or [])
    if drop is None and held is not None:
        drop = {"tier": held["tier"], "name": held["found"]}
    elif drop is not None:
        drop = {"tier": drop.tier, "name": drop.found}
    return drop, held


def _hold(regions, drop, watches):
    for watch in watches:
        tier = str(watch.get("tier") or "")
        name = str(watch.get("name") or "")
        if drop is not None:
            if _norm_tier(tier) == _norm_tier(drop.tier) and names_match(drop.found, name):
                return watch
            continue
        found = find_loot(regions, tier, name)
        if found is not None:
            watch = dict(watch)
            watch["tier"] = found.tier
            watch["found"] = found.found
            return watch
    return None


def _norm_tier(text):
    return "".join(ch for ch in str(text).upper() if ch.isalpha())


def _log_drop(path, drop):
    if path is None:
        return
    entries = []
    if path.exists():
        try:
            data = json.loads(path.read_text())
        except json.JSONDecodeError:
            data = None
        if isinstance(data, list):
            entries = data
    entries.append(
        {
            "tier": drop["tier"],
            "name": drop["name"],
            "time": datetime.now().isoformat(timespec="seconds"),
        }
    )
    path.write_text(json.dumps(entries, indent=2) + "\n")


def _confidence(path):
    try:
        return load(path)["min_confidence"]
    except FileNotFoundError:
        return 60


if __name__ == "__main__":
    main()
