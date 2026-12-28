"""What may differ between tests/ref and this app, and why. A difference that is not listed fails shots.py, and so does an
entry that nothing needs any more. Pixels are those of the picture: left, top, right, bottom."""
from dataclasses import dataclass
from fnmatch import fnmatch

EVERYWHERE = (0, 0, 10_000, 10_000)


@dataclass
class Known:
    names: str  # which pictures, separated by spaces; * and ? as in a shell
    why: str
    part: tuple = EVERYWHERE  # the difference is inside
    largest: tuple = (10_000, 10_000)  # and no wider and higher than this
    far: int = 255  # and its colours are off by no more than this
    size: bool = False  # it also makes the picture larger or smaller

    def covers(self, name, what):
        """`what`: a rectangle and how far its colours are off, or a word."""
        if not any(fnmatch(name, n) for n in self.names.split()):
            return False
        if isinstance(what, str):
            return what == "size" and self.size
        x0, y0, x1, y1, far = what
        a, b, c, d = self.part
        return far <= self.far and a <= x0 and b <= y0 and x1 <= c and y1 <= d and x1 - x0 <= self.largest[0] and y1 - y0 <= self.largest[1]


GLASS = "The pill has one colour: Rune cannot bend and blur what is behind a window that floats over other programs."
BOX = "The Rust app lost the box of this icon and drew only its arrow and two hairlines."

# Meant to be so, for good.
ACCEPTED = [
    Known("pill-backdrop/*", GLASS, (155, 67, 197, 109), far=100),
    Known("pill-backdrop/recording_*", GLASS, (97, 71, 197, 109), far=100),
    Known("pill-backdrop/cancel_*", GLASS, (53, 71, 197, 109), far=100),
    Known("pill-backdrop/error_*", GLASS, (47, 31, 205, 109), far=100),
    Known("pill-timeline/error_t0500 pill-timeline/error_t0600", "The message comes to rest a moment later, and its arrow with it.",
          (353, 81, 376, 104), far=40),
    Known("tray/tall_gallery", "The button is as wide as its kerned text: 3 pixels less.", (330, 2120, 340, 2175)),
    Known("tray/page_settings-speech-to-text_*", BOX, (60, 198, 90, 228)),
    Known("tray/*stt-cloud*", BOX, (648, 270, 680, 300)),
    Known("tray/tall_settings-cleanup", BOX, (648, 1846, 678, 1872)),
    Known("tray/tall_settings-cleanup", "The line that the lower edge of the field cuts off shows a little more of its letters.",
          (60, 1334, 764, 1342)),
    Known("tray/page_settings-privacy_*", BOX, (717, 891, 746, 920)),
    Known("tray/page_settings-about_*", BOX, (717, 396, 746, 517)),
    Known("tray/home_full_* tray/home_scale1 tray/*settings-cleanup*",
          "Where two strokes of this icon cross, the Rust app painted them twice and so darker.", largest=(8, 8), far=90),
    Known("tray/page_settings-cleanup_*", "The top row of a line of letters that the lower edge of the page cuts off.",
          (60, 1226, 764, 1236)),
    Known("tray/page_settings-privacy_*", "The path of the data folder is that of this computer.", (60, 905, 664, 940)),
    Known("tray/page_settings-about_*", "The path of the data folder is that of this computer.", (60, 410, 664, 445)),
    Known("tray/page_settings-about_* tray/page_confirm_*", "About has one more line, which leads to the licences.",
          (0, 700, 824, 760), size=True),
    Known("moved/tray/page_confirm_*", "The ring around Cancel leaves half a pixel of the button's own edge.", (266, 178, 440, 246), far=70),
    # What it looks like there, MOVED says.
    Known("tray/page_confirm_*", "The question is in the middle of the page, which is higher by that line.", (50, 195, 775, 610)),
]

# Parts that must look the same elsewhere: names, the part in the reference, and how much further down it is here.
# Without the round corners, where the page shows.
MOVED = [("tray/page_confirm_*", (92, 222, 732, 486), 68)]

# Faults of this app, until they are mended.
FAULTS = [
    Known("tray/*", "look: the thin shadow of a switch's knob is only below it, and not at its sides.", (690, 0, 765, 10_000),
          (36, 24), far=30),
    Known("tray/page_hover_row", "look: the line below a row stays when the pointer is on the row.", (118, 497, 766, 502), far=12),
]

# While these move, only the outer edge of what is there is compared, and may be off by so many pixels. The Rust app let
# the parts flow into each other like drops; here they slide out from under each other, so they are elsewhere for a
# moment. At the other times the whole picture counts.
MOVING = {
    "preparing": ((0, 40, 80, 120, 160), 2),
    "recording": ((320,), 4),
    "thinking": ((40, 80, 120, 160, 200), 11),
    "cancel": ((40, 80, 120, 200, 260, 320), 7),
    "cancel-out": ((40, 80, 120), 8),
    "copied": ((0, 40, 80, 120, 160), 11),
    "error": ((0, 40, 80, 120, 160, 200, 260, 320), 7),
}


def moving(name):
    """That number of pixels, or None where nothing moves."""
    if not name.startswith("pill-timeline/"):
        return None
    state, _, t = name.removeprefix("pill-timeline/").rpartition("_t")
    times, room = MOVING[state]
    if int(t) not in times:
        return None
    # A long message was narrow at first in the Rust app, as part of the drop that it grew from.
    return 44 if state == "error" and int(t) < 160 else room
