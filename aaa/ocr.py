"""Read words and their boxes off a screenshot."""

from dataclasses import dataclass

import pytesseract
from PIL import Image, ImageChops, ImageEnhance, ImageFilter, ImageOps

# A bright channel becomes ink. Outlined white letters, and colored ones, both qualify.
GRAY_THRESHOLD = 200
# How far a rank letter may sit from a name fragment. A missed word in between
# leaves a gap wider than the letters that did get read.
RANK_REACH = 420

DEFAULT_CONFIDENCE = 60
TIERS = "DCBAS"


@dataclass
class Word:
    text: str
    conf: float
    box: tuple[int, int, int, int]  # left, top, right, bottom


@dataclass
class Region:
    words: list[Word]

    @property
    def text(self):
        return " ".join(word.text for word in self.words)

    @property
    def box(self):
        return union(word.box for word in self.words)

    @property
    def conf(self):
        return sum(word.conf for word in self.words) / len(self.words)


@dataclass
class Hit:
    text: str
    box: tuple[int, int, int, int]


@dataclass
class Loot:
    tier: str
    found: str
    tier_box: tuple[int, int, int, int]
    name_box: tuple[int, int, int, int]
    gap: int


def grayscale(image: Image.Image, threshold: int = GRAY_THRESHOLD) -> Image.Image:
    """Turn outlined text into solid black on white.

    Any channel above the threshold becomes black. That catches white letters
    with a dark border, and letters that are only bright in one channel.
    """
    red, green, blue = image.convert("RGB").split()

    def ink(channel):
        return channel.point(lambda pixel: 0 if pixel > threshold else 255)

    sheet = ImageChops.darker(ImageChops.darker(ink(red), ink(green)), ink(blue))
    sheet = sheet.filter(ImageFilter.EDGE_ENHANCE_MORE)
    sheet = ImageEnhance.Contrast(sheet).enhance(5)
    return sheet.convert("1")


def read_digits(image: Image.Image) -> int | None:
    """Read one number if the plain, black-and-white, and inverted passes agree."""
    big = image.resize((image.width * 4, image.height * 4), Image.Resampling.LANCZOS)
    ink = grayscale(big)
    found = []
    for sheet in (big, ink, ImageOps.invert(ink.convert("L"))):
        try:
            text = pytesseract.image_to_string(
                sheet,
                config="--psm 7 -c tessedit_char_whitelist=0123456789",
            )
        except pytesseract.TesseractNotFoundError:
            raise SystemExit("tesseract is not installed. Install it with: brew install tesseract")
        text = text.strip()
        if text.isdigit():
            found.append(int(text))
    if len(found) == 3 and len(set(found)) == 1:
        return found[0]
    return None


def read(image: Image.Image, min_confidence: float = DEFAULT_CONFIDENCE) -> list[Region]:
    """Read a black-and-white copy, then its inverse.

    White letters with a black or colored border disappear on the color
    screenshot. The inverse catches the same words the other way around.
    """
    ink = grayscale(image)
    words = []
    for sheet in (ink, ImageOps.invert(ink.convert("L"))):
        words.extend(_read_sheet(sheet, min_confidence))
    return _regions(_dedupe(words))


def find_drop(regions: list[Region], image: Image.Image | None = None, tiers: str = TIERS) -> Loot | None:
    """The rank letter on a reward, and the item name beside it.

    Common drops put a small letter on the name's line. Epic and legendary
    drops use a larger colored letter just to the left of the banner title,
    which has to be read on its own.
    """
    ranks = {letter.lower() for letter in tiers if letter.isalpha()}
    beside = _drop_beside(regions, ranks)
    if image is None:
        return beside
    banner = None
    for title in _titles(regions):
        read = _tier_beside(image, title.box, ranks)
        if read is None:
            continue
        letter, glyph = read
        found = Loot(letter, _pretty(title.text), glyph, title.box, max(0, title.box[0] - glyph[2]))
        # The item title is the tall line. "Legendary" and "Artifact" sit above it.
        if banner is None or _height(found.name_box) > _height(banner.name_box):
            banner = found
    return _choose_drop(beside, banner)


def names_match(found: str, name: str) -> bool:
    target = _norm(name)
    return len(target) >= 4 and _shared_run(_norm(found), target) >= 4


def find_loot(regions: list[Region], tier: str, name: str) -> Loot | None:
    """An item whose rank letter sits beside a fragment of its name.

    The rank is its own glyph, so it is often a separate word from the title.
    A fragment is enough: OCR may only catch part of a long name.
    """
    rank = _norm(tier)
    target = _norm(name)
    if len(rank) != 1 or len(target) < 4:
        return None
    words = [word for region in regions for word in region.words]
    fragments = [word for word in words if _fragment(word.text, target)]
    for cluster in _clusters(fragments):
        title = _title(cluster, words, rank)
        near = _rank_near(words, rank, union(word.box for word in title))
        if near:
            gap, letter = near
            return Loot(letter.text, _label(title), letter.box, union(word.box for word in title), gap)
        if _glued_rank(title, rank, target):
            box = union(word.box for word in title)
            return Loot(tier, _label(title), box, box, 0)
    return None


def _drop_beside(regions: list[Region], ranks: set[str]) -> Loot | None:
    words = [word for region in regions for word in region.words]
    best = None
    for word in words:
        got = _norm(word.text)
        if len(got) != 1 or got not in ranks:
            continue
        name_words = _name_right(word, words)
        label = _pretty(_label(name_words))
        if not _item_name(label, len(name_words)):
            continue
        gap = _horizontal_gap(word.box, union(item.box for item in name_words))
        height = max(8, word.box[3] - word.box[1])
        if gap > height * 1.5:
            continue
        found = Loot(got.upper(), label, word.box, union(item.box for item in name_words), gap)
        if best is None or found.gap < best.gap:
            best = found
    return best


def _titles(regions: list[Region]):
    for region in regions:
        words = _without_rank_token(region.words)
        label = _pretty(_label(words))
        if not _item_name(label, len(words)):
            continue
        yield Region(words)


def _without_rank_token(words: list[Word]) -> list[Word]:
    """Drop a broken rank read glued to the front of a banner title, like 'F3' or 'aS'."""
    if len(words) < 2:
        return words
    first = _norm(words[0].text)
    if len(first) <= 2 or any(ch.isdigit() for ch in first):
        return words[1:]
    return words


def _item_name(label: str, word_count: int) -> bool:
    if word_count < 1 or word_count > 5:
        return False
    letters = sum(ch.isalpha() for ch in label)
    if letters < 4:
        return False
    return not _is_label(_norm(label))


def _choose_drop(beside: Loot | None, banner: Loot | None) -> Loot | None:
    """The banner glyph wins on its own line and when the other line is a shorter caption."""
    if banner is None:
        return beside
    if beside is None:
        return banner
    if _height(banner.name_box) > _height(beside.name_box):
        return banner
    if _same_line(beside.name_box, banner.name_box):
        return banner
    return beside


def _same_line(a, b) -> bool:
    overlap = min(a[3], b[3]) - max(a[1], b[1])
    return overlap > 0.5 * min(_height(a), _height(b))


def _is_label(norm: str) -> bool:
    """Rarity captions and the 'tap anywhere' line, including a clipped first letter.

    'Artifact' is often read as the letter A plus 'rtifact'. The leftover is still the caption.
    """
    bits = (
        "artifact",
        "legend",
        "egend",
        "rare",
        "super",
        "uper",
        "epic",
        "trainer",
        "server",
        "adventure",
        "anywhere",
        "way",
    )
    if any(bit in norm for bit in bits):
        return True
    for word in ("artifact", "legendary", "superrare"):
        if len(norm) >= 5 and word.endswith(norm):
            return True
    return False


def _tier_beside(image: Image.Image, name_box, ranks: set[str]):
    """The colored rank glyph in the slot just left of a banner title."""
    left, top, right, bottom = name_box
    height = max(8, bottom - top)
    glyph = (
        max(0, int(left - height * 1.8)),
        max(0, top - height // 4),
        max(0, left - 8),
        bottom + height // 4,
    )
    crop = image.crop(glyph)
    if crop.width < 8 or crop.height < 8:
        return None
    big = crop.resize((crop.width * 4, crop.height * 4), Image.Resampling.LANCZOS)
    ink = grayscale(big)
    votes = []
    for sheet in (big, ink, ImageOps.invert(ink.convert("L"))):
        try:
            text = pytesseract.image_to_string(
                sheet,
                config="--psm 8 -c tessedit_char_whitelist=DCBASdcbas",
            )
        except pytesseract.TesseractNotFoundError:
            raise SystemExit("tesseract is not installed. Install it with: brew install tesseract")
        letters = [ch for ch in text.upper() if ch in {rank.upper() for rank in ranks}]
        if letters:
            votes.append(letters[-1])
    if len(votes) < 2 or len(set(votes)) != 1:
        return None
    return votes[0], glyph


def _height(box) -> int:
    return box[3] - box[1]


def _pretty(text: str) -> str:
    return " ".join("".join(ch if ch.isalnum() else " " for ch in text).split())


def _label(words: list[Word]) -> str:
    return " ".join(word.text for word in sorted(words, key=lambda item: item.box[0]))


def _name_right(letter: Word, words: list[Word]) -> list[Word]:
    """Words on the same line, starting just to the right of the rank letter."""
    chosen = []
    changed = True
    while changed:
        changed = False
        box = union([letter.box] + [word.box for word in chosen])
        for word in words:
            if word is letter or any(word is item for item in chosen):
                continue
            if word.box[0] < letter.box[2] - 4:
                continue
            if _beside(word.box, box):
                chosen.append(word)
                changed = True
    return chosen


def _title(cluster: list[Word], words: list[Word], rank: str) -> list[Word]:
    """The fragment plus short words on the same line, such as a trailing name."""
    chosen = list(cluster)
    changed = True
    while changed:
        changed = False
        box = union(word.box for word in chosen)
        for word in words:
            if any(word is item for item in chosen) or _norm(word.text) == rank:
                continue
            # Keep the rank letter, which sits to the left, out of the name.
            if word.box[0] + 4 < box[0]:
                continue
            if _beside(word.box, box):
                chosen.append(word)
                changed = True
    return chosen


def _read_sheet(image: Image.Image, min_confidence: float) -> list[Word]:
    try:
        data = pytesseract.image_to_data(
            image,
            output_type=pytesseract.Output.DICT,
            config="--psm 11",
        )
    except pytesseract.TesseractNotFoundError:
        raise SystemExit("tesseract is not installed. Install it with: brew install tesseract")

    words = []
    for i, raw in enumerate(data["text"]):
        text = raw.strip()
        if not text or not _norm(text):
            continue
        try:
            conf = float(data["conf"][i])
        except ValueError:
            continue
        if conf < min_confidence:
            continue
        left = int(data["left"][i])
        top = int(data["top"][i])
        words.append(
            Word(
                text=text,
                conf=conf,
                box=(left, top, left + int(data["width"][i]), top + int(data["height"][i])),
            )
        )
    return words


def _dedupe(words: list[Word]) -> list[Word]:
    kept = []
    for word in sorted(words, key=lambda item: item.conf, reverse=True):
        if any(_same_spot(word.box, other.box) for other in kept):
            continue
        kept.append(word)
    return kept


def _same_spot(a, b) -> bool:
    overlap = _intersection(a, b)
    if overlap <= 0:
        return False
    return overlap / min(area(a), area(b)) > 0.45


def find_phrase(regions: list[Region], phrase: str) -> Hit | None:
    target = _norm(phrase)
    if not target:
        return None
    for words in _phrase_sequences(regions):
        hit = _match_words(words, target)
        if hit:
            return hit
    return None


def _match_words(words: list[Word], target: str) -> Hit | None:
    for start in range(len(words)):
        pieces = []
        boxes = []
        for word in words[start:]:
            pieces.append(word.text)
            boxes.append(word.box)
            got = _norm(" ".join(pieces))
            if got == target:
                return Hit(" ".join(pieces), union(boxes))
            if not target.startswith(got):
                break
    return None


def _phrase_sequences(regions: list[Region]):
    ordered = sorted(regions, key=lambda region: (region.box[1], region.box[0]))
    for region in ordered:
        yield region.words
    # Button labels wrap onto a second line, like "Start" over "Adventure!".
    for index, region in enumerate(ordered):
        words = list(region.words)
        last = region
        for nxt in ordered[index + 1 :]:
            if not _stacked(last, nxt):
                continue
            words.extend(nxt.words)
            last = nxt
            yield list(words)
            if len(words) > 8:
                break


def _stacked(above: Region, below: Region) -> bool:
    gap = below.box[1] - above.box[3]
    height = max(8, min(above.box[3] - above.box[1], below.box[3] - below.box[1]))
    if gap < -4 or gap > height * 1.4:
        return False
    return _overlap_width(above.box, below.box) > 0.35


def find_any(regions: list[Region], phrases: list[str]) -> Hit | None:
    for phrase in sorted(phrases, key=lambda item: len(_norm(item)), reverse=True):
        hit = find_phrase(regions, phrase)
        if hit:
            return hit
    return None


def phrase_under(regions: list[Region], x: int, y: int, margin: int = 30) -> str | None:
    hits = [region for region in regions if contains(region.box, x, y, margin)]
    if not hits:
        return None
    region = min(hits, key=lambda item: area(item.box))
    if len(region.words) > 6:
        word = min(region.words, key=lambda item: area(item.box) if contains(item.box, x, y, margin) else 10**9)
        if contains(word.box, x, y, margin):
            return _clean(word.text)
    return _clean_words(region.words)


def screen_label(regions: list[Region], x: int, y: int, margin: int = 30) -> str | None:
    """A short title elsewhere on the screen, used to recognize where an icon tap happened."""
    choices = []
    for region in regions:
        if contains(region.box, x, y, margin):
            continue
        words = [word for word in region.words if not word.text.isdigit()]
        if not words or len(words) > 4:
            continue
        choices.append((region.box[1], words))
    if not choices:
        return None
    choices.sort(key=lambda item: item[0])
    return " ".join(word.text for word in choices[0][1])


def contains(box, x: int, y: int, margin: int = 0) -> bool:
    left, top, right, bottom = box
    return left - margin <= x <= right + margin and top - margin <= y <= bottom + margin


def center(box) -> tuple[int, int]:
    left, top, right, bottom = box
    return (left + right) // 2, (top + bottom) // 2


def union(boxes) -> tuple[int, int, int, int]:
    boxes = list(boxes)
    return (
        min(box[0] for box in boxes),
        min(box[1] for box in boxes),
        max(box[2] for box in boxes),
        max(box[3] for box in boxes),
    )


def area(box) -> int:
    return max(0, box[2] - box[0]) * max(0, box[3] - box[1])


def _intersection(a, b) -> int:
    left = max(a[0], b[0])
    top = max(a[1], b[1])
    right = min(a[2], b[2])
    bottom = min(a[3], b[3])
    if right <= left or bottom <= top:
        return 0
    return (right - left) * (bottom - top)


def _overlap_width(a, b) -> float:
    overlap = min(a[2], b[2]) - max(a[0], b[0])
    if overlap <= 0:
        return 0
    narrow = min(a[2] - a[0], b[2] - b[0])
    if narrow <= 0:
        return 0
    return overlap / narrow


def _regions(words: list[Word]) -> list[Region]:
    rows: list[list[Word]] = []
    for word in sorted(words, key=lambda item: (item.box[1], item.box[0])):
        mid = (word.box[1] + word.box[3]) / 2
        for row in rows:
            top = min(item.box[1] for item in row)
            bottom = max(item.box[3] for item in row)
            if top - 8 <= mid <= bottom + 8:
                row.append(word)
                break
        else:
            rows.append([word])

    regions = []
    for row in rows:
        row.sort(key=lambda item: item.box[0])
        chunk = [row[0]]
        for previous, word in zip(row, row[1:]):
            gap = word.box[0] - previous.box[2]
            height = max(previous.box[3] - previous.box[1], word.box[3] - word.box[1], 1)
            if gap > max(24, height * 0.8):
                regions.append(Region(chunk))
                chunk = [word]
            else:
                chunk.append(word)
        regions.append(Region(chunk))
    regions.sort(key=lambda item: (item.box[1], item.box[0]))
    return regions


def _clean_words(words: list[Word]) -> str:
    kept = list(words)
    while len(kept) > 1 and kept[-1].text.isdigit():
        kept.pop()
    return " ".join(word.text for word in kept)


def _clean(text: str) -> str:
    parts = text.split()
    while len(parts) > 1 and parts[-1].isdigit():
        parts.pop()
    return " ".join(parts)


def _norm(text: str) -> str:
    return "".join(ch for ch in text.lower() if ch.isalnum())


def _fragment(text: str, target: str) -> bool:
    got = _norm(text)
    return len(got) >= 4 and _shared_run(got, target) >= 4


def _shared_run(a: str, b: str) -> int:
    best = 0
    for start in range(len(a)):
        for other in range(len(b)):
            size = 0
            while start + size < len(a) and other + size < len(b) and a[start + size] == b[other + size]:
                size += 1
            if size > best:
                best = size
    return best


def _clusters(words: list[Word]) -> list[list[Word]]:
    groups: list[list[Word]] = []
    for word in sorted(words, key=lambda item: (item.box[1], item.box[0])):
        for group in groups:
            if any(_beside(word.box, other.box) for other in group):
                group.append(word)
                break
        else:
            groups.append([word])
    return groups


def _beside(a, b) -> bool:
    if not _same_line(a, b):
        return False
    height = max(8, min(a[3] - a[1], b[3] - b[1]))
    return _horizontal_gap(a, b) <= height * 1.2


def _same_line(a, b) -> bool:
    overlap = min(a[3], b[3]) - max(a[1], b[1])
    short = min(a[3] - a[1], b[3] - b[1])
    if short <= 0:
        return False
    return overlap / short > 0.4


def _horizontal_gap(a, b) -> int:
    if a[2] < b[0]:
        return b[0] - a[2]
    if b[2] < a[0]:
        return a[0] - b[2]
    return 0


def _rank_near(words: list[Word], rank: str, name_box):
    height = max(8, name_box[3] - name_box[1])
    best = None
    for word in words:
        if _norm(word.text) != rank:
            continue
        if not _same_line(word.box, name_box):
            continue
        gap = _horizontal_gap(word.box, name_box)
        if gap > max(height * 1.5, RANK_REACH):
            continue
        if best is None or gap < best[0]:
            best = (gap, word)
    return best


def _glued_rank(cluster: list[Word], rank: str, target: str) -> bool:
    for word in cluster:
        got = _norm(word.text)
        if got.startswith(rank) and _fragment(got[1:], target):
            return True
    return False
