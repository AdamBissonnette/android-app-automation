"""Load a config and decide which rule matches the current screen."""

import json
from pathlib import Path

from aaa.ocr import Region, center, find_any, phrase_under, screen_label

INCOMPLETE = "incomplete"


def load(path) -> dict:
    path = Path(path)
    if not path.exists():
        raise FileNotFoundError(path)
    data = json.loads(path.read_text())
    if not isinstance(data, dict):
        raise ValueError(f"{path} must be a JSON object.")
    data.setdefault("interval", 0.6)
    data.setdefault("min_confidence", 60)
    data.setdefault("rules", [])
    if not isinstance(data["rules"], list):
        raise ValueError(f"{path} rules must be a list.")
    return data


def save(path, data):
    Path(path).write_text(json.dumps(data, indent=2) + "\n")


def blank(path) -> dict:
    data = {
        "interval": 0.6,
        "match": 0.9,
        "jitter": 20,
        "pace": "fast",
        "min_confidence": 60,
        "_comment": "interval, match, jitter, and pace are global. Each mode has its own rules. A mode's start image is how run picks a mode when --mode is omitted.",
        "modes": {},
    }
    save(path, data)
    return data


def decide(config: dict, regions: list[Region]):
    """Return an action {name, x, y, how}, or (None, incomplete names)."""
    incomplete = []
    for rule in config["rules"]:
        action = resolve(rule, regions)
        if action is None:
            continue
        if action == INCOMPLETE:
            incomplete.append(rule.get("name") or "rule")
            continue
        return action, incomplete
    return None, incomplete


def resolve(rule: dict, regions: list[Region]):
    name = rule.get("name") or "rule"
    when = _phrases(rule.get("when"))
    hit = find_any(regions, when) if when else None
    if when and hit is None:
        return None

    tap = rule.get("tap")
    if _valid_tap(tap):
        return {"name": name, "x": int(tap[0]), "y": int(tap[1]), "how": "tap"}

    click = _phrases(rule.get("click"))
    target = find_any(regions, click) if click else hit
    if target is None:
        return INCOMPLETE
    # A rule that is waiting for a recorded point should not click its screen title.
    if "tap" in rule and not click:
        return INCOMPLETE
    x, y = center(target.box)
    return {"name": name, "x": x, "y": y, "how": f"click {target.text}"}


def apply_recording(config: dict, name: str, x: int, y: int, regions: list[Region], hit=None) -> dict:
    hx, hy = hit or (x, y)
    phrase = phrase_under(regions, hx, hy)
    rules = config["rules"]
    rule = next((item for item in rules if item.get("name") == name), None)
    created = rule is None
    if rule is None:
        rule = {"name": name}

    if phrase:
        rule["when"] = [phrase]
        rule.pop("tap", None)
        rule.pop("click", None)
    else:
        rule["tap"] = [int(x), int(y)]
        label = screen_label(regions, hx, hy)
        if label:
            rule["when"] = [label]

    if created:
        if "tap" in rule:
            rules.append(rule)
        else:
            index = next((i for i, item in enumerate(rules) if "tap" in item), len(rules))
            rules.insert(index, rule)
    return rule


def same_screen(rules: list, rule: dict) -> list[str]:
    when = rule.get("when")
    tap = rule.get("tap")
    if not when or not tap:
        return []
    names = []
    for other in rules:
        if other is rule or not other.get("tap"):
            continue
        if other.get("when") == when:
            names.append(other.get("name") or "rule")
    return names


def _phrases(value) -> list[str]:
    if value is None:
        return []
    if isinstance(value, str):
        return [value]
    return [str(item) for item in value]


def _valid_tap(tap) -> bool:
    return (
        isinstance(tap, (list, tuple))
        and len(tap) == 2
        and all(isinstance(item, (int, float)) for item in tap)
    )
