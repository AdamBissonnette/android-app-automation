"""Zone motion model and scrcpy touch packets. Run: python3 -m unittest"""

import random
import socket
import threading
import time
import unittest

import cv2
import numpy as np

from aaa.minigames.zone import Zone, _color, _hex
from aaa.stream import Screen, _touch, press_range
from aaa.walk import _flatten, scale_to_screen, screen_scale

WIDTH, HEIGHT = 420, 24
SPEED = 400.0
FPS = 60.0


def _bgr(h, s, v):
    return [int(c) for c in cv2.cvtColor(np.uint8([[[h, s, v]]]), cv2.COLOR_HSV2BGR)[0, 0]]


ACTIVE, ZONE, TARGET = (100, 255, 255), (27, 201, 254), (4, 210, 215)


MISS = {"bbox": [10, 30, 50, 50], "color": "#FD4544"}


def frame(zone, center, half=7, miss=False):
    img = np.zeros((HEIGHT + 40, WIDTH, 3), np.uint8)
    if miss:
        img[30:50, 10:50] = [68, 69, 253]
    img[0:6, 0:6] = _bgr(*ACTIVE)
    img[8:20, zone[0] : zone[1] + 1] = _bgr(*ZONE)
    left = int(round(center)) - half
    img[8:20, left : left + 2 * half] = _bgr(*TARGET)
    return img


def make(**extra):
    step = {"bbox": [0, 0, WIDTH, HEIGHT], "active": list(ACTIVE), "zone": list(ZONE), "targetColor": list(TARGET)}
    step.update(extra)
    return Zone(step)


def run(zone, path, zones=None, dt=1 / FPS, start=0.0):
    """Feed positions at dt apart. Returns [(time, center, reading)] for every tap."""
    taps = []
    for i, center in enumerate(path):
        now = start + i * dt
        span = zones(now) if zones else None
        reading = zone.update(frame(span or ZONE_SPAN, center), now=now)
        if reading["entered"]:
            taps.append((now, center, reading))
    return taps


ZONE_SPAN = (200, 211)


def sweep(a, b, speed=SPEED, dt=1 / FPS):
    n = int(abs(b - a) / speed / dt)
    return [a + (b - a) * i / n for i in range(n + 1)]


class ZoneTests(unittest.TestCase):
    def check_lands(self, zone, taps, span, lead, direction):
        self.assertEqual(len(taps), 1)
        _, center, reading = taps[0]
        landing = center + direction * SPEED * (reading["delay"] + lead)
        self.assertTrue(span[0] <= landing <= span[1], f"lands at {landing:.1f}, zone {span}")
        self.assertAlmostEqual(reading["t_center"], reading["delay"] + lead, delta=1.5 / FPS)

    def test_crosses_wide_and_tiny_zones_both_ways(self):
        lead = 0.06
        for span in ((150, 269), (200, 211)):
            for direction, path in ((1, sweep(20, 400)), (-1, sweep(400, 20))):
                with self.subTest(span=span, direction=direction):
                    global ZONE_SPAN
                    ZONE_SPAN = span
                    zone = make(timing=lead)
                    self.check_lands(zone, run(zone, path), span, lead, direction)

    def test_edge_aim_fires_before_center(self):
        global ZONE_SPAN
        ZONE_SPAN = (150, 269)
        center = run(make(timing=0.03), sweep(20, 400))[0][1]
        edge = run(make(timing=0.03, aim="edge"), sweep(20, 400))[0][1]
        self.assertLess(edge, center - 40)

    def test_late_tap_is_skipped_when_target_is_leaving(self):
        # Seen outside, then a long gap, and the target is already beside the zone with
        # less time left inside than a 40ms tap needs.
        for timing, taps in ((0.04, 0), (0.0, 1)):
            with self.subTest(timing=timing):
                zone = make(timing=timing)
                entered = [
                    zone.update(frame((200, 211), c), now=now)["entered"]
                    for now, c in ((0.0, 140), (0.05, 160), (0.15, 200), (0.20, 220), (0.25, 240))
                ]
                self.assertEqual(entered.count(True), taps)

    def test_bounce_reverses_velocity_and_hits_on_return(self):
        global ZONE_SPAN
        ZONE_SPAN = (250, 261)
        path = sweep(20, 390) + sweep(390, 20)[1:]
        zone = make(timing=0.05)
        speeds, taps = [], []
        for i, center in enumerate(path):
            reading = zone.update(frame(ZONE_SPAN, center), now=i / FPS)
            speeds.append(reading["vx"])
            if reading["entered"]:
                taps.append((center, reading))
        self.assertEqual(len(taps), 2)
        self.assertGreater(taps[0][1]["vx"], 0)
        self.assertLess(taps[1][1]["vx"], 0)
        for (center, reading), sign in zip(taps, (1, -1)):
            self.assertTrue(250 <= center + sign * SPEED * (0.05 + reading["delay"]) <= 261)

    def test_zone_jump_after_a_tap_rearms_inside_the_cooldown(self):
        first, second = (150, 161), (210, 221)
        zone = make(timing=0.05)
        taps = run(zone, sweep(20, 400), zones=lambda now: first if now < 0.44 else second)
        self.assertEqual(len(taps), 2)
        fired = [now + reading["delay"] for now, _, reading in taps]
        self.assertLess(fired[1] - fired[0], zone.cooldown)

    def test_cooldown_blocks_a_second_tap_without_a_jump(self):
        global ZONE_SPAN
        ZONE_SPAN = (150, 161)
        taps = run(make(timing=0.05), sweep(20, 400))
        self.assertEqual(len(taps), 1)

    def test_aim_must_be_known(self):
        with self.assertRaises(ValueError):
            make(aim="left")


def feed(zone, path, span, miss_at=(), dt=1 / FPS):
    """Frames at dt apart with the miss color on the listed frame numbers. Returns every reading."""
    readings = []
    for i, center in enumerate(path):
        readings.append(zone.update(frame(span(i) if callable(span) else span, center, miss=i in miss_at), now=i * dt))
    return readings


def first(readings, key):
    return next(i for i, r in enumerate(readings) if r[key])


class MissTests(unittest.TestCase):
    span = (200, 211)

    def test_hex_colors(self):
        self.assertEqual(_hex("#FD4544"), (253, 69, 68))
        self.assertEqual(_hex("fd4544"), (253, 69, 68))
        self.assertIsNone(_hex("output/f/buttons/bar.png"))
        self.assertIsNone(_hex("#FD45"))
        self.assertEqual(list(_color("#FF0000")), [0, 255, 255])

    def test_miss_needs_bbox_and_a_hex_color(self):
        for bad in ({"bbox": [1, 2, 3, 4]}, {"color": "#FD4544"}, {"bbox": [1, 2, 3, 4], "color": "red"}):
            with self.assertRaises(ValueError):
                make(miss=bad)
        with self.assertRaises(ValueError):
            make(autoTune={"enabled": True})

    def test_a_flash_counts_once_and_a_second_one_after_a_gap_counts_again(self):
        zone = make(miss=MISS)
        # 4 clear frames between the first two flashes, as in the recording
        shown = set(range(40, 59)) | set(range(63, 82)) | set(range(100, 119))
        readings = feed(zone, [20] * 130, self.span, miss_at=shown)
        self.assertEqual([i for i, r in enumerate(readings) if r["miss"]], [40, 63, 100])

    def test_a_flicker_inside_one_flash_is_not_a_second_miss(self):
        zone = make(miss=MISS)
        shown = (set(range(40, 60)) | set(range(61, 80))) - {50}
        readings = feed(zone, [20] * 90, self.span, miss_at=shown)
        self.assertEqual([i for i, r in enumerate(readings) if r["miss"]], [40])

    def test_color_below_min_pixels_is_not_a_miss(self):
        zone = make(miss={**MISS, "minPixels": 5000})
        self.assertEqual([r["miss"] for r in feed(zone, [20] * 50, self.span, miss_at=set(range(40, 50)))].count(True), 0)

    def test_zone_jump_after_a_tap_is_a_hit(self):
        zone = make(timing=0.06, miss=MISS)
        tap = first(feed(make(timing=0.06), sweep(20, 400), self.span), "entered")
        readings = feed(zone, sweep(20, 400), lambda i: self.span if i < tap + 4 else (300, 311))
        self.assertEqual([r["outcome"] for r in readings if r["outcome"]], ["hit"])
        self.assertEqual(zone.timing, 0.06)

    def settle(self, timing, miss_after, **tune):
        zone = make(timing=timing, miss=MISS, autoTune={"step": 0.01, **tune})
        tap = first(feed(make(timing=timing), sweep(20, 400), self.span), "entered")
        readings = feed(zone, sweep(20, 400), self.span, miss_at={tap + miss_after})
        return zone, [r for r in readings if r["outcome"]]

    def test_miss_before_the_zone_is_early_and_lowers_timing(self):
        zone, events = self.settle(0.06, 1)
        self.assertEqual([(e["outcome"], e["miss_reason"]) for e in events], [("miss", "early")])
        self.assertAlmostEqual(zone.timing, 0.05)
        self.assertAlmostEqual(events[0]["timing_was"], 0.06)

    def test_miss_after_the_zone_is_late_and_raises_timing(self):
        zone, events = self.settle(0.06, 12)
        self.assertEqual([(e["outcome"], e["miss_reason"]) for e in events], [("miss", "late")])
        self.assertAlmostEqual(zone.timing, 0.07)

    def test_timing_stays_between_min_and_max(self):
        zone, events = self.settle(0.05, 1, min=0.05)
        self.assertEqual(events[0]["miss_reason"], "early")
        self.assertEqual(zone.timing, 0.05)
        zone, events = self.settle(0.25, 30, max=0.25)
        self.assertEqual(events[0]["miss_reason"], "late")
        self.assertEqual(zone.timing, 0.25)

    def test_miss_with_no_tap_changes_nothing(self):
        zone = make(timing=0.06, miss=MISS, autoTune={})
        readings = feed(zone, [20] * 60, self.span, miss_at=set(range(40, 50)))
        self.assertTrue(readings[40]["miss"])
        self.assertIsNone(readings[40]["outcome"])
        self.assertEqual(zone.timing, 0.06)

    def test_bounce_between_tap_and_miss_is_ambiguous(self):
        zone = make(timing=0.06, miss=MISS, autoTune={})
        path = sweep(20, 260) + sweep(260, 150)[1:]
        readings = feed(zone, path, self.span, miss_at={39})
        events = [r for r in readings if r["outcome"]]
        self.assertEqual([e["miss_reason"] for e in events], ["ambiguous"])
        self.assertEqual(zone.timing, 0.06)


class TinyZoneTests(unittest.TestCase):
    """A 12px zone under a 42px bobber at 600px/s, over smooth and jittery frame times."""

    span = (200, 211)
    center = 205.5
    speed = 600.0

    def frame_times(self, jitter, phase, seed):
        rng = random.Random(seed)
        now = phase
        while True:
            yield now
            now += rng.uniform(0.028, 0.033) if jitter else 1 / FPS

    def position(self, t, direction, wall=None):
        """Bobber at time t. It starts at 20 going right, or at 400 going left, and bounces off wall."""
        start, end = (20, 400) if direction > 0 else (400, 20)
        travelled = self.speed * t
        if wall is None or travelled <= abs(wall - start):
            return start + direction * travelled
        return wall - direction * (travelled - abs(wall - start))

    def play(self, direction, jitter, phase, seed, wall=None, duration=1.4, timing=0.06):
        zone = make(timing=timing)
        taps = []
        for now in self.frame_times(jitter, phase, seed):
            if now > duration:
                break
            x = self.position(now, direction, wall)
            if not 10 <= x <= 410:
                continue
            reading = zone.update(frame(self.span, x, half=21), now=now)
            if reading["entered"]:
                fire = now + reading["delay"]
                landing = self.position(fire + timing, direction, wall)
                taps.append((fire, landing, reading))
        return taps

    def test_no_pass_is_skipped_and_every_tap_lands_on_the_zone(self):
        for direction in (1, -1):
            for jitter in (False, True):
                for k in range(12):
                    with self.subTest(direction=direction, jitter=jitter, k=k):
                        taps = self.play(direction, jitter, k / 12 / FPS, seed=k, duration=0.7)
                        self.assertEqual(len(taps), 1)
                        self.assertLessEqual(abs(taps[0][1] - self.center), 4.0)

    def test_delay_is_scheduled_inside_the_lookahead(self):
        taps = [tap for k in range(12) for tap in self.play(1, False, k / 12 / FPS, seed=k, duration=0.7)]
        delays = [reading["delay"] for _, _, reading in taps]
        self.assertTrue(all(0 <= d <= 0.05 for d in delays))
        self.assertGreater(max(delays), 0.005)

    def test_return_pass_after_a_wall_bounce_is_not_skipped(self):
        for wall in (400, 300, 260):
            for jitter in (False, True):
                for k in range(12):
                    with self.subTest(wall=wall, jitter=jitter, k=k):
                        taps = self.play(1, jitter, k / 12 / FPS, seed=k, wall=wall, duration=1.5)
                        self.assertEqual([tap[2]["vx"] > 0 for tap in taps], [True, False])
                        for _, landing, _ in taps:
                            # Near the wall a late frame leaves no room to be exact, but it still overlaps.
                            self.assertLessEqual(abs(landing - self.center), 8.0)

    def test_a_one_frame_kick_after_a_tap_is_not_a_new_pass(self):
        path = sweep(20, 400)
        span = (150, 269)
        tap = first(feed(make(timing=0.06), path, span), "entered")
        kicked = list(path)
        kicked[tap + 3] -= 20
        taps = [r for r in feed(make(timing=0.06), kicked, span) if r["entered"]]
        self.assertEqual(len(taps), 1)

    def test_reversal_clears_a_held_pass(self):
        zone = make(timing=0.06)
        zone.latched, zone.armed = True, False
        for i, x in enumerate((60, 70, 80, 90, 85, 75)):
            zone.update(frame(self.span, x, half=21), now=i / FPS)
        self.assertFalse(zone.latched)
        self.assertTrue(zone.armed)


class StreamTests(unittest.TestCase):
    def test_touch_packet_bytes(self):
        down = _touch(0, 540, 1832, 1080, 2400)
        up = _touch(1, 540, 1832, 1080, 2400)
        head = bytes([2, 0]) + (-2).to_bytes(8, "big", signed=True) + (540).to_bytes(4, "big") + (1832).to_bytes(4, "big")
        tail = (1080).to_bytes(2, "big") + (2400).to_bytes(2, "big")
        self.assertEqual(len(down), 32)
        self.assertEqual(down, head + tail + b"\xff\xff" + bytes(8))
        self.assertEqual(up, bytes([2, 1]) + head[2:] + tail + b"\x00\x00" + bytes(8))

    def test_press_range_parsing(self):
        self.assertEqual(press_range(None), (0.025, 0.040))
        self.assertEqual(press_range({"min": 0.03, "max": 0.05}), (0.03, 0.05))
        self.assertEqual(press_range({"min": 0.05, "max": 0.03}), (0.03, 0.05))
        self.assertEqual(press_range(0.03), (0.03, 0.03))
        low, high = press_range(0.03, 0.01)
        self.assertAlmostEqual(low, 0.02)
        self.assertAlmostEqual(high, 0.04)
        for bad in ("fast", 0, {"min": -1, "max": 0.1}):
            with self.assertRaises(ValueError):
                press_range(bad)

    def screen(self):
        screen = Screen()
        near, far = socket.socketpair()
        far.settimeout(2)
        screen._ctrl_sock = near
        screen._width, screen._height = 1080, 2400
        self.addCleanup(near.close)
        self.addCleanup(far.close)
        return screen, far

    def test_tap_clamps_and_sends_down_then_up(self):
        screen, far = self.screen()
        self.assertTrue(screen.has_control())
        self.assertTrue(screen.tap_async(5000, -3, duration=(0.02, 0.02)))
        data = b""
        while len(data) < 64:
            data += far.recv(64 - len(data))
        self.assertEqual(data[:32], _touch(0, 1079, 0, 1080, 2400))
        self.assertEqual(data[32:], _touch(1, 1079, 0, 1080, 2400))

    def test_delayed_tap_holds_the_slot_and_waits(self):
        screen, far = self.screen()
        start = time.perf_counter()
        self.assertTrue(screen.tap_async(10, 10, duration=0.01, delay=0.06))
        self.assertFalse(screen.tap_async(20, 20))
        far.settimeout(0.02)
        with self.assertRaises(socket.timeout):
            far.recv(32)
        far.settimeout(2)
        down = far.recv(32)
        self.assertGreaterEqual(time.perf_counter() - start, 0.055)
        self.assertEqual(down, _touch(0, 10, 10, 1080, 2400))
        self.assertEqual(far.recv(32), _touch(1, 10, 10, 1080, 2400))
        time.sleep(0.01)
        self.assertTrue(screen.tap_async(30, 30, duration=0.01))

    def test_no_control_socket_returns_false(self):
        self.assertFalse(Screen().tap_async(1, 1))

    def test_overlapping_taps_are_skipped_while_pressed(self):
        screen, far = self.screen()
        self.assertTrue(screen.tap_async(10, 10, duration=0.15))
        time.sleep(0.03)
        self.assertFalse(screen.tap_async(20, 20))
        self.assertFalse(screen.tap_async(30, 30))
        time.sleep(0.25)
        self.assertTrue(screen.tap_async(40, 40, duration=0.01))
        time.sleep(0.1)
        far.settimeout(0.2)
        data = b""
        try:
            while True:
                chunk = far.recv(4096)
                if not chunk:
                    break
                data += chunk
        except socket.timeout:
            pass
        self.assertEqual(len(data), 128)
        self.assertEqual([data[i + 1] for i in range(0, 128, 32)], [0, 1, 0, 1])
        self.assertEqual(data[:32], _touch(0, 10, 10, 1080, 2400))
        self.assertEqual(data[64:96], _touch(0, 40, 40, 1080, 2400))


LIVE = (1080, 2400)
MODE = {
    "screen": [960, 2142],
    "defaultTapX": 481,
    "defaultTapY": 1832,
    "maxY": 1960,
    "jitter": 20,
    "idle": {"x": 705, "y": 1693},
    "spot": {"x": 540, "y": 1830},
    "torches": [430, 1940, 570, 2000],
    "steps": [
        {
            "name": "zone",
            "type": "zone",
            "bbox": [244, 1558, 732, 1613],
            "miss": {"bbox": [466, 570, 580, 650], "minPixels": 200},
        },
        {"name": "reel", "type": "tap", "jitter": [20, 4]},
        {"name": "reward", "type": "tap", "tapX": 483, "tapY": 1937},
    ],
}


class ScreenScaleTests(unittest.TestCase):
    def test_same_size_or_no_screen_is_the_same_object(self):
        self.assertIs(scale_to_screen(MODE, (960, 2142)), MODE)
        self.assertIs(scale_to_screen(MODE, None), MODE)
        no_screen = {k: v for k, v in MODE.items() if k != "screen"}
        self.assertIs(scale_to_screen(no_screen, LIVE), no_screen)
        self.assertEqual(screen_scale(no_screen, LIVE), (1.0, 1.0))

    def test_other_size_scales_positions_boxes_and_counts(self):
        sx, sy = 1080 / 960, 2400 / 2142
        out = scale_to_screen(MODE, LIVE)
        self.assertEqual((out["defaultTapX"], out["defaultTapY"], out["maxY"]), (round(481 * sx), round(1832 * sy), round(1960 * sy)))
        self.assertEqual(out["idle"], {"x": round(705 * sx), "y": round(1693 * sy)})
        self.assertEqual(out["spot"], {"x": round(540 * sx), "y": round(1830 * sy)})
        self.assertEqual(out["torches"], [round(430 * sx), round(1940 * sy), round(570 * sx), round(2000 * sy)])
        self.assertEqual(out["jitter"], [round(20 * sx), round(20 * sy)])
        zone, reel, reward = out["steps"]
        self.assertEqual(zone["bbox"], [round(244 * sx), round(1558 * sy), round(732 * sx), round(1613 * sy)])
        self.assertEqual(zone["miss"]["bbox"], [round(466 * sx), round(570 * sy), round(580 * sx), round(650 * sy)])
        self.assertEqual(zone["miss"]["minPixels"], max(1, round(200 * sx * sy)))
        self.assertAlmostEqual(zone["_scale_x"], sx)
        self.assertEqual(reel["jitter"], [round(20 * sx), round(4 * sy)])
        self.assertEqual((reward["tapX"], reward["tapY"]), (round(483 * sx), round(1937 * sy)))
        self.assertEqual(MODE["steps"][0]["bbox"], [244, 1558, 732, 1613])

    def test_bad_screen_is_rejected(self):
        for bad in ([960], [960, 0], "960x2142", [960, -1], [True, 2], [960, 2142, 1]):
            with self.subTest(screen=bad), self.assertRaises(ValueError):
                screen_scale({**MODE, "screen": bad}, LIVE)

    def test_mode_screen_overrides_the_top_level_one(self):
        config = {"screen": [1, 1], "modes": {"a": {}, "b": {"screen": [960, 2142]}}}
        self.assertEqual(_flatten(config, "a")["screen"], [1, 1])
        self.assertEqual(_flatten(config, "b")["screen"], [960, 2142])

    def test_zone_thresholds_follow_the_width(self):
        plain = make()
        wide = Zone({"bbox": [0, 0, WIDTH, HEIGHT], "active": list(ACTIVE), "zone": list(ZONE), "targetColor": list(TARGET)}, 1.125)
        self.assertEqual((plain.min_speed, plain.bounce, plain.jump, plain.min_width, plain.gap), (20.0, 2, 25, 8, 6))
        self.assertEqual((wide.min_speed, wide.bounce, wide.jump), (22.5, 2.25, 28.125))


if __name__ == "__main__":
    unittest.main()

