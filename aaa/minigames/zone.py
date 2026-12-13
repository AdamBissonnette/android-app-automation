"""A target color crossing a zone color inside a box.

Colors are HSV triples, or images whose median color is sampled. The active
check matches cap images inside the box, left one first, or counts a color.

The target's speed is fitted over its last few positions. timing is how many
seconds a tap takes to land. The tap fires when the target would be at the aim
point by then, and only if it would still be inside the zone when it lands. When
the aim point is a frame or two ahead, the reading carries delay, the seconds to
wait before the tap, so it lands on the aim point and not on the next frame.
Optional keys: aim (center or edge), margin and cooldown in seconds, and
window, the number of positions the speed is fitted over. margin is the
spare time inside the zone, and shrinks for a zone too small to allow it.

miss watches a second box for a color that shows when a tap missed: bbox,
color as #RRGGBB, tolerance (RGB distance, 45) and minPixels (16). With a miss
box, each tap is followed until the zone jumps (a hit) or the color shows (a
miss). autoTune {step, min, max} then moves timing one step per miss: later
when the target had already passed the zone, earlier when it had not got there.
"""

import re
import time

import cv2
import numpy as np

from aaa.match import load_template

_MIN_SPEED = 20.0  # px/s. Slower than this is jitter, not a moving target
_BOUNCE = 2  # px back against the current direction that counts as a reversal
_JUMP = 25  # px the zone center moves after a tap when the tap hit
_GAP = 0.25  # seconds without the target before the positions start over
_REACH = 0.5  # share of the target's half width that still counts as inside the zone
_SETTLE = 0.06  # seconds past the landing of a tap that a turn-around may still be the game's kick
_PENDING = 0.6  # seconds after a tap that a hit or a miss can still be told apart
_CLEAR = 2  # frames without the miss color before the next one counts
_REFRACTORY = 0.25  # seconds after a miss before the next one counts


class Zone:
    def __init__(self, step, scale_x=1.0):
        bbox = step.get("bbox")
        if not isinstance(bbox, (list, tuple)) or len(bbox) != 4:
            raise ValueError(f"{step.get('name', 'zone')} needs bbox: [x1, y1, x2, y2].")
        self.bbox = tuple(int(v) for v in bbox)
        self.score_min = float(step.get("score", 0.45))
        self.active_templates = _active_templates(step.get("active"))
        self.active_hsv = None if self.active_templates else _color(step.get("active"))
        self.zone_hsv = _color(step.get("zone"))
        self.target_hsv = _color(step.get("targetColor"))
        first = self.active_templates[0] if self.active_templates else None
        self.rows = _rows(first, self.zone_hsv)
        self.timing = float(step.get("timing") or 0)
        self.aim = str(step.get("aim", "center"))
        if self.aim not in ("center", "edge"):
            raise ValueError(f"{step.get('name', 'zone')} aim must be center or edge.")
        self.margin = float(step.get("margin", 0.015))
        self.cooldown = float(step.get("cooldown", 0.18))
        self.window = max(2, int(step.get("window", 6)))
        self.span = None
        self.seen = False
        self.gone = None
        self.outside = 0
        self.armed = False
        self.latched = False
        self.miss = _miss(step.get("miss"), step.get("name", "zone"))
        self.tune = _tune(step.get("autoTune"), self.miss, step.get("name", "zone"))
        self._samples = []
        self._carry = None
        self._turned = False
        self._fire_dir = None
        self._last_tap = None
        self._pending = None
        self._miss_clear = _CLEAR
        self._miss_at = None
        self._event = {}
        # Horizontal pixel thresholds follow the screen width.
        sx = float(scale_x or 1.0)
        self.min_speed = _MIN_SPEED * sx
        self.bounce = _BOUNCE * sx
        self.jump = _JUMP * sx
        self.min_width = 8 * sx
        self.gap = 6 * sx

    def update(self, frame_bgr, now=None):
        """One frame. active stays true through a short dip. entered is once per pass.

        miss is true on the first frame of a miss. outcome is hit or miss for the
        last tap, once known, and miss_reason says early or late. timing is current.
        """
        now = time.monotonic() if now is None else float(now)
        self._event = {"miss": False, "outcome": None, "miss_reason": None, "timing_was": self.timing}
        if self.seen:
            self._watch_miss(frame_bgr, now)
        if self._pending is not None and now - self._pending["t"] > _PENDING:
            self._pending = None
        reading = self._frame(frame_bgr, now)
        reading.update(self._event, timing=self.timing)
        return reading

    def _frame(self, frame_bgr, now):
        band = _band(frame_bgr, self.bbox)
        score = self._score(band)
        if score < self.score_min:
            if not self.seen:
                return _reading(False, False, score, self.span)
            if self.gone is None:
                self.gone = now
            elif now - self.gone > 0.4:
                self.seen = False
                self._reset()
                return _reading(False, False, score, None)
            return _reading(True, False, score, self.span)
        self.seen = True
        self.gone = None
        before = self.span
        inside, target = self._presence(band)
        if self._last_tap is not None and _jumped(before, self.span, self.jump):
            self.latched = False
            self.armed = True
            self.outside = 0
            self._last_tap = None
        if self._pending is not None and _jumped(before, self.span, self.jump):
            self._event["outcome"] = "hit"
            self._pending = None
        vx = self._follow(now, target)
        if inside:
            self.outside = 0
        else:
            if target is not None and self.span is not None:
                self.armed = True
            if self.latched:
                self.outside += 1
                if self.outside >= 4:
                    self.latched = False
        entered = False
        delay = 0.0
        t_center = t_exit = None
        if target is not None and self.span is not None and vx is not None and abs(vx) >= self.min_speed:
            t_center, t_exit, t_aim = self._times(target, vx)
            if self.armed and not self.latched and (self._last_tap is None or now - self._last_tap >= self.cooldown):
                # The tap goes out wait seconds from now and lands timing seconds after that.
                # It has to land before the target leaves. Past the aim point it goes now.
                wait = t_aim - self.timing
                if wait <= self._lookahead() and t_exit >= max(self.timing, 0.0) + max(wait, 0.0) + self._margin(vx, target):
                    entered = True
                    delay = max(wait, 0.0)
                    self.latched = True
                    self.armed = False
                    self.outside = 0
                    self._last_tap = now + delay
                    self._fire_dir = 1 if vx > 0 else -1
                    if self.miss is not None:
                        self._pending = {
                            "t": now + delay,
                            "target": (target[0] + target[1]) / 2,
                            "vx": vx,
                            "span": self.span,
                        }
        return _reading(True, entered, score, self.span, vx, target, t_center, t_exit, delay)

    def _watch_miss(self, frame_bgr, now):
        """The miss color appearing after a clear gap. A flash is one miss however long it stays."""
        if self.miss is None:
            return
        if not _miss_shows(frame_bgr, self.miss):
            self._miss_clear += 1
            return
        fresh = self._miss_clear >= _CLEAR and (self._miss_at is None or now - self._miss_at >= _REFRACTORY)
        self._miss_clear = 0
        if not fresh:
            return
        self._miss_at = now
        self._event["miss"] = True
        if self._pending is not None:
            self._settle_miss(now)

    def _settle_miss(self, now):
        """Early or late, from where the target was on the last frame before the miss showed."""
        pending, self._pending = self._pending, None
        self._event["outcome"] = "miss"
        reason = "ambiguous"
        samples = self._samples
        # A bounce since the tap flips the direction, and then early or late cannot be told.
        speed = self._speed()
        if speed is not None and samples and now - samples[-1][0] <= 0.1 and abs(pending["vx"]) >= self.min_speed:
            if speed * pending["vx"] > 0:
                reason = _verdict(samples[-1][1], pending["span"], pending["vx"])
        self._event["miss_reason"] = reason
        if self.tune is not None and reason != "ambiguous":
            move = self.tune["step"] if reason == "late" else -self.tune["step"]
            self.timing = round(min(max(self.timing + move, self.tune["min"]), self.tune["max"]), 4)

    def _follow(self, now, target):
        """Add the target's center to the window. Speed in px/s, signed, or None.

        The target moves at one speed, so after a bounce the old speed is kept, turned
        around, for the first two positions. A window that spans the bounce would
        read far too slow. A bounce clear of the last tap starts a new pass. One close to it must hold for
        a second step, since the game kicks the target back for a frame when a tap lands.
        """
        if target is None:
            return None
        samples = self._samples
        center = (target[0] + target[1]) / 2
        if samples and now - samples[-1][0] > _GAP:
            samples.clear()
            self._carry = None
            self._turned = False
        if samples and now <= samples[-1][0]:
            return self._speed()
        current = self._speed()
        if current is not None and samples:
            step = center - samples[-1][1]
            if abs(step) > self.bounce:
                if self._turned and step * current > 0:
                    self._new_pass(current)
                self._turned = False
                if step * current < 0:
                    # The last position can be the bounce itself, so the speed leaves it out.
                    clean = _velocity(samples[:-1]) if len(samples) > 2 else current
                    self._carry = -clean
                    self._turned = True
                    samples.clear()
                    # Well after the last tap it is a bounce. Around the time it lands it may be the kick.
                    if self._last_tap is None or now - self._last_tap > max(self.timing, 0.0) + _SETTLE:
                        self._new_pass(-current)
                        self._turned = False
        samples.append((now, center))
        del samples[: -self.window]
        if len(samples) > 2:
            self._carry = None
            self._turned = False
        return self._speed()

    def _new_pass(self, speed):
        """The target is going back the way the last tap did not take it, so that tap no longer holds."""
        if self._fire_dir is None or speed * self._fire_dir < 0:
            self.latched = False
            self.armed = self.span is not None
            self.outside = 0
            self._last_tap = None

    def _speed(self):
        if self._carry is not None:
            return self._carry
        return _velocity(self._samples) if len(self._samples) > 1 else None

    def _times(self, target, vx):
        """Seconds until the target's center reaches the aim point, the zone center, and the far edge.

        The far edge counts as passed once the target has left it by part of its own width.
        """
        center = (target[0] + target[1]) / 2
        sign = 1 if vx > 0 else -1
        near, far = (self.span[0], self.span[1]) if vx > 0 else (self.span[1], self.span[0])
        reach = _REACH * (target[1] - target[0]) / 2
        t_center = ((self.span[0] + self.span[1]) / 2 - center) / vx
        t_exit = (far + sign * reach - center) / vx
        t_aim = t_center if self.aim == "center" else (near - center) / vx
        return t_center, t_exit, t_aim

    def _margin(self, vx, target):
        """margin, but never more than a quarter of the time a tiny zone spends half-crossed."""
        half = (self.span[1] - self.span[0]) / 2 + _REACH * (target[1] - target[0]) / 2
        return min(self.margin, 0.25 * half / abs(vx))

    def _lookahead(self):
        """How far ahead of the aim point a tap may be scheduled: about two frames, so none is skipped."""
        times = [t for t, _ in self._samples[-4:]]
        frame = max((b - a for a, b in zip(times, times[1:])), default=0.0)
        return min(max(2 * frame, 0.035), 0.05)

    def _score(self, band):
        """Left cap first. The right cap is checked only when the left one misses."""
        if band is None:
            return 0.0
        if not self.active_templates:
            hsv = cv2.cvtColor(band, cv2.COLOR_BGR2HSV)
            return 1.0 if int(_near(hsv, self.active_hsv).sum()) >= 12 else 0.0
        best = 0.0
        for template in self.active_templates:
            score = _template_score(band, template)
            if score >= self.score_min:
                return score
            best = max(best, score)
        return best

    def _presence(self, band):
        """Whether the target overlaps the zone, and the target's column span."""
        if band is None:
            return False, None
        top, bottom = self.rows if self.rows else (0, band.shape[0])
        if band.shape[0] < bottom:
            return False, None
        hsv = cv2.cvtColor(band[top:bottom], cv2.COLOR_BGR2HSV)
        zone_cols = np.where(_near(hsv, self.zone_hsv).sum(axis=0) >= 2)[0]
        zone_now = _span(_runs(zone_cols, gap=self.gap), self.gap)
        if zone_now is not None:
            _remember(self, zone_now)
        target_cols = np.where(_near(hsv, self.target_hsv).sum(axis=0) >= 3)[0]
        target = _longest(target_cols, self.gap) if len(target_cols) >= 5 else None
        if target is not None and target[1] - target[0] < self.min_width:
            target = None
        inside = self.span is not None and target is not None and _overlaps(target, self.span)
        return inside, target

    def drop(self):
        """The picture is gone, so the box is not a minigame anymore."""
        self.seen = False
        self._reset()

    def _reset(self):
        self.span = None
        self.gone = None
        self.outside = 0
        self.armed = False
        self.latched = False
        self._samples = []
        self._carry = None
        self._turned = False
        self._fire_dir = None
        self._last_tap = None
        self._pending = None
        self._miss_clear = _CLEAR


def _active_templates(active):
    if isinstance(active, str):
        return [load_template(active)]
    if isinstance(active, (list, tuple)) and active and all(isinstance(item, str) for item in active):
        return [load_template(item) for item in active]
    return []


def _template_score(band, template):
    if band.shape[0] < template.shape[0] or band.shape[1] < template.shape[1]:
        return 0.0
    result = cv2.matchTemplate(band, template, cv2.TM_CCOEFF_NORMED)
    _, score, _, _ = cv2.minMaxLoc(result)
    return float(score)


def _reading(active, entered, score, span, vx=None, target=None, t_center=None, t_exit=None, delay=0.0):
    return {
        "active": active,
        "entered": entered,
        "score": score,
        "span": span,
        "vx": vx,
        "target": target,
        "t_center": t_center,
        "t_exit": t_exit,
        "delay": delay,
    }


def _miss(spec, name):
    """The miss box as a bbox, an RGB color, a tolerance and a pixel count. None when not set."""
    if not spec:
        return None
    bbox = spec.get("bbox")
    rgb = _hex(spec.get("color"))
    if not isinstance(bbox, (list, tuple)) or len(bbox) != 4 or rgb is None:
        raise ValueError(f"{name} miss needs bbox: [x1, y1, x2, y2] and color: #RRGGBB.")
    return {
        "bbox": tuple(int(v) for v in bbox),
        "bgr": np.array(rgb[::-1], np.int32),
        "tolerance": float(spec.get("tolerance", 45)),
        "min": int(spec.get("minPixels", 16)),
    }


def _tune(spec, miss, name):
    if not spec:
        return None
    if isinstance(spec, dict) and not spec.get("enabled", True):
        return None
    if miss is None:
        raise ValueError(f"{name} autoTune needs a miss box.")
    tune = {"step": 0.01, "min": 0.0, "max": 0.25}
    for key in tune:
        tune[key] = float(spec.get(key, tune[key]))
    if tune["step"] <= 0 or tune["min"] > tune["max"]:
        raise ValueError(f"{name} autoTune needs a step above 0 and min not above max.")
    return tune


def _miss_shows(frame_bgr, miss):
    band = _band(frame_bgr, miss["bbox"])
    if band is None:
        return False
    gap = band.astype(np.int32) - miss["bgr"]
    near = (gap * gap).sum(axis=2) <= miss["tolerance"] ** 2
    return int(near.sum()) >= miss["min"]


def _verdict(center, span, vx):
    """Before the zone in the direction of travel is early, past it is late, inside is unclear."""
    sign = 1 if vx > 0 else -1
    near, far = (span[0], span[1]) if vx > 0 else (span[1], span[0])
    if (center - near) * sign < 0:
        return "early"
    if (center - far) * sign > 0:
        return "late"
    return "ambiguous"


def _velocity(samples):
    """Least-squares slope of x over t, in px/s."""
    n = len(samples)
    mean_t = sum(t for t, _ in samples) / n
    mean_x = sum(x for _, x in samples) / n
    spread = sum((t - mean_t) ** 2 for t, _ in samples)
    if spread <= 0:
        return 0.0
    return sum((t - mean_t) * (x - mean_x) for t, x in samples) / spread


def _jumped(old, new, jump=_JUMP):
    """The zone moved to a new place, which is what a hit does."""
    if old is None or new is None:
        return False
    return abs((old[0] + old[1]) / 2 - (new[0] + new[1]) / 2) > jump


def _hex(value):
    """RGB for #RRGGBB or RRGGBB, else None. A file path never looks like this."""
    if isinstance(value, str) and re.fullmatch(r"#?[0-9a-fA-F]{6}", value.strip()):
        text = value.strip().lstrip("#")
        return tuple(int(text[i : i + 2], 16) for i in (0, 2, 4))
    return None


def _color(value):
    rgb = _hex(value)
    if rgb is not None:
        return cv2.cvtColor(np.uint8([[rgb[::-1]]]), cv2.COLOR_BGR2HSV)[0, 0].astype(float)
    if isinstance(value, str):
        hsv = cv2.cvtColor(load_template(value), cv2.COLOR_BGR2HSV)
        strong = hsv[:, :, 1] > 80
        if int(strong.sum()) < 5:
            raise ValueError(f"{value} has no color to sample.")
        return np.median(hsv[strong], axis=0)
    if isinstance(value, (list, tuple)) and len(value) == 3:
        return np.array([float(v) for v in value])
    raise ValueError("A zone color must be [h, s, v] or an image.")


def _rows(image_bgr, zone_hsv):
    """Rows of the reference where the zone color sits. None uses the whole box."""
    if image_bgr is None:
        return None
    hsv = cv2.cvtColor(image_bgr, cv2.COLOR_BGR2HSV)
    found = np.where(_near(hsv, zone_hsv).any(axis=1))[0]
    if len(found) == 0:
        return None
    return int(found[0]), int(found[-1]) + 1


def _band(frame_bgr, bbox):
    x1, y1, x2, y2 = bbox
    height, width = frame_bgr.shape[:2]
    if x1 < 0 or y1 < 0 or x2 > width or y2 > height or x2 <= x1 or y2 <= y1:
        return None
    return frame_bgr[y1:y2, x1:x2]


def _near(hsv, target):
    hue, sat, val = (int(target[0]), int(target[1]), int(target[2]))
    distance = np.abs(hsv[:, :, 0].astype(np.int16) - hue)
    distance = np.minimum(distance, 180 - distance)
    return (distance <= 12) & (np.abs(hsv[:, :, 1].astype(np.int16) - sat) <= 90) & (
        np.abs(hsv[:, :, 2].astype(np.int16) - val) <= 90
    )


def _span(runs, gap=6):
    """One zone. Pieces with a target-sized gap between them are one span."""
    if not runs:
        return None
    merged = [runs[0]]
    for run in runs[1:]:
        if run[0] - merged[-1][1] <= 10 * gap:
            merged[-1] = (merged[-1][0], run[1])
        else:
            merged.append(run)
    return max(merged, key=lambda run: run[1] - run[0])


def _remember(zone, span):
    """Keep a few bright pixels from replacing the span they were covered from."""
    old = zone.span
    if old is None:
        zone.span = span
        return
    old_mid = (old[0] + old[1]) / 2
    new_mid = (span[0] + span[1]) / 2
    old_width = old[1] - old[0]
    new_width = span[1] - span[0]
    if abs(old_mid - new_mid) < 40 and new_width < 15 and new_width < old_width:
        return
    zone.span = span


def _overlaps(a, b):
    return a[0] <= b[1] and b[0] <= a[1]


def _runs(cols, gap=6):
    if len(cols) == 0:
        return []
    runs = []
    start = prev = int(cols[0])
    for col in cols[1:]:
        col = int(col)
        if col - prev > gap:
            runs.append((start, prev))
            start = col
        prev = col
    runs.append((start, prev))
    return runs


def _longest(cols, gap=6):
    best = (int(cols[0]), int(cols[0]))
    start = prev = int(cols[0])
    for col in cols[1:]:
        col = int(col)
        if col - prev > gap:
            if prev - start > best[1] - best[0]:
                best = (start, prev)
            start = col
        prev = col
    if prev - start > best[1] - best[0]:
        best = (start, prev)
    return best
