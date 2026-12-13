"""Find a button snippet on a screenshot. The first rule that matches is the one to press."""

from pathlib import Path

import cv2
import numpy as np
from PIL import Image


def load_buttons(config: dict) -> list[dict]:
    loaded = []
    for rule in config["rules"]:
        path = Path(rule["image"])
        if not path.exists():
            raise SystemExit(f"Missing button image {path}")
        template = _bgr(Image.open(path))
        loaded.append({**rule, "template": template})
    return loaded


def first_match(screen: Image.Image, buttons: list[dict], minimum: float):
    """Return the first button whose picture is on screen, or None."""
    screen_bgr = _bgr(screen)
    for button in buttons:
        found = _locate(screen_bgr, button["template"], minimum)
        if found is None:
            continue
        score, x, y = found
        return {
            "name": button["name"],
            "score": score,
            "x": x,
            "y": y,
            "image": button["image"],
            "state": button.get("state"),
        }
    return None


def locate(screen: Image.Image, template, minimum: float):
    """Center of a snippet, or None. Used for screens that are not button rules."""
    return locate_bgr(_bgr(screen), template, minimum)


def locate_bgr(screen_bgr, template, minimum: float):
    """Center of a snippet in a BGR frame, or None."""
    if screen_bgr is None:
        return None
    found = _locate(screen_bgr, template, minimum)
    if found is None:
        return None
    score, x, y = found
    return {"score": score, "x": x, "y": y}


def on_screen(screen: Image.Image, template, minimum: float) -> bool:
    """True when a snippet is visible. Used for screens that are not buttons."""
    return _locate(_bgr(screen), template, minimum) is not None


def load_template(path):
    path = Path(path)
    if not path.exists():
        raise SystemExit(f"Missing image {path}")
    return _bgr(Image.open(path))


def _locate(screen_bgr, template, minimum: float):
    height, width = template.shape[:2]
    if screen_bgr.shape[0] < height or screen_bgr.shape[1] < width:
        return None
    result = cv2.matchTemplate(screen_bgr, template, cv2.TM_CCOEFF_NORMED)
    _, score, _, corner = cv2.minMaxLoc(result)
    if score < minimum:
        return None
    return float(score), corner[0] + width // 2, corner[1] + height // 2


def _bgr(image: Image.Image):
    rgb = np.array(image.convert("RGB"))
    return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
